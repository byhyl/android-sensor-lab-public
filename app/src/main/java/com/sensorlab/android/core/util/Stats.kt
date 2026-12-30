package com.sensorlab.android.core.util

import kotlin.math.abs
import kotlin.math.sqrt

/** Descriptive statistics over nanosecond intervals. All values are in nanoseconds. */
data class IntervalStats(
    val count: Int,
    val meanNanos: Double?,
    val medianNanos: Double?,
    val stdNanos: Double?,
    val p95Nanos: Double?,
    val minNanos: Long?,
    val maxNanos: Long?,
    val duplicates: Int,
    val outOfOrder: Int,
    val longGaps: Int,
) {
    val impliedRateHz: Double? get() = meanNanos?.takeIf { it > 0.0 }?.let { 1_000_000_000.0 / it }
}

/** Statistics over a scalar series (e.g. static acceleration components). */
data class ScalarStats(
    val count: Int,
    val mean: Double,
    val stdDev: Double,
    val median: Double,
    val p95Abs: Double,
    val min: Double,
    val max: Double,
    val nonFinite: Int,
)

object StatsUtil {

    fun percent(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return Double.NaN
        if (sorted.size == 1) return sorted[0]
        val rank = (p / 100.0) * (sorted.size - 1)
        val lo = kotlin.math.floor(rank).toInt()
        val hi = kotlin.math.ceil(rank).toInt()
        if (lo == hi) return sorted[lo]
        val weight = rank - lo
        return sorted[lo] * (1.0 - weight) + sorted[hi] * weight
    }

    /**
     * Interval statistics between consecutive timestamps.
     *
     * @param longGapFactor an interval is a "long gap" when it exceeds
     *        max(median * longGapFactor, 1s).
     */
    fun intervalStats(
        timestamps: LongArray,
        longGapFactor: Double = 5.0,
        gapFloorNanos: Long = 1_000_000_000L,
    ): IntervalStats {
        if (timestamps.size < 2) {
            return IntervalStats(timestamps.size, null, null, null, null, null, null, 0, 0, 0)
        }
        val intervals = LongArray(timestamps.size - 1)
        var duplicates = 0
        var outOfOrder = 0
        for (i in 1 until timestamps.size) {
            val delta = timestamps[i] - timestamps[i - 1]
            intervals[i - 1] = delta
            if (delta == 0L) duplicates++
            if (delta < 0L) outOfOrder++
        }
        val valid = intervals.filter { it >= 0L }.map { it.toDouble() }.sorted().toDoubleArray()
        val mean = if (valid.isEmpty()) null else valid.average()
        val median = if (valid.isEmpty()) null else percent(valid, 50.0)
        val std = if (valid.isEmpty()) null else sqrt(valid.sumOf { (it - mean!!) * (it - mean) } / valid.size)
        val p95 = if (valid.isEmpty()) null else percent(valid, 95.0)
        val gapThreshold = maxOf(((median ?: 0.0) * longGapFactor).toLong(), gapFloorNanos)
        var longGaps = 0
        for (i in intervals) if (i > gapThreshold) longGaps++
        return IntervalStats(
            count = timestamps.size,
            meanNanos = mean,
            medianNanos = median,
            stdNanos = std,
            p95Nanos = p95,
            minNanos = valid.firstOrNull()?.toLong(),
            maxNanos = valid.lastOrNull()?.toLong(),
            duplicates = duplicates,
            outOfOrder = outOfOrder,
            longGaps = longGaps,
        )
    }

    fun scalarStats(values: List<Double>): ScalarStats {
        var nonFinite = 0
        val finite = ArrayList<Double>(values.size)
        for (v in values) {
            if (v.isFinite()) finite.add(v) else nonFinite++
        }
        if (finite.isEmpty()) {
            return ScalarStats(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, nonFinite)
        }
        val mean = finite.average()
        val variance = finite.sumOf { (it - mean) * (it - mean) } / finite.size
        val sorted = finite.sorted().toDoubleArray()
        val absSorted = finite.map { abs(it) }.sorted().toDoubleArray()
        return ScalarStats(
            count = finite.size,
            mean = mean,
            stdDev = sqrt(variance),
            median = percent(sorted, 50.0),
            p95Abs = percent(absSorted, 95.0),
            min = sorted.first(),
            max = sorted.last(),
            nonFinite = nonFinite,
        )
    }
}
