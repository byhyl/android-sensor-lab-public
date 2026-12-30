package com.sensorlab.android.gnss

import com.sensorlab.android.sensor.gnss.EnuMapMath
import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import com.sensorlab.android.sensor.gnss.OfflineBasemapTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 — [EnuMapMath] 纯 JVM 单测：网格步长 / 比例尺 / 标签格式化 / 包围盒 / 视口拟合 / 瓦片 ENU 范围。
 */
class EnuMapMathTest {

    // ---------------------------------------------------------------------------------------
    // 好看的数
    // ---------------------------------------------------------------------------------------

    @Test
    fun niceCeilRoundsUpToOneTwoFiveSequence() {
        assertEquals(1.0, EnuMapMath.niceCeil(1.0), 0.0)
        assertEquals(2.0, EnuMapMath.niceCeil(1.5), 1e-12)
        assertEquals(2.0, EnuMapMath.niceCeil(2.0), 0.0)
        assertEquals(5.0, EnuMapMath.niceCeil(2.5), 1e-12)
        assertEquals(5.0, EnuMapMath.niceCeil(5.0), 0.0)
        assertEquals(10.0, EnuMapMath.niceCeil(9.0), 1e-12)
        assertEquals(50.0, EnuMapMath.niceCeil(32.0), 1e-12)
        assertEquals(100.0, EnuMapMath.niceCeil(100.0), 0.0)
        assertEquals(0.05, EnuMapMath.niceCeil(0.03), 1e-12)
        assertEquals(0.005, EnuMapMath.niceCeil(0.0025), 1e-15)
    }

    @Test
    fun niceFloorRoundsDownToOneTwoFiveSequence() {
        assertEquals(5.0, EnuMapMath.niceFloor(9.0), 1e-12)
        assertEquals(10.0, EnuMapMath.niceFloor(10.0), 0.0)
        assertEquals(20.0, EnuMapMath.niceFloor(32.0), 1e-12)
        assertEquals(100.0, EnuMapMath.niceFloor(100.0), 0.0)
        assertEquals(5.0, EnuMapMath.niceFloor(5.0), 0.0)
        assertEquals(2.0, EnuMapMath.niceFloor(2.0), 0.0)
        assertEquals(1.0, EnuMapMath.niceFloor(1.0), 0.0)
        assertEquals(0.05, EnuMapMath.niceFloor(0.05), 1e-12)
        assertEquals(0.02, EnuMapMath.niceFloor(0.03), 1e-12)
    }

    @Test
    fun niceFunctionsHandleInvalidInputWithoutThrowing() {
        assertEquals(1.0, EnuMapMath.niceCeil(Double.NaN), 0.0)
        assertEquals(1.0, EnuMapMath.niceCeil(0.0), 0.0)
        assertEquals(1.0, EnuMapMath.niceCeil(-5.0), 0.0)
        assertEquals(1.0, EnuMapMath.niceFloor(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(1.0, EnuMapMath.niceFloor(0.0), 0.0)
    }

    // ---------------------------------------------------------------------------------------
    // 网格 / 比例尺
    // ---------------------------------------------------------------------------------------

    @Test
    fun gridStepGrowsWhenZoomedOut() {
        // 2 px/m，最小间距 64 px ⇒ 需要 >= 32 m ⇒ 取 50 m
        assertEquals(50.0, EnuMapMath.gridStepMeters(2.0), 1e-9)
        // 10 px/m ⇒ 需要 >= 6.4 m ⇒ 取 10 m
        assertEquals(10.0, EnuMapMath.gridStepMeters(10.0), 1e-9)
        // 0.5 px/m ⇒ 需要 >= 128 m ⇒ 取 200 m
        assertEquals(200.0, EnuMapMath.gridStepMeters(0.5), 1e-9)
        // 放大到 100 px/m ⇒ 需要 >= 0.64 m ⇒ 取 1 m
        assertEquals(1.0, EnuMapMath.gridStepMeters(100.0), 1e-9)
    }

    @Test
    fun gridStepInvalidScaleFallsBackToCoarseStep() {
        assertEquals(1_000_000.0, EnuMapMath.gridStepMeters(Double.NaN), 0.0)
        assertEquals(1_000_000.0, EnuMapMath.gridStepMeters(0.0), 0.0)
        assertEquals(1_000_000.0, EnuMapMath.gridStepMeters(-1.0), 0.0)
    }

    @Test
    fun scaleBarLengthStaysUnderTargetAndUsesNiceNumbers() {
        // 2 px/m，目标 110 px ⇒ 55 m 取整到 50 m ⇒ 100 px
        assertEquals(50.0, EnuMapMath.scaleBarMeters(2.0), 1e-9)
        // 0.5 px/m ⇒ 220 m 取整到 200 m
        assertEquals(200.0, EnuMapMath.scaleBarMeters(0.5), 1e-9)
        // 10 px/m ⇒ 11 m 取整到 10 m ⇒ 100 px
        assertEquals(10.0, EnuMapMath.scaleBarMeters(10.0), 1e-9)
        val barPixels = EnuMapMath.scaleBarMeters(2.0) * 2.0
        assertTrue(barPixels <= 110.0)
    }

    @Test
    fun metersLabelFormatsUnits() {
        assertEquals("50 m", EnuMapMath.formatMetersLabel(50.0))
        assertEquals("1 km", EnuMapMath.formatMetersLabel(1000.0))
        assertEquals("2 km", EnuMapMath.formatMetersLabel(2000.0))
        assertEquals("1.5 km", EnuMapMath.formatMetersLabel(1500.0))
        assertEquals("50 cm", EnuMapMath.formatMetersLabel(0.5))
        assertEquals("5 cm", EnuMapMath.formatMetersLabel(0.05))
        assertEquals("5 mm", EnuMapMath.formatMetersLabel(0.005))
        assertEquals("--", EnuMapMath.formatMetersLabel(Double.NaN))
        assertEquals("--", EnuMapMath.formatMetersLabel(0.0))
    }

    @Test
    fun signedMetersFormatKeepsSignAndZero() {
        assertEquals("+12.3", EnuMapMath.formatSignedMeters(12.34))
        assertEquals("-5.0", EnuMapMath.formatSignedMeters(-5.0))
        assertEquals("0", EnuMapMath.formatSignedMeters(0.0))
        assertEquals("--", EnuMapMath.formatSignedMeters(Double.NaN))
        assertEquals("+5", EnuMapMath.formatSignedMeters(5.0, decimals = 0))
    }

    // ---------------------------------------------------------------------------------------
    // 包围盒 / 视口
    // ---------------------------------------------------------------------------------------

    @Test
    fun boundsOfReturnsNullWithoutValidData() {
        assertNull(EnuMapMath.boundsOf(emptyList()))
        val nanPoint = EnuTrackPoint(Double.NaN, Double.NaN)
        assertNull(EnuMapMath.boundsOf(listOf(nanPoint)))
    }

    @Test
    fun boundsOfCoversTrackCurrentAndAccuracy() {
        val track = listOf(EnuTrackPoint(0.0, 0.0), EnuTrackPoint(10.0, 20.0))
        val bounds = EnuMapMath.boundsOf(track)
        assertNotNull(bounds)
        val b = bounds!!
        assertEquals(0.0, b.minEastM, 1e-12)
        assertEquals(10.0, b.maxEastM, 1e-12)
        assertEquals(0.0, b.minNorthM, 1e-12)
        assertEquals(20.0, b.maxNorthM, 1e-12)
        assertEquals(5.0, b.centerEastM, 1e-12)
        assertEquals(10.0, b.centerNorthM, 1e-12)

        val withAccuracy = EnuMapMath.boundsOf(
            points = emptyList(),
            current = EnuTrackPoint(100.0, 200.0),
            accuracyRadiusM = 30.0,
        )!!
        assertEquals(70.0, withAccuracy.minEastM, 1e-9)
        assertEquals(130.0, withAccuracy.maxEastM, 1e-9)
        assertEquals(170.0, withAccuracy.minNorthM, 1e-9)
        assertEquals(230.0, withAccuracy.maxNorthM, 1e-9)
    }

    @Test
    fun boundsOfMergesExtraBasemapBounds() {
        val extra = EnuMapMath.Bounds(-100.0, -50.0, 100.0, 50.0)
        val bounds = EnuMapMath.boundsOf(
            points = listOf(EnuTrackPoint(10.0, 20.0)),
            extra = extra,
        )!!
        assertEquals(-100.0, bounds.minEastM, 1e-12)
        assertEquals(100.0, bounds.maxEastM, 1e-12)
        assertEquals(50.0, bounds.maxNorthM, 1e-12)
    }

    @Test
    fun boundsUnionAndContainsWork() {
        val a = EnuMapMath.Bounds(0.0, 0.0, 10.0, 10.0)
        val b = EnuMapMath.Bounds(-5.0, 5.0, 3.0, 40.0)
        val union = a.union(b)
        assertEquals(-5.0, union.minEastM, 0.0)
        assertEquals(0.0, union.minNorthM, 0.0)
        assertEquals(10.0, union.maxEastM, 0.0)
        assertEquals(40.0, union.maxNorthM, 0.0)
        assertTrue(a.contains(5.0, 5.0))
        assertTrue(!a.contains(50.0, 5.0))
        assertTrue(a.contains(12.0, 5.0, marginM = 3.0))
        assertTrue(!a.contains(Double.NaN, 0.0))
        assertEquals(20.0, a.expandedBy(10.0).maxEastM, 0.0)
    }

    @Test
    fun fitViewportCentersAndFitsBounds() {
        val bounds = EnuMapMath.Bounds(0.0, 0.0, 100.0, 100.0)
        val viewport = EnuMapMath.fitViewport(bounds, widthPx = 400f, heightPx = 400f, paddingPx = 40f)
        assertEquals(3.2, viewport.pxPerMeter, 1e-9)
        assertEquals(50.0, viewport.centerEastM, 1e-9)
        assertEquals(50.0, viewport.centerNorthM, 1e-9)
    }

    @Test
    fun fitViewportEnforcesMinimumSpanForSinglePoint() {
        val pointBounds = EnuMapMath.Bounds(0.0, 0.0, 0.0, 0.0)
        val viewport = EnuMapMath.fitViewport(pointBounds, widthPx = 400f, heightPx = 400f, paddingPx = 40f)
        assertEquals(8.0, viewport.pxPerMeter, 1e-9)
        assertEquals(0.0, viewport.centerEastM, 0.0)
    }

    @Test
    fun fitViewportDegradesSafelyForInvalidInputs() {
        val invalidBounds = EnuMapMath.Bounds(Double.NaN, 0.0, 1.0, 1.0)
        val viewport = EnuMapMath.fitViewport(invalidBounds, widthPx = 0f, heightPx = -3f)
        assertEquals(EnuMapMath.DEFAULT_MIN_PX_PER_M, viewport.pxPerMeter, 0.0)
        assertTrue(viewport.centerEastM.isFinite() && viewport.centerNorthM.isFinite())
    }

    // ---------------------------------------------------------------------------------------
    // 瓦片：经纬度范围 → ENU 范围
    // ---------------------------------------------------------------------------------------

    @Test
    fun tileEnuBoundsConvertsGeoBoxToMeterBox() {
        val origin = EnuProjection.originOf(0.0, 0.0)
        val bounds = EnuMapMath.tileEnuBounds(origin, 0.0, 0.0, 0.001, 0.001)
        assertNotNull(bounds)
        val b = bounds!!
        assertEquals(0.0, b.minEastM, 1e-6)
        assertEquals(111.319, b.maxEastM, 0.05)
        assertEquals(0.0, b.minNorthM, 1e-6)
        assertEquals(110.574, b.maxNorthM, 0.05)
    }

    @Test
    fun tileEnuBoundsHandlesRealisticCampusTile() {
        val origin = EnuProjection.originOf(39.95, 116.30)
        val tile = OfflineBasemapTile(
            filePath = "/data/user/0/com.sensorlab.android/files/basemaps/bm/tile_0.png",
            westLonDeg = 116.30,
            southLatDeg = 39.95,
            eastLonDeg = 116.305,
            northLatDeg = 39.955,
        )
        val bounds = EnuMapMath.tileEnuBounds(origin, tile)
        assertNotNull(bounds)
        val b = bounds!!
        assertTrue(b.widthM > 400.0 && b.widthM < 500.0)
        assertTrue(b.heightM > 500.0 && b.heightM < 600.0)
        assertEquals(0.0, b.minEastM, 1e-5)
        assertEquals(0.0, b.minNorthM, 1e-5)
        assertEquals(0.0, b.minEastM / b.widthM, 1e-6)
    }

    @Test
    fun tileEnuBoundsRejectsInvalidInputs() {
        val origin = EnuProjection.originOf(39.9, 116.3)
        assertNull(EnuMapMath.tileEnuBounds(null, 0.0, 0.0, 1.0, 1.0))
        assertNull(EnuMapMath.tileEnuBounds(origin, 1.0, 0.0, 0.0, 1.0))
        assertNull(EnuMapMath.tileEnuBounds(origin, 0.0, 1.0, 1.0, 0.0))
        assertNull(EnuMapMath.tileEnuBounds(origin, Double.NaN, 0.0, 1.0, 1.0))
        assertNull(EnuMapMath.tileEnuBounds(origin, 0.0, -91.0, 1.0, 1.0))
    }

    @Test
    fun tileEnuBoundsAtBeijingBehavesLikeLocalMeters() {
        val origin = EnuProjection.originOf(39.95, 116.30)
        // 纬度 0.001° ≈ 111 m（北京比赤道略长），经度 0.001° 在 39.95° 纬度约 85 m。
        val bounds = EnuMapMath.tileEnuBounds(origin, 116.30, 39.95, 116.301, 39.951)!!
        assertTrue(bounds.widthM > 80.0 && bounds.widthM < 90.0)
        assertTrue(bounds.heightM > 105.0 && bounds.heightM < 120.0)
    }
}
