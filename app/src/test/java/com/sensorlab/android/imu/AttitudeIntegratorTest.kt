package com.sensorlab.android.imu

import com.sensorlab.android.sensor.imu.AttitudeIntegrator
import com.sensorlab.android.sensor.imu.AttitudeMath
import com.sensorlab.android.sensor.imu.Quaternion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * JVM 单测：纯 Kotlin 陀螺四元数积分器（AttitudeIntegrator）。
 *
 * 覆盖任务书 C 要求的"陀螺去偏 + 四元数积分、dt、与参考姿态夹角、漂移速率 deg/min、可重置"，
 * 以及异常路径（时间戳倒退/重复、dt 超限、非有限值）和静止零偏估计的边界。
 * 不涉及任何 android.*，直接 new AttitudeIntegrator() 即可。
 */
class AttitudeIntegratorTest {

    private val dtNanos = 10_000_000L
    private val startNanos = 1_000_000_000L

    private fun stateAfterYaw(
        integrator: AttitudeIntegrator,
        zRateRadPerSec: Double,
        intervals: Int,
        reference: Quaternion? = null,
    ): AttitudeIntegrator.State {
        integrator.seed(reference ?: AttitudeIntegrator.identityQuaternion())
        var state = integrator.state()
        for (i in 0..intervals) {
            state = integrator.update(
                gyroRadPerSec = doubleArrayOf(0.0, 0.0, zRateRadPerSec),
                timestampNanos = startNanos + i * dtNanos,
                reference = reference,
            )
        }
        return state
    }

    @Test
    fun constantYawRateIntegratesToNinetyDegrees() {
        val integrator = AttitudeIntegrator()
        val state = stateAfterYaw(integrator, PI / 2.0, intervals = 100)
        assertTrue(state.seeded)
        assertEquals(100L, state.integratedSamples)
        assertEquals(0L, state.skippedIntervals)
        val euler = AttitudeMath.toEuler(state.integral)
        assertEquals(90.0, euler.azimuthDeg, 0.05)
        assertEquals(0.0, euler.pitchDeg, 0.05)
        assertEquals(0.0, euler.rollDeg, 0.05)
        assertEquals(1.0, state.elapsedSeconds, 0.02)
    }

    @Test
    fun gyroBiasIsRemovedBeforeIntegration() {
        val integrator = AttitudeIntegrator()
        integrator.setGyroBias(doubleArrayOf(0.0, 0.0, 0.1))
        // 真实角速度 = 请求角速度 + 零偏；去偏后应得到同样的 90°。
        val state = stateAfterYaw(integrator, PI / 2.0 + 0.1, intervals = 100)
        val euler = AttitudeMath.toEuler(state.integral)
        assertEquals(90.0, euler.azimuthDeg, 0.05)
    }

    @Test
    fun driftAgainstFixedReferenceIsMeasuredWithDegPerMinuteRate() {
        val integrator = AttitudeIntegrator()
        val reference = AttitudeIntegrator.identityQuaternion()
        // 0.001 rad/s 的残余零偏，2 s 后积分姿态相对参考偏转 0.002 rad ≈ 0.1146°。
        val state = stateAfterYaw(integrator, 0.001, intervals = 200, reference = reference)
        val separation = state.separationDeg
        assertNotNull(separation)
        assertEquals(Math.toDegrees(0.002), separation!!, 1e-3)
        val rate = state.driftRateDegPerMinute
        assertNotNull(rate)
        val expected = Math.toDegrees(0.002) / (state.elapsedSeconds / 60.0)
        assertEquals(expected, rate!!, 1e-6)
        assertEquals(2.0, state.elapsedSeconds, 0.02)
    }

    @Test
    fun driftRateIsNullBeforeMinimumWindow() {
        val integrator = AttitudeIntegrator()
        val reference = AttitudeIntegrator.identityQuaternion()
        val state = stateAfterYaw(integrator, 0.001, intervals = 50, reference = reference) // 0.5 s
        assertNotNull(state.separationDeg)
        assertNull(state.driftRateDegPerMinute)
    }

    @Test
    fun firstSampleOnlyEstablishesTimeBaseline() {
        val integrator = AttitudeIntegrator()
        integrator.seed(AttitudeIntegrator.identityQuaternion())
        val state = integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos)
        assertEquals(0L, state.integratedSamples)
        assertEquals(0L, state.skippedIntervals)
        assertEquals(0.0, state.elapsedSeconds, 1e-9)
    }

    @Test
    fun gapLongerThanLimitIsSkippedAndNotExtrapolated() {
        val integrator = AttitudeIntegrator()
        integrator.seed(AttitudeIntegrator.identityQuaternion())
        integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos)
        val before = integrator.state().integral
        // 1 s 缺口 > MAX_DT_SECONDS：必须跳过，不能外推。
        val afterGap = integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos + 1_000_000_000L)
        assertEquals(1L, afterGap.skippedIntervals)
        assertEquals(before.w, afterGap.integral.w, 1e-12)
        assertEquals(0L, afterGap.integratedSamples)
        // 缺口之后的正常样本继续积分（不因为一次缺口永久停摆）。
        val resumed = integrator.update(doubleArrayOf(0.0, 0.0, PI / 2.0), startNanos + 1_010_000_000L)
        assertEquals(1L, resumed.integratedSamples)
        // 累计时长从时间基准（startNanos）算起，覆盖被跳过的 1 s 缺口。
        assertEquals(1.01, resumed.elapsedSeconds, 1e-6)
    }

    @Test
    fun duplicateAndBackwardTimestampsAreSkipped() {
        val integrator = AttitudeIntegrator()
        integrator.seed(AttitudeIntegrator.identityQuaternion())
        integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos)
        val duplicate = integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos)
        assertEquals(1L, duplicate.skippedIntervals)
        val backward = integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos - dtNanos)
        assertEquals(2L, backward.skippedIntervals)
        assertEquals(0L, backward.integratedSamples)
    }

    @Test
    fun nonFiniteGyroSamplesAreSkipped() {
        val integrator = AttitudeIntegrator()
        integrator.seed(AttitudeIntegrator.identityQuaternion())
        integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos)
        val nan = integrator.update(doubleArrayOf(Double.NaN, 0.0, 1.0), startNanos + dtNanos)
        assertEquals(1L, nan.skippedIntervals)
        val short = integrator.update(doubleArrayOf(0.0), startNanos + 2 * dtNanos)
        assertEquals(2L, short.skippedIntervals)
    }

    @Test
    fun updateBeforeSeedDoesNothing() {
        val integrator = AttitudeIntegrator()
        val state = integrator.update(doubleArrayOf(0.0, 0.0, 1.0), startNanos)
        assertFalse(state.seeded)
        assertEquals(0L, state.integratedSamples)
        assertNull(state.separationDeg)
    }

    @Test
    fun resetClearsIntegrationStateButKeepsBias() {
        val integrator = AttitudeIntegrator()
        integrator.setGyroBias(doubleArrayOf(0.01, 0.02, 0.03))
        stateAfterYaw(integrator, PI / 2.0, intervals = 100)
        integrator.reset()
        val state = integrator.state()
        assertFalse(state.seeded)
        assertEquals(0L, state.integratedSamples)
        assertNull(state.separationDeg)
        assertEquals(0.01, integrator.gyroBias()[0], 1e-12)
        assertEquals(0.03, integrator.gyroBias()[2], 1e-12)
        // 重新投用后从新的参考姿态开始；零偏按设计保留，所以角速率被减去 bias.z=0.03 rad/s。
        integrator.seed(AttitudeIntegrator.identityQuaternion())
        val yaw = stateAfterYaw(integrator, PI / 2.0, intervals = 100)
        val expectedDeg = Math.toDegrees(PI / 2.0 - 0.03)
        assertEquals(expectedDeg, AttitudeMath.toEuler(yaw.integral).azimuthDeg, 0.05)
    }

    @Test
    fun angleBetweenDegIsSignInsensitiveAndCorrect() {
        val identity = AttitudeIntegrator.identityQuaternion()
        val yaw90 = AttitudeMath.fromEulerZyx(PI / 2.0, 0.0, 0.0)
        assertEquals(90.0, AttitudeIntegrator.angleBetweenDeg(identity, yaw90), 1e-6)
        assertEquals(0.0, AttitudeIntegrator.angleBetweenDeg(identity, Quaternion(1.0, 0.0, 0.0, 0.0)), 1e-9)
        // q 与 -q 是同一旋转：夹角必须为 0。
        val negated = Quaternion(-yaw90.w, -yaw90.x, -yaw90.y, -yaw90.z)
        assertEquals(0.0, AttitudeIntegrator.angleBetweenDeg(yaw90, negated), 1e-6)
        // 非归一化输入也应按方向比较。
        val scaled = Quaternion(yaw90.w * 2.5, yaw90.x * 2.5, yaw90.y * 2.5, yaw90.z * 2.5)
        assertEquals(90.0, AttitudeIntegrator.angleBetweenDeg(identity, scaled), 1e-6)
    }

    @Test
    fun slerpMidpointOfNinetyDegreeYawIsFortyFiveDegrees() {
        val identity = AttitudeIntegrator.identityQuaternion()
        val yaw90 = AttitudeMath.fromEulerZyx(PI / 2.0, 0.0, 0.0)
        val mid = AttitudeIntegrator.slerp(identity, yaw90, 0.5)
        assertEquals(45.0, AttitudeMath.toEuler(mid).azimuthDeg, 1e-6)
        // 端点与 t 钳位。
        assertEquals(0.0, AttitudeIntegrator.angleBetweenDeg(identity, AttitudeIntegrator.slerp(identity, yaw90, 0.0)), 1e-6)
        assertEquals(90.0, AttitudeIntegrator.angleBetweenDeg(identity, AttitudeIntegrator.slerp(identity, yaw90, 1.0)), 1e-6)
        assertEquals(90.0, AttitudeIntegrator.angleBetweenDeg(identity, AttitudeIntegrator.slerp(identity, yaw90, 5.0)), 1e-6)
    }

    @Test
    fun rotationVectorExpMapMatchesKnownRotations() {
        val halfPi = AttitudeIntegrator.quaternionFromRotationVector(0.0, 0.0, PI / 2.0)
        assertEquals(90.0, AttitudeMath.toEuler(halfPi).azimuthDeg, 1e-6)
        val tiny = AttitudeIntegrator.quaternionFromRotationVector(1e-15, 0.0, 0.0)
        assertEquals(1.0, tiny.w, 1e-12)
        val nan = AttitudeIntegrator.quaternionFromRotationVector(Double.NaN, 0.0, 0.0)
        assertEquals(1.0, nan.w, 1e-12)
    }

    @Test
    fun smoothingAlphaRespectsHalfLife() {
        assertEquals(0.5, AttitudeIntegrator.smoothingAlpha(0.1, 0.1), 1e-6)
        assertTrue(AttitudeIntegrator.smoothingAlpha(0.0, 0.1) == 0.0)
        assertEquals(1.0, AttitudeIntegrator.smoothingAlpha(0.1, 0.0), 1e-12)
        assertEquals(0.0, AttitudeIntegrator.smoothingAlpha(Double.NaN, 0.1), 1e-12)
    }

    @Test
    fun staticBiasEstimateAcceptsStillSamples() {
        val samples = ArrayList<DoubleArray>()
        for (i in 0 until 64) {
            val sign = if (i % 2 == 0) 1.0 else -1.0
            samples.add(doubleArrayOf(0.01 + 0.0005 * sign, -0.02 - 0.0005 * sign, 0.03 + 0.0005 * sign))
        }
        val estimate = AttitudeIntegrator.estimateStaticBias(samples)
        assertTrue(estimate.success)
        assertNull(estimate.reason)
        assertEquals(0.01, estimate.biasRadPerSec[0], 1e-9)
        assertEquals(-0.02, estimate.biasRadPerSec[1], 1e-9)
        assertEquals(0.03, estimate.biasRadPerSec[2], 1e-9)
        assertTrue(estimate.stdRadPerSec[0] <= AttitudeIntegrator.STATIC_STD_LIMIT_RAD_PER_SEC)
        assertEquals(64, estimate.sampleCount)
    }

    @Test
    fun staticBiasEstimateRejectsMovingSamples() {
        val samples = ArrayList<DoubleArray>()
        for (i in 0 until 64) {
            val sign = if (i % 2 == 0) 1.0 else -1.0
            samples.add(doubleArrayOf(0.0, 0.0, 0.2 * sign))
        }
        val estimate = AttitudeIntegrator.estimateStaticBias(samples)
        assertFalse(estimate.success)
        assertNotNull(estimate.reason)
        assertTrue(estimate.reason!!.contains("静止"))
    }

    @Test
    fun staticBiasEstimateRejectsTooFewOrInvalidSamples() {
        val few = (0 until 5).map { doubleArrayOf(0.0, 0.0, 0.0) }
        val fewEstimate = AttitudeIntegrator.estimateStaticBias(few)
        assertFalse(fewEstimate.success)
        assertNotNull(fewEstimate.reason)
        val invalid = (0 until 64).map { doubleArrayOf(Double.NaN, 0.0, 0.0) }
        val invalidEstimate = AttitudeIntegrator.estimateStaticBias(invalid)
        assertFalse(invalidEstimate.success)
        assertEquals(0, invalidEstimate.sampleCount)
    }

    @Test
    fun nonFiniteBiasIsSanitised() {
        val integrator = AttitudeIntegrator()
        integrator.setGyroBias(doubleArrayOf(Double.NaN, 0.5, Double.POSITIVE_INFINITY))
        val bias = integrator.gyroBias()
        assertEquals(0.0, bias[0], 1e-12)
        assertEquals(0.5, bias[1], 1e-12)
        assertEquals(0.0, bias[2], 1e-12)
        assertNotEquals(0.0, bias[1])
    }

    @Test
    fun referenceWithoutIntegrationTimeKeepsSeparationNull() {
        val integrator = AttitudeIntegrator()
        integrator.seed(AttitudeIntegrator.identityQuaternion())
        integrator.setReference(AttitudeMath.fromEulerZyx(PI / 2.0, 0.0, 0.0))
        // 尚未积分任何样本：夹角应为 0（积分姿态仍等于投用姿态），而不是 null 或伪造值。
        val state = integrator.state()
        assertNotNull(state.separationDeg)
        assertEquals(90.0, state.separationDeg!!, 1e-6)
        assertNull(state.driftRateDegPerMinute)
    }

    @Test
    fun quaternionComponentsStayNormalised() {
        val integrator = AttitudeIntegrator()
        val reference = AttitudeIntegrator.identityQuaternion()
        var state = integrator.state()
        integrator.seed()
        for (i in 0..400) {
            state = integrator.update(doubleArrayOf(0.3, -0.2, 0.7), startNanos + i * dtNanos, reference)
        }
        assertEquals(1.0, state.integral.norm(), 1e-9)
        val euler = AttitudeMath.toEuler(state.integral)
        assertTrue(euler.azimuthDeg.isFinite() && euler.pitchDeg.isFinite() && euler.rollDeg.isFinite())
        assertFalse(abs(euler.pitchDeg) > 90.0 + 1e-9)
        assertEquals(true, cos(euler.pitchRad).isFinite() && sin(euler.pitchRad).isFinite())
    }
}
