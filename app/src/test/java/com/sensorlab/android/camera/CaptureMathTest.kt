package com.sensorlab.android.camera

import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.sensor.camera.AppliedManualSettings
import com.sensorlab.android.sensor.camera.CameraAfModeBits
import com.sensorlab.android.sensor.camera.CameraAeModeBits
import com.sensorlab.android.sensor.camera.CameraCapabilityBits
import com.sensorlab.android.sensor.camera.CaptureFile
import com.sensorlab.android.sensor.camera.CaptureMath
import com.sensorlab.android.sensor.camera.CropRect
import com.sensorlab.android.sensor.camera.ManualCapabilities
import com.sensorlab.android.sensor.camera.PRO_CAPTURE_SCHEMA
import com.sensorlab.android.sensor.camera.ProCaptureFormatNames
import com.sensorlab.android.sensor.camera.ProCaptureRecord
import com.sensorlab.android.sensor.camera.StreamConfiguration
import com.sensorlab.android.sensor.camera.imageFileNameForFormat
import com.sensorlab.android.sensor.camera.mimeTypeForFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 相机专业采集纯逻辑单测（任务书 B-3）：
 * 变焦裁剪计算、曝光/ISO/对焦钳位、YUV→RGB 采样、能力判定、sidecar JSON。
 *
 * 这些测试不依赖 android.*，可在普通 JVM 上运行；Camera2 IPC 与文件写盘由
 * ProCaptureController 负责，须真机验证（见 reports/phase2/01_camera_pro.md）。
 */
class CaptureMathTest {

    // ---------------------------------------------------------------------------------------------
    // 测试夹具
    // ---------------------------------------------------------------------------------------------

    private fun fullCapabilities(
        capabilities: IntArray = intArrayOf(
            CameraCapabilityBits.BACKWARD_COMPATIBLE,
            CameraCapabilityBits.MANUAL_SENSOR,
            CameraCapabilityBits.MANUAL_POST_PROCESSING,
            CameraCapabilityBits.RAW,
        ),
        aeModes: IntArray = intArrayOf(
            CameraAeModeBits.OFF,
            CameraAeModeBits.ON,
            CameraAeModeBits.ON_AUTO_FLASH,
        ),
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
        activeArrayWidth: Int = 4000,
        activeArrayHeight: Int = 3000,
        maxDigitalZoom: Float = 8f,
        rawSizeCount: Int = 2,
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
        activeArrayWidth = activeArrayWidth,
        activeArrayHeight = activeArrayHeight,
        maxDigitalZoom = maxDigitalZoom,
        rawSizeCount = rawSizeCount,
    )

    // ---------------------------------------------------------------------------------------------
    // 变焦 SCALER_CROP_REGION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun zoomOneCoversWholeActiveArray() {
        val active = CropRect(0, 0, 4000, 3000)
        assertEquals(active, CaptureMath.zoomToCropRegion(1f, active))
    }

    @Test
    fun zoomTwoHalvesAndCentersCrop() {
        val active = CropRect(0, 0, 4000, 3000)
        val crop = CaptureMath.zoomToCropRegion(2f, active)
        assertEquals(2000, crop.width)
        assertEquals(1500, crop.height)
        // 居中：左右/上下边距相等
        assertEquals(crop.left, active.width - crop.right)
        assertEquals(crop.top, active.height - crop.bottom)
        assertEquals(1000, crop.left)
        assertEquals(750, crop.top)
    }

    @Test
    fun zoomCropStaysInsideActiveArrayForExtremeZoom() {
        val active = CropRect(0, 0, 4000, 3000)
        val crop = CaptureMath.zoomToCropRegion(100_000f, active)
        assertEquals(1, crop.width)
        assertEquals(1, crop.height)
        assertTrue(crop.left >= active.left && crop.right <= active.right)
        assertTrue(crop.top >= active.top && crop.bottom <= active.bottom)
    }

    @Test
    fun zoomCropRespectsActiveArrayOriginOffset() {
        val active = CropRect(8, 12, 4008, 3012)
        val crop = CaptureMath.zoomToCropRegion(2f, active)
        assertEquals(2000, crop.width)
        assertEquals(1500, crop.height)
        assertEquals(8 + 1000, crop.left)
        assertEquals(12 + 750, crop.top)
        assertTrue(crop.left >= active.left && crop.right <= active.right)
    }

    @Test
    fun cropRegionToZoomInvertsZoomToCrop() {
        val active = CropRect(0, 0, 4000, 3000)
        for (zoom in listOf(1f, 1.5f, 2f, 3.7f, 8f)) {
            val crop = CaptureMath.zoomToCropRegion(zoom, active)
            assertEquals(zoom.toDouble(), CaptureMath.cropRegionToZoom(crop, active).toDouble(), 0.02)
        }
    }

    @Test
    fun invalidZoomFallsBackToNoZoomRegion() {
        val active = CropRect(0, 0, 640, 480)
        assertEquals(active, CaptureMath.zoomToCropRegion(Float.NaN, active))
        assertEquals(active, CaptureMath.zoomToCropRegion(0.2f, active))
    }

    @Test
    fun clampZoomStaysBetweenOneAndMaximum() {
        assertEquals(1f, CaptureMath.clampZoom(0.5f, 8f))
        assertEquals(8f, CaptureMath.clampZoom(1000f, 8f))
        assertEquals(3.5f, CaptureMath.clampZoom(3.5f, 8f))
        // 相机未上报有效最大数码变焦：恒为 1.0（不裁剪），如实降级
        assertEquals(1f, CaptureMath.clampZoom(4f, 1f))
        assertEquals(1f, CaptureMath.clampZoom(4f, 0f))
    }

    // ---------------------------------------------------------------------------------------------
    // 曝光 / ISO / 对焦钳位
    // ---------------------------------------------------------------------------------------------

    @Test
    fun clampIsoClampsToReportedRange() {
        assertEquals(50, CaptureMath.clampIso(1, 50, 6400))
        assertEquals(6400, CaptureMath.clampIso(99_999, 50, 6400))
        assertEquals(800, CaptureMath.clampIso(800, 50, 6400))
    }

    @Test
    fun clampIsoHandlesInvalidRange() {
        // 范围异常时钳到合法下限 1，绝不返回 0（0 不是合法 ISO 请求值）
        assertEquals(1, CaptureMath.clampIso(100, 0, 0))
        val caps = fullCapabilities(isoMin = 0, isoMax = 0)
        assertFalse(caps.manualIsoAvailable)
    }

    @Test
    fun clampExposureClampsToReportedRange() {
        assertEquals(100_000L, CaptureMath.clampExposureNanos(1L, 100_000L, 1_000_000_000L))
        assertEquals(1_000_000_000L, CaptureMath.clampExposureNanos(9_999_999_999L, 100_000L, 1_000_000_000L))
        assertEquals(500_000L, CaptureMath.clampExposureNanos(500_000L, 100_000L, 1_000_000_000L))
    }

    @Test
    fun clampExposureHandlesMissingOrInvertedRange() {
        assertEquals(123L, CaptureMath.clampExposureNanos(123L, 0L, 0L))
        // 上限小于下限时交换语义：至少保证落在下限
        val clamped = CaptureMath.clampExposureNanos(10L, 1_000L, 10L)
        assertTrue(clamped >= 1L)
    }

    @Test
    fun clampFocusDistanceStaysBetweenZeroAndMinimumDistance() {
        // 0 表示无穷远；上限是 LENS_INFO_MINIMUM_FOCUS_DISTANCE（屈光度）
        assertEquals(0f, CaptureMath.clampFocusDistanceDiopters(-3f, 10f))
        assertEquals(10f, CaptureMath.clampFocusDistanceDiopters(99f, 10f))
        assertEquals(2.5f, CaptureMath.clampFocusDistanceDiopters(2.5f, 10f))
    }

    @Test
    fun fixedFocusCameraRejectsManualFocus() {
        assertEquals(0f, CaptureMath.clampFocusDistanceDiopters(5f, 0f))
        val caps = fullCapabilities(
            afModes = intArrayOf(CameraAfModeBits.OFF),
            minimumFocusDistanceDiopters = 0f,
        )
        assertFalse(caps.manualFocusAvailable)
        assertTrue(caps.degradationNotes().any { it.contains("不支持手动锁焦") })
    }

    @Test
    fun focusDioptersToMeters() {
        assertEquals(1.0, CaptureMath.focusDioptersToMeters(1f) ?: 0.0, 1e-9)
        assertEquals(0.5, CaptureMath.focusDioptersToMeters(2f) ?: 0.0, 1e-9)
        assertNull(CaptureMath.focusDioptersToMeters(0f))
        assertNull(CaptureMath.focusDioptersToMeters(-1f))
    }

    @Test
    fun exposureSliderLogMappingRoundTrips() {
        val minNs = 100_000L
        val maxNs = 1_000_000_000L
        for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val nanos = CaptureMath.exposureFractionToNanos(fraction, minNs, maxNs)
            assertTrue(nanos in minNs..maxNs)
            assertEquals(fraction.toDouble(), CaptureMath.nanosToExposureFraction(nanos, minNs, maxNs).toDouble(), 0.01)
        }
        // 端点精确
        assertEquals(minNs, CaptureMath.exposureFractionToNanos(0f, minNs, maxNs))
        assertEquals(maxNs, CaptureMath.exposureFractionToNanos(1f, minNs, maxNs))
    }

    @Test
    fun isoSliderLinearMappingRoundTrips() {
        assertEquals(50, CaptureMath.isoFractionToIso(0f, 50, 6400))
        assertEquals(6400, CaptureMath.isoFractionToIso(1f, 50, 6400))
        assertEquals(3225, CaptureMath.isoFractionToIso(0.5f, 50, 6400))
        val iso = CaptureMath.isoFractionToIso(0.5f, 50, 6400)
        assertEquals(0.5, CaptureMath.isoToFraction(iso, 50, 6400).toDouble(), 0.01)
    }

    // ---------------------------------------------------------------------------------------------
    // YUV_420_888 → ARGB
    // ---------------------------------------------------------------------------------------------

    @Test
    fun yuvLimitedRangeBlackAndWhite() {
        // BT.601 limited range：Y=16 为黑，Y=235 为白，U/V=128 无色度
        assertEquals(0xFF000000.toInt(), CaptureMath.yuvToArgb(16, 128, 128))
        assertEquals(0xFFFFFFFF.toInt(), CaptureMath.yuvToArgb(235, 128, 128))
    }

    @Test
    fun yuvChromaAdjustsRedAndBlue() {
        val neutral = CaptureMath.yuvToArgb(126, 128, 128)
        val redish = CaptureMath.yuvToArgb(126, 128, 240)
        val blueish = CaptureMath.yuvToArgb(126, 240, 128)
        fun channel(argb: Int, shift: Int) = (argb shr shift) and 0xFF
        // BT.601：R 只由 Cr 决定（随 V 增大），G 同时受 Cb/Cr 影响（随 V 增大而减小），
        // B 只由 Cb 决定（与 V 无关）——因此红偏移时 B 不变，而不是变小。
        assertTrue("R 应随 V 增大", channel(redish, 16) > channel(neutral, 16))
        assertTrue("G 应随 V 增大而减小", channel(redish, 8) < channel(neutral, 8))
        assertEquals("B 不应受 V 影响", channel(neutral, 0), channel(redish, 0))
        // 蓝偏移：B 随 U 增大，R 与 U 无关，G 减小
        assertTrue("B 应随 U 增大", channel(blueish, 0) > channel(neutral, 0))
        assertTrue("G 应随 U 增大而减小", channel(blueish, 8) < channel(neutral, 8))
        assertEquals("R 不应受 U 影响", channel(neutral, 16), channel(blueish, 16))
        // alpha 恒为不透明
        assertEquals(0xFF, channel(neutral, 24))
    }

    @Test
    fun yuv420RespectsRowStridePadding() {
        // 2x2 图像，Y 行跨距 4（每行 2 字节 padding），U/V 平面各 1 字节（4:2:0 单宏块）
        val yPlane = byteArrayOf(
            16, 235.toByte(), 0, 0,
            235.toByte(), 16, 0, 0,
        )
        val uPlane = byteArrayOf(128.toByte())
        val vPlane = byteArrayOf(128.toByte())
        val argb = CaptureMath.yuv420ToArgb(
            yPlane = yPlane,
            uPlane = uPlane,
            vPlane = vPlane,
            width = 2,
            height = 2,
            yRowStride = 4,
            yPixelStride = 1,
            uRowStride = 1,
            uPixelStride = 1,
            vRowStride = 1,
            vPixelStride = 1,
        )
        assertNotNull(argb)
        assertEquals(4, argb!!.size)
        assertEquals(0xFF000000.toInt(), argb[0]) // (0,0) 黑
        assertEquals(0xFFFFFFFF.toInt(), argb[1]) // (1,0) 白
        assertEquals(0xFFFFFFFF.toInt(), argb[2]) // (0,1) 白
        assertEquals(0xFF000000.toInt(), argb[3]) // (1,1) 黑
    }

    @Test
    fun yuv420HandlesInterleavedUvPlanes() {
        // NV21/NV12 式半平面：U/V 平面共享同一 buffer，pixelStride=2
        val width = 2
        val height = 2
        val yPlane = byteArrayOf(126, 126, 126, 126)
        val uvBuffer = byteArrayOf(128.toByte(), 128.toByte(), 128.toByte(), 128.toByte())
        val uPlane = uvBuffer
        val vPlane = uvBuffer.copyOfRange(1, uvBuffer.size) // 模拟 V 平面偏移 1
        val argb = CaptureMath.yuv420ToArgb(
            yPlane = yPlane,
            uPlane = uPlane,
            vPlane = vPlane,
            width = width,
            height = height,
            yRowStride = 2,
            yPixelStride = 1,
            uRowStride = 2,
            uPixelStride = 2,
            vRowStride = 2,
            vPixelStride = 2,
        )
        assertNotNull(argb)
        // 灰色 126 → 各通道相等
        val pixel = argb!![0]
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        assertEquals(r, g)
        assertEquals(g, b)
    }

    @Test
    fun yuv420RejectsShortPlanesInsteadOfInventingData() {
        val argb = CaptureMath.yuv420ToArgb(
            yPlane = ByteArray(2), // 远小于所需
            uPlane = ByteArray(0),
            vPlane = ByteArray(0),
            width = 2,
            height = 2,
            yRowStride = 2,
            yPixelStride = 1,
            uRowStride = 1,
            uPixelStride = 1,
            vRowStride = 1,
            vPixelStride = 1,
        )
        assertNull(argb)
    }

    @Test
    fun yuv420StripConversionMatchesFullFrame() {
        val width = 3
        val height = 4
        val yPlane = ByteArray(width * height) { index -> (30 + index * 10).toByte() }
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val uPlane = ByteArray(chromaWidth * chromaHeight) { index -> (100 + index).toByte() }
        val vPlane = ByteArray(chromaWidth * chromaHeight) { index -> (140 + index).toByte() }
        val full = CaptureMath.yuv420ToArgb(
            yPlane, uPlane, vPlane, width, height,
            yRowStride = width, yPixelStride = 1,
            uRowStride = chromaWidth, uPixelStride = 1,
            vRowStride = chromaWidth, vPixelStride = 1,
        )!!
        // 分两块转换（与 ProCaptureController 的 PNG 分块写盘一致）
        val strip1 = CaptureMath.yuv420ToArgb(
            yPlane, uPlane, vPlane, width, height,
            yRowStride = width, yPixelStride = 1,
            uRowStride = chromaWidth, uPixelStride = 1,
            vRowStride = chromaWidth, vPixelStride = 1,
            startRow = 0, rowCount = 2,
        )!!
        val strip2 = CaptureMath.yuv420ToArgb(
            yPlane, uPlane, vPlane, width, height,
            yRowStride = width, yPixelStride = 1,
            uRowStride = chromaWidth, uPixelStride = 1,
            vRowStride = chromaWidth, vPixelStride = 1,
            startRow = 2, rowCount = 2,
        )!!
        for (i in 0 until 2 * width) assertEquals(full[i], strip1[i])
        for (i in 0 until 2 * width) assertEquals(full[2 * width + i], strip2[i])
    }

    // ---------------------------------------------------------------------------------------------
    // 能力判定
    // ---------------------------------------------------------------------------------------------

    @Test
    fun fullCameraAdvertisesEveryManualCapability() {
        val caps = fullCapabilities()
        assertTrue(caps.manualExposureAvailable)
        assertTrue(caps.manualIsoAvailable)
        assertTrue(caps.manualFocusAvailable)
        assertTrue(caps.aeLockAvailable)
        assertTrue(caps.afLockAvailable)
        assertTrue(caps.zoomAvailable)
        assertTrue(caps.rawAvailable)
        assertTrue(caps.degradationNotes().isEmpty())
    }

    @Test
    fun legacyCameraDegradesWithReadableChineseNotes() {
        val caps = fullCapabilities(
            capabilities = intArrayOf(CameraCapabilityBits.BACKWARD_COMPATIBLE),
            aeModes = intArrayOf(CameraAeModeBits.ON),
            afModes = intArrayOf(CameraAfModeBits.AUTO),
            exposureTimeRangeAvailable = false,
            isoRangeAvailable = false,
            minimumFocusDistanceDiopters = 0f,
            maxDigitalZoom = 1f,
            rawSizeCount = 0,
        )
        assertFalse(caps.manualExposureAvailable)
        assertFalse(caps.manualIsoAvailable)
        assertFalse(caps.manualFocusAvailable)
        assertFalse(caps.zoomAvailable)
        assertFalse(caps.rawAvailable)
        assertTrue(caps.aeLockAvailable)
        val notes = caps.degradationNotes()
        assertTrue("RAW 提示缺失", notes.any { it.contains("该相机不支持 RAW") })
        assertTrue("手动曝光提示缺失", notes.any { it.contains("不支持手动曝光") })
        assertTrue("手动对焦提示缺失", notes.any { it.contains("不支持手动锁焦") })
        assertTrue("变焦提示缺失", notes.any { it.contains("不支持数码变焦") })
    }

    @Test
    fun rawRequiresBothCapabilityAndOutputSize() {
        val noSize = fullCapabilities(rawSizeCount = 0)
        assertFalse(noSize.rawAvailable)
        assertTrue(noSize.degradationNotes().any { it.contains("该相机不支持 RAW") })

        val noCapability = fullCapabilities(
            capabilities = intArrayOf(
                CameraCapabilityBits.BACKWARD_COMPATIBLE,
                CameraCapabilityBits.MANUAL_SENSOR,
            ),
            rawSizeCount = 3,
        )
        assertFalse(noCapability.rawAvailable)
    }

    @Test
    fun manualExposureRequiresManualSensorCapability() {
        val caps = fullCapabilities(
            capabilities = intArrayOf(CameraCapabilityBits.BACKWARD_COMPATIBLE, CameraCapabilityBits.RAW),
        )
        assertFalse(caps.manualExposureAvailable)
        assertFalse(caps.manualIsoAvailable)
        assertTrue(caps.degradationNotes().any { it.contains("MANUAL_SENSOR") })
    }

    @Test
    fun resolveAfModeKeepsSupportedMode() {
        val afModes = listOf(
            CameraAfModeBits.OFF,
            CameraAfModeBits.AUTO,
            CameraAfModeBits.CONTINUOUS_PICTURE,
        )
        assertEquals(CameraAfModeBits.AUTO, CaptureMath.resolveAfMode(CameraAfModeBits.AUTO, afModes, true))
        assertEquals(
            CameraAfModeBits.CONTINUOUS_PICTURE,
            CaptureMath.resolveAfMode(CameraAfModeBits.CONTINUOUS_PICTURE, afModes, true),
        )
        assertEquals(CameraAfModeBits.OFF, CaptureMath.resolveAfMode(CameraAfModeBits.OFF, afModes, true))
    }

    @Test
    fun resolveAfModeFallsBackWhenUnsupported() {
        // 相机只支持 AUTO：请求连续 AF 时回退 AUTO
        assertEquals(
            CameraAfModeBits.AUTO,
            CaptureMath.resolveAfMode(CameraAfModeBits.CONTINUOUS_PICTURE, listOf(CameraAfModeBits.AUTO), true),
        )
        // 相机只支持自动模式但请求手动对焦：回退到自动
        assertEquals(
            CameraAfModeBits.AUTO,
            CaptureMath.resolveAfMode(CameraAfModeBits.OFF, listOf(CameraAfModeBits.AUTO), false),
        )
        // 没有任何 AF 模式：返回 null，调用方不设置 AF 键
        assertNull(CaptureMath.resolveAfMode(CameraAfModeBits.AUTO, emptyList(), false))
        assertNull(CaptureMath.resolveAfMode(CameraAfModeBits.AUTO, listOf(CameraAfModeBits.OFF), false))
    }

    // ---------------------------------------------------------------------------------------------
    // sidecar JSON
    // ---------------------------------------------------------------------------------------------

    private fun sampleRecord(): ProCaptureRecord = ProCaptureRecord(
        captureId = "20261201_100000_000_yuv_1",
        createdAtUtcMillis = 1_764_576_000_000L,
        cameraId = "0",
        lensFacing = "back",
        hardwareLevel = "FULL",
        format = ProCaptureFormatNames.YUV_420_888,
        width = 4000,
        height = 3000,
        fullResolution = true,
        sensorActiveArrayWidth = 4000,
        sensorActiveArrayHeight = 3000,
        timestampSource = "REALTIME",
        timestampSourceKnown = true,
        imageTimestampNanos = 123_456_789L,
        captureResultTimestampNanos = 123_456_000L,
        captureResultTimestampAvailable = true,
        captureResultMatched = true,
        exposureTimeNanos = 8_000_000L,
        exposureTimeAvailable = true,
        sensitivityIso = 400,
        sensitivityAvailable = true,
        frameDurationNanos = 33_333_333L,
        frameDurationAvailable = true,
        focusDistanceDiopters = 2.5f,
        focusDistanceAvailable = true,
        focusDistanceMeters = 0.4,
        afState = 4,
        aeState = 2,
        applied = AppliedManualSettings(
            exposureTimeNanos = 8_000_000L,
            iso = 400,
            focusMode = "MANUAL",
            focusDistanceDiopters = 2.5f,
            aeLocked = false,
            afLocked = false,
            zoomRatio = 2f,
        ),
        cropRegion = CropRect(1000, 750, 3000, 2250),
        activeArray = CropRect(0, 0, 4000, 3000),
        streamConfigurations = listOf(
            StreamConfiguration("ImageReader", ProCaptureFormatNames.YUV_420_888, 4000, 3000, "单帧静态采集"),
        ),
        files = listOf(
            CaptureFile("image", "id/image.png", "/data/user/0/app/files/pro_capture/id/image.png", 1_000_000L, "image/png"),
        ),
        postProcessing = listOf("YUV→RGB BT.601 limited range", "PNG lossless"),
        notes = listOf("测试说明"),
    )

    @Test
    fun sidecarJsonContainsEveryContractField() {
        val record = sampleRecord()
        val encoded = record.toJson().toJsonString(pretty = true)
        val decoded = JsonValue.parse(encoded)
        assertEquals(PRO_CAPTURE_SCHEMA, decoded["schema"]?.asStringOrNull())
        assertEquals(record.captureId, decoded["capture_id"]?.asStringOrNull())
        assertEquals(4000L, decoded["width"]?.asLongOrNull())
        assertEquals(3000L, decoded["height"]?.asLongOrNull())
        assertEquals(true, decoded["full_resolution"]?.asBooleanOrNull())
        assertEquals("YUV_420_888", decoded["format"]?.asStringOrNull())
        assertEquals("0", decoded["camera"]?.get("camera_id")?.asStringOrNull())
        assertEquals("REALTIME", decoded["camera"]?.get("timestamp_source")?.asStringOrNull())
        assertEquals(123_456_789L, decoded["timestamps"]?.get("image_timestamp_nanos")?.asLongOrNull())
        assertEquals(true, decoded["timestamps"]?.get("capture_result_matched")?.asBooleanOrNull())
        assertEquals(8_000_000L, decoded["exposure"]?.get("time_nanos")?.asLongOrNull())
        assertEquals(400L, decoded["exposure"]?.get("iso")?.asLongOrNull())
        assertEquals(0.4, decoded["focus"]?.get("distance_meters")?.asDoubleOrNull() ?: 0.0, 1e-9)
        assertEquals("FOCUSED_LOCKED", decoded["states"]?.get("af_state_name")?.asStringOrNull())
        assertEquals("CONVERGED", decoded["states"]?.get("ae_state_name")?.asStringOrNull())
        assertEquals("MANUAL", decoded["applied_settings"]?.get("focus_mode")?.asStringOrNull())
        assertEquals(2.0, decoded["zoom"]?.get("ratio")?.asDoubleOrNull() ?: 0.0, 1e-9)
        assertEquals(1000L, decoded["zoom"]?.get("crop_region")?.get("left")?.asLongOrNull())
        val stream = decoded["stream_config"]?.asArrayOrNull()
        assertNotNull(stream)
        assertEquals(1, stream!!.size)
        assertEquals("ImageReader", stream[0].get("surface")?.asStringOrNull())
        val files = decoded["files"]?.asArrayOrNull()
        assertNotNull(files)
        assertEquals("image", files!![0].get("role")?.asStringOrNull())
        assertTrue(files[0].get("absolute_path")!!.asStringOrNull()!!.endsWith("image.png"))
        assertNotNull(decoded["post_processing"])
        assertEquals(listOf("测试说明"), decoded["notes"]?.asArrayOrNull()?.mapNotNull { it.asStringOrNull() })
    }

    @Test
    fun sidecarJsonKeepsUnavailableMeasurementsAsNullNotZero() {
        val record = sampleRecord().copy(
            exposureTimeAvailable = false,
            sensitivityAvailable = false,
            focusDistanceAvailable = false,
            focusDistanceMeters = null,
            cropRegion = null,
            applied = AppliedManualSettings(
                exposureTimeNanos = null,
                iso = null,
                focusMode = "AUTO",
                focusDistanceDiopters = null,
                aeLocked = true,
                afLocked = false,
                zoomRatio = 1f,
            ),
        )
        val decoded = JsonValue.parse(record.toJson().toJsonString(pretty = false))
        assertEquals(false, decoded["exposure"]?.get("time_available")?.asBooleanOrNull())
        assertEquals(false, decoded["exposure"]?.get("iso_available")?.asBooleanOrNull())
        assertEquals(false, decoded["focus"]?.get("diopters_available")?.asBooleanOrNull())
        assertNull(decoded["focus"]?.get("distance_meters")?.asStringOrNull())
        assertNull(decoded["applied_settings"]?.get("exposure_time_nanos")?.asLongOrNull())
        assertNull(decoded["applied_settings"]?.get("iso")?.asLongOrNull())
        assertEquals(JsonValue.Null, decoded["applied_settings"]?.get("exposure_time_nanos"))
        assertEquals(JsonValue.Null, decoded["zoom"]?.get("crop_region"))
    }

    @Test
    fun sidecarFileNamingIsFormatSpecific() {
        assertEquals("image.png", imageFileNameForFormat(ProCaptureFormatNames.YUV_420_888))
        assertEquals("image.dng", imageFileNameForFormat(ProCaptureFormatNames.RAW_SENSOR))
        assertEquals("image.jpg", imageFileNameForFormat(ProCaptureFormatNames.JPEG))
        assertEquals("image/png", mimeTypeForFormat(ProCaptureFormatNames.YUV_420_888))
        assertEquals("image/x-adobe-dng", mimeTypeForFormat(ProCaptureFormatNames.RAW_SENSOR))
        assertEquals("image/jpeg", mimeTypeForFormat(ProCaptureFormatNames.JPEG))
    }

    @Test
    fun recordSummaryIsHumanReadable() {
        val summary = sampleRecord().summaryZh()
        assertTrue(summary.contains("YUV_420_888"))
        assertTrue(summary.contains("4000×3000"))
        assertTrue(summary.contains("全分辨率"))
    }

    // ---------------------------------------------------------------------------------------------
    // 状态名称映射
    // ---------------------------------------------------------------------------------------------

    @Test
    fun stateNameMappingsCoverKnownValues() {
        assertEquals("FOCUSED_LOCKED", CaptureMath.afStateName(4))
        assertEquals("INACTIVE", CaptureMath.afStateName(0))
        assertEquals("CONVERGED", CaptureMath.aeStateName(2))
        assertEquals("LOCKED", CaptureMath.aeStateName(3))
        assertTrue(CaptureMath.afStateName(99).contains("99"))
        assertTrue(CaptureMath.aeStateName(-1).contains("-1"))
    }

    @Test
    fun invalidActiveArrayProducesNoZoomState() {
        val caps = fullCapabilities(activeArrayWidth = 0, activeArrayHeight = 0)
        assertFalse(caps.zoomAvailable)
        assertTrue(caps.degradationNotes().any { it.contains("不支持数码变焦") })
        assertTrue(abs(CaptureMath.cropRegionToZoom(CropRect(0, 0, 10, 10), CropRect(0, 0, 0, 0)) - 1f) < 1e-6)
    }
}
