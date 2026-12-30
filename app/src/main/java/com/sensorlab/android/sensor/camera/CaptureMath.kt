package com.sensorlab.android.sensor.camera

import com.sensorlab.android.core.util.JsonValue
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 相机专业采集（B 任务）的纯逻辑层。
 *
 * 本文件**不依赖任何 android.* 类型**，因此可以在普通 JVM 单元测试中直接验证：
 *  - 数码变焦 SCALER_CROP_REGION 计算（基于 activeArray，含边界与钳位）；
 *  - 曝光时间 / ISO / 手动对焦距离的钳位；
 *  - YUV_420_888 → RGB（BT.601 limited range）采样，支持 rowStride/pixelStride 与分块转换；
 *  - 相机手动能力判定（MANUAL_SENSOR / MANUAL_POST_PROCESSING / RAW）与中文降级提示；
 *  - AE/AF state 数值 → 名称映射（sidecar 与 UI 共用）。
 *
 * Android 侧（ProCaptureController）只负责 Camera2 IPC、Buffer 生命周期与文件落盘，
 * 所有可测数学都收敛到这里。
 */

/** 纯 Kotlin 整数矩形，语义等价于 android.graphics.Rect（left/top/right/bottom）。 */
data class CropRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun toJson(): JsonValue = JsonValue.obj(
        "left" to JsonValue.of(left),
        "top" to JsonValue.of(top),
        "right" to JsonValue.of(right),
        "bottom" to JsonValue.of(bottom),
        "width" to JsonValue.of(width),
        "height" to JsonValue.of(height),
    )

    companion object {
        /** 以 (0,0) 为原点的矩形；负尺寸被钳到 0。 */
        fun ofSize(width: Int, height: Int): CropRect =
            CropRect(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0))
    }
}

/**
 * 镜像 android.hardware.camera2.CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_* 的数值。
 * 纯逻辑层不能 import android.*，故在此固定镜像；数值与 Android 平台定义一致（单测覆盖）。
 */
object CameraCapabilityBits {
    const val BACKWARD_COMPATIBLE = 0
    const val MANUAL_SENSOR = 1
    const val MANUAL_POST_PROCESSING = 2
    const val RAW = 3
    const val READ_SENSOR_SETTINGS = 4
    const val BURST_CAPTURE = 5
}

/** 镜像 android.hardware.camera2.CameraMetadata.CONTROL_AE_MODE_*。 */
object CameraAeModeBits {
    const val OFF = 0
    const val ON = 1
    const val ON_AUTO_FLASH = 2
    const val ON_ALWAYS_FLASH = 3
    const val ON_AUTO_FLASH_REDEYE = 4
}

/** 镜像 android.hardware.camera2.CameraMetadata.CONTROL_AF_MODE_*。 */
object CameraAfModeBits {
    const val OFF = 0
    const val AUTO = 1
    const val MACRO = 2
    const val CONTINUOUS_VIDEO = 3
    const val CONTINUOUS_PICTURE = 4
    const val EDOF = 5
}

/** 镜像 android.hardware.camera2.CameraMetadata.CONTROL_AF_STATE_*。 */
object CameraAfStateBits {
    const val INACTIVE = 0
    const val PASSIVE_SCAN = 1
    const val PASSIVE_FOCUSED = 2
    const val ACTIVE_SCAN = 3
    const val FOCUSED_LOCKED = 4
    const val NOT_FOCUSED_LOCKED = 5
    const val PASSIVE_UNFOCUSED = 6
}

/** 镜像 android.hardware.camera2.CameraMetadata.CONTROL_AE_STATE_*。 */
object CameraAeStateBits {
    const val INACTIVE = 0
    const val SEARCHING = 1
    const val CONVERGED = 2
    const val LOCKED = 3
    const val FLASH_REQUIRED = 4
    const val PRECAPTURE = 5
}

/**
 * 一台相机的“手动采集能力”快照。所有字段都来自 CameraCharacteristics 的运行时读取；
 * 缺失项按“不可用”处理，并由 [degradationNotes] 生成如实的用户可读降级说明。
 */
data class ManualCapabilities(
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
    val supportsRaw: Boolean,
    val exposureTimeRangeAvailable: Boolean,
    val exposureTimeMinNs: Long,
    val exposureTimeMaxNs: Long,
    val isoRangeAvailable: Boolean,
    val isoMin: Int,
    val isoMax: Int,
    val aeModes: List<Int>,
    val afModes: List<Int>,
    val minimumFocusDistanceDiopters: Float,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val maxDigitalZoom: Float,
    val rawSizeCount: Int,
) {
    /** 只有 MANUAL_SENSOR + 有效曝光范围才允许写 SENSOR_EXPOSURE_TIME。 */
    val manualExposureAvailable: Boolean
        get() = supportsManualSensor && exposureTimeRangeAvailable &&
            exposureTimeMaxNs > 0L && exposureTimeMaxNs > exposureTimeMinNs

    /** 只有 MANUAL_SENSOR + 有效 ISO 范围才允许写 SENSOR_SENSITIVITY。 */
    val manualIsoAvailable: Boolean
        get() = supportsManualSensor && isoRangeAvailable && isoMax > isoMin && isoMin > 0

    val aeAutoAvailable: Boolean get() = aeModes.any { it != CameraAeModeBits.OFF }
    val afAutoAvailable: Boolean get() = afModes.any { it != CameraAfModeBits.OFF }
    val aeLockAvailable: Boolean get() = aeAutoAvailable
    val afLockAvailable: Boolean get() = afAutoAvailable

    /** MF 需要 CONTROL_AF_MODE_OFF 被支持，且最小对焦距离 > 0（0 表示定焦/无穷远固定）。 */
    val manualFocusAvailable: Boolean
        get() = afModes.contains(CameraAfModeBits.OFF) && minimumFocusDistanceDiopters > 0f

    /** 数码变焦需要 activeArray 有效且 SCALER_AVAILABLE_MAX_DIGITAL_ZOOM > 1.0。 */
    val zoomAvailable: Boolean
        get() = maxDigitalZoom > 1f && activeArrayWidth > 1 && activeArrayHeight > 1

    /** RAW 能力 + 至少一个 RAW_SENSOR 输出尺寸（两者缺一都不能写 DNG）。 */
    val rawAvailable: Boolean get() = supportsRaw && rawSizeCount > 0

    /**
     * 能力缺失/降级的中文说明。UI 直接展示，报告与 sidecar 也引用同一份文本，避免口径漂移。
     * 顺序：RAW → 手动传感器 → 手动后处理 → 曝光 → ISO → 对焦 → 变焦 → 锁定。
     */
    fun degradationNotes(): List<String> {
        val notes = ArrayList<String>(8)
        if (!rawAvailable) {
            notes.add("该相机不支持 RAW/DNG：CameraCharacteristics 未声明 RAW 能力或没有 RAW_SENSOR 输出尺寸，RAW 采集已禁用。")
        }
        if (!supportsManualSensor) {
            notes.add("该相机不支持手动曝光/ISO（无 MANUAL_SENSOR 能力）：曝光与 ISO 将使用自动模式。")
        }
        if (supportsManualSensor && !manualExposureAvailable) {
            notes.add("该相机未上报有效曝光时间范围（SENSOR_INFO_EXPOSURE_TIME_RANGE 缺失或异常）：不支持手动曝光时间。")
        }
        if (supportsManualSensor && !manualIsoAvailable) {
            notes.add("该相机未上报有效 ISO 范围（SENSOR_INFO_SENSITIVITY_RANGE 缺失或异常）：不支持手动 ISO。")
        }
        if (!supportsManualPostProcessing) {
            notes.add("该相机未声明 MANUAL_POST_PROCESSING：手动参数已写入请求，但不保证在 RAW 后处理链路中逐位保真。")
        }
        if (!manualFocusAvailable) {
            notes.add("该相机不支持手动锁焦（AF 可用模式不含 OFF，或最小对焦距离为 0，可能是定焦镜头）：MF 已禁用。")
        }
        if (!zoomAvailable) {
            notes.add("该相机不支持数码变焦（SCALER_AVAILABLE_MAX_DIGITAL_ZOOM ≤ 1.0 或 activeArray 无效）：变焦已禁用。")
        }
        if (!aeLockAvailable) {
            notes.add("该相机没有可用的 AE 自动模式：AE 锁定不可用。")
        }
        if (!afLockAvailable) {
            notes.add("该相机没有可用的 AF 自动模式：AF 锁定不可用。")
        }
        return notes
    }
}

/** 手动采集的纯数学与判定工具。 */
object CaptureMath {

    /** 滑杆换算用：曝光时间按对数映射，ISO 按线性映射。 */
    fun clampIso(requested: Int, minIso: Int, maxIso: Int): Int {
        val lo = minIso.coerceAtLeast(1)
        val hi = maxIso.coerceAtLeast(lo)
        return requested.coerceIn(lo, hi)
    }

    fun clampIso(requested: Int, capabilities: ManualCapabilities): Int =
        clampIso(requested, capabilities.isoMin, capabilities.isoMax)

    fun clampExposureNanos(requestedNs: Long, minNs: Long, maxNs: Long): Long {
        // 范围缺失（maxNs <= 0）时调用方本不该设置手动曝光；这里保守地只保证 > 0。
        if (maxNs <= 0L) return requestedNs.coerceAtLeast(1L)
        val lo = minNs.coerceAtLeast(1L).coerceAtMost(maxNs)
        val hi = maxNs.coerceAtLeast(lo)
        return requestedNs.coerceIn(lo, hi)
    }

    fun clampExposureNanos(requestedNs: Long, capabilities: ManualCapabilities): Long =
        clampExposureNanos(requestedNs, capabilities.exposureTimeMinNs, capabilities.exposureTimeMaxNs)

    /** LENS_FOCUS_DISTANCE 单位是屈光度（1/m），0 表示无穷远；上限是最小对焦距离。 */
    fun clampFocusDistanceDiopters(requested: Float, minimumFocusDistanceDiopters: Float): Float {
        val hi = if (minimumFocusDistanceDiopters.isFinite() && minimumFocusDistanceDiopters > 0f) {
            minimumFocusDistanceDiopters
        } else {
            0f
        }
        if (!requested.isFinite()) return 0f
        return requested.coerceIn(0f, hi)
    }

    /** 数码变焦钳位到 [1.0, maxDigitalZoom]；maxDigitalZoom 无效时恒为 1.0（即不缩放）。 */
    fun clampZoom(requested: Float, maxDigitalZoom: Float): Float {
        val hi = if (maxDigitalZoom.isFinite() && maxDigitalZoom > 1f) maxDigitalZoom else 1f
        if (!requested.isFinite()) return 1f
        return requested.coerceIn(1f, kotlin.math.max(1f, hi))
    }

    /**
     * 由变焦倍率计算 SCALER_CROP_REGION。
     *
     * 规则：zoom=1 时裁剪区域 = 整个 activeArray；zoom=z 时宽高各除以 z 并居中取整，
     * 结果始终落在 activeArray 内，且宽高至少 1 像素。与 android.graphics.Rect 无关，可单测。
     */
    fun zoomToCropRegion(zoom: Float, activeArray: CropRect): CropRect {
        if (activeArray.width <= 0 || activeArray.height <= 0) return activeArray
        val z = if (!zoom.isFinite() || zoom < 1f) 1f else zoom
        val width = (activeArray.width / z.toDouble()).roundToInt().coerceIn(1, activeArray.width)
        val height = (activeArray.height / z.toDouble()).roundToInt().coerceIn(1, activeArray.height)
        val left = activeArray.left + (activeArray.width - width) / 2
        val top = activeArray.top + (activeArray.height - height) / 2
        return CropRect(left, top, left + width, top + height)
    }

    /** 由裁剪区域反算等效变焦倍率（x/y 两轴平均，至少 1.0）；用于 UI 回读。 */
    fun cropRegionToZoom(crop: CropRect, activeArray: CropRect): Float {
        if (crop.width <= 0 || crop.height <= 0 || activeArray.width <= 0 || activeArray.height <= 0) return 1f
        val zoomByWidth = activeArray.width.toFloat() / crop.width.toFloat()
        val zoomByHeight = activeArray.height.toFloat() / crop.height.toFloat()
        return ((zoomByWidth + zoomByHeight) / 2f).coerceAtLeast(1f)
    }

    /** 屈光度 → 米；0/负值表示无穷远，返回 null。 */
    fun focusDioptersToMeters(diopters: Float): Double? {
        if (!diopters.isFinite() || diopters <= 0f) return null
        return 1.0 / diopters.toDouble()
    }

    /** 曝光时间对数滑杆：fraction 0..1 → [minNs, maxNs]（对数均匀）。 */
    fun exposureFractionToNanos(fraction: Float, minNs: Long, maxNs: Long): Long {
        val lo = minNs.coerceAtLeast(1L)
        val hi = maxNs.coerceAtLeast(lo)
        if (hi <= lo) return lo
        val f = fraction.coerceIn(0f, 1f).toDouble()
        val value = lo.toDouble() * (hi.toDouble() / lo.toDouble()).pow(f)
        return value.roundToLong().coerceIn(lo, hi)
    }

    /** 曝光时间 → 对数滑杆位置 0..1（[exposureFractionToNanos] 的逆运算）。 */
    fun nanosToExposureFraction(nanos: Long, minNs: Long, maxNs: Long): Float {
        val lo = minNs.coerceAtLeast(1L)
        val hi = maxNs.coerceAtLeast(lo)
        if (hi <= lo) return 0f
        val v = nanos.coerceIn(lo, hi).toDouble()
        return (kotlin.math.ln(v / lo.toDouble()) / kotlin.math.ln(hi.toDouble() / lo.toDouble()))
            .toFloat().coerceIn(0f, 1f)
    }

    /** ISO 线性滑杆：fraction 0..1 → [minIso, maxIso]。 */
    fun isoFractionToIso(fraction: Float, minIso: Int, maxIso: Int): Int {
        val lo = minIso.coerceAtLeast(1)
        val hi = maxIso.coerceAtLeast(lo)
        if (hi == lo) return lo
        val f = fraction.coerceIn(0f, 1f)
        return (lo + (hi - lo) * f.toDouble()).roundToInt().coerceIn(lo, hi)
    }

    fun isoToFraction(iso: Int, minIso: Int, maxIso: Int): Float {
        val lo = minIso.coerceAtLeast(1)
        val hi = maxIso.coerceAtLeast(lo)
        if (hi == lo) return 0f
        return ((iso.coerceIn(lo, hi) - lo).toFloat() / (hi - lo).toFloat()).coerceIn(0f, 1f)
    }

    /**
     * 相机手动能力判定（纯函数）。输入全部是 CameraCharacteristics 的原始值，
     * 输出 [ManualCapabilities]。判定规则见各 getter 注释。
     */
    fun manualCapabilities(
        capabilities: IntArray,
        aeModes: IntArray,
        afModes: IntArray,
        exposureTimeRangeAvailable: Boolean,
        exposureTimeMinNs: Long,
        exposureTimeMaxNs: Long,
        isoRangeAvailable: Boolean,
        isoMin: Int,
        isoMax: Int,
        minimumFocusDistanceDiopters: Float,
        activeArrayWidth: Int,
        activeArrayHeight: Int,
        maxDigitalZoom: Float,
        rawSizeCount: Int,
    ): ManualCapabilities {
        val capabilitySet = capabilities.toSet()
        return ManualCapabilities(
            supportsManualSensor = capabilitySet.contains(CameraCapabilityBits.MANUAL_SENSOR),
            supportsManualPostProcessing = capabilitySet.contains(CameraCapabilityBits.MANUAL_POST_PROCESSING),
            supportsRaw = capabilitySet.contains(CameraCapabilityBits.RAW),
            exposureTimeRangeAvailable = exposureTimeRangeAvailable,
            exposureTimeMinNs = exposureTimeMinNs,
            exposureTimeMaxNs = exposureTimeMaxNs,
            isoRangeAvailable = isoRangeAvailable,
            isoMin = isoMin,
            isoMax = isoMax,
            aeModes = aeModes.toList(),
            afModes = afModes.toList(),
            minimumFocusDistanceDiopters = minimumFocusDistanceDiopters,
            activeArrayWidth = activeArrayWidth.coerceAtLeast(0),
            activeArrayHeight = activeArrayHeight.coerceAtLeast(0),
            maxDigitalZoom = maxDigitalZoom,
            rawSizeCount = rawSizeCount,
        )
    }

    /**
     * 请求的 AF 模式 → 实际可用的 AF 模式（CameraAfModeBits 数值）。
     *
     * 规则：
     *  - 请求 OFF（手动对焦）时，仅当相机允许 AF_MODE_OFF 且最小对焦距离 > 0 才保留，否则回退到自动模式；
     *  - 请求的自动模式不被支持时，按 连续图像 → 自动 → 连续视频 → 微距 → EDOF 顺序回退；
     *  - 相机完全没有 AF 模式（或只上报 OFF 且不支持手动对焦）时返回 null，调用方不应设置 AF 键。
     */
    fun resolveAfMode(requestedMode: Int, afModes: List<Int>, manualFocusAvailable: Boolean): Int? {
        if (requestedMode == CameraAfModeBits.OFF) {
            if (manualFocusAvailable && afModes.contains(CameraAfModeBits.OFF)) return CameraAfModeBits.OFF
        } else if (afModes.contains(requestedMode)) {
            return requestedMode
        }
        val autoModes = afModes.filter { it != CameraAfModeBits.OFF }
        if (autoModes.isEmpty()) return null
        val fallbackOrder = intArrayOf(
            CameraAfModeBits.CONTINUOUS_PICTURE,
            CameraAfModeBits.AUTO,
            CameraAfModeBits.CONTINUOUS_VIDEO,
            CameraAfModeBits.MACRO,
            CameraAfModeBits.EDOF,
        )
        for (mode in fallbackOrder) {
            if (autoModes.contains(mode)) return mode
        }
        return autoModes.first()
    }

    // ---------------------------------------------------------------------------------------------
    // YUV_420_888 → ARGB
    // ---------------------------------------------------------------------------------------------

    /**
     * 单个 YUV 像素 → ARGB（BT.601 limited range：Y 16..235, U/V 128 中心）。
     * 相机默认输出 limited range，未声明 COLOR_RANGE=FULL 时不假设 full range。
     */
    fun yuvToArgb(y: Int, u: Int, v: Int): Int {
        val luminance = (y - 16).coerceIn(0, 219)
        val cb = u - 128
        val cr = v - 128
        val r = (298 * luminance + 409 * cr + 128) shr 8
        val g = (298 * luminance - 100 * cb - 208 * cr + 128) shr 8
        val b = (298 * luminance + 516 * cb + 128) shr 8
        return (0xFF shl 24) or
            (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or
            b.coerceIn(0, 255)
    }

    /**
     * 分块把 YUV_420_888 平面转成 ARGB IntArray。
     *
     * @param startRow 起始行（含），[rowCount] 行数；用于全分辨率图像的分块转换，控制内存峰值。
     * @param out 输出数组，长度必须 ≥ width * rowCount；默认按需新建。
     * @return ARGB 数组；当平面数据不足以覆盖所需行时返回 null（不静默造数据）。
     *
     * 支持任意 rowStride / pixelStride（RGB_888 式交错 U/V、NV21 式半平面、planar 均可）。
     */
    @Suppress("LongParameterList")
    fun yuv420ToArgb(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        width: Int,
        height: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vRowStride: Int,
        vPixelStride: Int,
        startRow: Int = 0,
        rowCount: Int = height,
        out: IntArray = IntArray(width * rowCount),
    ): IntArray? {
        if (width <= 0 || height <= 0 || rowCount <= 0) return null
        if (startRow < 0 || startRow + rowCount > height) return null
        if (yRowStride <= 0 || uRowStride <= 0 || vRowStride <= 0) return null
        if (yPixelStride <= 0 || uPixelStride <= 0 || vPixelStride <= 0) return null
        if (yRowStride < (width - 1) * yPixelStride + 1) return null
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        if (uRowStride < (chromaWidth - 1) * uPixelStride + 1) return null
        if (vRowStride < (chromaWidth - 1) * vPixelStride + 1) return null
        if (out.size < width * rowCount) return null

        val lastYRow = startRow + rowCount - 1
        val maxYIndex = lastYRow * yRowStride + (width - 1) * yPixelStride
        if (yPlane.size <= maxYIndex) return null
        val lastChromaRow = lastYRow / 2
        if (lastChromaRow >= chromaHeight) return null
        val maxUIndex = lastChromaRow * uRowStride + (chromaWidth - 1) * uPixelStride
        val maxVIndex = lastChromaRow * vRowStride + (chromaWidth - 1) * vPixelStride
        if (uPlane.size <= maxUIndex || vPlane.size <= maxVIndex) return null

        var outIndex = 0
        for (row in startRow until startRow + rowCount) {
            val yRowOffset = row * yRowStride
            val chromaRowOffset = (row / 2)
            for (col in 0 until width) {
                val y = yPlane[yRowOffset + col * yPixelStride].toInt() and 0xFF
                val chromaCol = col / 2
                val u = uPlane[chromaRowOffset * uRowStride + chromaCol * uPixelStride].toInt() and 0xFF
                val v = vPlane[chromaRowOffset * vRowStride + chromaCol * vPixelStride].toInt() and 0xFF
                out[outIndex++] = yuvToArgb(y, u, v)
            }
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // 状态名称
    // ---------------------------------------------------------------------------------------------

    fun afStateName(state: Int): String = when (state) {
        CameraAfStateBits.INACTIVE -> "INACTIVE"
        CameraAfStateBits.PASSIVE_SCAN -> "PASSIVE_SCAN"
        CameraAfStateBits.PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
        CameraAfStateBits.ACTIVE_SCAN -> "ACTIVE_SCAN"
        CameraAfStateBits.FOCUSED_LOCKED -> "FOCUSED_LOCKED"
        CameraAfStateBits.NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
        CameraAfStateBits.PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
        else -> "AF_STATE(" + state + ")"
    }

    fun aeStateName(state: Int): String = when (state) {
        CameraAeStateBits.INACTIVE -> "INACTIVE"
        CameraAeStateBits.SEARCHING -> "SEARCHING"
        CameraAeStateBits.CONVERGED -> "CONVERGED"
        CameraAeStateBits.LOCKED -> "LOCKED"
        CameraAeStateBits.FLASH_REQUIRED -> "FLASH_REQUIRED"
        CameraAeStateBits.PRECAPTURE -> "PRECAPTURE"
        else -> "AE_STATE(" + state + ")"
    }
}
