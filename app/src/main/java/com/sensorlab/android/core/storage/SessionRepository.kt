package com.sensorlab.android.core.storage

import android.content.Context
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.SessionContract
import com.sensorlab.android.core.model.SessionSummary
import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.core.util.Logx
import java.io.File

/**
 * Read/delete access to finished sessions. Only json metadata is parsed, never whole CSV files,
 * so the browser stays responsive with many sessions on disk.
 */
object SessionRepository {

    private const val TAG = "SessionRepository"

    fun manifestFile(sessionDir: File): File = File(sessionDir, SessionContract.MANIFEST_FILE)

    fun listSessions(context: Context, limit: Int = Int.MAX_VALUE): List<SessionSummary> {
        val sessions = mutableListOf<SessionSummary>()
        for (dir in SessionStorage.listSessionDirs(context)) {
            if (sessions.size >= limit) break
            val summary = summarise(dir) ?: continue
            sessions.add(summary)
        }
        return sessions
    }

    fun summarise(dir: File): SessionSummary? {
        val manifest = manifestFile(dir)
        if (!manifest.exists()) {
            // Session was opened but never closed (crash / force stop): report it honestly.
            return SessionSummary(
                sessionId = dir.name,
                directory = dir.absolutePath,
                label = "(未完成会话)",
                startUtcMillis = dir.lastModified(),
                durationSeconds = 0.0,
                totalBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() },
                totalRows = 0,
                completedCleanly = false,
                modalities = emptyList(),
                config = null,
            )
        }
        return try {
            val json = JsonValue.parse(manifest.readText(Charsets.UTF_8))
            val config = json["config"]?.let { RecordingConfig.fromJson(it) }
            val counterModalities = json["counters"]?.asArrayOrNull()
                ?.mapNotNull { it["modality"]?.asStringOrNull() }
                ?.mapNotNull { name -> Modality.entries.firstOrNull { it.name == name } }
                ?.distinct() ?: emptyList()
            val modalities = if (config?.cameraFormat == RecordingConfig.CAMERA_VIDEO_FORMAT &&
                File(dir, "camera/video.mp4").isFile && Modality.CAMERA !in counterModalities
            ) counterModalities + Modality.CAMERA else counterModalities
            val rows = json["rows_per_file"]?.asObjectOrNull()?.values?.sumOf { it.asLongOrNull() ?: 0L } ?: 0L
            SessionSummary(
                sessionId = json["session_id"]?.asStringOrNull() ?: dir.name,
                directory = dir.absolutePath,
                label = json["label"]?.asStringOrNull().orEmpty(),
                startUtcMillis = json["start_utc_millis"]?.asLongOrNull() ?: dir.lastModified(),
                durationSeconds = json["duration_seconds"]?.asDoubleOrNull() ?: 0.0,
                totalBytes = json["bytes_per_file"]?.asObjectOrNull()?.values?.sumOf { it.asLongOrNull() ?: 0L }
                    ?: dir.walkTopDown().filter { it.isFile }.sumOf { it.length() },
                totalRows = rows,
                completedCleanly = json["completed_cleanly"]?.asBooleanOrNull() ?: false,
                modalities = modalities,
                config = config,
            )
        } catch (t: Throwable) {
            Logx.w(TAG, "manifest parse failed for ${dir.name}", t)
            null
        }
    }

    fun deleteSession(context: Context, sessionDir: File): Boolean {
        val root = SessionStorage.rootDir(context).canonicalFile
        val target = sessionDir.canonicalFile
        if (!isWithinSessionRoot(root, target)) return false
        return target.deleteRecursively()
    }

    internal fun isWithinSessionRoot(root: File, target: File): Boolean =
        target.path != root.path && target.path.startsWith(root.path + File.separator)

    fun loadJson(sessionDir: File, relPath: String): JsonValue? {
        val file = File(sessionDir, relPath)
        if (!file.exists()) return null
        return try { JsonValue.parse(file.readText(Charsets.UTF_8)) } catch (t: Throwable) { null }
    }

    data class SessionFileEntry(val relPath: String, val bytes: Long, val isDirectory: Boolean)

    fun listFiles(sessionDir: File): List<SessionFileEntry> =
        sessionDir.walkTopDown()
            .filter { it.absolutePath != sessionDir.absolutePath }
            .map { SessionFileEntry(it.relativeTo(sessionDir).invariantSeparatorsPath, if (it.isFile) it.length() else 0L, it.isDirectory) }
            .sortedBy { it.relPath }
            .toList()
}
