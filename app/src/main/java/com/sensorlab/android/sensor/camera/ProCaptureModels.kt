package com.sensorlab.android.sensor.camera

import com.sensorlab.android.core.util.JsonValue

/**
 * 专业采集的落盘数据模型与 sidecar JSON 定义（纯 Kotlin，无 android.* 依赖）。
 *
 * 目录布局（App 私有目录，无需任何存储权限）：
 *
 *     <filesDir>/pro_capture/<captureId>/
 *         image.png | image.dng | image.jpg     ← 采集图像本体
 *         meta.json                            ← sidecar（本文件定义的 schema）
 *
 * sidecar schema：sensorlab.pro_capture/v1。字段说明见 reports/phase2/01_camera_pro.md，
 * 与 PHASE2_CONTRACTS.md 第 4 节“专业采集 sidecar 由 camera 队友定义”一致。
 */

/** 采集图像格式名（sidecar format 字段与 UI 共用）。 */
object ProCaptureFormatNames {
    const val YUV_420_888 = "YUV_420_888"
    const val RAW_SENSOR = "RAW_SENSOR"
    const val JPEG = "JPEG"
}

const val PRO_CAPTURE_SCHEMA: String = "sensorlab.pro_capture/v1"
const val PRO_CAPTURE_SIDECAR_NAME: String = "meta.json"

/** 图像文件名（固定在采集目录内，格式唯一确定文件名）。 */
fun imageFileNameForFormat(format: String): String = when (format) {
    ProCaptureFormatNames.YUV_420_888 -> "image.png"
    ProCaptureFormatNames.RAW_SENSOR -> "image.dng"
    ProCaptureFormatNames.JPEG -> "image.jpg"
    else -> "image.bin"
}

fun mimeTypeForFormat(format: String): String = when (format) {
    ProCaptureFormatNames.YUV_420_888 -> "image/png"
    ProCaptureFormatNames.RAW_SENSOR -> "image/x-adobe-dng"
    ProCaptureFormatNames.JPEG -> "image/jpeg"
    else -> "application/octet-stream"
}

/** 本次采集实际参与配置的 Surface（流配置审计用）。 */
data class StreamConfiguration(
    val surface: String,
    val format: String,
    val width: Int,
    val height: Int,
    val usage: String,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "surface" to JsonValue.of(surface),
        "format" to JsonValue.of(format),
        "width" to JsonValue.of(width),
        "height" to JsonValue.of(height),
        "usage" to JsonValue.of(usage),
    )
}

/** 落盘文件条目。relative_path 相对 pro_capture 根目录，absolute_path 为 App 私有目录绝对路径。 */
data class CaptureFile(
    val role: String,
    val relativePath: String,
    val absolutePath: String,
    val bytes: Long,
    val mimeType: String,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "role" to JsonValue.of(role),
        "relative_path" to JsonValue.of(relativePath),
        "absolute_path" to JsonValue.of(absolutePath),
        "bytes" to JsonValue.of(bytes),
        "mime_type" to JsonValue.of(mimeType),
    )
}

/** 本次请求实际生效（钳位后）的手动参数。null 表示该参数未设置（走自动）。 */
data class AppliedManualSettings(
    val exposureTimeNanos: Long?,
    val iso: Int?,
    val focusMode: String,
    val focusDistanceDiopters: Float?,
    val aeLocked: Boolean,
    val afLocked: Boolean,
    val zoomRatio: Float,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "exposure_time_nanos" to (exposureTimeNanos?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "iso" to (iso?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "focus_mode" to JsonValue.of(focusMode),
        "focus_distance_diopters" to (focusDistanceDiopters?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "ae_locked" to JsonValue.of(aeLocked),
        "af_locked" to JsonValue.of(afLocked),
        "zoom_ratio" to JsonValue.of(zoomRatio),
    )
}

/**
 * 一次专业采集的完整记录。所有“可获取”标志位都如实反映 CaptureResult 是否上报该键，
 * 不使用 0 / 默认值伪装真实测量值。
 */
data class ProCaptureRecord(
    val captureId: String,
    val createdAtUtcMillis: Long,
    val cameraId: String,
    val lensFacing: String,
    val hardwareLevel: String,
    val format: String,
    val width: Int,
    val height: Int,
    val fullResolution: Boolean,
    val sensorActiveArrayWidth: Int,
    val sensorActiveArrayHeight: Int,
    val timestampSource: String,
    val timestampSourceKnown: Boolean,
    val imageTimestampNanos: Long,
    val captureResultTimestampNanos: Long,
    val captureResultTimestampAvailable: Boolean,
    val captureResultMatched: Boolean,
    val exposureTimeNanos: Long,
    val exposureTimeAvailable: Boolean,
    val sensitivityIso: Int,
    val sensitivityAvailable: Boolean,
    val frameDurationNanos: Long,
    val frameDurationAvailable: Boolean,
    val focusDistanceDiopters: Float,
    val focusDistanceAvailable: Boolean,
    val focusDistanceMeters: Double?,
    val afState: Int,
    val aeState: Int,
    val applied: AppliedManualSettings,
    val cropRegion: CropRect?,
    val activeArray: CropRect?,
    val streamConfigurations: List<StreamConfiguration>,
    val files: List<CaptureFile>,
    val postProcessing: List<String>,
    val notes: List<String>,
) {
    val imageFile: CaptureFile? get() = files.firstOrNull { it.role == "image" }

    /** sidecar JSON；字段命名使用 snake_case，单位全部写进字段名（ns / diopters / meters）。 */
    fun toJson(): JsonValue = JsonValue.obj(
        "schema" to JsonValue.of(PRO_CAPTURE_SCHEMA),
        "capture_id" to JsonValue.of(captureId),
        "created_utc_millis" to JsonValue.of(createdAtUtcMillis),
        "camera" to JsonValue.obj(
            "camera_id" to JsonValue.of(cameraId),
            "lens_facing" to JsonValue.of(lensFacing),
            "hardware_level" to JsonValue.of(hardwareLevel),
            "timestamp_source" to JsonValue.of(timestampSource),
            "timestamp_source_known" to JsonValue.of(timestampSourceKnown),
        ),
        "format" to JsonValue.of(format),
        "width" to JsonValue.of(width),
        "height" to JsonValue.of(height),
        "full_resolution" to JsonValue.of(fullResolution),
        "sensor_active_array_width" to JsonValue.of(sensorActiveArrayWidth),
        "sensor_active_array_height" to JsonValue.of(sensorActiveArrayHeight),
        "timestamps" to JsonValue.obj(
            "image_timestamp_nanos" to JsonValue.of(imageTimestampNanos),
            "capture_result_timestamp_nanos" to JsonValue.of(captureResultTimestampNanos),
            "capture_result_timestamp_available" to JsonValue.of(captureResultTimestampAvailable),
            "capture_result_matched" to JsonValue.of(captureResultMatched),
        ),
        "exposure" to JsonValue.obj(
            "time_nanos" to JsonValue.of(exposureTimeNanos),
            "time_available" to JsonValue.of(exposureTimeAvailable),
            "iso" to JsonValue.of(sensitivityIso),
            "iso_available" to JsonValue.of(sensitivityAvailable),
            "frame_duration_nanos" to JsonValue.of(frameDurationNanos),
            "frame_duration_available" to JsonValue.of(frameDurationAvailable),
        ),
        "focus" to JsonValue.obj(
            "diopters" to JsonValue.of(focusDistanceDiopters),
            "diopters_available" to JsonValue.of(focusDistanceAvailable),
            "distance_meters" to (focusDistanceMeters?.let { JsonValue.of(it) } ?: JsonValue.Null),
        ),
        "states" to JsonValue.obj(
            "af_state" to JsonValue.of(afState),
            "af_state_name" to JsonValue.of(CaptureMath.afStateName(afState)),
            "ae_state" to JsonValue.of(aeState),
            "ae_state_name" to JsonValue.of(CaptureMath.aeStateName(aeState)),
        ),
        "applied_settings" to applied.toJson(),
        "zoom" to JsonValue.obj(
            "ratio" to JsonValue.of(applied.zoomRatio),
            "crop_region" to (cropRegion?.toJson() ?: JsonValue.Null),
            "active_array" to (activeArray?.toJson() ?: JsonValue.Null),
        ),
        "stream_config" to JsonValue.arr(streamConfigurations.map { it.toJson() }),
        "files" to JsonValue.arr(files.map { it.toJson() }),
        "post_processing" to JsonValue.arrOfStrings(postProcessing),
        "notes" to JsonValue.arrOfStrings(notes),
    )

    /** 人读摘要（报告/UI 提示用；不含任何未测量值）。 */
    fun summaryZh(): String = buildString {
        append(format)
        append(" · ")
        append(width)
        append("×")
        append(height)
        if (fullResolution) append("（全分辨率）")
        append(" · ")
        append(captureId)
    }
}
