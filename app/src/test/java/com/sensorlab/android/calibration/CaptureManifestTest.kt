package com.sensorlab.android.calibration

import com.sensorlab.android.core.util.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * capture_manifest.json 编码与 imu.csv / gnss.csv 行格式单测。
 * 逐字段核对 CALIBRATION_FORMAT.md 第 1 节（冻结契约），并验证不可用字段写 null/空而不是占位数值。
 */
class CaptureManifestTest {

    private val sampleEntry = CaptureImageEntry(
        index = 1,
        file = "images/IMG_0001.png",
        cameraId = "0",
        pairId = null,
        widthPx = 4096,
        heightPx = 3072,
        sensorTimestampNs = 123456789012L,
        capturedElapsedRealtimeNs = 98765432100L,
        capturedUtcMillis = 1764584400000L,
        exposureNs = 8000000L,
        iso = 100,
        focusMode = "MANUAL",
        focusDistanceDiopters = 10.0,
        zoomRatio = 1.0,
        imuSampleIndex = 42L,
        note = "manual_exposure_iso=true",
    )

    private fun sampleManifest(
        images: List<CaptureImageEntry> = listOf(sampleEntry),
        imuFile: String? = CalibDatasetLayout.IMU_FILE,
        gnssFile: String? = CalibDatasetLayout.GNSS_FILE,
        gnssHasFix: Boolean = true,
    ): CaptureManifest = CaptureManifest(
        datasetId = "DS_20261201_173000",
        createdUtcMillis = 1764584400000L,
        createdUtcIso = "2026-12-01T09:00:00Z",
        device = CaptureDeviceInfo("ExampleVendor", "DemoPhone", 36),
        board = CaptureBoardSpec(9, 6, 25.0, "内角点 9x6（棋盘格列/行内角点数）"),
        cameraIds = listOf("0"),
        cameras = mapOf("0" to CaptureCameraInfo("0", "back", 4096, 3072, 90)),
        pairing = CapturePairing("single_camera", "single_camera=单相机采集", emptyList()),
        images = images,
        imuFile = imuFile,
        imuHeader = CaptureManifestCodec.IMU_HEADER,
        gnssFile = gnssFile,
        gnssHasFix = gnssHasFix,
        notes = listOf("单相机模式", "全分辨率 YUV_420_888 → 8-bit RGB 无损 PNG"),
    )

    // ---------------------------------------------------------------------------------------------
    // CSV 表头 / 行（冻结契约）
    // ---------------------------------------------------------------------------------------------

    @Test
    fun imuCsvHeaderMatchesContract() {
        assertEquals(
            "timestamp_ns,gyro_x,gyro_y,gyro_z,accel_x,accel_y,accel_z",
            ImuCsvCodec.headerLine(),
        )
        assertEquals(
            listOf("timestamp_ns", "gyro_x", "gyro_y", "gyro_z", "accel_x", "accel_y", "accel_z"),
            CaptureManifestCodec.IMU_HEADER,
        )
    }

    @Test
    fun gnssCsvHeaderMatchesContract() {
        assertEquals(
            "utc_millis,lat_deg,lon_deg,alt_m,accuracy_m,speed_mps,bearing_deg",
            GnssCsvCodec.headerLine(),
        )
        assertEquals(
            listOf("utc_millis", "lat_deg", "lon_deg", "alt_m", "accuracy_m", "speed_mps", "bearing_deg"),
            CaptureManifestCodec.GNSS_HEADER,
        )
    }

    @Test
    fun imuRowWritesBothSensorTriples() {
        val row = ImuCsvCodec.row(ImuCsvRow(123L, listOf(0.5, -1.0, 2.0), listOf(9.8, 0.1, -0.2)))
        assertEquals("123,0.5,-1.0,2.0,9.8,0.1,-0.2", row)
    }

    @Test
    fun imuRowLeavesMissingGroupEmpty() {
        val accelOnly = ImuCsvCodec.row(ImuCsvRow(123L, null, listOf(9.8, 0.1, -0.2)))
        assertEquals("123,,,,9.8,0.1,-0.2", accelOnly)
        val gyroOnly = ImuCsvCodec.row(ImuCsvRow(123L, listOf(0.5, -1.0, 2.0), null))
        assertEquals("123,0.5,-1.0,2.0,,,", gyroOnly)
    }

    @Test
    fun imuRowsMustBeStrictlyAscending() {
        assertTrue(ImuCsvCodec.isAscending(listOf(ImuCsvRow(1, null, null), ImuCsvRow(2, null, null), ImuCsvRow(3, null, null))))
        assertFalse(ImuCsvCodec.isAscending(listOf(ImuCsvRow(1, null, null), ImuCsvRow(1, null, null))))
        assertFalse(ImuCsvCodec.isAscending(listOf(ImuCsvRow(2, null, null), ImuCsvRow(1, null, null))))
    }

    @Test
    fun gnssRowWritesKnownFieldsAndBlanksUnknown() {
        val row = GnssCsvRow(
            utcMillis = 1764584400000L,
            latDeg = 39.95,
            lonDeg = 116.30,
            altM = null,
            accuracyM = 5.0,
            speedMps = null,
            bearingDeg = null,
        )
        assertEquals("1764584400000,39.95,116.3,,5.0,,", GnssCsvCodec.row(row))
    }

    @Test
    fun imageRelPathIsPosixZeroPadded() {
        assertEquals("images/IMG_0001.png", CalibDatasetLayout.imageRelPath(1))
        assertEquals("images/IMG_0042.png", CalibDatasetLayout.imageRelPath(42))
    }

    // ---------------------------------------------------------------------------------------------
    // capture_manifest.json 字段
    // ---------------------------------------------------------------------------------------------

    private fun encoded(manifest: CaptureManifest): JsonValue = CaptureManifestCodec.encode(manifest)

    @Test
    fun manifestTopLevelFieldsMatchContract() {
        val json = encoded(sampleManifest())
        assertEquals("sensorlab.calib_capture/v1", json["schema"]?.asStringOrNull())
        assertEquals("DS_20261201_173000", json["dataset_id"]?.asStringOrNull())
        assertEquals(1764584400000L, json["created_utc_millis"]?.asLongOrNull())
        assertEquals("2026-12-01T09:00:00Z", json["created_utc_iso"]?.asStringOrNull())
        assertEquals(1, json["camera_ids"]?.asArrayOrNull()?.size)
        assertEquals("0", json["camera_ids"]?.get(0)?.asStringOrNull())
        assertEquals(2, json["notes"]?.asArrayOrNull()?.size)
    }

    @Test
    fun manifestDeviceBoardAndCameraFieldsMatchContract() {
        val json = encoded(sampleManifest())
        val device = json["device"]
        assertEquals("ExampleVendor", device?.get("manufacturer")?.asStringOrNull())
        assertEquals("DemoPhone", device?.get("model")?.asStringOrNull())
        assertEquals(36, device?.get("android_sdk")?.asLongOrNull()?.toInt())
        val board = json["board"]
        assertEquals(9, board?.get("cols")?.asLongOrNull()?.toInt())
        assertEquals(6, board?.get("rows")?.asLongOrNull()?.toInt())
        assertEquals(25.0, board?.get("square_size_mm")?.asDoubleOrNull() ?: 0.0, 1e-12)
        assertNotNull(board?.get("note")?.asStringOrNull())
        val camera = json["cameras"]?.get("0")
        assertEquals("back", camera?.get("lens_facing")?.asStringOrNull())
        val activeArray = camera?.get("active_array")?.asArrayOrNull()
        assertEquals(2, activeArray?.size)
        assertEquals(4096, activeArray?.get(0)?.asLongOrNull()?.toInt())
        assertEquals(3072, activeArray?.get(1)?.asLongOrNull()?.toInt())
        assertEquals(90, camera?.get("sensor_orientation_deg")?.asLongOrNull()?.toInt())
        val pairing = json["pairing"]
        assertEquals("single_camera", pairing?.get("mode")?.asStringOrNull())
        assertEquals(0, pairing?.get("pairs")?.asArrayOrNull()?.size)
    }

    @Test
    fun manifestImageEntryFieldsMatchContract() {
        val json = encoded(sampleManifest())
        val image = json["images"]?.get(0)
        assertNotNull(image)
        assertEquals(1, image?.get("index")?.asLongOrNull()?.toInt())
        assertEquals("images/IMG_0001.png", image?.get("file")?.asStringOrNull())
        assertEquals("0", image?.get("camera_id")?.asStringOrNull())
        assertNull(image?.get("pair_id")?.asDoubleOrNull())
        assertEquals(4096, image?.get("width_px")?.asLongOrNull()?.toInt())
        assertEquals(3072, image?.get("height_px")?.asLongOrNull()?.toInt())
        assertEquals(123456789012L, image?.get("sensor_timestamp_ns")?.asLongOrNull())
        assertEquals(98765432100L, image?.get("captured_elapsed_realtime_ns")?.asLongOrNull())
        assertEquals(1764584400000L, image?.get("captured_utc_millis")?.asLongOrNull())
        assertEquals(8000000L, image?.get("exposure_ns")?.asLongOrNull())
        assertEquals(100, image?.get("iso")?.asLongOrNull()?.toInt())
        assertEquals("MANUAL", image?.get("focus_mode")?.asStringOrNull())
        assertEquals(10.0, image?.get("focus_distance_diopters")?.asDoubleOrNull() ?: 0.0, 1e-12)
        assertEquals(1.0, image?.get("zoom_ratio")?.asDoubleOrNull() ?: 0.0, 1e-12)
        assertEquals(42L, image?.get("imu_sample_index")?.asLongOrNull())
        assertEquals("manual_exposure_iso=true", image?.get("note")?.asStringOrNull())
    }

    @Test
    fun unavailableImageFieldsAreNullNotPlaceholder() {
        val emptyEntry = sampleEntry.copy(
            pairId = null,
            sensorTimestampNs = null,
            capturedElapsedRealtimeNs = null,
            exposureNs = null,
            iso = null,
            focusMode = "UNKNOWN",
            focusDistanceDiopters = null,
            zoomRatio = null,
            imuSampleIndex = null,
        )
        val json = encoded(sampleManifest(images = listOf(emptyEntry)))
        val image = json["images"]?.get(0)
        assertTrue(image?.get("pair_id") is JsonValue.Null)
        assertTrue(image?.get("sensor_timestamp_ns") is JsonValue.Null)
        assertTrue(image?.get("exposure_ns") is JsonValue.Null)
        assertTrue(image?.get("iso") is JsonValue.Null)
        assertTrue(image?.get("focus_distance_diopters") is JsonValue.Null)
        assertTrue(image?.get("zoom_ratio") is JsonValue.Null)
        assertTrue(image?.get("imu_sample_index") is JsonValue.Null)
        assertEquals("UNKNOWN", image?.get("focus_mode")?.asStringOrNull())
    }

    @Test
    fun imuAndGnssSectionsReflectAvailability() {
        val withSensors = encoded(sampleManifest())
        assertEquals("imu.csv", withSensors["imu"]?.get("file")?.asStringOrNull())
        assertEquals(7, withSensors["imu"]?.get("header")?.asArrayOrNull()?.size)
        assertEquals("gnss.csv", withSensors["gnss"]?.get("file")?.asStringOrNull())
        assertEquals(true, withSensors["gnss"]?.get("has_fix")?.asBooleanOrNull())

        val without = encoded(sampleManifest(imuFile = null, gnssFile = null, gnssHasFix = false))
        assertTrue(without["imu"]?.get("file") is JsonValue.Null)
        assertTrue(without["gnss"]?.get("file") is JsonValue.Null)
        assertEquals(false, without["gnss"]?.get("has_fix")?.asBooleanOrNull())
    }

    @Test
    fun manifestPrettyJsonReparses() {
        val text = CaptureManifestCodec.toJsonString(sampleManifest(), pretty = true)
        assertTrue(text.contains("\n"))
        val reparsed = JsonValue.parse(text)
        assertEquals("sensorlab.calib_capture/v1", reparsed["schema"]?.asStringOrNull())
        assertEquals("DS_20261201_173000", reparsed["dataset_id"]?.asStringOrNull())
        assertEquals(1, reparsed["images"]?.asArrayOrNull()?.size)
    }
}
