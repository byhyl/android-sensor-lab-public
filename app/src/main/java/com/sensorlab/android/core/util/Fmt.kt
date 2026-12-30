package com.sensorlab.android.core.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Presentation helpers shared by every lab screen. Locale is fixed to zh-CN for the instrument UI. */
object Fmt {
    val UI_LOCALE: Locale = Locale.SIMPLIFIED_CHINESE

    fun number(value: Double, decimals: Int = 3): String {
        if (value.isNaN()) return "NaN"
        if (value.isInfinite()) return if (value > 0) "+Inf" else "-Inf"
        return String.format(Locale.ROOT, "%.${decimals}f", value)
    }

    fun number(value: Float, decimals: Int = 3): String = number(value.toDouble(), decimals)

    fun hz(value: Double?): String = if (value == null || value.isNaN()) "-- Hz" else "${number(value, 2)} Hz"

    fun nanos(value: Long?): String = if (value == null) "-- ns" else "$value ns"

    fun millisNanos(nanos: Long?): String = if (nanos == null) "-- ms" else "${number(nanos / 1_000_000.0, 3)} ms"

    fun bytes(value: Long): String {
        if (value < 1024) return "$value B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = value.toDouble() / 1024.0
        var idx = 0
        while (v >= 1024.0 && idx < units.size - 1) { v /= 1024.0; idx++ }
        return "${number(v, 2)} ${units[idx]}"
    }

    fun percent(value: Double?, decimals: Int = 1): String =
        if (value == null || value.isNaN()) "--" else "${number(value * 100.0, decimals)}%"

    fun utcIsoTime(utcMillis: Long): String {
        val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        df.timeZone = TimeZone.getTimeZone("UTC")
        return df.format(Date(utcMillis))
    }

    fun localTime(utcMillis: Long): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", UI_LOCALE)
        df.timeZone = TimeZone.getDefault()
        return df.format(Date(utcMillis))
    }

    fun duration(seconds: Double): String {
        val total = seconds.toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "${h}h${m}m${s}s" else if (m > 0) "${m}m${s}s" else "${number(seconds, 1)}s"
    }
}
