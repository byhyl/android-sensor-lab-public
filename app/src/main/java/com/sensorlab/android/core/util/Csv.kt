package com.sensorlab.android.core.util

/**
 * CSV writing helpers.
 *
 * - Doubles use [Double.toString] (locale independent, round-trip safe for Python/C++/MATLAB).
 * - Non-finite values are emitted verbatim as `NaN`, `Infinity`, `-Infinity` so downstream
 *   analysis can count them instead of silently receiving a corrupted value.
 * - Fields are escaped per RFC 4180 subset: quoted only when they contain , " \n or \r.
 */
object Csv {
    fun double(value: Double): String {
        if (value.isNaN()) return "NaN"
        if (value == Double.POSITIVE_INFINITY) return "Infinity"
        if (value == Double.NEGATIVE_INFINITY) return "-Infinity"
        return value.toString()
    }

    fun doubleOrEmpty(value: Double?): String = if (value == null) "" else double(value)

    fun long(value: Long?): String = if (value == null) "" else value.toString()

    fun escape(field: String): String {
        val needsQuote = field.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuote) return field
        val sb = StringBuilder(field.length + 8)
        sb.append('"')
        for (c in field) {
            if (c == '"') sb.append("\"\"") else sb.append(c)
        }
        sb.append('"')
        return sb.toString()
    }

    fun row(fields: List<String>): String = fields.joinToString(",") { escape(it) }

    fun header(vararg columns: String): String = row(columns.toList())

    /** Splits one CSV line honouring double quotes. Used by the offline quality analyzer. */
    fun parseLine(line: String): List<String> {
        val out = ArrayList<String>(8)
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') { sb.append('"'); i++ } else inQuotes = false
                } else sb.append(c)
            } else {
                when (c) {
                    ',' -> { out.add(sb.toString()); sb.setLength(0) }
                    '"' -> inQuotes = true
                    else -> sb.append(c)
                }
            }
            i++
        }
        out.add(sb.toString())
        return out
    }
}
