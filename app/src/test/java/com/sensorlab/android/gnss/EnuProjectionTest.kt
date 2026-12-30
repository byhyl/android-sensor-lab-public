package com.sensorlab.android.gnss

import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Phase 2 — [EnuProjection] 纯 JVM 单测：WGS84 → ECEF → ENU 正反算与距离。
 *
 * 已知点取自 WGS84 经典量级：赤道处 1° 纬度弧长约 110574.39 m、1° 经度弧长约 111319.49 m，
 * 因此 0.001° 分别约 110.574 m / 111.319 m。容差 0.02 m 覆盖切平面近似与浮点误差。
 */
class EnuProjectionTest {

    private val tolerancDeg = 1e-9

    @Test
    fun equatorOriginMapsToItselfAtZero() {
        val origin = EnuProjection.originOf(0.0, 0.0)
        val point = EnuProjection.toEnu(origin, 0.0, 0.0)
        assertEquals(0.0, point.eastM, 1e-9)
        assertEquals(0.0, point.northM, 1e-9)
        assertEquals(0.0, point.upM, 1e-9)
        assertEquals("gnss", point.source)
        assertEquals(0L, point.utcMillis)
    }

    @Test
    fun oneMilliDegreeNorthAtEquatorIsAbout110Point574Meters() {
        val origin = EnuProjection.originOf(0.0, 0.0)
        val point = EnuProjection.toEnu(origin, 0.001, 0.0)
        assertEquals(0.0, point.eastM, 1e-6)
        assertEquals(110.574, point.northM, 0.02)
        assertTrue(abs(point.northM - 110.574) < 0.02)
    }

    @Test
    fun oneMilliDegreeEastAtEquatorIsAbout111Point319Meters() {
        val origin = EnuProjection.originOf(0.0, 0.0)
        val point = EnuProjection.toEnu(origin, 0.0, 0.001)
        assertEquals(111.319, point.eastM, 0.02)
        assertEquals(0.0, point.northM, 1e-6)
    }

    @Test
    fun altitudeDifferenceMapsToUpComponent() {
        val origin = EnuProjection.originOf(39.9, 116.3, 50.0)
        val point = EnuProjection.toEnu(origin, 39.9, 116.3, 60.0)
        assertEquals(0.0, point.eastM, 1e-6)
        assertEquals(0.0, point.northM, 1e-6)
        assertEquals(10.0, point.upM, 1e-6)
    }

    @Test
    fun geoToEnuToGeoRoundTripRecoversCoordinates() {
        val origin = EnuProjection.originOf(39.9123, 116.3012, 48.5)
        val points = listOf(
            Triple(39.912345, 116.301234, 50.0),
            Triple(39.913, 116.302, 60.5),
            Triple(39.910, 116.299, 30.0),
            Triple(39.90, 116.31, 0.0),
        )
        for (geo in points) {
            val enu = EnuProjection.toEnu(origin, geo.first, geo.second, geo.third)
            assertTrue(enu.eastM.isFinite() && enu.northM.isFinite() && enu.upM.isFinite())
            val back = EnuProjection.toGeo(origin, enu.eastM, enu.northM, enu.upM)
            assertEquals(geo.first, back.latDeg, tolerancDeg)
            assertEquals(geo.second, back.lonDeg, tolerancDeg)
            assertEquals(geo.third, back.altM, 1e-4)
        }
    }

    @Test
    fun toGeoThenToEnuRoundTripRecoversMeterOffsets() {
        val origins = listOf(
            EnuProjection.originOf(39.9, 116.3),
            EnuProjection.originOf(0.0, 0.0),
            EnuProjection.originOf(60.0, -120.0, 10.0),
            EnuProjection.originOf(-33.9, 18.4, 5.0),
        )
        for (origin in origins) {
            for (offsets in listOf(doubleArrayOf(100.0, 50.0, 0.0), doubleArrayOf(-30.0, 220.0, 3.0))) {
                val geo = EnuProjection.toGeo(origin, offsets[0], offsets[1], offsets[2])
                val enu = EnuProjection.toEnu(origin, geo.latDeg, geo.lonDeg, geo.altM)
                assertEquals(offsets[0], enu.eastM, 1e-4)
                assertEquals(offsets[1], enu.northM, 1e-4)
                assertEquals(offsets[2], enu.upM, 1e-4)
            }
        }
    }

    @Test
    fun distanceMIsHorizontalThreeFourFive() {
        val a = EnuTrackPoint(0.0, 0.0)
        val b = EnuTrackPoint(3.0, 4.0)
        assertEquals(5.0, EnuProjection.distanceM(a, b), 1e-12)
        assertEquals(5.0, EnuProjection.distanceM(b, a), 1e-12)
        assertEquals(0.0, EnuProjection.distanceM(a, a), 1e-12)
    }

    @Test
    fun distance3DmIncludesUpComponent() {
        val a = EnuTrackPoint(0.0, 0.0, 0.0)
        val b = EnuTrackPoint(3.0, 4.0, 12.0)
        assertEquals(13.0, EnuProjection.distance3Dm(a, b), 1e-12)
    }

    @Test
    fun accuracyAndTimestampAreCarriedThrough() {
        val origin = EnuProjection.originOf(31.2, 121.5)
        val point = EnuProjection.toEnu(origin, 31.2001, 121.5001, accuracyM = 3.5, utcMillis = 1_700_000_000_000L)
        assertEquals(3.5, point.accuracyM!!, 1e-12)
        assertEquals(1_700_000_000_000L, point.utcMillis)
        assertEquals("gnss", point.source)
        val noAccuracy = EnuProjection.toEnu(origin, 31.2, 121.5)
        assertTrue(noAccuracy.accuracyM == null)
    }

    @Test
    fun offsetMReturnsEastNorthUpTriple() {
        val origin = EnuProjection.originOf(0.0, 0.0)
        val enu = EnuProjection.offsetM(origin, 0.0, 0.001)
        assertEquals(3, enu.size)
        assertEquals(111.319, enu[0], 0.02)
        assertEquals(0.0, enu[1], 1e-6)
        // 111 m 东向处切平面相对地球曲率下沉：U ≈ -aθ²/2 ≈ -9.7e-4 m（物理正确，非误差）
        assertEquals(-9.7e-4, enu[2], 1e-4)
    }

    @Test
    fun nonFiniteInputProducesNonFiniteOutputInsteadOfFakeZero() {
        val origin = EnuProjection.originOf(39.9, 116.3)
        val point = EnuProjection.toEnu(origin, Double.NaN, 116.3)
        assertTrue(!point.eastM.isFinite() || !point.northM.isFinite())
        val badOrigin = EnuProjection.originOf(Double.NaN, Double.NaN)
        val bad = EnuProjection.toEnu(badOrigin, 39.9, 116.3)
        assertTrue(!bad.eastM.isFinite() || !bad.northM.isFinite())
    }

    @Test
    fun originOfKeepsGivenAltitude() {
        val origin = EnuProjection.originOf(10.0, 20.0, 123.4)
        assertEquals(10.0, origin.latDeg, 0.0)
        assertEquals(20.0, origin.lonDeg, 0.0)
        assertEquals(123.4, origin.altM, 0.0)
        val defaults = EnuProjection.originOf(10.0, 20.0)
        assertEquals(0.0, defaults.altM, 0.0)
    }

    @Test
    fun wgs84ConstantsMatchPublishedValues() {
        assertEquals(6_378_137.0, EnuProjection.WGS84_A_M, 0.0)
        assertEquals(0.0066943799901413, EnuProjection.WGS84_E2, 1e-12)
        assertEquals(6_356_752.314245, EnuProjection.WGS84_B_M, 0.01)
    }
}
