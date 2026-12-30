package com.sensorlab.android.quality

import com.sensorlab.android.core.util.JsonValue
import java.io.File

/**
 * Read only metadata of one finished session.
 *
 * Everything is optional: a session killed before the manifest was written must still be analysable
 * and the report must say which metadata is missing instead of inventing it.
 */

internal data class ChannelCounterInfo(
    val droppedQueueFull: Long,
    val writeErrors: Long,
)

internal data class ManifestInfo(
    val present: Boolean,
    val parseError: String?,
    val sessionId: String?,
    val label: String?,
    val completedCleanly: Boolean?,
    val durationSeconds: Double?,
    val startUtcMillis: Long?,
    val counters: Map<String, ChannelCounterInfo>,
    val clockDomains: List<String>,
    val rowsPerFile: Map<String, Long>,
    val enableGnss: Boolean,
    val enableCamera: Boolean,
    val imuChannels: List<String>,
    val environmentChannels: List<String>,
    val cameraJpegPeriodMs: Long?,
    val cameraFormat: String? = null,
) {
    companion object {

        val EMPTY = ManifestInfo(
            present = false,
            parseError = null,
            sessionId = null,
            label = null,
            completedCleanly = null,
            durationSeconds = null,
            startUtcMillis = null,
            counters = emptyMap(),
            clockDomains = emptyList(),
            rowsPerFile = emptyMap(),
            enableGnss = false,
            enableCamera = false,
            imuChannels = emptyList(),
            environmentChannels = emptyList(),
            cameraJpegPeriodMs = null,
        )

        fun load(file: File): ManifestInfo {
            if (!file.isFile) return EMPTY
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (t: Throwable) {
                return EMPTY.copy(present = true, parseError = "读取失败: " + t.javaClass.simpleName + ": " + t.message)
            }
            val json = try {
                JsonValue.parse(text)
            } catch (t: Throwable) {
                return EMPTY.copy(present = true, parseError = "JSON 解析失败: " + t.javaClass.simpleName + ": " + t.message)
            }
            val counters = LinkedHashMap<String, ChannelCounterInfo>()
            json["counters"]?.asArrayOrNull()?.forEach { item ->
                val key = item["channel_key"]?.asStringOrNull() ?: return@forEach
                counters[key] = ChannelCounterInfo(
                    droppedQueueFull = item["dropped_queue_full"]?.asLongOrNull() ?: 0L,
                    writeErrors = item["write_errors"]?.asLongOrNull() ?: 0L,
                )
            }
            val rowsPerFile = LinkedHashMap<String, Long>()
            json["rows_per_file"]?.asObjectOrNull()?.forEach { (key, value) ->
                rowsPerFile[key] = value.asLongOrNull() ?: 0L
            }
            val config = json["config"]
            return ManifestInfo(
                present = true,
                parseError = null,
                sessionId = json["session_id"]?.asStringOrNull(),
                label = json["label"]?.asStringOrNull(),
                completedCleanly = json["completed_cleanly"]?.asBooleanOrNull(),
                durationSeconds = json["duration_seconds"]?.asDoubleOrNull(),
                startUtcMillis = json["start_utc_millis"]?.asLongOrNull(),
                counters = counters,
                clockDomains = json["clock_domains"]?.asArrayOrNull()?.mapNotNull { it.asStringOrNull() } ?: emptyList(),
                rowsPerFile = rowsPerFile,
                enableGnss = config?.get("enable_gnss")?.asBooleanOrNull() ?: false,
                enableCamera = config?.get("enable_camera")?.asBooleanOrNull() ?: false,
                imuChannels = config?.get("imu_channels")?.asArrayOrNull()?.mapNotNull { it.asStringOrNull() } ?: emptyList(),
                environmentChannels = config?.get("environment_channels")?.asArrayOrNull()?.mapNotNull { it.asStringOrNull() } ?: emptyList(),
                cameraJpegPeriodMs = config?.get("camera_jpeg_period_ms")?.asLongOrNull(),
                cameraFormat = config?.get("camera_format")?.asStringOrNull(),
            )
        }
    }
}

internal data class SensorMeta(
    val channelKey: String,
    val sensorName: String?,
    val unit: String?,
    val reportingMode: String?,
    val isOnChange: Boolean?,
)

/** Snapshot of quality/sensor_catalogue.json, written by the recorder at session start. */
internal class SensorCatalogueInfo(val sensors: Map<String, SensorMeta>, val present: Boolean) {

    companion object {

        val EMPTY = SensorCatalogueInfo(emptyMap(), false)

        fun load(file: File): SensorCatalogueInfo {
            if (!file.isFile) return EMPTY
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (t: Throwable) {
                return EMPTY
            }
            val json = try {
                JsonValue.parse(text)
            } catch (t: Throwable) {
                return EMPTY
            }
            val sensorsObject = json["sensors"]?.asObjectOrNull() ?: return EMPTY
            val sensors = LinkedHashMap<String, SensorMeta>()
            for ((key, value) in sensorsObject) {
                sensors[key] = SensorMeta(
                    channelKey = key,
                    sensorName = value["sensor_name"]?.asStringOrNull(),
                    unit = value["unit"]?.asStringOrNull(),
                    reportingMode = value["reporting_mode"]?.asStringOrNull(),
                    isOnChange = value["is_on_change"]?.asBooleanOrNull(),
                )
            }
            return SensorCatalogueInfo(sensors, true)
        }
    }
}

/**
 * Maps a CSV file to the channel key used by the manifest counters and the sensor catalogue.
 * The CSV file name is the recording contract (see LabRecord.relPath), never a hardcoded device id.
 */
internal object ChannelKeys {

    fun fromFile(modalityDir: String, fileStem: String): String = when (modalityDir) {
        "gnss" -> when (fileStem) {
            "locations" -> "location"
            "satellites" -> "satellite"
            "measurements" -> "measurement"
            else -> fileStem
        }
        "camera" -> if (fileStem == "frames") "image" else fileStem
        "system" -> if (fileStem == "events") "event" else fileStem
        else -> fileStem
    }

    /** Standard Android on-change sensor channel keys; used only when the catalogue is missing. */
    private val ON_CHANGE_CHANNELS = setOf(
        "proximity",
        "light",
        "step_detector",
        "significant_motion",
        "motion_detect",
        "stationary_detect",
        "low_latency_offbody_detect",
        "hinge_angle",
    )

    fun isOnChangeInferred(modalityDir: String, channelKey: String): Boolean {
        if (modalityDir != "environment" && modalityDir != "imu") return false
        return ON_CHANGE_CHANNELS.contains(channelKey)
    }
}
