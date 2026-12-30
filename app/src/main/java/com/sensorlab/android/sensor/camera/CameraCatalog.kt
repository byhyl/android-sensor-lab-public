package com.sensorlab.android.sensor.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Range
import android.util.Size
import android.view.SurfaceHolder
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.CameraAuditReport
import com.sensorlab.android.core.model.CameraDeviceAudit
import com.sensorlab.android.core.util.Logx
import kotlin.math.abs

/**
 * Dynamic Camera2 enumeration and capability audit (owner: Vision module).
 *
 * Rules:
 *  - Camera IDs are discovered at runtime via CameraManager.cameraIdList; never hardcoded.
 *  - Calibrated intrinsics / distortion are not exposed by Camera2; report them as unavailable.
 *  - Do not claim multi camera synchronisation.
 *
 * Threading: every function is stateless and may be called from any thread. Camera2 IPC calls are
 * executed on the calling thread, so the UI must call [audit]/[describe] from an IO thread.
 */
object CameraCatalog {

    private const val TAG = "CameraCatalog"

    /** Calibrated intrinsics are never published by the public Camera2 API. */
    const val NOTE_INTRINSICS_UNAVAILABLE: String =
        "内参不可用：Camera2 公共 API 不提供标定内参矩阵（fx, fy, cx, cy），需离线标定（棋盘格 + 张正友法等）。V1.0 不填充任何估计值。"

    /** Calibrated lens distortion is never published by the public Camera2 API. */
    const val NOTE_DISTORTION_UNAVAILABLE: String =
        "畸变不可用：Camera2 公共 API 不提供标定畸变模型（k1,k2,p1,p2,k3），需离线标定。V1.0 不填充任何估计值。"

    /** Multi-camera extrinsics must be calibrated offline. */
    const val NOTE_EXTRINSICS_UNAVAILABLE: String =
        "外参不可用：多相机 R/t 需离线标定，Camera2 公共 API 不提供。V1.0 不宣称任何外参。"

    /** Timestamp source of the SENSOR_TIMESTAMP stream. */
    data class TimestampSourceInfo(val name: String, val known: Boolean)

    // ---------------------------------------------------------------------------------------------
    // Enumeration
    // ---------------------------------------------------------------------------------------------

    private fun cameraManager(context: Context): CameraManager? = try {
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    } catch (t: Throwable) {
        Logx.w(TAG, "CameraManager unavailable", t)
        null
    }

    /** Camera IDs reported by the system, in system order. Empty when no camera is exposed. */
    fun cameraIds(context: Context): List<String> {
        val manager = cameraManager(context) ?: return emptyList()
        return try {
            manager.cameraIdList?.toList() ?: emptyList()
        } catch (t: Throwable) {
            Logx.w(TAG, "cameraIdList failed", t)
            emptyList()
        }
    }

    /** CameraCharacteristics of one camera, or null when it cannot be read. */
    fun characteristics(context: Context, cameraId: String): CameraCharacteristics? {
        val manager = cameraManager(context) ?: return null
        return try {
            manager.getCameraCharacteristics(cameraId)
        } catch (t: Throwable) {
            Logx.w(TAG, "getCameraCharacteristics($cameraId) failed", t)
            null
        }
    }

    /**
     * Preferred capture camera: first back-facing camera when present, otherwise the first ID.
     * Never assumes a fixed ID ("0" is not guaranteed to be the back camera on every device).
     */
    fun defaultCameraId(context: Context): String? {
        val ids = cameraIds(context)
        if (ids.isEmpty()) return null
        for (id in ids) {
            val c = characteristics(context, id) ?: continue
            val facing = try { c.get(CameraCharacteristics.LENS_FACING) } catch (t: Throwable) { null }
            if (facing == CameraMetadata.LENS_FACING_BACK) return id
        }
        return ids.first()
    }

    fun isBackFacing(context: Context, cameraId: String): Boolean {
        val c = characteristics(context, cameraId) ?: return false
        return try { c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK } catch (t: Throwable) { false }
    }

    private fun streamMap(characteristics: CameraCharacteristics): StreamConfigurationMap? =
        try { characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) } catch (t: Throwable) { null }

    private fun safeSizes(map: StreamConfigurationMap?, format: Int): List<Size> {
        if (map == null) return emptyList()
        return try {
            map.getOutputSizes(format)?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun supportedJpegSizes(context: Context, cameraId: String): List<Size> {
        val c = characteristics(context, cameraId) ?: return emptyList()
        return safeSizes(streamMap(c), ImageFormat.JPEG).sortedByDescending { it.width.toLong() * it.height }
    }

    fun supportedRawSizes(context: Context, cameraId: String): List<Size> {
        val c = characteristics(context, cameraId) ?: return emptyList()
        return safeSizes(streamMap(c), ImageFormat.RAW_SENSOR).sortedByDescending { it.width.toLong() * it.height }
    }

    fun supportedPreviewSizes(context: Context, cameraId: String): List<Size> {
        val c = characteristics(context, cameraId) ?: return emptyList()
        val map = streamMap(c) ?: return emptyList()
        val holderSizes = try {
            map.getOutputSizes(SurfaceHolder::class.java)?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        if (holderSizes.isNotEmpty()) {
            return holderSizes.sortedByDescending { it.width.toLong() * it.height }
        }
        // Some devices do not list SurfaceHolder sizes explicitly; SurfaceTexture sizes are the
        // same producer class of buffers and are accepted by SurfaceView in practice.
        return try {
            map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList()
                ?.sortedByDescending { it.width.toLong() * it.height }
                ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun supportedYuvSizes(context: Context, cameraId: String): List<Size> {
        val c = characteristics(context, cameraId) ?: return emptyList()
        return safeSizes(streamMap(c), ImageFormat.YUV_420_888).sortedByDescending { it.width.toLong() * it.height }
    }

    /** Size closest to the requested aspect/size; used because requested sizes may be unsupported. */
    fun nearestSize(candidates: List<Size>, wantWidth: Int, wantHeight: Int): Size? {
        if (candidates.isEmpty()) return null
        val tw = wantWidth.coerceAtLeast(1)
        val th = wantHeight.coerceAtLeast(1)
        val comparator = compareBy<Size>(
            { abs(it.width - tw).toDouble() / tw + abs(it.height - th).toDouble() / th },
            { abs(it.width.toLong() * it.height - tw.toLong() * th) },
        )
        return candidates.minWithOrNull(comparator)
    }

    fun nearestJpegSize(context: Context, cameraId: String, width: Int, height: Int): Size? =
        nearestSize(supportedJpegSizes(context, cameraId), width, height)

    fun nearestPreviewSize(context: Context, cameraId: String, width: Int, height: Int): Size? =
        nearestSize(supportedPreviewSizes(context, cameraId), width, height)

    // ---------------------------------------------------------------------------------------------
    // Timestamp source
    // ---------------------------------------------------------------------------------------------

    /**
     * Interprets SENSOR_INFO_TIMESTAMP_SOURCE.
     * UNKNOWN (0) means the camera timestamp domain cannot be compared to CLOCK_BOOTTIME.
     * REALTIME (1) means it can. A missing key is reported as UNKNOWN with known=false.
     */
    fun timestampSourceOf(characteristics: CameraCharacteristics): TimestampSourceInfo {
        val value: Int? = try {
            characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        } catch (t: Throwable) {
            null
        }
        return when (value) {
            null -> TimestampSourceInfo("UNKNOWN", false)
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> TimestampSourceInfo("REALTIME", true)
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> TimestampSourceInfo("UNKNOWN", true)
            else -> TimestampSourceInfo("UNKNOWN($value)", false)
        }
    }

    fun timestampSource(context: Context, cameraId: String): TimestampSourceInfo {
        val c = characteristics(context, cameraId) ?: return TimestampSourceInfo("UNKNOWN", false)
        return timestampSourceOf(c)
    }

    // ---------------------------------------------------------------------------------------------
    // Human readable capability names
    // ---------------------------------------------------------------------------------------------

    /**
     * Extra runtime facts that [CameraDeviceAudit] does not carry (AE/AF mode lists, stream
     * throughput and focus calibration). Used by the Vision Lab capability view so that the UI
     * never has to parse strings or guess capabilities.
     */
    data class CameraRuntimeDetails(
        val capabilities: List<String>,
        val aeModes: List<String>,
        val afModes: List<String>,
        val maxAeFps: Int?,
        val maxJpegFps: Double?,
        val maxYuvFps: Double?,
        val maxRawFps: Double?,
        val focusDistanceCalibration: String,
    ) {
        val aeAvailable: Boolean get() = aeModes.any { it != "OFF" }
        val afAvailable: Boolean get() = afModes.any { it != "OFF" }
        val maxStreamFps: Double? get() = maxJpegFps ?: maxYuvFps ?: maxRawFps
    }

    /** Reads [CameraRuntimeDetails]; returns null when the characteristics cannot be read. */
    fun runtimeDetails(context: Context, cameraId: String): CameraRuntimeDetails? {
        val c = characteristics(context, cameraId) ?: return null
        return try {
            runtimeDetailsOf(c)
        } catch (t: Throwable) {
            Logx.w(TAG, "runtimeDetails($cameraId) failed", t)
            null
        }
    }

    /** Pure CameraCharacteristics interpretation; never throws. */
    fun runtimeDetailsOf(c: CameraCharacteristics): CameraRuntimeDetails {
        val capabilities: IntArray = try {
            c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        } catch (t: Throwable) {
            intArrayOf()
        }
        val aeModes: List<String> = try {
            c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.map { aeModeName(it) } ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val afModes: List<String> = try {
            c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.map { afModeName(it) } ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val maxAeFps: Int? = try {
            c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.mapNotNull { range -> range?.upper }
                ?.maxOrNull()
        } catch (t: Throwable) {
            null
        }
        val map = streamMap(c)
        val calibration = try {
            focusDistanceCalibrationName(c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION))
        } catch (t: Throwable) {
            focusDistanceCalibrationName(null)
        }
        return CameraRuntimeDetails(
            capabilities = capabilityNames(capabilities),
            aeModes = aeModes,
            afModes = afModes,
            maxAeFps = maxAeFps,
            maxJpegFps = maxFpsForFormat(map, ImageFormat.JPEG),
            maxYuvFps = maxFpsForFormat(map, ImageFormat.YUV_420_888),
            maxRawFps = maxFpsForFormat(map, ImageFormat.RAW_SENSOR),
            focusDistanceCalibration = calibration,
        )
    }

    private fun maxFpsForFormat(map: StreamConfigurationMap?, format: Int): Double? {
        if (map == null) return null
        return try {
            val sizes = map.getOutputSizes(format) ?: return null
            var best = 0.0
            for (size in sizes) {
                val minDurationNs = map.getOutputMinFrameDuration(format, size)
                if (minDurationNs > 0L) {
                    val fps = 1_000_000_000.0 / minDurationNs.toDouble()
                    if (fps > best) best = fps
                }
            }
            if (best > 0.0) best else null
        } catch (t: Throwable) {
            null
        }
    }

    private fun aeModeName(mode: Int): String = when (mode) {
        CameraMetadata.CONTROL_AE_MODE_OFF -> "OFF"
        CameraMetadata.CONTROL_AE_MODE_ON -> "ON"
        CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH -> "ON_AUTO_FLASH"
        CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH -> "ON_ALWAYS_FLASH"
        CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE -> "ON_AUTO_FLASH_REDEYE"
        else -> "AE_0x" + Integer.toHexString(mode)
    }

    private fun afModeName(mode: Int): String = when (mode) {
        CameraMetadata.CONTROL_AF_MODE_OFF -> "OFF"
        CameraMetadata.CONTROL_AF_MODE_AUTO -> "AUTO"
        CameraMetadata.CONTROL_AF_MODE_MACRO -> "MACRO"
        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "CONTINUOUS_VIDEO"
        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "CONTINUOUS_PICTURE"
        CameraMetadata.CONTROL_AF_MODE_EDOF -> "EDOF"
        else -> "AF_0x" + Integer.toHexString(mode)
    }

    fun formatName(format: Int): String = when (format) {
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        ImageFormat.PRIVATE -> "PRIVATE"
        ImageFormat.YV12 -> "YV12"
        ImageFormat.NV21 -> "NV21"
        ImageFormat.DEPTH16 -> "DEPTH16"
        else -> "FORMAT_0x" + Integer.toHexString(format)
    }

    /** Names of the REQUEST_AVAILABLE_CAPABILITIES bit values actually reported by the device. */
    fun capabilityNames(capabilities: IntArray): List<String> {
        val out = ArrayList<String>(capabilities.size)
        for (cap in capabilities) {
            val name = when (cap) {
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING -> "REMOSAIC_REPROCESSING"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "STREAM_USE_CASE"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES -> "COLOR_SPACE_PROFILES"
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "DYNAMIC_RANGE_TEN_BIT"
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                    ) {
                        "LOGICAL_MULTI_CAMERA"
                    } else {
                        "CAP_0x" + Integer.toHexString(cap)
                    }
                }
            }
            out.add(name)
        }
        return out
    }

    fun focusDistanceCalibrationName(value: Int?): String = when (value) {
        null -> "UNKNOWN(未上报)"
        CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "UNCALIBRATED"
        CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
        CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "CALIBRATED"
        else -> "UNKNOWN($value)"
    }

    fun lensFacingName(facing: Int): String = when (facing) {
        android.hardware.camera2.CameraMetadata.LENS_FACING_FRONT -> "front"
        android.hardware.camera2.CameraMetadata.LENS_FACING_BACK -> "back"
        android.hardware.camera2.CameraMetadata.LENS_FACING_EXTERNAL -> "external"
        else -> "unknown($facing)"
    }

    fun hardwareLevelName(level: Int): String = when (level) {
        android.hardware.camera2.CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        android.hardware.camera2.CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        android.hardware.camera2.CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        android.hardware.camera2.CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        android.hardware.camera2.CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN($level)"
    }

    // ---------------------------------------------------------------------------------------------
    // 手动能力（录制固定相机参数用）
    // ---------------------------------------------------------------------------------------------

    /** 读取相机的手动能力快照；相机特性读取失败返回 null（调用方如实降级，不猜测）。 */
    fun manualCapabilities(context: Context, cameraId: String): ManualCapabilities? =
        characteristics(context, cameraId)?.let { manualCapabilitiesOf(it) }

    /** 从 CameraCharacteristics 提取手动能力；纯判定逻辑在 [CaptureMath.manualCapabilities]。 */
    fun manualCapabilitiesOf(c: CameraCharacteristics): ManualCapabilities {
        fun <T> safeGet(block: () -> T?): T? = try {
            block()
        } catch (t: Throwable) {
            null
        }
        val capabilities: IntArray = safeGet { c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) } ?: intArrayOf()
        val aeModes: IntArray = safeGet { c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) } ?: intArrayOf()
        val afModes: IntArray = safeGet { c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) } ?: intArrayOf()
        val exposureRange = safeGet { c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }
        val isoRange = safeGet { c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }
        val minimumFocusDistance: Float = safeGet { c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) } ?: 0f
        val activeArray = safeGet { c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) }
        val maxDigitalZoom: Float = safeGet { c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) } ?: 1f
        return CaptureMath.manualCapabilities(
            capabilities = capabilities,
            aeModes = aeModes,
            afModes = afModes,
            exposureTimeRangeAvailable = exposureRange != null,
            exposureTimeMinNs = exposureRange?.lower ?: 0L,
            exposureTimeMaxNs = exposureRange?.upper ?: 0L,
            isoRangeAvailable = isoRange != null,
            isoMin = isoRange?.lower ?: 0,
            isoMax = isoRange?.upper ?: 0,
            minimumFocusDistanceDiopters = minimumFocusDistance,
            activeArrayWidth = activeArray?.width() ?: 0,
            activeArrayHeight = activeArray?.height() ?: 0,
            maxDigitalZoom = maxDigitalZoom,
            rawSizeCount = 0,
        )
    }

    /** CONTROL_AWB_LOCK_AVAILABLE；null = 未上报或读取失败（未知，调用方可尝试写入并如实记录）。 */
    fun awbLockSupported(context: Context, cameraId: String): Boolean? = try {
        characteristics(context, cameraId)?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------------------------------------------
    // Per camera audit
    // ---------------------------------------------------------------------------------------------

    /**
     * Reads every capability of one camera. Returns null when the characteristics cannot be read
     * (camera service failure, permission problem). Never throws.
     */
    fun describe(context: Context, cameraId: String): CameraDeviceAudit? {
        val c = characteristics(context, cameraId) ?: return null
        return try {
            buildAudit(cameraId, c)
        } catch (t: Throwable) {
            Logx.w(TAG, "audit of camera $cameraId failed", t)
            null
        }
    }

    private fun buildAudit(cameraId: String, c: CameraCharacteristics): CameraDeviceAudit {
        val capabilities: IntArray = try {
            c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        } catch (t: Throwable) {
            intArrayOf()
        }
        val map = streamMap(c)
        val jpegSizes = safeSizes(map, ImageFormat.JPEG).sortedByDescending { it.width.toLong() * it.height }
        val yuvSizes = safeSizes(map, ImageFormat.YUV_420_888).sortedByDescending { it.width.toLong() * it.height }
        val rawSizes = safeSizes(map, ImageFormat.RAW_SENSOR).sortedByDescending { it.width.toLong() * it.height }
        val outputFormats = try {
            map?.outputFormats?.map { formatName(it) }?.distinct()?.sorted() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val supportsLogicalMultiCamera = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
        val physicalIds: List<String> = if (supportsLogicalMultiCamera) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    c.physicalCameraIds?.toList() ?: emptyList()
                } else {
                    emptyList()
                }
            } catch (t: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val isoRange: Range<Int>? = try { c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) } catch (t: Throwable) { null }
        val exposureRange: Range<Long>? = try { c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) } catch (t: Throwable) { null }
        val physicalSize = try { c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) } catch (t: Throwable) { null }
        val pixelArray = try { c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) } catch (t: Throwable) { null }
        val activeArray = try { c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) } catch (t: Throwable) { null }
        val focalLengths = try { c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList() } catch (t: Throwable) { null }
        val apertures = try { c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList() } catch (t: Throwable) { null }
        val minFocusDistance = try { c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) } catch (t: Throwable) { null }
        val timestamp = timestampSourceOf(c)
        val rawCapability = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        return CameraDeviceAudit(
            cameraId = cameraId,
            lensFacing = lensFacingName(try { c.get(CameraCharacteristics.LENS_FACING) } catch (t: Throwable) { null } ?: -1),
            hardwareLevel = hardwareLevelName(try { c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) } catch (t: Throwable) { null } ?: -1),
            supportsRaw = rawCapability || rawSizes.isNotEmpty(),
            supportsManualSensor = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
            supportsManualPostProcessing = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING),
            supportsLogicalMultiCamera = supportsLogicalMultiCamera,
            physicalCameraIds = physicalIds,
            supportsDepthOutput = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT),
            focalLengthsMm = focalLengths ?: emptyList(),
            sensorPhysicalWidthMm = physicalSize?.width ?: 0f,
            sensorPhysicalHeightMm = physicalSize?.height ?: 0f,
            sensorPixelArrayWidth = pixelArray?.width ?: 0,
            sensorPixelArrayHeight = pixelArray?.height ?: 0,
            activeArrayWidth = activeArray?.width() ?: 0,
            activeArrayHeight = activeArray?.height() ?: 0,
            sensorOrientationDeg = try { c.get(CameraCharacteristics.SENSOR_ORIENTATION) } catch (t: Throwable) { null } ?: 0,
            isoRangeMin = isoRange?.lower ?: 0,
            isoRangeMax = isoRange?.upper ?: 0,
            isoRangeAvailable = isoRange != null,
            exposureTimeRangeMinNs = exposureRange?.lower ?: 0L,
            exposureTimeRangeMaxNs = exposureRange?.upper ?: 0L,
            exposureTimeRangeAvailable = exposureRange != null,
            apertureValues = apertures ?: emptyList(),
            focusDistanceDiopters = minFocusDistance,
            timestampSource = timestamp.name,
            timestampSourceKnown = timestamp.known,
            maxDigitalZoom = try { c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) } catch (t: Throwable) { null } ?: 1f,
            maxAnalogSensitivity = try { c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) } catch (t: Throwable) { null } ?: 0,
            flashAvailable = try { c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) } catch (t: Throwable) { null } ?: false,
            outputFormats = outputFormats,
            jpegSizes = jpegSizes.map { "${it.width}x${it.height}" },
            yuvSizes = yuvSizes.map { "${it.width}x${it.height}" },
            rawSizes = rawSizes.map { "${it.width}x${it.height}" },
            fpsRanges = fpsRangeLines(c, map, jpegSizes, yuvSizes, rawSizes),
            intrinsicsAvailable = false,
            intrinsicsNote = NOTE_INTRINSICS_UNAVAILABLE,
            distortionAvailable = false,
            distortionNote = NOTE_DISTORTION_UNAVAILABLE,
            extrinsicsAvailable = false,
            extrinsicsNote = NOTE_EXTRINSICS_UNAVAILABLE,
        )
    }

    /**
     * AE target FPS ranges plus JPEG/YUV/RAW stream throughput translated from minFrameDuration.
     * FPS values are hardware limits per size, not a promise of GUI-visible frame rate.
     */
    private fun fpsRangeLines(
        c: CameraCharacteristics,
        map: StreamConfigurationMap?,
        jpegSizes: List<Size>,
        yuvSizes: List<Size>,
        rawSizes: List<Size>,
    ): List<String> {
        val out = ArrayList<String>()
        try {
            val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ranges?.forEach { range -> if (range != null) out.add("AE_TARGET_FPS[${range.lower}-${range.upper}]") }
        } catch (t: Throwable) {
            out.add("AE_TARGET_FPS 读取失败")
        }
        if (map == null) return out
        fun maxFps(format: Int, size: Size): Double? {
            return try {
                val minDurationNs = map.getOutputMinFrameDuration(format, size)
                if (minDurationNs > 0L) 1_000_000_000.0 / minDurationNs.toDouble() else null
            } catch (t: Throwable) {
                null
            }
        }
        fun append(formatName: String, format: Int, sizes: List<Size>, limit: Int) {
            for (size in sizes.take(limit)) {
                val fps = maxFps(format, size) ?: continue
                out.add("$formatName ${size.width}x${size.height} maxFps≈${String.format(java.util.Locale.ROOT, "%.2f", fps)}")
            }
        }
        append("JPEG", ImageFormat.JPEG, jpegSizes, 6)
        append("YUV_420_888", ImageFormat.YUV_420_888, yuvSizes, 3)
        append("RAW_SENSOR", ImageFormat.RAW_SENSOR, rawSizes, 3)
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Whole device audit
    // ---------------------------------------------------------------------------------------------

    /**
     * Full device camera audit. Never throws.
     *
     * auditCompleted=false is returned when the CAMERA permission is missing or a camera's
     * characteristics could not be read; errorMessage carries the concrete reason.
     */
    fun audit(context: Context): CameraAuditReport {
        val notes = ArrayList<String>()
        val permissionGranted = Permissions.hasCamera(context)
        val ids = cameraIds(context)
        if (ids.isEmpty()) {
            notes.add("CameraManager.cameraIdList 返回空列表：设备未暴露任何相机，或相机服务不可用。")
            val error = if (permissionGranted) {
                "未检测到可用相机（cameraIdList 为空）。"
            } else {
                "缺少 CAMERA 权限，且未检测到可用相机。"
            }
            return CameraAuditReport(
                cameraIds = emptyList(),
                cameras = emptyList(),
                permissionGranted = permissionGranted,
                auditCompleted = false,
                errorMessage = error,
                notes = notes,
            )
        }
        notes.add("相机 ID 由 CameraManager.cameraIdList 运行时枚举，共 ${ids.size} 个：${ids.joinToString(", ")}")
        if (!permissionGranted) {
            notes.add("缺少 CAMERA 权限：仅可枚举 cameraIdList，未读取 CameraCharacteristics。")
            return CameraAuditReport(
                cameraIds = ids,
                cameras = emptyList(),
                permissionGranted = false,
                auditCompleted = false,
                errorMessage = "缺少 CAMERA 权限：无法完成相机能力审计，请先在「视觉」页授予相机权限。",
                notes = notes,
            )
        }
        val cameras = ArrayList<CameraDeviceAudit>(ids.size)
        val errors = ArrayList<String>()
        for (id in ids) {
            try {
                val audit = describe(context, id)
                if (audit == null) {
                    errors.add("camera $id: 读取 CameraCharacteristics 失败")
                    continue
                }
                cameras.add(audit)
                val characteristics = characteristics(context, id)
                if (characteristics != null) notes.addAll(perCameraNotes(id, characteristics))
            } catch (t: Throwable) {
                errors.add("camera $id: 审计异常 ${t.javaClass.simpleName}")
            }
        }
        notes.add(NOTE_INTRINSICS_UNAVAILABLE)
        notes.add(NOTE_DISTORTION_UNAVAILABLE)
        notes.add(NOTE_EXTRINSICS_UNAVAILABLE)
        notes.add(
            "多相机同步：物理相机 ID 仅在 supportsLogicalMultiCamera=true 时列出，且仅代表能力声明，" +
                "V1.0 未验证任何同步采集，不得据此宣称多相机已同步。"
        )
        for (audit in cameras) {
            if (audit.supportsLogicalMultiCamera) {
                notes.add(
                    "camera ${audit.cameraId}: 声明 LOGICAL_MULTI_CAMERA，物理相机 ID=" +
                        "${audit.physicalCameraIds.joinToString(", ")}（仅能力声明，未验证同步采集）"
                )
            }
        }
        val completed = errors.isEmpty() && cameras.size == ids.size
        return CameraAuditReport(
            cameraIds = ids,
            cameras = cameras,
            permissionGranted = true,
            auditCompleted = completed,
            errorMessage = if (errors.isEmpty()) null else "部分相机审计失败：${errors.joinToString("；")}",
            notes = notes,
        )
    }

    private fun perCameraNotes(cameraId: String, c: CameraCharacteristics): List<String> {
        val notes = ArrayList<String>()
        val capabilities: IntArray = try {
            c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        } catch (t: Throwable) {
            intArrayOf()
        }
        val calibration = try { c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) } catch (t: Throwable) { null }
        val timestamp = timestampSourceOf(c)
        notes.add(
            "camera $cameraId: 能力=[${capabilityNames(capabilities).joinToString(",")}]，" +
                "focus_distance_calibration=${focusDistanceCalibrationName(calibration)}，" +
                "timestamp_source=${timestamp.name}(known=${timestamp.known})"
        )
        notes.add(
            "camera $cameraId: Camera2 的 LENS_INTRINSIC_CALIBRATION / LENS_RADIAL_DISTORTION 等字段" +
                "在多数设备为 null 且语义未经质量验证，V1.0 不读取、不填充、不宣称已获得标定参数。"
        )
        return notes
    }
}
