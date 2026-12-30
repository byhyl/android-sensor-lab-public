package com.sensorlab.android.sensor.camera

import com.sensorlab.android.core.model.RecordingConfig
import java.util.Locale

/**
 * 录制时“固定相机参数”的请求与可执行计划（纯 Kotlin，可 JVM 单测）。
 *
 * 输入是 [RecordingConfig] 里的 camera* 字段与运行时读取的 [ManualCapabilities]；
 * 输出只描述“实际会写进 CaptureRequest 的键 + 会发生什么降级”，Camera2 侧只按计划执行，
 * 不在相机回调里做任何能力判断，避免 3A 状态变化导致行为漂移。
 */

/** 用户请求的固定相机参数（RecordingConfig.camera* 的映射）。 */
data class CameraManualRequest(
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val focusDistanceDiopters: Float? = null,
    val aeLock: Boolean = false,
    val afLock: Boolean = false,
    val awbLock: Boolean = false,
) {
    val hasAny: Boolean
        get() = exposureTimeNs != null || iso != null || focusDistanceDiopters != null ||
            aeLock || afLock || awbLock

    companion object {
        /** 从录制配置读取；非法值（<=0）视为未设置，绝不写入 0 曝光/0 ISO。 */
        fun from(config: RecordingConfig): CameraManualRequest = CameraManualRequest(
            exposureTimeNs = config.cameraExposureTimeNs?.takeIf { it > 0L },
            iso = config.cameraIso?.takeIf { it > 0 },
            focusDistanceDiopters = config.cameraFocusDistanceDiopters,
            aeLock = config.cameraAeLock,
            afLock = config.cameraAfLock,
            awbLock = config.cameraAwbLock,
        )
    }
}

/**
 * 实际可执行的 CaptureRequest 动作。字段为 null/false 表示“不设置该键”，由相机保持默认行为。
 */
data class CameraManualPlan(
    /** 需要先设置 CONTROL_AE_MODE=OFF（手动曝光/ISO 任一存在时）。 */
    val controlAeModeOff: Boolean = false,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val aeLock: Boolean = false,
    /** 需要设置 CONTROL_AF_MODE=OFF（手动对焦，或 AF 锁定冻结当前对焦位置）。 */
    val controlAfModeOff: Boolean = false,
    val focusDistanceDiopters: Float? = null,
    val awbLock: Boolean = false,
    /** 实际生效值的中文摘要（写入相机 source notes）。 */
    val appliedNotes: List<String> = emptyList(),
    /** 降级/钳位说明（写入相机 source notes 与 UI）。 */
    val warningNotes: List<String> = emptyList(),
) {
    val hasAnyApplied: Boolean
        get() = controlAeModeOff || exposureTimeNs != null || iso != null || aeLock ||
            controlAfModeOff || focusDistanceDiopters != null || awbLock
}

object CameraManualPlanner {

    /**
     * 计算执行计划。
     *
     * @param capabilities 相机运行时手动能力；null 表示尚未读取/读取失败（按“全部不可用”降级）
     * @param awbLockSupported CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE；null 表示未知（尝试写入）
     */
    fun plan(
        request: CameraManualRequest?,
        capabilities: ManualCapabilities?,
        awbLockSupported: Boolean?,
    ): CameraManualPlan {
        if (request == null || !request.hasAny) return CameraManualPlan()
        val applied = ArrayList<String>()
        val warnings = ArrayList<String>()
        if (capabilities == null) {
            warnings.add("未读取到所选相机的手动能力（相机不存在或特性读取失败）：固定相机参数未应用，按自动模式录制。")
            return CameraManualPlan(warningNotes = warnings)
        }

        var controlAeOff = false
        var exposureNs: Long? = null
        var iso: Int? = null
        var aeLock = false

        // ---- 曝光时间 / ISO：任一存在即 AE 模式切 OFF ----
        request.exposureTimeNs?.let { requested ->
            if (capabilities.manualExposureAvailable) {
                val clamped = CaptureMath.clampExposureNanos(requested, capabilities)
                exposureNs = clamped
                controlAeOff = true
                applied.add("曝光时间 " + formatExposureNs(clamped))
                if (clamped != requested) {
                    warnings.add(
                        "请求曝光 " + formatExposureNs(requested) + " 超出相机范围 [" +
                            formatExposureNs(capabilities.exposureTimeMinNs) + ", " +
                            formatExposureNs(capabilities.exposureTimeMaxNs) + "]，已钳位为 " + formatExposureNs(clamped)
                    )
                }
            } else {
                warnings.add("该相机不支持手动曝光（无 MANUAL_SENSOR 或未上报 SENSOR_INFO_EXPOSURE_TIME_RANGE），曝光保持自动。")
            }
        }
        request.iso?.let { requested ->
            if (capabilities.manualIsoAvailable) {
                val clamped = CaptureMath.clampIso(requested, capabilities)
                iso = clamped
                controlAeOff = true
                applied.add("ISO " + clamped)
                if (clamped != requested) {
                    warnings.add(
                        "请求 ISO " + requested + " 超出相机范围 [" + capabilities.isoMin + ", " +
                            capabilities.isoMax + "]，已钳位为 " + clamped
                    )
                }
            } else {
                warnings.add("该相机不支持手动 ISO（无 MANUAL_SENSOR 或未上报 SENSOR_INFO_SENSITIVITY_RANGE），ISO 保持自动。")
            }
        }
        if (request.aeLock) {
            if (controlAeOff) {
                applied.add("AE 已由手动曝光/ISO 固定（无需额外 AE_LOCK）")
            } else if (capabilities.aeLockAvailable) {
                aeLock = true
                applied.add("AE 锁定（CONTROL_AE_LOCK=true）")
            } else {
                warnings.add("该相机没有可用的 AE 自动模式，AE 锁定未应用。")
            }
        }

        // ---- 对焦：固定距离 → AF_MODE=OFF + LENS_FOCUS_DISTANCE ----
        var controlAfOff = false
        var focusDiopters: Float? = null
        request.focusDistanceDiopters?.let { requested ->
            if (capabilities.manualFocusAvailable) {
                val clamped = CaptureMath.clampFocusDistanceDiopters(requested, capabilities.minimumFocusDistanceDiopters)
                focusDiopters = clamped
                controlAfOff = true
                applied.add(
                    if (clamped <= 0f) "手动对焦：无穷远（0.0 diopters）"
                    else "手动对焦 " + formatDiopters(clamped) + " diopters"
                )
                if (clamped != requested) {
                    warnings.add(
                        "请求对焦 " + formatDiopters(requested) + " diopters 超出相机范围 [0.0, " +
                            formatDiopters(capabilities.minimumFocusDistanceDiopters) + "]，已钳位为 " +
                            formatDiopters(clamped) + " diopters"
                    )
                }
            } else {
                warnings.add("该相机不支持手动对焦（AF 可用模式不含 OFF 或 LENS_INFO_MINIMUM_FOCUS_DISTANCE=0），对焦保持自动。")
            }
        }

        // ---- AF 锁定：Camera2 没有独立 AF_LOCK 键，用 AF_MODE=OFF 冻结当前对焦位置 ----
        if (request.afLock) {
            if (controlAfOff) {
                applied.add("AF 已由手动对焦固定（AF_MODE=OFF），无需额外锁定")
            } else if (capabilities.afModes.contains(CameraAfModeBits.OFF)) {
                controlAfOff = true
                applied.add("AF 锁定：AF_MODE=OFF（冻结当前对焦位置；Camera2 无独立 AF_LOCK 键）")
                warnings.add("AF 锁定通过 AF_MODE=OFF 冻结当前镜头位置：若此前未合焦，锁定位置可能不是目标物；需要精确对焦请同时固定对焦距离。")
            } else {
                warnings.add("该相机 AF 可用模式不含 OFF，无法冻结对焦，AF 锁定未应用。")
            }
        }

        // ---- AWB 锁定 ----
        var awbLock = false
        if (request.awbLock) {
            if (awbLockSupported == false) {
                warnings.add("该相机未声明 AWB 锁定能力（CONTROL_AWB_LOCK_AVAILABLE=false），AWB 锁定未应用。")
            } else {
                awbLock = true
                applied.add("AWB 锁定（CONTROL_AWB_LOCK=true）")
            }
        }

        return CameraManualPlan(
            controlAeModeOff = controlAeOff,
            exposureTimeNs = exposureNs,
            iso = iso,
            aeLock = aeLock,
            controlAfModeOff = controlAfOff,
            focusDistanceDiopters = focusDiopters,
            awbLock = awbLock,
            appliedNotes = applied,
            warningNotes = warnings,
        )
    }

    /** 曝光时间的可读格式：>=1 ms 用 ms，否则 us。 */
    fun formatExposureNs(ns: Long): String {
        if (ns <= 0L) return "0"
        return if (ns >= 1_000_000L) {
            String.format(Locale.ROOT, "%.2f ms", ns / 1_000_000.0)
        } else {
            String.format(Locale.ROOT, "%.1f us", ns / 1_000.0)
        }
    }

    fun formatDiopters(diopters: Float): String =
        if (!diopters.isFinite()) "--" else String.format(Locale.ROOT, "%.3f", diopters)

}
