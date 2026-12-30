package com.sensorlab.android.core.model

import com.sensorlab.android.core.util.IntervalStats
import com.sensorlab.android.core.util.ScalarStats
import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.core.util.Csv

/** Quality of one CSV channel, derived only from data that is actually on disk. */
data class ChannelQuality(
    val relPath: String,
    val modality: Modality?,
    val channelKey: String,
    val sensorName: String?,
    val units: String?,
    val isOnChangeSensor: Boolean,
    val sampleCount: Int,
    val interval: IntervalStats,
    val observedRateHz: Double?,
    val nonFiniteValues: Int,
    val duplicateTimestamps: Int,
    val outOfOrderTimestamps: Int,
    val longGaps: Int,
    val queueDropped: Long,
    val writeErrors: Long,
    val valueStats: List<ScalarStats>,
    val valueColumns: List<String>,
    val staticBiasEstimate: List<Double>?,
    val staticBiasNote: String?,
    val notes: List<String>,
) {
    fun toJson(): JsonValue {
        val valueObj = LinkedHashMap<String, JsonValue>()
        for (i in valueStats.indices) {
            val s = valueStats[i]
            val name = valueColumns.getOrElse(i) { "v$i" }
            valueObj[name] = JsonValue.obj(
                "count" to JsonValue.of(s.count),
                "mean" to JsonValue.of(s.mean),
                "std_dev" to JsonValue.of(s.stdDev),
                "median" to JsonValue.of(s.median),
                "p95_abs" to JsonValue.of(s.p95Abs),
                "min" to JsonValue.of(s.min),
                "max" to JsonValue.of(s.max),
                "non_finite" to JsonValue.of(s.nonFinite),
            )
        }
        return JsonValue.obj(
            "file" to JsonValue.of(relPath),
            "modality" to JsonValue.of(modality?.name ?: "UNKNOWN"),
            "channel_key" to JsonValue.of(channelKey),
            "sensor_name" to JsonValue.of(sensorName),
            "units" to JsonValue.of(units),
            "is_on_change_sensor" to JsonValue.of(isOnChangeSensor),
            "sample_count" to JsonValue.of(sampleCount),
            "observed_rate_hz" to JsonValue.of(observedRateHz ?: 0.0),
            "interval_mean_ns" to JsonValue.of(interval.meanNanos ?: 0.0),
            "interval_median_ns" to JsonValue.of(interval.medianNanos ?: 0.0),
            "interval_std_ns" to JsonValue.of(interval.stdNanos ?: 0.0),
            "interval_p95_ns" to JsonValue.of(interval.p95Nanos ?: 0.0),
            "interval_min_ns" to JsonValue.of(interval.minNanos ?: 0L),
            "interval_max_ns" to JsonValue.of(interval.maxNanos ?: 0L),
            "non_finite_values" to JsonValue.of(nonFiniteValues),
            "duplicate_timestamps" to JsonValue.of(duplicateTimestamps),
            "out_of_order_timestamps" to JsonValue.of(outOfOrderTimestamps),
            "long_gaps" to JsonValue.of(longGaps),
            "app_queue_dropped" to JsonValue.of(queueDropped),
            "write_errors" to JsonValue.of(writeErrors),
            "value_stats" to JsonValue.obj(valueObj),
            "static_bias_estimate" to JsonValue.arr((staticBiasEstimate ?: emptyList()).map { JsonValue.of(it) }),
            "static_bias_note" to JsonValue.of(staticBiasNote),
            "notes" to JsonValue.arrOfStrings(notes),
        )
    }
}

data class Cn0Stats(
    val count: Int,
    val meanDbHz: Double,
    val medianDbHz: Double,
    val p95DbHz: Double,
    val minDbHz: Double,
    val maxDbHz: Double,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "count" to JsonValue.of(count),
        "mean_dbhz" to JsonValue.of(meanDbHz),
        "median_dbhz" to JsonValue.of(medianDbHz),
        "p95_dbhz" to JsonValue.of(p95DbHz),
        "min_dbhz" to JsonValue.of(minDbHz),
        "max_dbhz" to JsonValue.of(maxDbHz),
    )
}

data class GnssQuality(
    val locationFixes: Int,
    val meanFixIntervalMs: Double?,
    val p95FixIntervalMs: Double?,
    val satelliteObservations: Int,
    val usedInFixObservations: Int,
    val constellations: Map<String, Int>,
    val cn0: Cn0Stats?,
    val cn0ByConstellation: Map<String, Cn0Stats>,
    val measurementRows: Int,
    val adrValidRows: Int,
    val pseudorangeValidRows: Int,
    val clockRows: Int,
    val clockDiscontinuities: Int,
    val nmeaRows: Int,
    val notes: List<String>,
) {
    fun toJson(): JsonValue {
        val byConst = LinkedHashMap<String, JsonValue>()
        for ((k, v) in cn0ByConstellation) byConst[k] = v.toJson()
        return JsonValue.obj(
            "location_fixes" to JsonValue.of(locationFixes),
            "mean_fix_interval_ms" to JsonValue.of(meanFixIntervalMs ?: 0.0),
            "p95_fix_interval_ms" to JsonValue.of(p95FixIntervalMs ?: 0.0),
            "satellite_observations" to JsonValue.of(satelliteObservations),
            "used_in_fix_observations" to JsonValue.of(usedInFixObservations),
            "constellations" to JsonValue.Obj(LinkedHashMap(constellations.mapValues { JsonValue.of(it.value) })),
            "cn0" to (cn0?.toJson() ?: JsonValue.Null),
            "cn0_by_constellation" to JsonValue.obj(byConst),
            "measurement_rows" to JsonValue.of(measurementRows),
            "adr_valid_rows" to JsonValue.of(adrValidRows),
            "pseudorange_valid_rows" to JsonValue.of(pseudorangeValidRows),
            "clock_rows" to JsonValue.of(clockRows),
            "clock_discontinuities" to JsonValue.of(clockDiscontinuities),
            "nmea_rows" to JsonValue.of(nmeaRows),
            "notes" to JsonValue.arrOfStrings(notes),
        )
    }
}

data class CameraQuality(
    val frames: Int,
    val meanIntervalMs: Double?,
    val medianIntervalMs: Double?,
    val p95IntervalMs: Double?,
    val observedFps: Double?,
    val duplicateTimestamps: Int,
    val outOfOrderTimestamps: Int,
    val longGaps: Int,
    val timestampSourceKnownFrames: Int,
    val captureResultMatchedFrames: Int,
    val exposureMetadataFrames: Int,
    val totalBytes: Long,
    val notes: List<String>,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "frames" to JsonValue.of(frames),
        "mean_interval_ms" to JsonValue.of(meanIntervalMs ?: 0.0),
        "median_interval_ms" to JsonValue.of(medianIntervalMs ?: 0.0),
        "p95_interval_ms" to JsonValue.of(p95IntervalMs ?: 0.0),
        "observed_fps" to JsonValue.of(observedFps ?: 0.0),
        "duplicate_timestamps" to JsonValue.of(duplicateTimestamps),
        "out_of_order_timestamps" to JsonValue.of(outOfOrderTimestamps),
        "long_gaps" to JsonValue.of(longGaps),
        "timestamp_source_known_frames" to JsonValue.of(timestampSourceKnownFrames),
        "capture_result_matched_frames" to JsonValue.of(captureResultMatchedFrames),
        "exposure_metadata_frames" to JsonValue.of(exposureMetadataFrames),
        "total_bytes" to JsonValue.of(totalBytes),
        "notes" to JsonValue.arrOfStrings(notes),
    )
}

/** Aggregated quality report for one session. */
data class QualityReport(
    val schemaVersion: Int,
    val sessionId: String,
    val generatedAtUtcMillis: Long,
    val channelQuality: List<ChannelQuality>,
    val gnss: GnssQuality,
    val camera: CameraQuality,
    val integrityEvents: Int,
    val integrityEventCodes: Map<String, Int>,
    val overallNotes: List<String>,
    val reservedAnalyses: List<String>,
    val textReport: String,
) {
    fun toJson(): JsonValue = JsonValue.obj(
        "schema_version" to JsonValue.of(schemaVersion),
        "session_id" to JsonValue.of(sessionId),
        "generated_at_utc_millis" to JsonValue.of(generatedAtUtcMillis),
        "generated_at_utc_iso" to JsonValue.of(com.sensorlab.android.core.util.Fmt.utcIsoTime(generatedAtUtcMillis)),
        "channels" to JsonValue.arr(channelQuality.map { it.toJson() }),
        "gnss" to gnss.toJson(),
        "camera" to camera.toJson(),
        "integrity_events" to JsonValue.of(integrityEvents),
        "integrity_event_codes" to JsonValue.Obj(LinkedHashMap(integrityEventCodes.mapValues { JsonValue.of(it.value) })),
        "overall_notes" to JsonValue.arrOfStrings(overallNotes),
        "reserved_analyses" to JsonValue.arrOfStrings(reservedAnalyses),
    )
}
