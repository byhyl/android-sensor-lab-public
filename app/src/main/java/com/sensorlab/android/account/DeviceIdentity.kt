package com.sensorlab.android.account

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest

/** Device payload sent to POST /v1/auth/login and POST /v1/devices. */
data class DeviceIdentityPayload(
    val name: String,
    val platform: String,
    val fingerprintHash: String,
)

/**
 * Stable, privacy-minimal device identity for account binding.
 *
 * The raw identifiers never leave the device: only a SHA-256 hash of
 * (ANDROID_ID + manufacturer + model + brand + package name) is uploaded, which is enough for the
 * server to recognise the same installation without collecting a hardware serial / IMEI.
 */
object DeviceIdentity {

    const val PLATFORM: String = "android"

    private const val HASH_DOMAIN = "sensorlab-android-device-v1"

    @Volatile
    private var cachedFingerprint: String? = null

    /** Human readable device name used in the personal center ("Demo Phone"). */
    fun deviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isNotEmpty()) return model
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return if (manufacturer.isNotEmpty()) manufacturer else "Android 设备"
    }

    fun platform(): String = PLATFORM

    /** SHA-256 (lowercase hex) fingerprint, stable for the lifetime of the installation. */
    fun fingerprintHash(context: Context): String {
        cachedFingerprint?.let { return it }
        val appContext = context.applicationContext ?: context
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val material = listOf(
            HASH_DOMAIN,
            androidId,
            Build.MANUFACTURER.orEmpty(),
            Build.MODEL.orEmpty(),
            Build.BRAND.orEmpty(),
            appContext.packageName,
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        val hex = builder.toString()
        cachedFingerprint = hex
        return hex
    }

    fun payload(context: Context): DeviceIdentityPayload = DeviceIdentityPayload(
        name = deviceName(),
        platform = PLATFORM,
        fingerprintHash = fingerprintHash(context),
    )

    /** One line hardware summary for the personal center. */
    fun summary(context: Context): String = buildString {
        append(Build.MANUFACTURER.orEmpty().trim())
        append(' ')
        append(Build.MODEL.orEmpty().trim())
        append(" · Android ")
        append(Build.VERSION.RELEASE)
        append(" (API ")
        append(Build.VERSION.SDK_INT)
        append(')')
        append(" · ")
        append(context.packageName)
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
