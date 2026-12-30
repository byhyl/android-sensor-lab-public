package com.sensorlab.android.calibration

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.core.util.Logx
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 标定数据的 App 私有目录布局（无需存储权限，不上传、不联网）：
 *
 *   <external-files>/calibration/
 *     <datasetId>/                  App 采集生成的数据集（CALIBRATION_FORMAT 第 1 节）
 *       capture_manifest.json
 *       images/IMG_0001.png ...
 *       imu.csv
 *       gnss.csv
 *     imports/                     通过 SAF 导入的 calibration.json 副本
 *       calibration_<utc>.json
 *     user_lever_arm.json          用户手工录入的杆臂（USER_MEASURED，不参与自动计算）
 */
object CalibStorage {

    private const val TAG = "CalibStorage"
    const val ROOT_DIR = "calibration"
    const val IMPORTS_DIR = "imports"
    const val DATASET_MANIFEST = "capture_manifest.json"
    const val USER_LEVER_ARM_FILE = "user_lever_arm.json"

    /** 采集数据集根目录（<external-files>/calibration）。 */
    fun rootDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, ROOT_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun importsDir(context: Context): File {
        val dir = File(rootDir(context), IMPORTS_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 与契约示例一致的 UTC 数据集 ID：DS_yyyyMMdd_HHmmss；撞名时追加 _2、_3。 */
    fun newDatasetId(context: Context, utcMillis: Long = System.currentTimeMillis()): String {
        val format = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        val base = "DS_" + format.format(Date(utcMillis))
        var candidate = base
        var suffix = 2
        while (File(rootDir(context), candidate).exists()) {
            candidate = base + "_" + suffix
            suffix += 1
        }
        return candidate
    }

    /** 创建 <root>/<datasetId>/images；失败返回 null（具体原因由调用方记录）。 */
    fun createDatasetDir(context: Context, datasetId: String): File? {
        val dir = File(rootDir(context), datasetId)
        if (!dir.exists() && !dir.mkdirs()) return null
        val images = File(dir, CalibDatasetLayout.IMAGES_DIR)
        if (!images.exists() && !images.mkdirs()) return null
        return dir
    }

    /** 列出可用数据集（仅含 capture_manifest.json 的目录），按名称倒序。 */
    fun listDatasetDirs(context: Context): List<File> {
        val root = rootDir(context)
        return root.listFiles()
            ?.filter { it.isDirectory && it.name != IMPORTS_DIR }
            ?.filter { File(it, DATASET_MANIFEST).isFile }
            ?.sortedByDescending { it.name }
            ?: emptyList()
    }

    /** 按 dataset_id 精确查找数据集目录；不存在返回 null。 */
    fun datasetDir(context: Context, datasetId: String?): File? {
        if (datasetId.isNullOrBlank()) return null
        val root = rootDir(context)
        val dir = File(root, datasetId)
        return if (dir.isDirectory) dir else null
    }

    /**
     * 把数据集内相对路径解析为真实文件，并做路径穿越保护。
     * 返回 null 表示文件不存在或路径非法（UI 必须降级提示，不得猜测路径）。
     */
    fun resolveDatasetFile(datasetDir: File?, relPath: String): File? {
        if (datasetDir == null || relPath.isBlank()) return null
        val normalized = relPath.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.matches(Regex("^[A-Za-z]:.*"))) return null
        if (normalized.split('/').any { it == ".." }) return null
        return try {
            val root = datasetDir.canonicalFile
            val file = File(root, normalized).canonicalFile
            if (file.path != root.path && !file.path.startsWith(root.path + File.separator)) return null
            if (!file.isFile) null else file
        } catch (t: Throwable) {
            Logx.w(TAG, "resolveDatasetFile failed for $relPath", t)
            null
        }
    }
}

/** 导入结果：要么成功（含保存的本地副本），要么中文错误列表。 */
sealed class CalibImportOutcome {
    data class Loaded(
        val fileName: String,
        val calibration: CalibrationImport,
        val savedFile: File?,
    ) : CalibImportOutcome()

    data class Rejected(
        val fileName: String?,
        val errors: List<String>,
    ) : CalibImportOutcome()
}

/**
 * calibration.json 导入（SAF）+ 数据集图像解析 + 用户手工杆臂持久化。
 *
 * 所有方法都可能做文件 IO，必须在后台线程（Dispatchers.IO）调用；本类不访问网络。
 */
class CalibImportStore(context: Context) {

    private val appContext: Context = context.applicationContext

    companion object {
        private const val TAG = "CalibImportStore"
        private const val MAX_IMPORT_BYTES = 32L * 1024 * 1024
        private const val MAX_IMPORT_FILES = 20
        private const val DISPLAY_MAX_DIM = 2048
    }

    // ---------------------------------------------------------------------------------------------
    // calibration.json 导入
    // ---------------------------------------------------------------------------------------------

    /**
     * 从 SAF Uri 读取 calibration.json：解析校验通过后才复制到 App 私有目录（避免脏文件堆积）。
     */
    fun importFromUri(uri: Uri): CalibImportOutcome {
        val text = try {
            readText(uri)
        } catch (t: Throwable) {
            return CalibImportOutcome.Rejected(
                fileName = uri.lastPathSegment,
                errors = listOf("读取所选文件失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"),
            )
        }
        return when (val result = CalibJsonCodec.parse(text)) {
            is CalibJsonCodec.Result.Failure -> CalibImportOutcome.Rejected(
                fileName = displayName(uri),
                errors = result.errors,
            )
            is CalibJsonCodec.Result.Success -> {
                val stamp = System.currentTimeMillis()
                val name = String.format(Locale.ROOT, "calibration_%d.json", stamp)
                val target = File(CalibStorage.importsDir(appContext), name)
                try {
                    SessionStorage.writeText(target, text)
                    pruneOldImports()
                    CalibImportOutcome.Loaded(name, result.calibration, target)
                } catch (t: Throwable) {
                    // 保存失败不影响本次展示：savedFile = null，并在 UI 中提示"未持久化"。
                    Logx.w(TAG, "保存导入副本失败", t)
                    CalibImportOutcome.Loaded(name, result.calibration, null)
                }
            }
        }
    }

    /** 已导入的 calibration.json 副本，按时间倒序（最多 [MAX_IMPORT_FILES] 个）。 */
    fun listImportedFiles(): List<File> = CalibStorage.importsDir(appContext)
        .listFiles()
        ?.filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
        ?.sortedByDescending { it.name }
        ?: emptyList()

    /** 重新加载某个已导入副本。 */
    fun loadFile(file: File): CalibImportOutcome {
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            return CalibImportOutcome.Rejected(file.name, listOf("读取本地副本失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"))
        }
        return when (val result = CalibJsonCodec.parse(text)) {
            is CalibJsonCodec.Result.Failure -> CalibImportOutcome.Rejected(file.name, result.errors)
            is CalibJsonCodec.Result.Success -> CalibImportOutcome.Loaded(file.name, result.calibration, file)
        }
    }

    private fun readText(uri: Uri): String {
        val output = java.io.ByteArrayOutputStream()
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法打开所选文件（openInputStream 返回 null）。")
        input.use { stream ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_IMPORT_BYTES) throw IllegalArgumentException("文件过大（超过 ${MAX_IMPORT_BYTES / 1024 / 1024} MB），不像是标定 JSON。")
                output.write(buffer, 0, read)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun displayName(uri: Uri): String? = try {
        appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        } ?: uri.lastPathSegment
    } catch (t: Throwable) {
        uri.lastPathSegment
    }

    private fun pruneOldImports() {
        try {
            val files = listImportedFiles()
            if (files.size <= MAX_IMPORT_FILES) return
            for (old in files.drop(MAX_IMPORT_FILES)) old.delete()
        } catch (t: Throwable) {
            Logx.w(TAG, "清理旧导入副本失败", t)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 数据集图像
    // ---------------------------------------------------------------------------------------------

    /** 按 calibration.json 的 source_dataset 查找 App 内数据集目录；找不到返回 null（UI 需降级提示）。 */
    fun datasetDirFor(calibration: CalibrationImport): File? = CalibStorage.datasetDir(appContext, calibration.sourceDataset)

    fun listDatasetDirs(): List<File> = CalibStorage.listDatasetDirs(appContext)

    /** 解析数据集图像文件；找不到返回 null。 */
    fun resolveImage(datasetDir: File?, relPath: String): File? = CalibStorage.resolveDatasetFile(datasetDir, relPath)

    fun decodeImageFile(file: File): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, DISPLAY_MAX_DIM)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        }
    } catch (t: Throwable) {
        Logx.w(TAG, "decodeImageFile failed", t)
        null
    }

    /** 手动选择图像（SAF）的降级路径；解码失败返回 null。 */
    fun decodeImageUri(uri: Uri): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        appContext.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, DISPLAY_MAX_DIM)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }
        }
    } catch (t: Throwable) {
        Logx.w(TAG, "decodeImageUri failed", t)
        null
    }

    private fun sampleSizeFor(width: Int, height: Int, maxDimension: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= maxDimension || height / (sample * 2) >= maxDimension) {
            sample *= 2
        }
        return sample
    }

    // ---------------------------------------------------------------------------------------------
    // 用户手工录入杆臂（USER_MEASURED，不参与任何自动化计算）
    // ---------------------------------------------------------------------------------------------

    /** 保存用户手工录入的杆臂（米）。返回 null 表示成功，否则为中文错误。 */
    fun saveManualLeverArm(valueMeters: List<Double>): String? {
        if (valueMeters.size != 3 || valueMeters.any { !it.isFinite() }) {
            return "杆臂必须为 3 个有限数值（单位：米）。"
        }
        val json = JsonValue.obj(
            "schema" to JsonValue.of("sensorlab.user_lever_arm/v1"),
            "source" to JsonValue.of("USER_MEASURED"),
            "value_m" to JsonValue.arr(valueMeters.map { JsonValue.of(it) }),
            "saved_utc_millis" to JsonValue.of(System.currentTimeMillis()),
            "note" to JsonValue.of("用户手工录入（钢尺/全站仪等物理测量）；不参与自动计算，不属于 calibration.json。"),
        )
        return try {
            SessionStorage.writeText(File(CalibStorage.rootDir(appContext), CalibStorage.USER_LEVER_ARM_FILE), json.toJsonString(true))
            null
        } catch (t: Throwable) {
            Logx.w(TAG, "保存手工杆臂失败", t)
            "保存手工杆臂失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"
        }
    }

    /** 读取手工杆臂；不存在或格式非法返回 null。 */
    fun loadManualLeverArm(): List<Double>? {
        val file = File(CalibStorage.rootDir(appContext), CalibStorage.USER_LEVER_ARM_FILE)
        if (!file.isFile) return null
        return try {
            val root = JsonValue.parse(file.readText(Charsets.UTF_8))
            if (root["schema"]?.asStringOrNull() != "sensorlab.user_lever_arm/v1") return null
            if (root["source"]?.asStringOrNull() != "USER_MEASURED") return null
            val values = root["value_m"]?.asArrayOrNull()?.mapNotNull { it.asDoubleOrNull() } ?: return null
            if (values.size != 3 || values.any { !it.isFinite() }) null else values
        } catch (t: Throwable) {
            Logx.w(TAG, "读取手工杆臂失败", t)
            null
        }
    }

    fun clearManualLeverArm() {
        try {
            File(CalibStorage.rootDir(appContext), CalibStorage.USER_LEVER_ARM_FILE).delete()
        } catch (t: Throwable) {
            Logx.w(TAG, "删除手工杆臂失败", t)
        }
    }
}
