package com.sensorlab.android.core.viz

/**
 * Fixed capacity ring buffer used by every waveform view.
 *
 * Sampling runs on framework threads at up to several hundred Hz while the Compose UI only reads a
 * decimated copy at display rate, so the UI can never throttle acquisition and high rate data never
 * triggers a full tree recomposition per sample.
 */
class ChartBuffer(val capacity: Int = 4096) {

    private val timestamps = LongArray(capacity)
    private val values = DoubleArray(capacity)
    private var head = 0
    private var size = 0
    private var totalAdded = 0L

    @Synchronized
    fun add(timestampNanos: Long, value: Double) {
        timestamps[head] = timestampNanos
        values[head] = value
        head = (head + 1) % capacity
        if (size < capacity) size++
        totalAdded++
    }

    @Synchronized
    fun clear() {
        head = 0
        size = 0
        totalAdded = 0
    }

    @Synchronized
    fun count(): Int = size

    @Synchronized
    fun totalAdded(): Long = totalAdded

    /** Chronological snapshot used by the renderer. */
    @Synchronized
    fun snapshot(): ChartSeries {
        val ts = LongArray(size)
        val vs = DoubleArray(size)
        val start = if (size == capacity) head else 0
        for (i in 0 until size) {
            val idx = (start + i) % capacity
            ts[i] = timestamps[idx]
            vs[i] = values[idx]
        }
        return ChartSeries(ts, vs, totalAdded)
    }

    /** Down-samples to at most [maxPoints] using min/max preserving decimation per bucket. */
    @Synchronized
    fun decimate(maxPoints: Int = 512): ChartSeries {
        val series = snapshot()
        return series.decimate(maxPoints)
    }
}

/**
 * Immutable chart data. Decimation keeps the visual envelope (min and max per bucket) so spikes are
 * never hidden, which matters for sensor diagnostics.
 */
data class ChartSeries(val timestampsNanos: LongArray, val values: DoubleArray, val totalAdded: Long) {

    fun decimate(maxPoints: Int): ChartSeries {
        if (values.size <= maxPoints || maxPoints < 4) return this
        val bucketCount = maxPoints / 2
        val bucketSize = values.size.toDouble() / bucketCount
        val outTs = LongArray(bucketCount * 2)
        val outVs = DoubleArray(bucketCount * 2)
        var outIdx = 0
        for (b in 0 until bucketCount) {
            val from = (b * bucketSize).toInt().coerceIn(0, values.size - 1)
            val to = (((b + 1) * bucketSize).toInt()).coerceIn(from + 1, values.size)
            var minIdx = from
            var maxIdx = from
            for (i in from until to) {
                if (values[i] < values[minIdx]) minIdx = i
                if (values[i] > values[maxIdx]) maxIdx = i
            }
            val first = minOf(minIdx, maxIdx)
            val second = maxOf(minIdx, maxIdx)
            outTs[outIdx] = timestampsNanos[first]
            outVs[outIdx] = values[first]
            outIdx++
            outTs[outIdx] = timestampsNanos[second]
            outVs[outIdx] = values[second]
            outIdx++
        }
        return ChartSeries(outTs, outVs, totalAdded)
    }

    fun isEmpty(): Boolean = values.isEmpty()

    fun minValue(): Double = if (values.isEmpty()) 0.0 else values.min()
    fun maxValue(): Double = if (values.isEmpty()) 0.0 else values.max()

    /** Linear interpolation of the value at [fraction] in [0,1] of the time span, for plotting. */
    fun bounds(): Pair<Long, Long> {
        if (timestampsNanos.isEmpty()) return 0L to 1L
        val first = timestampsNanos.first()
        val last = timestampsNanos.last()
        return first to if (last > first) last else first + 1
    }

    companion object {
        fun empty(): ChartSeries = ChartSeries(LongArray(0), DoubleArray(0), 0L)
    }
}

/** Multi-series ring buffer, used for tri-axial plots (x/y/z). */
class MultiChartBuffer(val seriesCount: Int, val capacity: Int = 4096) {
    val buffers: List<ChartBuffer> = List(seriesCount) { ChartBuffer(capacity) }

    fun add(timestampNanos: Long, values: DoubleArray) {
        for (i in 0 until seriesCount) buffers[i].add(timestampNanos, values.getOrElse(i) { Double.NaN })
    }

    fun clear() = buffers.forEach { it.clear() }

    fun lastValues(): DoubleArray {
        val out = DoubleArray(seriesCount) { Double.NaN }
        for (i in 0 until seriesCount) {
            val snap = buffers[i].snapshot()
            if (snap.values.isNotEmpty()) out[i] = snap.values.last()
        }
        return out
    }

    fun snapshots(maxPoints: Int = 512): List<ChartSeries> = buffers.map { it.decimate(maxPoints) }
}
