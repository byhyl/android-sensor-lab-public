package com.sensorlab.android.core.util

import android.util.Log
import java.util.Collections

/**
 * Application log helper with a bounded in-memory ring buffer so that the Hardware Inspector and
 * acceptance reports can show what actually happened at runtime without scraping logcat.
 */
object Logx {
    private const val TAG = "SensorLab"
    const val MAX_LINES = 400

    private val lines: MutableList<String> = Collections.synchronizedList(ArrayList())

    fun d(tag: String, message: String) {
        Log.d(TAG, "[$tag] $message")
        append("D/$tag", message)
    }

    fun i(tag: String, message: String) {
        Log.i(TAG, "[$tag] $message")
        append("I/$tag", message)
    }

    fun w(tag: String, message: String, tr: Throwable? = null) {
        Log.w(TAG, "[$tag] $message", tr)
        append("W/$tag", message + (tr?.let { " :: ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        Log.e(TAG, "[$tag] $message", tr)
        append("E/$tag", message + (tr?.let { " :: ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }

    private fun append(level: String, message: String) {
        lines.add("${Fmt.localTime(System.currentTimeMillis())} $level $message")
        while (lines.size > MAX_LINES) lines.removeAt(0)
    }

    fun snapshot(): List<String> = synchronized(lines) { ArrayList(lines) }

    fun clear() { lines.clear() }
}
