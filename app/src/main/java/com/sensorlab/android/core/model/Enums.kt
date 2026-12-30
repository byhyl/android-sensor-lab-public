package com.sensorlab.android.core.model

/** Top level data modality. The value is used as the session sub-directory name. */
enum class Modality(val dir: String, val labelZh: String) {
    IMU("imu", "惯性传感器"),
    ENVIRONMENT("environment", "环境传感器"),
    GNSS("gnss", "卫星导航"),
    CAMERA("camera", "视觉采集"),
    SYSTEM("system", "系统事件"),
    ;

    companion object {
        fun fromDir(dir: String): Modality? = entries.firstOrNull { it.dir == dir }
    }
}

/**
 * Time domain of a timestamp. The lab never re-writes a source timestamp, it only labels it.
 *
 * - [BOOTTIME]: CLOCK_BOOTTIME, nanoseconds since boot including suspend.
 *   `SensorEvent.timestamp`, `Location.elapsedRealtimeNanos` and
 *   `SystemClock.elapsedRealtimeNanos()` all live in this domain on modern Android.
 * - [MONOTONIC]: CLOCK_MONOTONIC (System.nanoTime), does not include suspend time.
 * - [REALTIME]: wall clock, can jump when NTP/user adjusts time.
 * - [GNSS]: GNSS system time (GPS/GLONASS/...); convert with the recorded bias fields.
 * - [CAMERA]: Camera2 SENSOR_TIMESTAMP; alignment is only known when
 *   SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME.
 * - [UTC]: civil time, nanoseconds precision is not meaningful.
 */
enum class ClockDomain(val id: String, val descriptionZh: String) {
    BOOTTIME("CLOCK_BOOTTIME", "开机以来单调时间（含休眠），elapsedRealtimeNanos"),
    MONOTONIC("CLOCK_MONOTONIC", "开机以来单调时间（不含休眠），nanoTime"),
    REALTIME("CLOCK_REALTIME", "系统墙上时间，可被 NTP/用户调整"),
    GNSS("GNSS_TIME", "GNSS 系统时间，需结合 fullBiasNanos/biasNanos 换算"),
    CAMERA("CAMERA_SENSOR_TIMESTAMP", "Camera2 SENSOR_TIMESTAMP，与 IMU 对齐需 timestamp source=REALTIME"),
    UTC("UTC", "民用协调世界时"),
    UNKNOWN("UNKNOWN", "来源未知，禁止假设已与其他时钟对齐"),
}

/**
 * Evidence level for a capability claim. The documentation and reports must always state which
 * level a claim was verified at: a sensor being listed by PackageManager is *not* proof that the
 * app can read it.
 */
enum class CapabilityEvidence(val rank: Int, val labelZh: String) {
    UNAVAILABLE(0, "不可用"),
    DECLARED(1, "系统声明支持"),
    ENUMERATED(2, "App 可枚举"),
    PERMISSION_GRANTED(3, "权限已授予"),
    REGISTERED(4, "注册成功"),
    DATA_RECEIVED(5, "实际收到数据"),
    QUALITY_VERIFIED(6, "质量校验通过"),
    ;
}

/** Severity of a recorded integrity event. */
enum class EventSeverity(val id: String) {
    INFO("INFO"), WARN("WARN"), ERROR("ERROR"), FATAL("FATAL")
}

/** Well known integrity event codes written to `system/events.csv`. */
object EventCode {
    const val QUEUE_OVERFLOW = "QUEUE_OVERFLOW"
    const val WRITE_ERROR = "WRITE_ERROR"
    const val SENSOR_REGISTER_FAILED = "SENSOR_REGISTER_FAILED"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val CAMERA_ERROR = "CAMERA_ERROR"
    const val GNSS_UNAVAILABLE = "GNSS_UNAVAILABLE"
    const val RECORDING_STARTED = "RECORDING_STARTED"
    const val RECORDING_STOPPED = "RECORDING_STOPPED"
    const val DURATION_LIMIT_REACHED = "DURATION_LIMIT_REACHED"
    const val STORAGE_LOW = "STORAGE_LOW"
    const val SESSION_ABNORMAL_END = "SESSION_ABNORMAL_END"
}
