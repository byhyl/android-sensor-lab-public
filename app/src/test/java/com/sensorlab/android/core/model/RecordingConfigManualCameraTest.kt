package com.sensorlab.android.core.model

import com.sensorlab.android.core.util.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RecordingConfig 的固定手动相机参数序列化（只增字段，旧 JSON 必须向后兼容）。 */
class RecordingConfigManualCameraTest {

    private fun roundTrip(config: RecordingConfig): RecordingConfig =
        RecordingConfig.fromJson(JsonValue.parse(config.toJson().toJsonString()))

    @Test
    fun manualFieldsRoundTripThroughJson() {
        val original = RecordingConfig(
            label = "manual",
            enableCamera = true,
            cameraExposureTimeNs = 5_000_000L,
            cameraIso = 800,
            cameraFocusDistanceDiopters = 2.5f,
            cameraAeLock = true,
            cameraAfLock = true,
            cameraAwbLock = true,
        )
        val parsed = roundTrip(original)
        assertEquals(original, parsed)
        assertEquals(5_000_000L, parsed.cameraExposureTimeNs ?: -1L)
        assertEquals(800, parsed.cameraIso ?: -1)
        assertEquals(2.5f, parsed.cameraFocusDistanceDiopters ?: Float.NaN, 0.0f)
        assertTrue(parsed.cameraAeLock)
        assertTrue(parsed.cameraAfLock)
        assertTrue(parsed.cameraAwbLock)
    }

    @Test
    fun infinityFocusIsPreservedNotTreatedAsMissing() {
        val parsed = roundTrip(
            RecordingConfig(
                cameraFocusDistanceDiopters = 0f,
                cameraExposureTimeNs = 1_000_000L,
            )
        )
        assertEquals(0f, parsed.cameraFocusDistanceDiopters ?: Float.NaN, 0.0f)
        assertEquals(1_000_000L, parsed.cameraExposureTimeNs ?: -1L)
        assertNull(parsed.cameraIso)
        assertFalse(parsed.cameraAeLock)
        assertFalse(parsed.cameraAfLock)
        assertFalse(parsed.cameraAwbLock)
    }

    @Test
    fun legacyJsonWithoutManualFieldsUsesDefaults() {
        val legacy = JsonValue.parse(
            "{\"label\":\"old\",\"enable_camera\":true,\"camera_jpeg_period_ms\":1000}"
        )
        val parsed = RecordingConfig.fromJson(legacy)
        assertEquals("old", parsed.label)
        assertTrue(parsed.enableCamera)
        assertNull(parsed.cameraExposureTimeNs)
        assertNull(parsed.cameraIso)
        assertNull(parsed.cameraFocusDistanceDiopters)
        assertFalse(parsed.cameraAeLock)
        assertFalse(parsed.cameraAfLock)
        assertFalse(parsed.cameraAwbLock)
    }

    @Test
    fun toJsonWritesExplicitNullForUnsetManualValues() {
        val json = RecordingConfig().toJson()
        assertTrue(json["camera_exposure_time_ns"] is JsonValue.Null)
        assertTrue(json["camera_iso"] is JsonValue.Null)
        assertTrue(json["camera_focus_distance_diopters"] is JsonValue.Null)
        assertFalse(json["camera_ae_lock"]?.asBooleanOrNull() ?: true)
        assertFalse(json["camera_af_lock"]?.asBooleanOrNull() ?: true)
        assertFalse(json["camera_awb_lock"]?.asBooleanOrNull() ?: true)
    }

    @Test
    fun nonPositiveManualValuesAreTreatedAsUnset() {
        val json = JsonValue.parse(
            "{\"camera_exposure_time_ns\":0,\"camera_iso\":-100,\"camera_focus_distance_diopters\":null}"
        )
        val parsed = RecordingConfig.fromJson(json)
        assertNull(parsed.cameraExposureTimeNs)
        assertNull(parsed.cameraIso)
        assertNull(parsed.cameraFocusDistanceDiopters)
    }
}
