package com.sensorlab.android.recorder

import com.sensorlab.android.core.model.ClockDomain
import com.sensorlab.android.core.model.EventRecord
import com.sensorlab.android.core.model.EventSeverity
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.SensorSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sample(seq: Long, key: String = "accel", modality: Modality = Modality.IMU): SensorSample =
        SensorSample(
            seq = seq,
            channelKey = key,
            modality = modality,
            sensorType = 1,
            typeName = "accelerometer",
            sensorName = "test-sensor",
            timestampNanos = seq * 10_000_000L,
            clockDomain = ClockDomain.BOOTTIME,
            receiveNanos = seq * 10_000_000L + 5_000L,
            sessionElapsedNanos = seq * 10_000_000L,
            values = doubleArrayOf(1.0, 2.0, 3.0),
            biasEstimate = null,
            accuracy = 3,
            flags = 0,
        )

    @Test
    fun writesHeaderAndRowsAndCounts() {
        val dir = tempFolder.newFolder("session")
        val writer = SessionWriter(dir, capacity = 1024)
        writer.start()
        for (i in 1..10) assertTrue(writer.offer(sample(i.toLong())))
        val result = writer.close()
        assertTrue(result.completedCleanly)
        val file = java.io.File(dir, "imu/accel.csv")
        assertTrue(file.exists())
        val lines = file.readLines()
        assertEquals(11, lines.size) // header + 10 rows
        assertTrue(lines[0].startsWith("seq,timestamp_ns,receive_nanos,session_elapsed_nanos,accuracy"))
        assertTrue(lines[1].startsWith("1,10000000,10005000,10000000,3"))
        assertEquals(10L, result.rowsPerFile["imu/accel.csv"])
        val counter = result.counters.first { it.channelKey == "accel" }
        assertEquals(10L, counter.offered)
        assertEquals(10L, counter.written)
        assertEquals(0L, counter.droppedQueueFull)
        assertTrue(result.fileSha256.containsKey("imu/accel.csv"))
        assertTrue(result.fileSha256["imu/accel.csv"]!!.length == 64)
    }

    @Test
    fun overflowIsCountedExplicitlyNeverSilent() {
        val dir = tempFolder.newFolder("crash")
        // Tiny queue but the writer thread is not started yet, so every offer beyond capacity drops.
        val writer = SessionWriter(dir, capacity = 1024)
        var offered = 0
        var accepted = 0
        for (i in 1..2000) {
            offered++
            if (writer.offer(sample(i.toLong()))) accepted++
        }
        val result = writer.close()
        val counter = result.counters.first { it.channelKey == "accel" }
        assertEquals(offered.toLong(), counter.offered)
        assertEquals(accepted.toLong(), counter.written)
        assertTrue("drops must be counted", counter.droppedQueueFull > 0)
    }

    @Test
    fun eventRecordsGoToSystemEventsFile() {
        val dir = tempFolder.newFolder("events")
        val writer = SessionWriter(dir, capacity = 1024)
        writer.start()
        writer.offer(
            EventRecord(
                seq = 1,
                receiveNanos = 1_000L,
                sessionElapsedNanos = 1_000L,
                severity = EventSeverity.WARN,
                code = "QUEUE_OVERFLOW",
                detail = "test",
            )
        )
        writer.close()
        val file = java.io.File(dir, "system/events.csv")
        assertTrue(file.exists())
        assertTrue(file.readText().contains("QUEUE_OVERFLOW"))
    }

    @Test
    fun closeTimeoutLeavesFilesOpenUntilWorkerExits() {
        val dir = tempFolder.newFolder("slow-writer")
        val enteredCsv = java.util.concurrent.CountDownLatch(1)
        val releaseCsv = java.util.concurrent.CountDownLatch(1)
        val writer = SessionWriter(dir, capacity = 1024, closeTimeoutMillis = 50L)
        writer.start()
        val blockingRecord = object : com.sensorlab.android.core.model.LabRecord {
            override val seq = 1L
            override val modality = Modality.IMU
            override val channelKey = "blocked"
            override val timestampNanos = 1L
            override val clockDomain = ClockDomain.BOOTTIME
            override val receiveNanos = 1L
            override val sessionElapsedNanos = 1L
            override val relPath = "imu/blocked.csv"
            override fun csvHeader() = "seq"
            override fun csvRow(): String {
                enteredCsv.countDown()
                check(releaseCsv.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return "1"
            }
        }
        assertTrue(writer.offer(blockingRecord))
        assertTrue(enteredCsv.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val timedOut = writer.close()
        assertTrue("a live writer must not be reported as complete", !timedOut.completedCleanly)
        assertTrue("do not close the sink while the worker uses it", java.io.File(dir, "imu/blocked.csv").exists())

        releaseCsv.countDown()
        val completed = writer.close()
        assertTrue(completed.completedCleanly)
        assertEquals(1L, completed.rowsPerFile["imu/blocked.csv"])
        assertTrue(writer.close().completedCleanly)
    }

    @Test
    fun differentModalitiesUseDifferentDirectories() {
        val dir = tempFolder.newFolder("multi")
        val writer = SessionWriter(dir, capacity = 4096)
        writer.start()
        writer.offer(sample(1, key = "accel"))
        writer.offer(sample(2, key = "light", modality = Modality.ENVIRONMENT))
        writer.close()
        assertTrue(java.io.File(dir, "imu/accel.csv").exists())
        assertTrue(java.io.File(dir, "environment/light.csv").exists())
    }
}
