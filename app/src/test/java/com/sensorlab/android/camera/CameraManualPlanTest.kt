package com.sensorlab.android.camera

import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.sensor.camera.CameraAfModeBits
import com.sensorlab.android.sensor.camera.CameraAeModeBits
import com.sensorlab.android.sensor.camera.CameraCapabilityBits
import com.sensorlab.android.sensor.camera.CameraManualPlan
import com.sensorlab.android.sensor.camera.CameraManualPlanner
import com.sensorlab.android.sensor.camera.CameraManualRequest
import com.sensorlab.android.sensor.camera.CaptureMath
import com.sensorlab.android.sensor.camera.ManualCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 固定相机参数（录制时生效）的纯 JVM 决策测试：能力 clamp、AE/AF 模式、锁定、降级说明。
 * 全部输入/输出均为纯数据，不依赖 Camera2 或真机。
 */
class CameraManualPlanTest {

    private fun capabilities(
        capabilities: IntArray = intArrayOf(
            CameraCapabilityBits.BACKWARD_COMPATIBLE,
            CameraCapabilityBits.MANUAL_SENSOR,
            CameraCapabilityBits.MANUAL_POST_PROCESSING,
        ),
        aeModes: IntArray = intArrayOf(CameraAeModeBits.OFF, CameraAeModeBits.ON),
        afModes: IntArray = intArrayOf(
            CameraAfModeBits.OFF,
            CameraAfModeBits.AUTO,
            CameraAfModeBits.CONTINUOUS_PICTURE,
        ),
        exposureTimeRangeAvailable: Boolean = true,
        exposureTimeMinNs: Long = 100_000L,
        exposureTimeMaxNs: Long = 1_000_000_000L,
        isoRangeAvailable: Boolean = true,
        isoMin: Int = 50,
        isoMax: Int = 6400,
        minimumFocusDistanceDiopters: Float = 10f,
    ): ManualCapabilities = CaptureMath.manualCapabilities(
        capabilities = capabilities,
        aeModes = aeModes,
        afModes = afModes,
        exposureTimeRangeAvailable = exposureTimeRangeAvailable,
        exposureTimeMinNs = exposureTimeMinNs,
        exposureTimeMaxNs = exposureTimeMaxNs,
        isoRangeAvailable = isoRangeAvailable,
        isoMin = isoMin,
        isoMax = isoMax,
        minimumFocusDistanceDiopters = minimumFocusDistanceDiopters,
        activeArrayWidth = 4000,
        activeArrayHeight = 3000,
        maxDigitalZoom = 8f,
        rawSizeCount = 0,
    )

    @Test
    fun fullySupportedRequestIsFullyApplied() {
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(
                exposureTimeNs = 20_000_000L,
                iso = 400,
                focusDistanceDiopters = 2f,
                aeLock = true,
                afLock = true,
                awbLock = true,
            ),
            capabilities(),
            awbLockSupported = true,
        )
        assertTrue(plan.controlAeModeOff)
        assertEquals(20_000_000L, plan.exposureTimeNs ?: -1L)
        assertEquals(400, plan.iso ?: -1)
        assertEquals(2f, plan.focusDistanceDiopters ?: Float.NaN, 0.0f)
        assertTrue(plan.controlAfModeOff)
        assertTrue(plan.awbLock)
        assertTrue(plan.hasAnyApplied)
        assertTrue("unexpected warnings: " + plan.warningNotes, plan.warningNotes.isEmpty())
        assertTrue(plan.appliedNotes.isNotEmpty())
        // 手动对焦 + AF 锁定：焦点已由 AF_MODE=OFF + 固定距离保证
        assertTrue(plan.appliedNotes.any { it.contains("AF_MODE=OFF") || it.contains("手动对焦") })
    }

    @Test
    fun outOfRangeValuesAreClampedWithWarnings() {
        val caps = capabilities()
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(
                exposureTimeNs = caps.exposureTimeMaxNs + 500_000_000L,
                iso = caps.isoMax + 1000,
                focusDistanceDiopters = caps.minimumFocusDistanceDiopters + 5f,
            ),
            caps,
            awbLockSupported = true,
        )
        assertEquals(caps.exposureTimeMaxNs, plan.exposureTimeNs ?: -1L)
        assertEquals(caps.isoMax, plan.iso ?: -1)
        assertEquals(caps.minimumFocusDistanceDiopters, plan.focusDistanceDiopters ?: Float.NaN, 0.0f)
        assertEquals(3, plan.warningNotes.size)
        assertTrue(plan.warningNotes.any { it.contains("曝光") })
        assertTrue(plan.warningNotes.any { it.contains("ISO") })
        assertTrue(plan.warningNotes.any { it.contains("对焦") })
    }

    @Test
    fun cameraWithoutManualSensorDegradesExposureAndIso() {
        val caps = capabilities(
            capabilities = intArrayOf(CameraCapabilityBits.BACKWARD_COMPATIBLE),
        )
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(exposureTimeNs = 5_000_000L, iso = 400),
            caps,
            awbLockSupported = true,
        )
        assertFalse(plan.controlAeModeOff)
        assertNull(plan.exposureTimeNs)
        assertNull(plan.iso)
        assertEquals(2, plan.warningNotes.size)
        assertTrue(plan.warningNotes.all { it.contains("不支持手动") })
    }

    @Test
    fun cameraWithoutManualFocusDegradesFocusButKeepsExposure() {
        val caps = capabilities(minimumFocusDistanceDiopters = 0f)
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(exposureTimeNs = 5_000_000L, focusDistanceDiopters = 1f),
            caps,
            awbLockSupported = true,
        )
        assertEquals(5_000_000L, plan.exposureTimeNs ?: -1L)
        assertFalse(plan.controlAfModeOff)
        assertNull(plan.focusDistanceDiopters)
        assertTrue(plan.warningNotes.any { it.contains("手动对焦") })
    }

    @Test
    fun unknownCapabilitiesDegradeEverythingWithWarning() {
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(exposureTimeNs = 5_000_000L, iso = 400, awbLock = true),
            capabilities = null,
            awbLockSupported = null,
        )
        assertFalse(plan.hasAnyApplied)
        assertEquals(1, plan.warningNotes.size)
        assertTrue(plan.warningNotes[0].contains("未读取到"))
    }

    @Test
    fun afLockWithoutManualFocusFreezesWithAfModeOff() {
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(afLock = true),
            capabilities(),
            awbLockSupported = true,
        )
        // Camera2 没有独立 AF_LOCK：按需求用 AF_MODE=OFF 冻结当前对焦位置，并如实提示冻结位置可能不是目标物。
        assertTrue(plan.controlAfModeOff)
        assertNull(plan.focusDistanceDiopters)
        assertTrue(plan.appliedNotes.any { it.contains("AF_MODE=OFF") })
        assertTrue("freeze warning expected: " + plan.warningNotes, plan.warningNotes.any { it.contains("冻结") })
    }

    @Test
    fun afLockUnsupportedWhenCameraCannotTurnAfOff() {
        val caps = capabilities(
            afModes = intArrayOf(CameraAfModeBits.AUTO, CameraAfModeBits.CONTINUOUS_PICTURE),
        )
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(afLock = true),
            caps,
            awbLockSupported = true,
        )
        assertFalse(plan.controlAfModeOff)
        assertTrue(plan.warningNotes.any { it.contains("AF 可用模式") })
    }

    @Test
    fun awbLockUnsupportedIsReported() {
        val plan = CameraManualPlanner.plan(
            CameraManualRequest(awbLock = true),
            capabilities(),
            awbLockSupported = false,
        )
        assertFalse(plan.awbLock)
        assertTrue(plan.warningNotes.any { it.contains("AWB") })
    }

    @Test
    fun emptyRequestProducesEmptyPlan() {
        val empty = CameraManualPlanner.plan(null, capabilities(), true)
        assertEquals(CameraManualPlan(), empty)
        assertEquals(empty, CameraManualPlanner.plan(CameraManualRequest(), capabilities(), true))
    }

    @Test
    fun requestMapsFromRecordingConfigAndSanitizesInvalidValues() {
        val request = CameraManualRequest.from(
            RecordingConfig(
                cameraExposureTimeNs = 0L,
                cameraIso = -1,
                cameraFocusDistanceDiopters = 0f,
                cameraAeLock = true,
                cameraAfLock = false,
                cameraAwbLock = true,
            )
        )
        assertNull(request.exposureTimeNs)
        assertNull(request.iso)
        assertEquals(0f, request.focusDistanceDiopters ?: Float.NaN, 0.0f)
        assertTrue(request.aeLock)
        assertTrue(request.awbLock)
        assertTrue(request.hasAny)

        val full = CameraManualRequest.from(
            RecordingConfig(
                cameraExposureTimeNs = 5_000_000L,
                cameraIso = 800,
                cameraFocusDistanceDiopters = 2.5f,
            )
        )
        assertEquals(5_000_000L, full.exposureTimeNs ?: -1L)
        assertEquals(800, full.iso ?: -1)
        assertEquals(2.5f, full.focusDistanceDiopters ?: Float.NaN, 0.0f)
    }
}
