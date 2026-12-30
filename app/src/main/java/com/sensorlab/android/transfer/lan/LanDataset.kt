package com.sensorlab.android.transfer.lan

import com.sensorlab.android.core.util.JsonValue
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 数据集类型，wire 值与 LAN_PROTOCOL.md 的 kind 字段一致。 */
enum class LanDatasetKind(val wire: String) {
    SESSION("session"),
    CALIBRATION("calibration"),
}

/**
 * 一个可下载数据集的元数据（GET /api/datasets 列表项）。
 * modified 使用 UTC ISO 秒级时间，与协议示例一致。
 */
data class LanDatasetInfo(
    val id: String,
    val kind: LanDatasetKind,
    val bytes: Long,
    val files: Int,
    val modifiedUtcMillis: Long,
) {

    fun toJson(): JsonValue = JsonValue.obj(
        "id" to JsonValue.of(id),
        "kind" to JsonValue.of(kind.wire),
        "bytes" to JsonValue.of(bytes),
        "files" to JsonValue.of(files),
        "modified" to JsonValue.of(isoUtc(modifiedUtcMillis)),
    )

    companion object {
        fun isoUtc(utcMillis: Long): String {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(Date(utcMillis))
        }
    }
}

/**
 * 数据集扫描（纯 JVM，可单测）。
 *
 * 规则与协议一致：
 *  - 只看 sessions/ 与 calibration/ 的直接子目录；
 *  - 目录名必须通过 [LanPathPolicy] 白名单；
 *  - 必须带对应 manifest（session_manifest.json / capture_manifest.json）且非空，
 *    这样列表里不会出现 PC 无法识别的“半截数据集”；
 *  - 不跟随符号链接，只统计真实文件；超过文件数上限的数据集不对外提供。
 */
object LanDatasetScanner {

    const val SESSION_MANIFEST = "session_manifest.json"
    const val CALIBRATION_MANIFEST = "capture_manifest.json"

    /** 单数据集文件数上限，避免超大目录扫描/打包拖垮手机。 */
    const val MAX_FILES_PER_DATASET = 200_000

    fun scan(
        sessionRoot: File?,
        calibrationRoot: File?,
        maxDatasets: Int = LanProtocol.MAX_DATASETS,
    ): List<LanDatasetInfo> {
        val all = ArrayList<LanDatasetInfo>()
        all += scanRoot(sessionRoot, LanDatasetKind.SESSION, maxDatasets)
        all += scanRoot(calibrationRoot, LanDatasetKind.CALIBRATION, maxDatasets)
        return all
            .sortedWith(compareByDescending<LanDatasetInfo> { it.modifiedUtcMillis }.thenByDescending { it.id })
            .take(maxDatasets.coerceAtLeast(0))
    }

    fun scanRoot(
        root: File?,
        kind: LanDatasetKind,
        maxDatasets: Int = LanProtocol.MAX_DATASETS,
    ): List<LanDatasetInfo> {
        if (root == null || !root.isDirectory) return emptyList()
        val manifestName = manifestName(kind)
        val children = try {
            root.listFiles()?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val out = ArrayList<LanDatasetInfo>()
        for (child in children) {
            if (out.size >= maxDatasets) break
            if (!child.isDirectory) continue
            if (isSymbolicLink(child)) continue
            val id = child.name
            val valid = when (kind) {
                LanDatasetKind.SESSION -> LanPathPolicy.isValidSessionId(id)
                LanDatasetKind.CALIBRATION -> LanPathPolicy.isValidCalibrationId(id)
            }
            if (!valid) continue
            val manifest = File(child, manifestName)
            if (!manifest.isFile || manifest.length() <= 0L) continue
            val measured = measure(child) ?: continue
            out += LanDatasetInfo(
                id = id,
                kind = kind,
                bytes = measured.first,
                files = measured.second,
                modifiedUtcMillis = maxOf(child.lastModified(), manifest.lastModified()),
            )
        }
        return out.sortedByDescending { it.id }
    }

    fun manifestName(kind: LanDatasetKind): String = when (kind) {
        LanDatasetKind.SESSION -> SESSION_MANIFEST
        LanDatasetKind.CALIBRATION -> CALIBRATION_MANIFEST
    }

    /** 返回 (bytes, files)；文件数超限或遍历失败返回 null（该数据集不对外提供）。 */
    private fun measure(dir: File): Pair<Long, Int>? {
        var bytes = 0L
        var files = 0
        var tooMany = false
        try {
            Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                    files += 1
                    if (files > MAX_FILES_PER_DATASET) {
                        tooMany = true
                        return FileVisitResult.TERMINATE
                    }
                    bytes += attrs.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        } catch (t: Throwable) {
            return null
        }
        if (tooMany) return null
        return bytes to files
    }

    private fun isSymbolicLink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (t: Throwable) {
        true
    }
}
