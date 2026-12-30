package com.sensorlab.android.core.capability

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.sensorlab.android.core.model.PermissionStatus

/**
 * Single place that answers "may this app actually use the capability?".
 *
 * HIGH_SAMPLING_RATE_SENSORS is a normal permission on API 31+; it is still declared in the
 * manifest and must be checked before requesting rates above 200 Hz (Android silently caps the
 * sampling rate otherwise).
 */
object Permissions {

    /** Above this rate Android 12+ requires HIGH_SAMPLING_RATE_SENSORS; no cap on API 26..30. */
    const val HIGH_RATE_THRESHOLD_HZ = 200

    fun hasCamera(context: Context): Boolean = granted(context, Manifest.permission.CAMERA)

    fun hasFineLocation(context: Context): Boolean = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasCoarseLocation(context: Context): Boolean = granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)

    fun hasHighSamplingRate(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return granted(context, "android.permission.HIGH_SAMPLING_RATE_SENSORS")
    }

    private fun granted(context: Context, permission: String): Boolean = try {
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun snapshot(context: Context): PermissionStatus {
        val declaredHighRate = declaredInManifest(context, "android.permission.HIGH_SAMPLING_RATE_SENSORS")
        return PermissionStatus(
            camera = hasCamera(context),
            fineLocation = hasFineLocation(context),
            coarseLocation = hasCoarseLocation(context),
            highSamplingRateSensorsGranted = hasHighSamplingRate(context),
            highSamplingRateSensorsDeclared = declaredHighRate,
            highSamplingRateSensorsApplies = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) granted(context, "android.permission.POST_NOTIFICATIONS") else true,
            storageNote = "V1.0 全部数据写入 App 私有外部目录，经 SAF 由用户选择位置导出，无需存储权限。",
        )
    }

    private fun declaredInManifest(context: Context, permission: String): Boolean = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }
        info.requestedPermissions?.contains(permission) ?: false
    } catch (t: Throwable) { false }

    /** Explains why a requested rate may be silently reduced. */
    fun highRateNote(context: Context, requestedRateHz: Int): String? {
        if (requestedRateHz <= HIGH_RATE_THRESHOLD_HZ) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "API < 31：高频采样无需 HIGH_SAMPLING_RATE_SENSORS 权限，但仍受传感器 minDelay 限制。"
        }
        return if (hasHighSamplingRate(context)) {
            "已持有 HIGH_SAMPLING_RATE_SENSORS，可请求 >200 Hz（实际仍受 minDelay 限制）。"
        } else {
            "缺少 HIGH_SAMPLING_RATE_SENSORS：Android 12+ 会将采样率限制在约 200 Hz 以内。"
        }
    }
}
