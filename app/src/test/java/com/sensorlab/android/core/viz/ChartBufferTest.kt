package com.sensorlab.android.core.viz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartBufferTest {

    @Test
    fun ringBufferKeepsLatestSamplesInOrder() {
        val buffer = ChartBuffer(capacity = 4)
        for (i in 1..6) buffer.add(i * 1_000_000L, i.toDouble())
        val snap = buffer.snapshot()
        assertEquals(4, snap.values.size)
        assertEquals(3.0, snap.values.first(), 1e-9)
        assertEquals(6.0, snap.values.last(), 1e-9)
        assertEquals(6L, buffer.totalAdded())
    }

    @Test
    fun decimationPreservesExtremes() {
        val buffer = ChartBuffer(capacity = 1000)
        for (i in 0 until 1000) {
            val v = if (i == 321) 1000.0 else if (i == 654) -1000.0 else kotlin.math.sin(i / 10.0)
            buffer.add(i * 1_000_000L, v)
        }
        val decimated = buffer.decimate(100)
        assertTrue(decimated.values.size <= 100)
        assertTrue(decimated.values.max() >= 999.9)
        assertTrue(decimated.values.min() <= -999.9)
    }

    @Test
    fun multiBufferHandlesAxisCount() {
        val multi = MultiChartBuffer(seriesCount = 3, capacity = 10)
        multi.add(1L, doubleArrayOf(1.0, 2.0, 3.0))
        val last = multi.lastValues()
        assertEquals(1.0, last[0], 1e-9)
        assertEquals(2.0, last[1], 1e-9)
        assertEquals(3.0, last[2], 1e-9)
    }

    @Test
    fun emptySeriesIsSafe() {
        val series = ChartSeries.empty()
        assertTrue(series.isEmpty())
        assertEquals(0L to 1L, series.bounds())
    }
}
