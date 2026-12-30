package com.sensorlab.android.recorder

import com.sensorlab.android.core.model.ChannelCounters
import com.sensorlab.android.core.model.EventCode
import com.sensorlab.android.core.model.EventRecord
import com.sensorlab.android.core.model.EventSeverity
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.Logx
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Counters for one channel, thread safe and cheap to snapshot. */
class ChannelCounterBlock(val channelKey: String, val modality: Modality) {
    val offered = AtomicLong(0)
    val written = AtomicLong(0)
    val droppedQueueFull = AtomicLong(0)
    val writeErrors = AtomicLong(0)

    fun snapshot(): ChannelCounters = ChannelCounters(
        channelKey = channelKey,
        modality = modality,
        offered = offered.get(),
        written = written.get(),
        droppedQueueFull = droppedQueueFull.get(),
        writeErrors = writeErrors.get(),
    )
}

data class WriterCloseResult(
    val rowsPerFile: Map<String, Long>,
    val bytesPerFile: Map<String, Long>,
    val fileSha256: Map<String, String>,
    val counters: List<ChannelCounters>,
    val completedCleanly: Boolean,
    val finalized: Boolean,
    val notes: List<String>,
)

/**
 * Single background writer for one session.
 *
 * - The bounded queue protects the acquisition threads; a full queue increments an explicit
 *   per-channel drop counter and emits a rate limited QUEUE_OVERFLOW event.
 * - Every record is opened against a per-file buffered writer; the writer thread is the only thread
 *   that touches files, so record ordering inside a file follows enqueue order.
 * - Nothing is silently discarded: drops, write errors and open failures are all counted.
 */
class SessionWriter(
    private val sessionDir: File,
    capacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val flushEveryRecords: Int = 256,
    private val closeTimeoutMillis: Long = 20_000L,
) {
    private val queueCapacity: Int = capacity.coerceAtLeast(1024)
    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 60000
        private const val TAG = "SessionWriter"
    }

    private class FileSink(val file: File, val writer: BufferedWriter) {
        var rows: Long = 0
        var chars: Long = 0
    }

    private val queue = ArrayBlockingQueue<LabRecord>(capacity.coerceAtLeast(1024))
    private val counters = ConcurrentHashMap<String, ChannelCounterBlock>()
    private val sinks = HashMap<String, FileSink>()
    private val rowsPerFile = LinkedHashMap<String, Long>()
    private val bytesPerFile = LinkedHashMap<String, Long>()
    private val notes = ArrayList<String>()
    private val droppedTotal = AtomicLong(0)
    private val writtenTotal = AtomicLong(0)
    @Volatile private var running = true
    private var lastOverflowEventAt = 0L
    private var thread: Thread? = null
    private val lifecycleLock = Any()
    private val closeLock = Any()
    private var closed = false
    private var finalized = false
    private var finalResult: WriterCloseResult? = null
    private var writerFailure = false

    fun start() {
        synchronized(lifecycleLock) {
            if (thread != null || closed) return
            val t = Thread({ runWriterLoop() }, "sensorlab-session-writer")
            t.priority = Thread.NORM_PRIORITY
            t.isDaemon = false
            thread = t
            t.start()
        }
        Logx.i(TAG, "writer started dir=${sessionDir.absolutePath} capacity=${queue.remainingCapacity()}")
    }

    fun counterFor(channelKey: String, modality: Modality): ChannelCounterBlock =
        counters.getOrPut(channelKey) { ChannelCounterBlock(channelKey, modality) }

    /** Enqueues a record. Returns false when the bounded queue is full (drop is counted). */
    fun offer(record: LabRecord): Boolean = synchronized(lifecycleLock) {
        val block = counterFor(record.channelKey, record.modality)
        block.offered.incrementAndGet()
        if (closed) {
            block.droppedQueueFull.incrementAndGet()
            droppedTotal.incrementAndGet()
            return@synchronized false
        }
        val accepted = queue.offer(record)
        if (!accepted) {
            block.droppedQueueFull.incrementAndGet()
            droppedTotal.incrementAndGet()
        }
        accepted
    }

    fun queueDepth(): Int = queue.size
    fun queueCapacity(): Int = queueCapacity
    fun remainingCapacity(): Int = queue.remainingCapacity()
    fun droppedCount(): Long = droppedTotal.get()
    fun writtenCount(): Long = writtenTotal.get()

    fun counterSnapshot(): List<ChannelCounters> = counters.values.map { it.snapshot() }.sortedBy { it.channelKey }

    /** Bytes currently on disk for this session (cheap enough to poll from the UI). */
    fun bytesOnDisk(): Long = sessionDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun runWriterLoop() {
        try {
            while (running) {
                val first = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                writeRecord(first)
                var drained = 0
                while (drained < 512) {
                    val next = queue.poll() ?: break
                    writeRecord(next)
                    drained++
                }
                maybeEmitOverflowEvent()
            }
        } catch (t: Throwable) {
            writerFailure = true
            notes.add("writer loop failed: ${t.javaClass.simpleName}: ${t.message}")
            Logx.e(TAG, "writer loop failed", t)
        } finally {
            drainRemaining()
            closeAllSinks()
        }
    }

    private fun maybeEmitOverflowEvent() {
        val now = System.currentTimeMillis()
        if (now - lastOverflowEventAt < 1000L) return
        val dropped = droppedTotal.get()
        if (dropped == 0L) return
        if (dropped == lastReportedDrops) return
        lastReportedDrops = dropped
        lastOverflowEventAt = now
        val detail = "bounded queue overflow, cumulative dropped=$dropped, queue=${queue.size}/${queueCapacity}"
        writeRecordDirect(
            EventRecord(
                seq = -1L,
                receiveNanos = 0L,
                sessionElapsedNanos = -1L,
                severity = EventSeverity.WARN,
                code = EventCode.QUEUE_OVERFLOW,
                detail = detail,
            )
        )
    }

    private var lastReportedDrops = 0L

    private fun drainRemaining() {
        try {
            var remaining = 0
            while (true) {
                val record = queue.poll() ?: break
                writeRecord(record)
                remaining++
                if (remaining > 2_000_000) break
            }
            flushAll()
        } catch (t: Throwable) {
            notes.add("drain failed: ${t.message}")
        }
    }

    private fun writeRecord(record: LabRecord) {
        try {
            val sink = sinkFor(record)
            val row = record.csvRow()
            sink.writer.write(row)
            sink.writer.newLine()
            sink.rows++
            sink.chars += row.length + 2
            rowsPerFile[record.relPath] = sink.rows
            counterFor(record.channelKey, record.modality).written.incrementAndGet()
            writtenTotal.incrementAndGet()
            if (sink.rows % flushEveryRecords == 0L) sink.writer.flush()
        } catch (t: Throwable) {
            writerFailure = true
            counterFor(record.channelKey, record.modality).writeErrors.incrementAndGet()
            notes.add("write error ${record.relPath}: ${t.javaClass.simpleName}: ${t.message}")
            Logx.e(TAG, "write error ${record.relPath}", t)
        }
    }

    private fun writeRecordDirect(record: LabRecord) {
        try {
            val sink = sinkFor(record)
            sink.writer.write(record.csvRow())
            sink.writer.newLine()
            sink.rows++
            rowsPerFile[record.relPath] = sink.rows
            writtenTotal.incrementAndGet()
        } catch (t: Throwable) {
            Logx.e(TAG, "direct write failed", t)
        }
    }

    private fun sinkFor(record: LabRecord): FileSink {
        val existing = sinks[record.relPath]
        if (existing != null) return existing
        val file = File(sessionDir, record.relPath)
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val writer = BufferedWriter(
            OutputStreamWriter(FileOutputStream(file, false), Charsets.UTF_8),
            64 * 1024,
        )
        writer.write(record.csvHeader())
        writer.newLine()
        val sink = FileSink(file, writer)
        sinks[record.relPath] = sink
        return sink
    }

    private fun flushAll() {
        for (sink in sinks.values) {
            try { sink.writer.flush() } catch (t: Throwable) {
                writerFailure = true
                notes.add("flush failed: ${t.message}")
            }
        }
    }

    private fun closeAllSinks(): Boolean {
        var success = true
        for (sink in sinks.values) {
            try {
                sink.writer.flush()
                sink.writer.close()
            } catch (t: Throwable) {
                success = false
                writerFailure = true
                notes.add("close failed: ${t.message}")
            }
        }
        return success
    }

    /** Stops the writer, drains the queue and closes every file. Idempotent. */
    fun close(): WriterCloseResult = synchronized(closeLock) {
        if (finalized) {
            return@synchronized finalResult ?: WriterCloseResult(rowsPerFile, bytesPerFile, emptyMap(), counterSnapshot(), false, false, notes.toList())
        }
        synchronized(lifecycleLock) {
            closed = true
            running = false
        }

        val t = thread
        if (t != null) {
            try {
                // The worker owns every sink. Never close or hash files while it may still be writing.
                t.join(closeTimeoutMillis.coerceAtLeast(0L))
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                notes.add("writer close interrupted; files left open because worker termination is unconfirmed")
                return@synchronized WriterCloseResult(rowsPerFile, bytesPerFile, emptyMap(), counterSnapshot(), false, false, notes.toList())
            }
            if (t.isAlive) {
                notes.add("writer did not terminate within ${closeTimeoutMillis.coerceAtLeast(0L)} ms; files left open and session is incomplete")
                return@synchronized WriterCloseResult(rowsPerFile, bytesPerFile, emptyMap(), counterSnapshot(), false, false, notes.toList())
            }
        } else {
            drainRemaining()
        }

        if (t?.isAlive == true) {
            notes.add("writer thread did not terminate; files left open for safe retry")
            return@synchronized WriterCloseResult(rowsPerFile, bytesPerFile, emptyMap(), counterSnapshot(), false, false, notes.toList())
        }

        val closedSuccessfully = if (t == null) closeAllSinks() else true
        val sha = LinkedHashMap<String, String>()
        for ((rel, sink) in sinks) {
            bytesPerFile[rel] = sink.file.length()
            if (sink.file.length() <= 64L * 1024L * 1024L) {
                try { sha[rel] = SessionStorage.sha256(sink.file) } catch (te: Throwable) { notes.add("sha256 failed $rel: ${te.message}") }
            } else {
                notes.add("sha256 skipped for large file $rel")
            }
        }
        val completedCleanly = closedSuccessfully && !writerFailure && counterSnapshot().none { it.writeErrors > 0 }
        if (!completedCleanly) notes.add("writer reported one or more write, flush, or close failures")
        val result = WriterCloseResult(rowsPerFile, bytesPerFile, sha, counterSnapshot(), completedCleanly, true, notes.toList())
        finalResult = result
        finalized = true
        Logx.i(TAG, "writer closed rows=${rowsPerFile.values.sum()} files=${sinks.size} drops=${droppedTotal.get()}")
        result
    }
}
