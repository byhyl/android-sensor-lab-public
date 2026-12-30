package com.sensorlab.android.core.model

import com.sensorlab.android.core.util.JsonValue

/** Recording lifecycle state. */
enum class RecordingState(val labelZh: String) {
    IDLE("空闲"),
    PREPARING("准备中"),
    RECORDING("采集中"),
    STOPPING("停止中"),
    COMPLETED("已完成"),
    ERROR("错误"),
}

/**
 * Everything the user selected for one capture session. Defaults are intentionally conservative
 * (highest supported rate is opt-in) so that a new session is always recordable on any device.
 */
data class RecordingConfig(
    val label: String = "",
    val imuChannels: List<String> = emptyList(),
    val imuRequestedRateHz: Int = 100,
    val imuMaxReportLatencyUs: Int = 0,
    val environmentChannels: List<String> = emptyList(),
    val environmentRequestedRateHz: Int = 10,
    val enableGnss: Boolean = false,
    val gnssMinIntervalMs: Long = 1000L,
    val gnssMinDistanceMeters: Float = 0f,
    val enableGnssMeasurements: Boolean = true,
    val enableNmea: Boolean = false,
    val enableCamera: Boolean = false,
    val cameraId: String? = null,
    val cameraCaptureWidth: Int = 1280,
    val cameraCaptureHeight: Int = 720,
    val cameraJpegPeriodMs: Long = 1000L,
    val cameraFormat: String = "JPEG",
    // ---- 固定手动相机参数（只增字段；null/0/false 表示保持自动/不锁定）----
    /** 固定曝光时间（纳秒）；null = 自动曝光。 */
    val cameraExposureTimeNs: Long? = null,
    /** 固定 ISO；null = 自动 ISO。 */
    val cameraIso: Int? = null,
    /** 固定对焦距离（屈光度 = 1/m；0f = 无穷远）；null = 自动对焦。 */
    val cameraFocusDistanceDiopters: Float? = null,
    /** 锁定自动曝光（仅在未固定曝光/ISO 时生效，Camera2 语义）。 */
    val cameraAeLock: Boolean = false,
    /** 锁定自动对焦（未固定对焦距离时用 AF 单次触发；固定对焦时由 AF_MODE=OFF 保证）。 */
    val cameraAfLock: Boolean = false,
    /** 锁定自动白平衡（CONTROL_AWB_LOCK）。 */
    val cameraAwbLock: Boolean = false,
    val maxDurationSec: Int? = null,
    val keepScreenOn: Boolean = true,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "label" to JsonValue.of(label),
        "imu_channels" to JsonValue.arrOfStrings(imuChannels),
        "imu_requested_rate_hz" to JsonValue.of(imuRequestedRateHz),
        "imu_max_report_latency_us" to JsonValue.of(imuMaxReportLatencyUs),
        "environment_channels" to JsonValue.arrOfStrings(environmentChannels),
        "environment_requested_rate_hz" to JsonValue.of(environmentRequestedRateHz),
        "enable_gnss" to JsonValue.of(enableGnss),
        "gnss_min_interval_ms" to JsonValue.of(gnssMinIntervalMs),
        "gnss_min_distance_m" to JsonValue.of(gnssMinDistanceMeters),
        "enable_gnss_measurements" to JsonValue.of(enableGnssMeasurements),
        "enable_nmea" to JsonValue.of(enableNmea),
        "enable_camera" to JsonValue.of(enableCamera),
        "camera_id" to JsonValue.of(cameraId),
        "camera_width" to JsonValue.of(cameraCaptureWidth),
        "camera_height" to JsonValue.of(cameraCaptureHeight),
        "camera_jpeg_period_ms" to JsonValue.of(cameraJpegPeriodMs),
        "camera_format" to JsonValue.of(cameraFormat),
        "camera_exposure_time_ns" to (cameraExposureTimeNs?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "camera_iso" to (cameraIso?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "camera_focus_distance_diopters" to (cameraFocusDistanceDiopters?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "camera_ae_lock" to JsonValue.of(cameraAeLock),
        "camera_af_lock" to JsonValue.of(cameraAfLock),
        "camera_awb_lock" to JsonValue.of(cameraAwbLock),
        "max_duration_sec" to JsonValue.of(maxDurationSec ?: 0),
        "keep_screen_on" to JsonValue.of(keepScreenOn),
    )

    companion object {
        const val CAMERA_VIDEO_FORMAT = "MP4"

        fun fromJson(v: JsonValue): RecordingConfig {
            fun strList(key: String): List<String> = v[key]?.asArrayOrNull()?.mapNotNull { it.asStringOrNull() } ?: emptyList()
            fun long(key: String, def: Long): Long = v[key]?.asLongOrNull() ?: def
            fun int(key: String, def: Int): Int = v[key]?.asLongOrNull()?.toInt() ?: def
            fun bool(key: String, def: Boolean): Boolean = v[key]?.asBooleanOrNull() ?: def
            fun str(key: String): String? = v[key]?.asStringOrNull()
            val maxDuration = int("max_duration_sec", 0)
            return RecordingConfig(
                label = str("label") ?: "",
                imuChannels = strList("imu_channels"),
                imuRequestedRateHz = int("imu_requested_rate_hz", 100),
                imuMaxReportLatencyUs = int("imu_max_report_latency_us", 0),
                environmentChannels = strList("environment_channels"),
                environmentRequestedRateHz = int("environment_requested_rate_hz", 10),
                enableGnss = bool("enable_gnss", false),
                gnssMinIntervalMs = long("gnss_min_interval_ms", 1000L),
                gnssMinDistanceMeters = (v["gnss_min_distance_m"]?.asDoubleOrNull() ?: 0.0).toFloat(),
                enableGnssMeasurements = bool("enable_gnss_measurements", true),
                enableNmea = bool("enable_nmea", false),
                enableCamera = bool("enable_camera", false),
                cameraId = str("camera_id"),
                cameraCaptureWidth = int("camera_width", 1280),
                cameraCaptureHeight = int("camera_height", 720),
                cameraJpegPeriodMs = long("camera_jpeg_period_ms", 1000L),
                cameraFormat = str("camera_format") ?: "JPEG",
                cameraExposureTimeNs = v["camera_exposure_time_ns"]?.asLongOrNull()?.takeIf { it > 0L },
                cameraIso = v["camera_iso"]?.asLongOrNull()?.toInt()?.takeIf { it > 0 },
                cameraFocusDistanceDiopters = v["camera_focus_distance_diopters"]?.asDoubleOrNull()?.toFloat(),
                cameraAeLock = bool("camera_ae_lock", false),
                cameraAfLock = bool("camera_af_lock", false),
                cameraAwbLock = bool("camera_awb_lock", false),
                maxDurationSec = if (maxDuration > 0) maxDuration else null,
                keepScreenOn = bool("keep_screen_on", true),
            )
        }
    }
}

/** Per channel counters maintained by the writer. Overflow is always explicit, never silent. */
data class ChannelCounters(
    val channelKey: String,
    val modality: Modality,
    val offered: Long = 0,
    val written: Long = 0,
    val droppedQueueFull: Long = 0,
    val writeErrors: Long = 0,
) {
    val droppedTotal: Long get() = droppedQueueFull + writeErrors
    fun toJson(): JsonValue = JsonValue.obj(
        "channel_key" to JsonValue.of(channelKey),
        "modality" to JsonValue.of(modality.name),
        "offered" to JsonValue.of(offered),
        "written" to JsonValue.of(written),
        "dropped_queue_full" to JsonValue.of(droppedQueueFull),
        "write_errors" to JsonValue.of(writeErrors),
    )
}

/** Live recording status published to the UI. */
data class RecordingStatus(
    val state: RecordingState,
    val sessionId: String? = null,
    val sessionDir: String? = null,
    val startUtcMillis: Long = 0L,
    val startElapsedRealtimeNanos: Long = 0L,
    val elapsedSeconds: Double = 0.0,
    val counters: List<ChannelCounters> = emptyList(),
    val queueDepth: Int = 0,
    val queueCapacity: Int = 0,
    val bytesWritten: Long = 0L,
    val writeRateBytesPerSec: Double = 0.0,
    val storageFreeBytes: Long = 0L,
    val storageTotalBytes: Long = 0L,
    val gnssStateNote: String? = null,
    val cameraStateNote: String? = null,
    val warningMessage: String? = null,
    val errorMessage: String? = null,
) {
    val totalOffered: Long get() = counters.sumOf { it.offered }
    val totalWritten: Long get() = counters.sumOf { it.written }
    val totalDropped: Long get() = counters.sumOf { it.droppedTotal }
}

/**
 * Summary persisted in `session_manifest.json`.
 *
 * [schemaVersion]/[schema] 标识数据契约版本（常量见 [SessionContract]）；[appVersionName]/[device]
 * 复用 metadata.json 已有的信息，使 PC/质检只读 session_manifest.json 就能确认 App 版本与设备。
 */
data class SessionManifest(
    val schemaVersion: Int = SessionContract.MANIFEST_SCHEMA_VERSION,
    val appVersion: String,
    val sessionId: String,
    val label: String,
    val startUtcMillis: Long,
    val stopUtcMillis: Long,
    val startElapsedRealtimeNanos: Long,
    val stopElapsedRealtimeNanos: Long,
    val durationSeconds: Double,
    val config: RecordingConfig,
    val counters: List<ChannelCounters>,
    val rowsPerFile: Map<String, Long>,
    val bytesPerFile: Map<String, Long>,
    val fileSha256: Map<String, String>,
    val clockDomains: List<String>,
    val gnssTimebaseSummary: String?,
    val cameraTimestampSources: List<String>,
    val integrityEvents: Int,
    val completedCleanly: Boolean,
    val notes: List<String>,
    /** manifest schema 标识，如 `sensorlab.session/v2`；缺失该字段的旧会话按 v1 兼容。 */
    val schema: String = SessionContract.MANIFEST_SCHEMA,
    /** 安装包 versionName（含 flavor 后缀），与 metadata.json 的 app_version_name 一致。 */
    val appVersionName: String? = null,
    /** DeviceInfo 快照（设备/系统/屏幕等），与 metadata.json 的 device 字段同源，便于单独校验 manifest。 */
    val device: JsonValue? = null,
    /** 采集方案（profile）引用；仅当本次采集选择了方案时非 null（自定义配置不写这些字段）。 */
    val profileId: String? = null,
    val profileName: String? = null,
    val profileSchema: String? = null,
) {
    fun toJson(): JsonValue {
        val fields = LinkedHashMap<String, JsonValue>()
        fields["schema"] = JsonValue.of(schema)
        fields["schema_version"] = JsonValue.of(schemaVersion)
        fields["app_version"] = JsonValue.of(appVersion)
        fields["app_version_name"] = JsonValue.of(appVersionName)
        fields["device"] = device ?: JsonValue.Null
        fields["session_id"] = JsonValue.of(sessionId)
        fields["label"] = JsonValue.of(label)
        fields["start_utc_millis"] = JsonValue.of(startUtcMillis)
        fields["stop_utc_millis"] = JsonValue.of(stopUtcMillis)
        fields["start_utc_iso"] = JsonValue.of(com.sensorlab.android.core.util.Fmt.utcIsoTime(startUtcMillis))
        fields["stop_utc_iso"] = JsonValue.of(com.sensorlab.android.core.util.Fmt.utcIsoTime(stopUtcMillis))
        fields["start_elapsed_realtime_nanos"] = JsonValue.of(startElapsedRealtimeNanos)
        fields["stop_elapsed_realtime_nanos"] = JsonValue.of(stopElapsedRealtimeNanos)
        fields["duration_seconds"] = JsonValue.of(durationSeconds)
        fields["config"] = config.toJson()
        fields["counters"] = JsonValue.arr(counters.map { it.toJson() })
        fields["rows_per_file"] = JsonValue.Obj(LinkedHashMap(rowsPerFile.mapValues { JsonValue.of(it.value) }))
        fields["bytes_per_file"] = JsonValue.Obj(LinkedHashMap(bytesPerFile.mapValues { JsonValue.of(it.value) }))
        fields["file_sha256"] = JsonValue.Obj(LinkedHashMap(fileSha256.mapValues { JsonValue.of(it.value) }))
        fields["clock_domains"] = JsonValue.arrOfStrings(clockDomains)
        fields["gnss_timebase_summary"] = JsonValue.of(gnssTimebaseSummary)
        fields["camera_timestamp_sources"] = JsonValue.arrOfStrings(cameraTimestampSources)
        fields["integrity_events"] = JsonValue.of(integrityEvents)
        fields["completed_cleanly"] = JsonValue.of(completedCleanly)
        fields["notes"] = JsonValue.arrOfStrings(notes)
        // 方案引用只在选择 profile 时写入；自定义配置保持字段缺省（旧读取方不受影响）。
        if (profileId != null) {
            fields["profile_id"] = JsonValue.of(profileId)
            fields["profile_name"] = JsonValue.of(profileName)
            fields["profile_schema"] = JsonValue.of(profileSchema)
        }
        return JsonValue.Obj(fields)
    }
}

/**
 * 采集方案（RecordingProfile）在 session_manifest.json 中的引用，用于数据可复现。
 * 只有用户明确选择了内置方案时才写入；手动配置（自定义）不写。
 */
data class SessionProfileRef(
    val id: String,
    val name: String,
    val schema: String = SessionContract.PROFILE_SCHEMA,
)

/** Lightweight row for the session browser. */
data class SessionSummary(
    val sessionId: String,
    val directory: String,
    val label: String,
    val startUtcMillis: Long,
    val durationSeconds: Double,
    val totalBytes: Long,
    val totalRows: Long,
    val completedCleanly: Boolean,
    val modalities: List<Modality>,
    val config: RecordingConfig?,
)
