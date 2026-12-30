package com.sensorlab.android.core.storage

import android.content.Context
import com.sensorlab.android.core.model.SessionContract
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Session directory layout. All data is written to the app private external directory so that it
 * can be pulled with `adb pull` during research without any storage permission.
 *
 * <pre>
 * &lt;root&gt;/&lt;sessionId&gt;/
 *   metadata.json
 *   device_capabilities.json
 *   timebase.json
 *   session_manifest.json
 *   imu/&lt;channel&gt;.csv
 *   environment/&lt;channel&gt;.csv
 *   gnss/{locations,satellites,measurements,clock,nmea}.csv
 *   camera/frames.csv, camera/images/&lt;frame&gt;.jpg
 *   quality/{quality_report.json,quality_report.txt,schema.json}
 *   system/events.csv
 * </pre>
 */
object SessionStorage {

    /**
     * metadata.json / timebase.json / sensor_catalogue.json / quality schema.json 共用的 sidecar 版本。
     * session_manifest.json 使用独立的 [SessionContract.MANIFEST_SCHEMA_VERSION]。
     */
    const val SCHEMA_VERSION = SessionContract.SIDECAR_SCHEMA_VERSION

    fun rootDir(context: Context): File {
        val external = context.getExternalFilesDir(null)
        val base = external ?: context.filesDir
        val dir = File(base, "sessions")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun newSessionId(utcMillis: Long = System.currentTimeMillis()): String {
        val df = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT)
        df.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return "S_" + df.format(Date(utcMillis))
    }

    /** Creates a session directory with every modality sub-directory. */
    fun createSessionDirectory(context: Context, sessionId: String): File {
        val dir = File(rootDir(context), sessionId)
        for (sub in listOf("imu", "environment", "gnss", "camera/images", "quality", "system", "algorithm")) {
            File(dir, sub).mkdirs()
        }
        return dir
    }

    fun listSessionDirs(context: Context): List<File> =
        rootDir(context).listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()

    fun resolve(root: File, relPath: String): File = File(root, relPath)

    /** Writes a text file atomically (temp + rename) so a crash cannot leave a half written JSON. */
    fun writeText(file: File, content: String) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File.createTempFile(".session-", ".tmp", file.absoluteFile.parentFile)
        try {
            tmp.writeText(content, Charsets.UTF_8)
            java.nio.file.Files.move(tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
