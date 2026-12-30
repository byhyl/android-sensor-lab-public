package com.sensorlab.android.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsTest {

    @Test
    fun intervalStatsUsesTimestampsAsNanoseconds() {
        val ts = longArrayOf(0, 10_000_000, 20_000_000, 30_000_000)
        val stats = StatsUtil.intervalStats(ts)
        assertEquals(4, stats.count)
        assertEquals(10_000_000.0, stats.meanNanos ?: 0.0, 1e-6)
        assertEquals(100.0, stats.impliedRateHz ?: 0.0, 1e-6)
        assertEquals(0, stats.duplicates)
        assertEquals(0, stats.outOfOrder)
        assertEquals(0, stats.longGaps)
    }

    @Test
    fun detectsDuplicatesAndOutOfOrderTimestamps() {
        val ts = longArrayOf(0, 10_000_000, 10_000_000, 5_000_000)
        val stats = StatsUtil.intervalStats(ts)
        assertEquals(1, stats.duplicates)
        assertEquals(1, stats.outOfOrder)
    }

    @Test
    fun detectsLongGaps() {
        // 100 Hz nominal, one 2 s hole
        val ts = LongArray(20) { it * 10_000_000L } + longArrayOf(2_500_000_000L) + LongArray(20) { 2_510_000_000L + it * 10_000_000L }
        val stats = StatsUtil.intervalStats(ts)
        assertEquals(1, stats.longGaps)
    }

    @Test
    fun percentileIsInterpolated() {
        val sorted = doubleArrayOf(1.0, 2.0, 3.0, 4.0)
        assertEquals(1.0, StatsUtil.percent(sorted, 0.0), 1e-9)
        assertEquals(4.0, StatsUtil.percent(sorted, 100.0), 1e-9)
        assertEquals(2.5, StatsUtil.percent(sorted, 50.0), 1e-9)
    }

    @Test
    fun scalarStatsCountsNonFiniteValues() {
        val stats = StatsUtil.scalarStats(listOf(1.0, 2.0, Double.NaN, Double.POSITIVE_INFINITY, 3.0))
        assertEquals(3, stats.count)
        assertEquals(2, stats.nonFinite)
        assertEquals(2.0, stats.mean, 1e-9)
        assertNotNull(stats.stdDev)
        assertTrue(stats.stdDev > 0.0)
    }

    @Test
    fun emptyInputDoesNotCrash() {
        val stats = StatsUtil.intervalStats(LongArray(0))
        assertEquals(0, stats.count)
        assertEquals(null, stats.meanNanos)
        val scalar = StatsUtil.scalarStats(emptyList())
        assertEquals(0, scalar.count)
        assertTrue(scalar.mean.isNaN())
    }
}
