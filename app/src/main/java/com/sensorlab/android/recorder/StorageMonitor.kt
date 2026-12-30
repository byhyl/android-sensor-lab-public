package com.sensorlab.android.recorder

import android.content.Context
import android.os.Environment
import android.os.StatFs

/** Storage head-room probe used to stop a session before the disk fills up. */
object StorageMonitor {

    data class StorageSnapshot(
        val totalBytes: Long,
        val freeBytes: Long,
        val usedFraction: Double,
        val lowSpace: Boolean,
    )

    /** Keep at least this much free space so that manifest/CSV close-out cannot fail. */
    const val RESERVE_BYTES: Long = 256L * 1024L * 1024L

    /** Shown only when free space is actually below [RESERVE_BYTES]. */
    const val LOW_SPACE_WARNING: String = "存储空间不足，建议立即停止采集。"

    fun snapshot(context: Context): StorageSnapshot {
        val path = context.getExternalFilesDir(null)?.absolutePath ?: Environment.getDataDirectory().absolutePath
        val stat = try { StatFs(path) } catch (t: Throwable) { null }
        if (stat == null) return StorageSnapshot(0, 0, 0.0, false)
        val total = stat.blockCountLong * stat.blockSizeLong
        val free = stat.availableBlocksLong * stat.blockSizeLong
        val usedFraction = if (total > 0) (total - free).toDouble() / total else 0.0
        return StorageSnapshot(total, free, usedFraction, free < RESERVE_BYTES)
    }
}
