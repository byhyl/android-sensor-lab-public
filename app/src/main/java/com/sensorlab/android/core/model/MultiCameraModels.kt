package com.sensorlab.android.core.model

import com.sensorlab.android.core.util.JsonValue

/**
 * Phase 2 — 多摄并发能力审计模型（任务 A）。
 *
 * 所有字段均来自 Camera2 公共 API 的运行时探测；未探测到的一律为 null/unknown，绝不填充默认值。
 */

/** 单个 App 可见逻辑相机的静态信息。 */
data class LogicalCameraInfo(
    val cameraId: String,
    /** "back" / "front" / "external" / "unknown" */
    val lensFacing: String,
    val hardwareLevel: String,
    /** CameraCharacteristics.getPhysicalCameraIds()（API 28+，可为空）。 */
    val physicalCameraIds: List<String>,
    val logicalMultiCameraDeclared: Boolean,
    val focalLengthsMm: List<Float>,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val sensorOrientationDeg: Int,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean,
    val maxYuvWidth: Int,
    val maxYuvHeight: Int,
    val maxJpegWidth: Int,
    val maxJpegHeight: Int,
    val maxRawWidth: Int,
    val maxRawHeight: Int,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "camera_id" to JsonValue.of(cameraId),
        "lens_facing" to JsonValue.of(lensFacing),
        "hardware_level" to JsonValue.of(hardwareLevel),
        "physical_camera_ids" to JsonValue.arrOfStrings(physicalCameraIds),
        "logical_multi_camera_declared" to JsonValue.of(logicalMultiCameraDeclared),
        "focal_lengths_mm" to JsonValue.arr(focalLengthsMm.map { JsonValue.of(it) }),
        "active_array" to JsonValue.arr(listOf(JsonValue.of(activeArrayWidth), JsonValue.of(activeArrayHeight))),
        "sensor_orientation_deg" to JsonValue.of(sensorOrientationDeg),
        "supports_raw" to JsonValue.of(supportsRaw),
        "supports_manual_sensor" to JsonValue.of(supportsManualSensor),
        "max_yuv" to JsonValue.arr(listOf(JsonValue.of(maxYuvWidth), JsonValue.of(maxYuvHeight))),
        "max_jpeg" to JsonValue.arr(listOf(JsonValue.of(maxJpegWidth), JsonValue.of(maxJpegHeight))),
        "max_raw" to JsonValue.arr(listOf(JsonValue.of(maxRawWidth), JsonValue.of(maxRawHeight))),
    )
}

/** CameraManager.getConcurrentCameraIds() 声明的一组可并发相机（API 30+）。 */
data class DeclaredConcurrentSet(
    val cameraIds: List<String>,
) {
    fun toJson(): JsonValue = JsonValue.obj("camera_ids" to JsonValue.arrOfStrings(cameraIds))
}

/** 实际并发 open 探测结果（真的同时打开相机，失败如实记录异常）。 */
data class ConcurrentOpenAttempt(
    val requestedCameraIds: List<String>,
    val openedCameraIds: List<String>,
    /** cameraId -> 失败原因（仅失败相机）。 */
    val failures: Map<String, String>,
    val allOpened: Boolean,
    val elapsedMs: Long,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "requested_camera_ids" to JsonValue.arrOfStrings(requestedCameraIds),
        "opened_camera_ids" to JsonValue.arrOfStrings(openedCameraIds),
        "failures" to JsonValue.Obj(LinkedHashMap(failures.mapValues { JsonValue.of(it.value) })),
        "all_opened" to JsonValue.of(allOpened),
        "elapsed_ms" to JsonValue.of(elapsedMs),
    )
}

/** 单相机会话在指定格式/最大分辨率下的限制（由 StreamConfigurationMap 公共 API 推导）。 */
data class PerSessionLimit(
    val cameraId: String,
    /** "YUV_420_888" / "JPEG" / "RAW_SENSOR" */
    val format: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val minFrameDurationNsAtMaxSize: Long?,
    /** 1e9 / minFrameDuration（最大分辨率下）；null 表示该尺寸不支持或未声明。 */
    val maxFpsAtMaxSize: Double?,
    /** 高帧率（高速度）配置，如 "1920x1080@120fps"。 */
    val highSpeedConfigs: List<String>,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "camera_id" to JsonValue.of(cameraId),
        "format" to JsonValue.of(format),
        "max_size" to JsonValue.arr(listOf(JsonValue.of(maxWidth), JsonValue.of(maxHeight))),
        "min_frame_duration_ns_at_max_size" to JsonValue.of(minFrameDurationNsAtMaxSize ?: -1L),
        "max_fps_at_max_size" to JsonValue.of(maxFpsAtMaxSize ?: 0.0),
        "high_speed_configs" to JsonValue.arrOfStrings(highSpeedConfigs),
    )
}

/** 多摄并发审计总报告。 */
data class MultiCameraAuditReport(
    val generatedAtUtcMillis: Long,
    val appVisibleCameraIds: List<String>,
    val cameras: List<LogicalCameraInfo>,
    val concurrentSetsDeclared: List<DeclaredConcurrentSet>,
    val concurrentOpenAttempts: List<ConcurrentOpenAttempt>,
    val perSessionLimits: List<PerSessionLimit>,
    val rearCameraCount: Int,
    /** 三个后置镜头能否同时启用：null = 证据不足（如 App 仅见 <3 个后置相机，无法探测），不得猜造。 */
    val threeRearConcurrentPossible: Boolean?,
    /** 一句式结论（中文，如实描述证据边界）。 */
    val verdict: String,
    val evidence: List<String>,
    val notes: List<String>,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "generated_at_utc_millis" to JsonValue.of(generatedAtUtcMillis),
        "app_visible_camera_ids" to JsonValue.arrOfStrings(appVisibleCameraIds),
        "cameras" to JsonValue.arr(cameras.map { it.toJson() }),
        "concurrent_sets_declared" to JsonValue.arr(concurrentSetsDeclared.map { it.toJson() }),
        "concurrent_open_attempts" to JsonValue.arr(concurrentOpenAttempts.map { it.toJson() }),
        "per_session_limits" to JsonValue.arr(perSessionLimits.map { it.toJson() }),
        "rear_camera_count" to JsonValue.of(rearCameraCount),
        "three_rear_concurrent_possible" to if (threeRearConcurrentPossible == null) JsonValue.Null else JsonValue.of(threeRearConcurrentPossible),
        "verdict" to JsonValue.of(verdict),
        "evidence" to JsonValue.arrOfStrings(evidence),
        "notes" to JsonValue.arrOfStrings(notes),
    )
}
