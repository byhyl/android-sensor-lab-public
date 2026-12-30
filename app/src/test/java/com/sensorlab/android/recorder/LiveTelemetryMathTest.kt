package com.sensorlab.android.recorder

import com.sensorlab.android.core.model.ClockDomain
import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.SensorSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 实时监看的纯 JVM 逻辑测试：四元数/欧拉角解析、GNSS 解析、状态聚合与预览节流。
 * 相机 Bitmap 解码属于 Android 边界，不在本测试覆盖（由 LiveTelemetry 的节流/失败忽略保证）。
 */
class LiveTelemetryMathTest {

    private fun imuSample(
        channel: String,
        values: DoubleArray,
        seq: Long = 1L,
        modality: Modality = Modality.IMU,
    ): SensorSample = SensorSample(
        seq = seq,
        channelKey = channel,
        modality = modality,
        sensorType = 1,
        typeName = channel,
        sensorName = "test-sensor",
        timestampNanos = seq * 10_000_000L,
        clockDomain = ClockDomain.BOOTTIME,
        receiveNanos = seq * 10_000_000L,
        sessionElapsedNanos = seq * 10_000_000L,
        values = values,
    )

    private fun location(
        lat: Double = 39.9042,
        lon: Double = 116.4074,
        altitude: Double = 50.0,
        hasAltitude: Boolean = true,
        speed: Double = 1.5,
        hasSpeed: Boolean = true,
        sats: Int = 12,
        used: Int = 8,
        accuracy: Double = 3.5,
        hasAccuracy: Boolean = true,
    ): GnssLocationRecord = GnssLocationRecord(
        seq = 1L,
        timestampNanos = 1_000_000L,
        clockDomain = ClockDomain.BOOTTIME,
        receiveNanos = 1_000_000L,
        sessionElapsedNanos = 1_000_000L,
        provider = "gps",
        utcTimeMillis = 1_700_000_000_000L,
        elapsedRealtimeNanosNative = 1_000_000L,
        latitudeDeg = lat,
        longitudeDeg = lon,
        altitudeEllipsoidM = altitude,
        hasAltitude = hasAltitude,
        mslAltitudeM = null,
        hasMslAltitude = false,
        mslAltitudeAccuracyM = null,
        speedMps = speed,
        hasSpeed = hasSpeed,
        bearingDeg = 0.0,
        hasBearing = false,
        bearingAccuracyDeg = null,
        hasBearingAccuracy = false,
        horizontalAccuracyM = accuracy,
        hasHorizontalAccuracy = hasAccuracy,
        verticalAccuracyM = null,
        hasVerticalAccuracy = false,
        speedAccuracyMps = null,
        hasSpeedAccuracy = false,
        isMock = false,
        satelliteCount = sats,
        satellitesUsedInFix = used,
        ttffMillis = null,
    )

    // ------------------------------------------------------------------------------------------
    // 姿态解析
    // ------------------------------------------------------------------------------------------

    @Test
    fun identityRotationVectorParsesToIdentityQuaternion() {
        val q = LiveTelemetryMath.rotationVectorQuaternion(doubleArrayOf(0.0, 0.0, 0.0, 1.0))
        assertNotNull(q)
        assertEquals(1.0, q!!.w, 1e-12)
        val euler = LiveTelemetryMath.eulerOf(q)
        assertEquals(0.0, euler.azimuthDeg, 1e-9)
        assertEquals(0.0, euler.pitchDeg, 1e-9)
        assertEquals(0.0, euler.rollDeg, 1e-9)
    }

    @Test
    fun yawRotationVectorProducesExpectedEulerYaw() {
        val half = Math.PI / 4.0
        val q = LiveTelemetryMath.rotationVectorQuaternion(
            doubleArrayOf(0.0, 0.0, Math.sin(half), Math.cos(half))
        )
        assertNotNull(q)
        val euler = LiveTelemetryMath.eulerOf(q!!)
        assertEquals(90.0, euler.azimuthDeg, 1e-6)
    }

    @Test
    fun corruptRotationVectorIsRejected() {
        assertNull(LiveTelemetryMath.rotationVectorQuaternion(doubleArrayOf()))
        assertNull(LiveTelemetryMath.rotationVectorQuaternion(doubleArrayOf(0.0, 0.0, 0.0)))
        assertNull(LiveTelemetryMath.rotationVectorQuaternion(doubleArrayOf(0.0, 0.0, 0.0, 0.0)))
        assertNull(LiveTelemetryMath.rotationVectorQuaternion(doubleArrayOf(Double.NaN, 0.0, 0.0, 1.0)))
        assertNull(LiveTelemetryMath.rotationVectorQuaternion(doubleArrayOf(0.0, 0.0, 0.0, 5.0)))
    }

    // ------------------------------------------------------------------------------------------
    // GNSS 解析
    // ------------------------------------------------------------------------------------------

    @Test
    fun gnssLocationParsesAllDisplayFields() {
        val fix = LiveTelemetryMath.gnssFixOf(location())
        assertNotNull(fix)
        assertEquals(39.9042, fix!!.latitudeDeg, 1e-9)
        assertEquals(116.4074, fix.longitudeDeg, 1e-9)
        assertEquals(50.0, fix.altitudeM, 1e-9)
        assertTrue(fix.hasAltitude)
        assertEquals(1.5, fix.speedMps, 1e-9)
        assertTrue(fix.hasSpeed)
        assertEquals(12, fix.satellites)
        assertEquals(8, fix.satellitesUsedInFix)
        assertEquals(3.5, fix.horizontalAccuracyM, 1e-9)
        assertTrue(fix.hasAccuracy)
    }

    @Test
    fun invalidGnssCoordinatesAreRejected() {
        assertNull(LiveTelemetryMath.gnssFixOf(location(lat = Double.NaN)))
        assertNull(LiveTelemetryMath.gnssFixOf(location(lon = Double.POSITIVE_INFINITY)))
        assertNull(LiveTelemetryMath.gnssFixOf(location(lat = 120.0)))
        assertNull(LiveTelemetryMath.gnssFixOf(location(lon = 200.0)))
    }

    // ------------------------------------------------------------------------------------------
    // 聚合器
    // ------------------------------------------------------------------------------------------

    @Test
    fun aggregatorTracksLatestImuAndGnssValues() {
        val aggregator = LiveTelemetryAggregator()
        assertFalse(aggregator.snapshot().hasAttitude)

        assertTrue(aggregator.onSensorSample(imuSample("rotation_vector", doubleArrayOf(0.0, 0.0, 0.0, 1.0))))
        val withAttitude = aggregator.snapshot()
        assertTrue(withAttitude.hasAttitude)
        assertNotNull(withAttitude.euler)
        assertEquals(1L, withAttitude.imuSampleCount)

        assertTrue(aggregator.onSensorSample(imuSample("accel", doubleArrayOf(0.1, 0.2, 9.8))))
        assertTrue(aggregator.onSensorSample(imuSample("gyro", doubleArrayOf(0.01, -0.02, 0.03))))
        val imu = aggregator.snapshot()
        assertEquals(0.1, imu.accel!!.x, 1e-12)
        assertEquals(9.8, imu.accel!!.z, 1e-12)
        assertEquals(-0.02, imu.gyro!!.y, 1e-12)
        assertEquals(3L, imu.imuSampleCount)

        assertTrue(aggregator.onGnssRecord(location()))
        val gnss = aggregator.snapshot()
        assertTrue(gnss.hasGnss)
        assertEquals(12, gnss.gnss!!.satellites)
        assertEquals(1L, gnss.gnssSampleCount)
    }

    @Test
    fun aggregatorIgnoresInvalidOrUnrelatedRecords() {
        val aggregator = LiveTelemetryAggregator()
        assertFalse(aggregator.onSensorSample(imuSample("accel", doubleArrayOf(Double.NaN, 0.0, 0.0))))
        assertFalse(aggregator.onSensorSample(imuSample("accel", doubleArrayOf(1.0, 2.0))))
        assertFalse(aggregator.onSensorSample(imuSample("light", doubleArrayOf(100.0))))
        assertFalse(aggregator.onSensorSample(imuSample("accel", doubleArrayOf(1.0, 2.0, 3.0), modality = Modality.ENVIRONMENT)))
        assertFalse(aggregator.onGnssRecord(location(lat = Double.NaN)))
        assertFalse(aggregator.snapshot().hasAttitude)
        assertNull(aggregator.snapshot().accel)
        assertEquals(0L, aggregator.snapshot().imuSampleCount)
    }

    @Test
    fun resetSessionClearsButSnapshotPersistsUntilReset() {
        val aggregator = LiveTelemetryAggregator()
        aggregator.onSensorSample(imuSample("rotation_vector", doubleArrayOf(0.0, 0.0, 0.0, 1.0)))
        aggregator.onGnssRecord(location())
        // 会话停止时聚合器快照保留（preview 清空由 Android 层负责）
        assertNotNull(aggregator.snapshot().quaternion)
        assertNotNull(aggregator.snapshot().gnss)

        aggregator.resetSession()
        assertNull(aggregator.snapshot().quaternion)
        assertNull(aggregator.snapshot().gnss)
        assertEquals(0L, aggregator.snapshot().imuSampleCount)
        assertEquals(0L, aggregator.snapshot().gnssSampleCount)
    }

    // ------------------------------------------------------------------------------------------
    // 预览节流
    // ------------------------------------------------------------------------------------------

    @Test
    fun previewThrottleAcceptsFirstFrameThenRespectsInterval() {
        val throttle = PreviewThrottle(500L)
        assertTrue(throttle.shouldAccept(1_000L))
        assertFalse(throttle.shouldAccept(1_100L))
        assertFalse(throttle.shouldAccept(1_499L))
        assertTrue(throttle.shouldAccept(1_500L))
        assertFalse(throttle.shouldAccept(1_600L))
        assertTrue(throttle.shouldAccept(2_001L))
    }

    @Test
    fun previewThrottleResetAcceptsImmediately() {
        val throttle = PreviewThrottle(1_000L)
        assertTrue(throttle.shouldAccept(5_000L))
        assertFalse(throttle.shouldAccept(5_100L))
        throttle.reset()
        assertTrue(throttle.shouldAccept(5_100L))
    }
}
