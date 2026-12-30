package com.sensorlab.android.core.storage

import android.content.Context
import android.net.Uri
import com.sensorlab.android.core.util.Logx
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports a finished session as a ZIP through the Storage Access Framework.
 * The user picks the destination; the app never writes to public storage directly.
 */
object SessionExporter {

    private const val TAG = "SessionExporter"

    data class ExportResult(val success: Boolean, val entries: Int, val bytes: Long, val message: String?)

    fun exportToUri(
        context: Context,
        sessionDir: File,
        target: Uri,
        newlyCreated: Boolean = false,
        checkCancelled: () -> Unit = {},
        onProgress: (Int) -> Unit = {},
    ): ExportResult {
        if (!com.sensorlab.android.account.AccountManager.hasFeature("reports")) {
            return ExportResult(false, 0, 0, "未获得报告导出授权")
        }
        if (!sessionDir.isDirectory) return ExportResult(false, 0, 0, "会话目录不存在")
        var entries = 0
        var bytes = 0L
        return try {
            val files = sessionDir.walkTopDown().filter { it != sessionDir }.toList()
            val totalBytes = files.filter { it.isFile }.sumOf { it.length() }
            val buffer = ByteArray(64 * 1024)
            var percent = -1
            checkCancelled()
            val output = context.contentResolver.openOutputStream(target)
                ?: throw java.io.IOException("无法打开目标 URI")
            output.use { out ->
                ZipOutputStream(java.io.BufferedOutputStream(out, 128 * 1024)).use { zip ->
                    val rootName = sessionDir.name
                    for (file in files) {
                        checkCancelled()
                        val rel = file.relativeTo(sessionDir).invariantSeparatorsPath
                        val entryName = "$rootName/$rel"
                        if (file.isDirectory) {
                            zip.putNextEntry(ZipEntry("$entryName/"))
                            zip.closeEntry()
                        } else {
                            zip.putNextEntry(ZipEntry(entryName))
                            file.inputStream().use { input ->
                                while (true) {
                                    checkCancelled()
                                    if (!com.sensorlab.android.account.AccountManager.hasFeature("reports")) {
                                        throw java.io.IOException("导出授权已失效")
                                    }
                                    val size = input.read(buffer)
                                    if (size < 0) break
                                    zip.write(buffer, 0, size)
                                    bytes += size
                                    val next = if (totalBytes > 0) (100.0 * bytes / totalBytes).toInt().coerceIn(0, 99) else 0
                                    if (next != percent) {
                                        percent = next
                                        onProgress(next)
                                    }
                                }
                            }
                            zip.closeEntry()
                            entries++
                        }
                    }
                }
            }
            checkCancelled()
            onProgress(100)
            Logx.i(TAG, "exported session ${sessionDir.name} entries=$entries bytes=$bytes")
            ExportResult(true, entries, bytes, null)
        } catch (t: Exception) {
            val deleted = newlyCreated && runCatching {
                android.provider.DocumentsContract.deleteDocument(context.contentResolver, target)
            }.getOrDefault(false)
            val detail = if (deleted) "已清理未完成的 ZIP" else "目标文件可能不完整，请重新导出"
            if (t is java.util.concurrent.CancellationException) throw java.util.concurrent.CancellationException("已取消导出 · $detail")
            Logx.e(TAG, "export failed", t)
            ExportResult(false, entries, bytes, "$detail（${t.message ?: t.javaClass.simpleName}）")
        }
    }
}
