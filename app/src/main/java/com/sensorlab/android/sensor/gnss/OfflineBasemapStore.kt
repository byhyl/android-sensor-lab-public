package com.sensorlab.android.sensor.gnss

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.core.util.Logx
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Phase 2 — 离线底图包（sensorlab.basemap/v1）的本地存储与 SAF 导入（owner: GNSS 模块）。
 *
 * 工作方式（**不联网、不申请任何权限**）：
 *  1. 用户在系统文件选择器（ACTION_OPEN_DOCUMENT）里选择 zip；
 *  2. 复制到 cacheDir 临时文件后用 [ZipFile] 只读取清单里列出的条目（避免解压未引用条目 / zip 炸弹）；
 *  3. 校验 schema、文件名、PNG 文件头与可解码性、体积/像素上限；
 *  4. 原子式写入 filesDir/basemaps/<id>/（先写 .staging_*，再 rename），失败清理临时目录；
 *  5. 列表 / 选择 / 删除都只操作 App 私有目录，原始 zip 与用户文件不被修改。
 *
 * 所有对外方法的失败都返回**用户可读的中文原因**；I/O 在调用线程执行，UI 需放到
 * Dispatchers.IO 调用（见 [com.sensorlab.android.ui.gnss.LocalMapTab]）。
 */
class OfflineBasemapStore(context: Context) {

    companion object {
        private const val TAG = "OfflineBasemapStore"

        /** App 私有目录下的底图根目录名（filesDir/basemaps）。 */
        const val ROOT_DIR_NAME: String = "basemaps"

        /** 每个底图包目录内的导入元数据文件名（记录 label / 导入时间 / 来源）。 */
        const val IMPORT_META_FILE: String = "import_meta.json"

        /** 导入元数据 schema（本 App 内部格式，非冻结契约）。 */
        const val IMPORT_META_SCHEMA: String = "sensorlab.import/v1"

        /** zip 压缩包体积上限（256 MiB）。 */
        const val MAX_ARCHIVE_BYTES: Long = 256L * 1024L * 1024L

        /** 单个 PNG 瓦片体积上限（32 MiB）。 */
        const val MAX_TILE_BYTES: Long = 32L * 1024L * 1024L

        /** 全部瓦片体积上限（128 MiB）。 */
        const val MAX_TOTAL_TILE_BYTES: Long = 128L * 1024L * 1024L

        /** 单个瓦片像素上限（约 4096×8192），防止超大 PNG 解码 OOM。 */
        const val MAX_TILE_PIXELS: Long = 33_554_432L

        private const val PREFS_NAME = "lab_offline_basemaps"
        private const val PREF_SELECTED_ID = "selected_id"
        private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    }

    /** 列表项：底图 + 派生统计 + 可读告警（如部分瓦片缺失）。 */
    data class BasemapEntry(
        val basemap: OfflineBasemap,
        val tileCount: Int,
        val totalBytes: Long,
        val noteZh: String?,
    )

    /** 导入结果：成功带落盘后的底图与统计；失败带中文原因。 */
    sealed class ImportResult {
        data class Success(
            val basemap: OfflineBasemap,
            val tileCount: Int,
            val totalBytes: Long,
        ) : ImportResult()

        data class Failure(val messageZh: String) : ImportResult()
    }

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val rootDir: File
        get() = File(appContext.filesDir, ROOT_DIR_NAME)

    // =========================================================================================
    // 列表 / 选择
    // =========================================================================================

    /**
     * 扫描私有目录中的底图包（按导入时间倒序）。
     *
     * 清单损坏 / 非法目录名 / 无有效瓦片的包会被跳过；部分瓦片缺失时保留可用瓦片并给出中文告警，
     * 不伪造缺失文件。
     */
    fun list(): List<BasemapEntry> {
        val root = rootDir
        if (!root.isDirectory) return emptyList()
        val directories = root.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
            ?: return emptyList()
        val entries = ArrayList<BasemapEntry>(directories.size)
        for (directory in directories) {
            val id = directory.name
            if (!ID_PATTERN.matches(id)) continue
            val manifestFile = File(directory, BasemapManifest.MANIFEST_FILE)
            if (!manifestFile.isFile) continue
            val manifestText = try {
                manifestFile.readText()
            } catch (t: Throwable) {
                Logx.w(TAG, "读取底图清单失败：" + id, t)
                continue
            }
            val parsed = BasemapManifest.parse(manifestText)
            if (parsed !is BasemapManifest.Result.Ok) continue
            val meta = readMeta(directory)
            var totalBytes = 0L
            var missingTiles = 0
            val tiles = ArrayList<OfflineBasemapTile>(parsed.tiles.size)
            for (spec in parsed.tiles) {
                val tileFile = File(directory, spec.file)
                if (!tileFile.isFile) {
                    missingTiles++
                    continue
                }
                totalBytes += tileFile.length()
                tiles += OfflineBasemapTile(
                    filePath = tileFile.absolutePath,
                    westLonDeg = spec.westLonDeg,
                    southLatDeg = spec.southLatDeg,
                    eastLonDeg = spec.eastLonDeg,
                    northLatDeg = spec.northLatDeg,
                )
            }
            if (tiles.isEmpty()) continue
            entries += BasemapEntry(
                basemap = OfflineBasemap(
                    id = id,
                    label = meta?.label ?: parsed.label,
                    importedAtUtcMillis = meta?.importedAtUtcMillis ?: directory.lastModified(),
                    tiles = tiles,
                ),
                tileCount = tiles.size,
                totalBytes = totalBytes,
                noteZh = if (missingTiles > 0) {
                    "该底图包有 " + missingTiles + " 个瓦片文件缺失，已跳过缺失项（地图上会留下空洞）。"
                } else {
                    null
                },
            )
        }
        return entries.sortedByDescending { it.basemap.importedAtUtcMillis }
    }

    /** 当前选择的底图 id；未选择或记录已失效返回 null。 */
    fun selectedId(): String? {
        val stored = prefs.getString(PREF_SELECTED_ID, null) ?: return null
        if (stored.isBlank() || !ID_PATTERN.matches(stored)) return null
        return stored
    }

    /** 记住用户选择；[id] 为 null/非法时清除选择（"不显示底图"）。 */
    fun select(id: String?) {
        val editor = prefs.edit()
        if (id == null || id.isBlank() || !ID_PATTERN.matches(id)) {
            editor.remove(PREF_SELECTED_ID)
        } else {
            editor.putString(PREF_SELECTED_ID, id)
        }
        editor.apply()
    }

    // =========================================================================================
    // 导入（SAF zip）
    // =========================================================================================

    /**
     * 从 SAF 返回的 [uri] 导入一个底图 zip 包。
     *
     * 失败绝不留下半成品目录；成功返回落盘后的 [OfflineBasemap]（tiles 内为绝对路径）。
     * 该函数执行磁盘 I/O，必须在后台线程调用。
     */
    fun importFromUri(uri: Uri?): ImportResult {
        if (uri == null) {
            return ImportResult.Failure("未选择文件：请通过系统文件选择器选择底图 zip 包。")
        }
        val timestamp = System.currentTimeMillis()
        val tempZip = File(appContext.cacheDir, "basemap_import_" + timestamp + ".zip")
        val stagingDir = File(rootDir, ".staging_" + timestamp)
        var zipFile: ZipFile? = null
        var createdDir: File? = null
        var succeeded = false
        try {
            val copiedBytes = copyUriToFile(uri, tempZip)
            if (copiedBytes <= 0L) {
                return ImportResult.Failure("所选文件为空，无法导入。")
            }
            zipFile = try {
                ZipFile(tempZip)
            } catch (t: Throwable) {
                Logx.w(TAG, "所选文件不是有效 zip", t)
                return ImportResult.Failure("所选文件不是有效的 zip 压缩包（或文件已损坏）。")
            }

            val manifestRead = readManifestEntry(zipFile)
            if (manifestRead is ManifestRead.Failure) {
                return ImportResult.Failure(manifestRead.messageZh)
            }
            val manifestText = (manifestRead as ManifestRead.Success).text
            val parsed = BasemapManifest.parse(manifestText)
            if (parsed is BasemapManifest.Result.Failure) {
                return ImportResult.Failure(parsed.messageZh)
            }
            val manifest = parsed as BasemapManifest.Result.Ok

            var totalTileBytes = 0L
            val tilesToWrite = ArrayList<Pair<BasemapManifest.TileSpec, ByteArray>>(manifest.tiles.size)
            for (index in manifest.tiles.indices) {
                val spec = manifest.tiles[index]
                val entry = zipFile.getEntry(spec.file)
                if (entry == null || entry.isDirectory) {
                    return ImportResult.Failure(
                        "压缩包中缺少瓦片文件：" + spec.file + "（tiles[" + (index + 1) + "]）。",
                    )
                }
                if (entry.size > MAX_TILE_BYTES) {
                    return ImportResult.Failure("瓦片过大：" + spec.file + "（单个上限 32 MB）。")
                }
                val bytes = readEntryBytes(zipFile, entry, MAX_TILE_BYTES)
                    ?: return ImportResult.Failure("读取瓦片失败或超出大小上限：" + spec.file)
                totalTileBytes += bytes.size.toLong()
                if (totalTileBytes > MAX_TOTAL_TILE_BYTES) {
                    return ImportResult.Failure("瓦片总大小超出上限（128 MB）。")
                }
                if (!BasemapManifest.isPngHeader(bytes)) {
                    return ImportResult.Failure("瓦片不是 PNG 图片：" + spec.file)
                }
                val decodeError = validatePngDecodable(bytes, spec.file)
                if (decodeError != null) return ImportResult.Failure(decodeError)
                tilesToWrite += spec to bytes
            }

            val root = rootDir
            if (!root.isDirectory && !root.mkdirs()) {
                return ImportResult.Failure("无法创建 App 私有底图目录：存储可能不可用。")
            }
            stagingDir.deleteRecursively()
            if (!stagingDir.mkdirs()) {
                return ImportResult.Failure("无法创建底图临时目录：存储可能不可用。")
            }
            for (pair in tilesToWrite) {
                File(stagingDir, pair.first.file).writeBytes(pair.second)
            }
            File(stagingDir, BasemapManifest.MANIFEST_FILE).writeText(manifestText)

            val id = newId()
            val finalDir = File(root, id)
            if (!stagingDir.renameTo(finalDir)) {
                // rename 失败（跨卷/文件系统差异）时退化为复制后删除；失败由外层 catch 处理。
                stagingDir.copyRecursively(finalDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            createdDir = finalDir
            val importedAt = System.currentTimeMillis()
            writeMeta(
                directory = finalDir,
                label = manifest.label,
                importedAtUtcMillis = importedAt,
                tileCount = tilesToWrite.size,
                totalBytes = totalTileBytes,
                sourceFileName = sourceDisplayName(uri),
            )
            val tiles = manifest.tiles.map { spec ->
                OfflineBasemapTile(
                    filePath = File(finalDir, spec.file).absolutePath,
                    westLonDeg = spec.westLonDeg,
                    southLatDeg = spec.southLatDeg,
                    eastLonDeg = spec.eastLonDeg,
                    northLatDeg = spec.northLatDeg,
                )
            }
            Logx.i(TAG, "底图导入成功 id=" + id + " tiles=" + tiles.size + " bytes=" + totalTileBytes)
            succeeded = true
            return ImportResult.Success(
                basemap = OfflineBasemap(
                    id = id,
                    label = manifest.label,
                    importedAtUtcMillis = importedAt,
                    tiles = tiles,
                ),
                tileCount = tiles.size,
                totalBytes = totalTileBytes,
            )
        } catch (t: Throwable) {
            Logx.w(TAG, "底图导入失败", t)
            return ImportResult.Failure(
                when (t) {
                    is SecurityException -> "读取所选文件失败：访问权限可能已失效，请重新选择文件。"
                    is IOException -> "读写底图失败：" + (t.message ?: t.javaClass.simpleName)
                    else -> "导入底图失败：" + (t.message ?: t.javaClass.simpleName)
                },
            )
        } finally {
            try {
                zipFile?.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "关闭 zip 失败", t)
            }
            tempZip.delete()
            stagingDir.deleteRecursively()
            if (!succeeded) {
                // 失败时清理已 rename 的半成品目录，避免私有目录里留下不完整底图包。
                val partial = createdDir
                if (partial != null) {
                    try {
                        partial.deleteRecursively()
                    } catch (t: Throwable) {
                        Logx.w(TAG, "清理失败的底图目录失败", t)
                    }
                }
            }
        }
    }

    // =========================================================================================
    // 删除
    // =========================================================================================

    /** 删除 App 私有目录中的底图包（含 PNG 瓦片与清单）。id 非法或目录不存在返回 false。 */
    fun delete(id: String): Boolean {
        if (!ID_PATTERN.matches(id)) return false
        val root = rootDir
        val directory = File(root, id)
        val expectedPath = root.absolutePath + File.separator + id
        if (directory.absolutePath != expectedPath) return false
        return try {
            val deleted = directory.deleteRecursively()
            val gone = deleted || !directory.exists()
            if (gone && selectedId() == id) select(null)
            gone
        } catch (t: Throwable) {
            Logx.w(TAG, "删除底图失败：" + id, t)
            false
        }
    }

    // =========================================================================================
    // 内部实现
    // =========================================================================================

    private data class ImportMeta(val label: String?, val importedAtUtcMillis: Long)

    private sealed class ManifestRead {
        data class Success(val text: String) : ManifestRead()
        data class Failure(val messageZh: String) : ManifestRead()
    }

    private fun readManifestEntry(zipFile: ZipFile): ManifestRead {
        val entry = zipFile.getEntry(BasemapManifest.MANIFEST_FILE)
            ?: return ManifestRead.Failure(
                "压缩包根目录缺少 " + BasemapManifest.MANIFEST_FILE +
                    "：请把清单与 PNG 瓦片一起放在压缩包根目录（不支持子目录）。",
            )
        if (entry.isDirectory) {
            return ManifestRead.Failure(BasemapManifest.MANIFEST_FILE + " 不是文件。")
        }
        if (entry.size > BasemapManifest.MAX_MANIFEST_BYTES.toLong()) {
            return ManifestRead.Failure(BasemapManifest.MANIFEST_FILE + " 过大（上限 1 MB）。")
        }
        val bytes = readEntryBytes(zipFile, entry, BasemapManifest.MAX_MANIFEST_BYTES.toLong())
            ?: return ManifestRead.Failure("读取 " + BasemapManifest.MANIFEST_FILE + " 失败或超出大小上限。")
        val text = try {
            String(bytes, Charsets.UTF_8)
        } catch (t: Throwable) {
            return ManifestRead.Failure(BasemapManifest.MANIFEST_FILE + " 不是 UTF-8 文本。")
        }
        return ManifestRead.Success(text)
    }

    private fun readEntryBytes(zipFile: ZipFile, entry: ZipEntry, limit: Long): ByteArray? {
        if (limit <= 0L) return null
        val output = ByteArrayOutputStream()
        try {
            zipFile.getInputStream(entry).use { input ->
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    if (output.size().toLong() + read.toLong() > limit) return null
                    output.write(chunk, 0, read)
                }
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "读取 zip 条目失败：" + entry.name, t)
            return null
        }
        return output.toByteArray()
    }

    private fun validatePngDecodable(bytes: ByteArray, fileName: String): String? {
        return try {
            val options = BitmapFactory.Options()
            options.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val width = options.outWidth
            val height = options.outHeight
            when {
                width <= 0 || height <= 0 -> "瓦片 PNG 无法解码（尺寸未知）：" + fileName
                width.toLong() * height.toLong() > MAX_TILE_PIXELS ->
                    "瓦片像素过多（" + width + "×" + height + "，上限 " + MAX_TILE_PIXELS + "）：" + fileName

                else -> null
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "PNG 边界解码失败：" + fileName, t)
            "瓦片 PNG 解码失败：" + fileName + "（" + t.javaClass.simpleName + "）"
        }
    }

    private fun copyUriToFile(uri: Uri, target: File): Long {
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("系统文件提供者返回空输入流")
        input.use { source ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read.toLong()
                    if (total > MAX_ARCHIVE_BYTES) {
                        throw IOException("压缩包超过 256 MB 上限")
                    }
                    output.write(buffer, 0, read)
                }
                return total
            }
        }
    }

    private fun newId(): String {
        val base = "bm_" + System.currentTimeMillis()
        var candidate = base
        var suffix = 0
        while (File(rootDir, candidate).exists()) {
            suffix++
            candidate = base + "_" + suffix
        }
        return candidate
    }

    private fun readMeta(directory: File): ImportMeta? {
        val metaFile = File(directory, IMPORT_META_FILE)
        if (!metaFile.isFile) return null
        return try {
            val obj = JsonValue.parse(metaFile.readText()).asObjectOrNull() ?: return null
            ImportMeta(
                label = obj["label"]?.asStringOrNull()?.takeIf { it.isNotBlank() },
                importedAtUtcMillis = obj["importedAtUtcMillis"]?.asLongOrNull() ?: 0L,
            )
        } catch (t: Throwable) {
            Logx.w(TAG, "读取导入元数据失败：" + directory.name, t)
            null
        }
    }

    private fun writeMeta(
        directory: File,
        label: String,
        importedAtUtcMillis: Long,
        tileCount: Int,
        totalBytes: Long,
        sourceFileName: String?,
    ) {
        val meta = JsonValue.obj(
            "schema" to JsonValue.of(IMPORT_META_SCHEMA),
            "label" to JsonValue.of(label),
            "importedAtUtcMillis" to JsonValue.of(importedAtUtcMillis),
            "tileCount" to JsonValue.of(tileCount),
            "totalBytes" to JsonValue.of(totalBytes),
            "sourceFileName" to JsonValue.of(sourceFileName ?: ""),
        )
        File(directory, IMPORT_META_FILE).writeText(meta.toJsonString())
    }

    private fun sourceDisplayName(uri: Uri): String? = try {
        appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    } catch (t: Throwable) {
        Logx.w(TAG, "查询文件名失败", t)
        null
    }
}
