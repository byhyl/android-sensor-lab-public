package com.sensorlab.android.core.time

import com.sensorlab.android.core.model.ClockDomain
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.JsonValue

/** A measured offset between two clock domains. Never assume alignment without one of these. */
data class ClockOffsetRecord(
    val fromDomain: ClockDomain,
    val toDomain: ClockDomain,
    /** to = from + offsetNanos (best estimate). */
    val offsetNanos: Double,
    /** 1-sigma style uncertainty of the estimate, nanoseconds. */
    val uncertaintyNanos: Double,
    val method: String,
    val valid: Boolean,
    val note: String,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "from_domain" to JsonValue.of(fromDomain.id),
        "to_domain" to JsonValue.of(toDomain.id),
        "offset_nanos" to JsonValue.of(offsetNanos),
        "uncertainty_nanos" to JsonValue.of(uncertaintyNanos),
        "method" to JsonValue.of(method),
        "valid" to JsonValue.of(valid),
        "note" to JsonValue.of(note),
    )
}

/** The session time base: captured once at session start and written to `timebase.json`. */
data class TimebaseSnapshot(
    val schemaVersion: Int,
    val sessionId: String,
    val startUtcMillis: Long,
    val startElapsedRealtimeNanos: Long,
    val startNanoTime: Long,
    val utcReadElapsedRealtimeNanos: Long,
    val utcReadUncertaintyNanos: Long,
    val bootClockResolutionNanos: Long,
    val timeZoneId: String,
    val timeZoneOffsetMillis: Int,
    val clockOffsets: List<ClockOffsetRecord>,
    val notes: List<String>,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "schema_version" to JsonValue.of(schemaVersion),
        "session_id" to JsonValue.of(sessionId),
        "start_utc_millis" to JsonValue.of(startUtcMillis),
        "start_utc_iso" to JsonValue.of(Fmt.utcIsoTime(startUtcMillis)),
        "start_elapsed_realtime_nanos" to JsonValue.of(startElapsedRealtimeNanos),
        "start_nano_time" to JsonValue.of(startNanoTime),
        "utc_read_elapsed_realtime_nanos" to JsonValue.of(utcReadElapsedRealtimeNanos),
        "utc_read_uncertainty_nanos" to JsonValue.of(utcReadUncertaintyNanos),
        "boot_clock_resolution_nanos" to JsonValue.of(bootClockResolutionNanos),
        "time_zone_id" to JsonValue.of(timeZoneId),
        "time_zone_offset_millis" to JsonValue.of(timeZoneOffsetMillis),
        "clock_domains" to JsonValue.obj(
            "sensor_event_timestamp" to JsonValue.of(ClockDomain.BOOTTIME.id),
            "location_elapsed_realtime_nanos" to JsonValue.of(ClockDomain.BOOTTIME.id),
            "system_elapsed_realtime_nanos" to JsonValue.of(ClockDomain.BOOTTIME.id),
            "nano_time" to JsonValue.of(ClockDomain.MONOTONIC.id),
            "utc_millis" to JsonValue.of(ClockDomain.UTC.id),
            "gnss_receiver_clock" to JsonValue.of(ClockDomain.GNSS.id),
            "camera_sensor_timestamp" to JsonValue.of(ClockDomain.CAMERA.id),
        ),
        "clock_offsets" to JsonValue.arr(clockOffsets.map { it.toJson() }),
        "notes" to JsonValue.arrOfStrings(notes),
    )

    /** Session elapsed nanoseconds for a CLOCK_BOOTTIME stamp. Never negative-clamped silently. */
    fun sessionElapsedNanos(boottimeNanos: Long): Long = boottimeNanos - startElapsedRealtimeNanos

    /**
     * Maps a CLOCK_BOOTTIME stamp to UTC milliseconds using the constant-rate assumption.
     * Uncertainty grows with the unknown drift of the boottime clock (order of ppm) and with the
     * start-of-session UTC read uncertainty.
     */
    fun boottimeToUtcMillis(boottimeNanos: Long): Double {
        val delta = (boottimeNanos - utcReadElapsedRealtimeNanos).toDouble()
        return startUtcMillis + delta / 1_000_000.0
    }
}

/**
 * Creates and owns the session time base. This is the single source of truth for "when did the
 * session start" in both clock domains; every provider receives its start stamp through
 * [com.sensorlab.android.core.model.RecordingContext].
 */
class TimebaseManager(private val clock: MonotonicClock = AndroidClock) {

    fun captureSessionStart(sessionId: String): TimebaseSnapshot {
        val t0 = clock.elapsedRealtimeNanos()
        val utc = clock.currentTimeMillis()
        val t1 = clock.elapsedRealtimeNanos()
        val mono = clock.nanoTime()
        val tz = java.util.TimeZone.getDefault()
        return TimebaseSnapshot(
            schemaVersion = 1,
            sessionId = sessionId,
            startUtcMillis = utc,
            startElapsedRealtimeNanos = t1,
            startNanoTime = mono,
            utcReadElapsedRealtimeNanos = (t0 + t1) / 2L,
            utcReadUncertaintyNanos = kotlin.math.abs(t1 - t0),
            bootClockResolutionNanos = 1L,
            timeZoneId = tz.id,
            timeZoneOffsetMillis = tz.getOffset(utc),
            clockOffsets = emptyList(),
            notes = listOf(
                "会话启动时刻同时读取 CLOCK_BOOTTIME 与 UTC；两者读取间隔即 UTC 映射不确定度。",
                "SensorEvent.timestamp / Location.elapsedRealtimeNanos / SystemClock.elapsedRealtimeNanos 同属 CLOCK_BOOTTIME。",
                "UTC 映射假设 BOOTTIME 与 UTC 在该区间内速率恒定，未做时钟驯服。",
                "相机时间戳只有在 SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME 时才与该时间基准可比。",
            ),
        )
    }

    fun nowElapsedRealtimeNanos(): Long = clock.elapsedRealtimeNanos()
}

/**
 * Pure time-base mathematics, kept free of Android types so it can be unit tested.
 */
object TimebaseMath {

    /** GPS epoch (1980-01-06T00:00:00Z) expressed as Unix milliseconds. */
    const val GPS_EPOCH_TO_UNIX_MILLIS: Long = 315_964_800_000L

    /** Converts a raw GnssClock snapshot into GNSS time since the GPS epoch, in nanoseconds. */
    fun gnssTimeSinceEpochNanos(
        timeNanos: Long,
        fullBiasNanos: Long,
        hasBiasNanos: Boolean,
        biasNanos: Double,
    ): Double {
        val bias = if (hasBiasNanos) biasNanos else 0.0
        return timeNanos.toDouble() - fullBiasNanos.toDouble() - bias
    }

    /**
     * Best effort GNSS→UTC conversion. Returns null when the snapshot is not usable
     * (fullBiasNanos == 0 on some devices before the first fix).
     */
    fun gnssUtcMillis(
        timeNanos: Long,
        fullBiasNanos: Long,
        hasBiasNanos: Boolean,
        biasNanos: Double,
        hasLeapSecond: Boolean,
        leapSecond: Int,
    ): Double? {
        if (fullBiasNanos == 0L) return null
        val gnssSinceEpoch = gnssTimeSinceEpochNanos(timeNanos, fullBiasNanos, hasBiasNanos, biasNanos)
        val leap = if (hasLeapSecond) leapSecond.toDouble() else 0.0
        return GPS_EPOCH_TO_UNIX_MILLIS + gnssSinceEpoch / 1_000_000.0 - leap * 1000.0
    }

    /**
     * Diagnostic GNSS→BOOTTIME offset: how many nanoseconds must be added to GNSS time to obtain
     * the device CLOCK_BOOTTIME scale.
     *
     * This value includes the unknown callback latency of the GNSS measurement callback, therefore
     * it is an upper bound used for *diagnostics only*. It must never be used to rewrite timestamps.
     */
    fun gnssToBoottimeOffsetNanos(
        receiveElapsedRealtimeNanos: Long,
        timeNanos: Long,
        fullBiasNanos: Long,
        hasBiasNanos: Boolean,
        biasNanos: Double,
        hasLeapSecond: Boolean,
        leapSecond: Int,
    ): ClockOffsetRecord {
        val gnssUtc = gnssUtcMillis(timeNanos, fullBiasNanos, hasBiasNanos, biasNanos, hasLeapSecond, leapSecond)
            ?: return ClockOffsetRecord(
                fromDomain = ClockDomain.GNSS,
                toDomain = ClockDomain.BOOTTIME,
                offsetNanos = Double.NaN,
                uncertaintyNanos = Double.NaN,
                method = "gnss_clock_snapshot",
                valid = false,
                note = "fullBiasNanos 为 0 或缺失，GNSS 时钟不可用；不做任何时间映射。",
            )
        val bootUtcMillis = receiveElapsedRealtimeNanos.toDouble() / 1_000_000.0
        // The two UTC scales differ by the GPS epoch offset only if the device UTC is not the GPS epoch;
        // compare UTC millis values directly.
        val offsetNanos = (bootUtcMillis - gnssUtc) * 1_000_000.0
        return ClockOffsetRecord(
            fromDomain = ClockDomain.GNSS,
            toDomain = ClockDomain.BOOTTIME,
            offsetNanos = offsetNanos,
            uncertaintyNanos = Double.POSITIVE_INFINITY,
            method = "gnss_clock_snapshot_minus_callback_time",
            valid = true,
            note = "该偏移包含回调延迟，仅用于同步诊断；未用于改写任何原始时间戳。",
        )
    }

    /** Interprets a Camera2 timestamp in relation to the session time base. */
    fun cameraTimestampDiagnostic(
        imageTimestampNanos: Long,
        receiveElapsedRealtimeNanos: Long,
        timestampSourceRealtime: Boolean,
        timestampSourceKnown: Boolean,
    ): Pair<Boolean, String> {
        if (!timestampSourceKnown) {
            return false to "SENSOR_INFO_TIMESTAMP_SOURCE 未知：不得假设相机时间戳与 IMU 已对齐。"
        }
        if (!timestampSourceRealtime) {
            return false to "时间戳来源为 UNKNOWN(0)：相机时间戳与 CLOCK_BOOTTIME 的关系未定义。"
        }
        val latency = receiveElapsedRealtimeNanos - imageTimestampNanos
        return true to "时间戳来源为 REALTIME：与 CLOCK_BOOTTIME 可比，本帧回调延迟约 ${latency / 1_000_000.0} ms（含处理与回调延迟）。"
    }
}
