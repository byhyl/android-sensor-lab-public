package com.sensorlab.android.core.capability

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.DisplayMetrics
import android.view.WindowManager
import com.sensorlab.android.core.model.DeviceInfo
import java.util.Locale
import java.util.TimeZone

/** Collects static device facts. Never reads telephony identifiers. */
object DeviceInfoProvider {

    fun collect(context: Context): DeviceInfo {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        runCatching { activityManager?.getMemoryInfo(memoryInfo) }
        val stat = runCatching { StatFs(Environment.getDataDirectory().absolutePath) }.getOrNull()
        val metrics = screenMetrics(context)
        return DeviceInfo(
            manufacturer = Build.MANUFACTURER ?: "unknown",
            brand = Build.BRAND ?: "unknown",
            model = Build.MODEL ?: "unknown",
            device = Build.DEVICE ?: "unknown",
            product = Build.PRODUCT ?: "unknown",
            hardware = Build.HARDWARE ?: "unknown",
            board = Build.BOARD ?: "unknown",
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH,
            supportedAbis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            primaryAbi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown",
            socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null,
            socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null,
            isEmulator = isProbablyEmulator(),
            totalRamBytes = memoryInfo.totalMem,
            availableRamBytes = memoryInfo.availMem,
            totalStorageBytes = stat?.let { it.blockCountLong * it.blockSizeLong } ?: 0L,
            availableStorageBytes = stat?.let { it.availableBlocksLong * it.blockSizeLong } ?: 0L,
            screenWidthPx = metrics.first,
            screenHeightPx = metrics.second,
            screenDensityDpi = metrics.third,
            locale = Locale.getDefault().toLanguageTag(),
            timeZoneId = TimeZone.getDefault().id,
        )
    }

    private fun screenMetrics(context: Context): Triple<Int, Int, Int> {
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        } catch (t: Throwable) { Triple(0, 0, 0) }
    }

    private fun isProbablyEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.MODEL.contains("sdk") || Build.PRODUCT.contains("sdk") || Build.HARDWARE.contains("goldfish") ||
            Build.HARDWARE.contains("ranchu")

    /** PackageManager declares-feature snapshot, useful for cross-device comparison. */
    fun featureSnapshot(context: Context): Map<String, Boolean> {
        val pm = context.packageManager
        val features = listOf(
            PackageManager.FEATURE_CAMERA_ANY,
            PackageManager.FEATURE_CAMERA_FLASH,
            PackageManager.FEATURE_LOCATION,
            PackageManager.FEATURE_LOCATION_GPS,
            PackageManager.FEATURE_SENSOR_ACCELEROMETER,
            PackageManager.FEATURE_SENSOR_GYROSCOPE,
            PackageManager.FEATURE_SENSOR_COMPASS,
            PackageManager.FEATURE_SENSOR_BAROMETER,
            PackageManager.FEATURE_SENSOR_LIGHT,
            PackageManager.FEATURE_SENSOR_PROXIMITY,
            PackageManager.FEATURE_SENSOR_STEP_COUNTER,
            PackageManager.FEATURE_USB_HOST,
            PackageManager.FEATURE_BLUETOOTH,
            PackageManager.FEATURE_BLUETOOTH_LE,
            PackageManager.FEATURE_WIFI,
            PackageManager.FEATURE_NFC,
            PackageManager.FEATURE_TELEPHONY,
        )
        val out = LinkedHashMap<String, Boolean>()
        for (f in features) out[f] = pm.hasSystemFeature(f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            out["android.hardware.sensor.high_sampling_rate"] = pm.hasSystemFeature("android.hardware.sensor.high_sampling_rate")
        }
        return out
    }
}
