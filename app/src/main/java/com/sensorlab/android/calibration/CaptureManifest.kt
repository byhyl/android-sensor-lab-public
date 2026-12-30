package com.sensorlab.android.calibration

import com.sensorlab.android.core.util.Csv
import com.sensorlab.android.core.util.JsonValue
import java.util.Locale

/**
 * 标定采集数据集写入格式（纯 Kotlin，无 android.* 依赖，可 JVM 单测）。
 *
 * 严格遵循 CALIBRATION_FORMAT.md 第 1 节（冻结）：
 *  - capture_manifest.json（schema = sensorlab.calib_capture/v1）
 *  - images/IMG_0001.png 全分辨率无损 PNG（8-bit RGB）
 *  - imu.csv（固定 7 列表头）
 *  - gnss.csv（固定 7 列表头）
 *
 * 所有"不可用"必须显式写 null/空，不允许用占位数值冒充真实测量。
 */

const val CALIB_CAPTURE_SCHEMA: String = "sensorlab.calib_capture/v1"

/** 数据集内相对路径常量（POSIX 风格）。 */
object CalibDatasetLayout {
    const val IMAGES_DIR = "images"
    const val IMU_FILE = "imu.csv"
    const val GNSS_FILE = "gnss.csv"
    const val MANIFEST_FILE = "capture_manifest.json"

    /** IMG_0001.png 起，1 基序号，方便与 manifest images[].index 对应。 */
    fun imageRelPath(index: Int): String = String.format(Locale.ROOT, "images/IMG_%04d.png", index)
}

/** 设备信息（采集侧记录 Build.*，不带任何推断）。 */
data class CaptureDeviceInfo(
    val manufacturer: String,
    val model: String,
    val androidSdk: Int,
)

/** 棋盘规格 + 说明；note 原样写入 manifest，供 PC 端人工核对。 */
data class CaptureBoardSpec(
    val cols: Int,
    val rows: Int,
    val squareSizeMm: Double,
    val note: String,
)

/** 参与本次数据集的相机信息（Camera2 运行时读取）。 */
data class CaptureCameraInfo(
    val cameraId: String,
    val lensFacing: String,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val sensorOrientationDeg: Int,
)

/** pairing.pairs 元素：同一时刻/同一静止场景下各相机的图像文件。 */
data class CapturePair(
    val id: Int,
    val images: Map<String, String>,
)

/** 采集配对模式；App 当前只实现 single_camera（见报告"诚实边界"）。 */
data class CapturePairing(
    val mode: String,
    val note: String,
    val pairs: List<CapturePair>,
)

/** 单帧图像记录，字段与 capture_manifest.json images[] 一致。 */
data class CaptureImageEntry(
    val index: Int,
    val file: String,
    val cameraId: String,
    val pairId: Int?,
    val widthPx: Int,
    val heightPx: Int,
    val sensorTimestampNs: Long?,
    val capturedElapsedRealtimeNs: Long?,
    val capturedUtcMillis: Long,
    val exposureNs: Long?,
    val iso: Int?,
    val focusMode: String,
    val focusDistanceDiopters: Double?,
    val zoomRatio: Double?,
    val imuSampleIndex: Long?,
    val note: String,
)

/** capture_manifest.json 完整模型。 */
data class CaptureManifest(
    val datasetId: String,
    val createdUtcMillis: Long,
    val createdUtcIso: String,
    val device: CaptureDeviceInfo,
    val board: CaptureBoardSpec,
    val cameraIds: List<String>,
    val cameras: Map<String, CaptureCameraInfo>,
    val pairing: CapturePairing,
    val images: List<CaptureImageEntry>,
    /** null 表示本次采集没有 IMU 数据（无文件）。 */
    val imuFile: String?,
    val imuHeader: List<String>,
    val gnssFile: String?,
    val gnssHasFix: Boolean,
    val notes: List<String>,
)

/** capture_manifest.json 编码。 */
object CaptureManifestCodec {

    /** 固定 IMU CSV 表头（契约冻结）。 */
    val IMU_HEADER: List<String> = listOf("timestamp_ns", "gyro_x", "gyro_y", "gyro_z", "accel_x", "accel_y", "accel_z")

    /** 固定 GNSS CSV 表头（契约冻结）。 */
    val GNSS_HEADER: List<String> = listOf("utc_millis", "lat_deg", "lon_deg", "alt_m", "accuracy_m", "speed_mps", "bearing_deg")

    fun encode(manifest: CaptureManifest): JsonValue {
        // 显式构造 Map<String, JsonValue>，避免 Map<String, JsonValue.Obj> 的方差问题。
        val cameraObjects = LinkedHashMap<String, JsonValue>()
        for ((id, camera) in manifest.cameras) {
            cameraObjects[id] = JsonValue.obj(
                "lens_facing" to JsonValue.of(camera.lensFacing),
                "active_array" to JsonValue.arr(
                    listOf(JsonValue.of(camera.activeArrayWidth), JsonValue.of(camera.activeArrayHeight))
                ),
                "sensor_orientation_deg" to JsonValue.of(camera.sensorOrientationDeg),
            )
        }
        val pairObjects = manifest.pairing.pairs.map { pair ->
            val imageObjects = LinkedHashMap<String, JsonValue>()
            for ((cameraId, file) in pair.images) {
                imageObjects[cameraId] = JsonValue.of(file)
            }
            JsonValue.obj(
                "id" to JsonValue.of(pair.id),
                "images" to JsonValue.obj(imageObjects),
            )
        }
        return JsonValue.obj(
            "schema" to JsonValue.of(CALIB_CAPTURE_SCHEMA),
            "dataset_id" to JsonValue.of(manifest.datasetId),
            "created_utc_millis" to JsonValue.of(manifest.createdUtcMillis),
            "created_utc_iso" to JsonValue.of(manifest.createdUtcIso),
            "device" to JsonValue.obj(
                "manufacturer" to JsonValue.of(manifest.device.manufacturer),
                "model" to JsonValue.of(manifest.device.model),
                "android_sdk" to JsonValue.of(manifest.device.androidSdk),
            ),
            "board" to JsonValue.obj(
                "cols" to JsonValue.of(manifest.board.cols),
                "rows" to JsonValue.of(manifest.board.rows),
                "square_size_mm" to JsonValue.of(manifest.board.squareSizeMm),
                "note" to JsonValue.of(manifest.board.note),
            ),
            "camera_ids" to JsonValue.arrOfStrings(manifest.cameraIds),
            "cameras" to JsonValue.obj(cameraObjects),
            "pairing" to JsonValue.obj(
                "mode" to JsonValue.of(manifest.pairing.mode),
                "note" to JsonValue.of(manifest.pairing.note),
                "pairs" to JsonValue.arr(pairObjects),
            ),
            "images" to JsonValue.arr(manifest.images.map { encodeImage(it) }),
            "imu" to JsonValue.obj(
                "file" to JsonValue.of(manifest.imuFile),
                "header" to JsonValue.arrOfStrings(manifest.imuHeader),
            ),
            "gnss" to JsonValue.obj(
                "file" to JsonValue.of(manifest.gnssFile),
                "has_fix" to JsonValue.of(manifest.gnssHasFix),
            ),
            "notes" to JsonValue.arrOfStrings(manifest.notes),
        )
    }

    fun toJsonString(manifest: CaptureManifest, pretty: Boolean = true): String = encode(manifest).toJsonString(pretty)

    private fun encodeImage(entry: CaptureImageEntry): JsonValue = JsonValue.obj(
        "index" to JsonValue.of(entry.index),
        "file" to JsonValue.of(entry.file),
        "camera_id" to JsonValue.of(entry.cameraId),
        "pair_id" to (entry.pairId?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "width_px" to JsonValue.of(entry.widthPx),
        "height_px" to JsonValue.of(entry.heightPx),
        "sensor_timestamp_ns" to (entry.sensorTimestampNs?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "captured_elapsed_realtime_ns" to (entry.capturedElapsedRealtimeNs?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "captured_utc_millis" to JsonValue.of(entry.capturedUtcMillis),
        "exposure_ns" to (entry.exposureNs?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "iso" to (entry.iso?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "focus_mode" to JsonValue.of(entry.focusMode),
        "focus_distance_diopters" to (entry.focusDistanceDiopters?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "zoom_ratio" to (entry.zoomRatio?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "imu_sample_index" to (entry.imuSampleIndex?.let { JsonValue.of(it) } ?: JsonValue.Null),
        "note" to JsonValue.of(entry.note),
    )
}

/**
 * imu.csv 一行。
 *
 * 契约表头把陀螺仪与加速度计合并在同一行：App 采集在**陀螺仪事件时间戳**上合并，
 * 加速度列取最近一次加速度计样本（零阶保持）。该合并规则会写进 manifest notes，
 * 原始双传感器独立时间戳未保存（见报告诚实边界）。缺失的一组写空字段。
 */
data class ImuCsvRow(
    val timestampNanos: Long,
    val gyro: List<Double>?,
    val accel: List<Double>?,
)

object ImuCsvCodec {
    fun headerLine(): String = Csv.header(*CaptureManifestCodec.IMU_HEADER.toTypedArray())

    fun row(sample: ImuCsvRow): String {
        val gyro = sample.gyro
        val accel = sample.accel
        require(gyro == null || gyro.size == 3) { "gyro 必须有 3 个分量" }
        require(accel == null || accel.size == 3) { "accel 必须有 3 个分量" }
        val fields = ArrayList<String>(7)
        fields.add(sample.timestampNanos.toString())
        for (i in 0 until 3) fields.add(Csv.doubleOrEmpty(gyro?.get(i)))
        for (i in 0 until 3) fields.add(Csv.doubleOrEmpty(accel?.get(i)))
        return Csv.row(fields)
    }

    /** 是否在时间戳上严格升序（供采集侧与单测校验）。 */
    fun isAscending(rows: List<ImuCsvRow>): Boolean {
        for (i in 1 until rows.size) {
            if (rows[i].timestampNanos <= rows[i - 1].timestampNanos) return false
        }
        return true
    }
}

/** gnss.csv 一行；未知字段按契约留空（null）。 */
data class GnssCsvRow(
    val utcMillis: Long,
    val latDeg: Double?,
    val lonDeg: Double?,
    val altM: Double?,
    val accuracyM: Double?,
    val speedMps: Double?,
    val bearingDeg: Double?,
)

object GnssCsvCodec {
    fun headerLine(): String = Csv.header(*CaptureManifestCodec.GNSS_HEADER.toTypedArray())

    fun row(sample: GnssCsvRow): String = Csv.row(
        listOf(
            sample.utcMillis.toString(),
            Csv.doubleOrEmpty(sample.latDeg),
            Csv.doubleOrEmpty(sample.lonDeg),
            Csv.doubleOrEmpty(sample.altM),
            Csv.doubleOrEmpty(sample.accuracyM),
            Csv.doubleOrEmpty(sample.speedMps),
            Csv.doubleOrEmpty(sample.bearingDeg),
        )
    )
}
