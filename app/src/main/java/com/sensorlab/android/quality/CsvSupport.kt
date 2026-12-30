package com.sensorlab.android.quality

import com.sensorlab.android.core.model.Cn0Stats
import com.sensorlab.android.core.util.Csv
import com.sensorlab.android.core.util.ScalarStats
import com.sensorlab.android.core.util.StatsUtil
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Dependency free CSV helpers for the offline quality analyzer.
 *
 * The analyzer is pure JVM code (no android imports) so it can be unit tested on the host and
 * re-run outside the app. Everything here is internal to the quality package.
 */

/** Header indexed view of one CSV file. Column order is never assumed, only column names. */
internal class CsvHeader(val columns: List<String>) {

    private val indexByColumn: Map<String, Int> = buildMap {
        for (i in columns.indices) {
            val name = columns[i]
            if (!containsKey(name)) put(name, i)
        }
    }

    val size: Int get() = columns.size

    fun indexOf(column: String): Int = indexByColumn[column] ?: -1

    fun has(column: String): Boolean = indexByColumn.containsKey(column)
}

/** Result of streaming the data rows of one CSV file. */
internal data class CsvRowResult(
    val dataRows: Int,
    val malformedRows: Int,
    val error: String?,
)

/** Reads the first non blank line of a CSV as its header. Returns null when unreadable/empty. */
internal fun readCsvHeader(file: File): CsvHeader? {
    if (!file.isFile) return null
    return try {
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val columns = Csv.parseLine(line)
                if (columns.isEmpty()) continue
                if (columns.all { it.isBlank() }) continue
                return CsvHeader(columns)
            }
            null
        }
    } catch (t: Throwable) {
        null
    }
}

/**
 * Streams every data row after the header, calling [onRow] with the parsed fields.
 * Rows whose column count is smaller than the header are still delivered (flagged as malformed)
 * so that a single truncated line cannot hide the rest of the file.
 */
internal fun streamCsvRows(file: File, header: CsvHeader, onRow: (List<String>) -> Unit): CsvRowResult {
    if (!file.isFile) return CsvRowResult(0, 0, "文件不存在")
    var rows = 0
    var malformed = 0
    return try {
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            var headerConsumed = false
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                if (!headerConsumed) {
                    headerConsumed = true
                    continue
                }
                val fields = try {
                    Csv.parseLine(line)
                } catch (t: Throwable) {
                    malformed++
                    continue
                }
                if (fields.size < header.size) malformed++
                rows++
                onRow(fields)
            }
        }
        CsvRowResult(rows, malformed, null)
    } catch (t: Throwable) {
        CsvRowResult(rows, malformed, t.javaClass.simpleName + ": " + t.message)
    }
}

/** Growable primitive long buffer; avoids one boxed Long per sample for long sessions. */
internal class LongBuffer(initialCapacity: Int = 512) {
    private var data = LongArray(if (initialCapacity < 8) 8 else initialCapacity)
    var size: Int = 0
        private set

    fun add(value: Long) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size] = value
        size++
    }

    fun toArray(): LongArray = data.copyOf(size)
}

/** Growable primitive double buffer; avoids one boxed Double per value. */
internal class DoubleBuffer(initialCapacity: Int = 512) {
    private var data = DoubleArray(if (initialCapacity < 8) 8 else initialCapacity)
    var size: Int = 0
        private set

    fun add(value: Double) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size] = value
        size++
    }

    fun toArray(): DoubleArray = data.copyOf(size)
}

internal fun longAt(fields: List<String>, index: Int): Long? {
    if (index < 0) return null
    val raw = fields.getOrNull(index)?.trim() ?: return null
    if (raw.isEmpty()) return null
    return raw.toLongOrNull()
}

internal fun doubleAt(fields: List<String>, index: Int): Double? {
    if (index < 0) return null
    val raw = fields.getOrNull(index)?.trim() ?: return null
    if (raw.isEmpty()) return null
    return raw.toDoubleOrNull()
}

internal fun stringAt(fields: List<String>, index: Int): String? {
    if (index < 0) return null
    return fields.getOrNull(index)?.trim()
}

internal fun longField(fields: List<String>, header: CsvHeader, column: String): Long? =
    longAt(fields, header.indexOf(column))

internal fun doubleField(fields: List<String>, header: CsvHeader, column: String): Double? =
    doubleAt(fields, header.indexOf(column))

internal fun stringField(fields: List<String>, header: CsvHeader, column: String): String? =
    stringAt(fields, header.indexOf(column))

internal fun boolField(fields: List<String>, header: CsvHeader, column: String): Boolean? {
    val raw = stringField(fields, header, column) ?: return null
    if (raw.isEmpty()) return null
    return when {
        raw.equals("true", ignoreCase = true) -> true
        raw.equals("false", ignoreCase = true) -> false
        raw == "1" -> true
        raw == "0" -> false
        else -> null
    }
}

/**
 * Exact descriptive statistics over a primitive array.
 *
 * Formula and quantile interpolation are identical to [StatsUtil.scalarStats] but the input never
 * has to be boxed into a List, which keeps long sessions analysable on a phone.
 */
internal fun scalarStatsOf(values: DoubleArray): ScalarStats {
    var nonFinite = 0
    var finiteCount = 0
    var sum = 0.0
    for (v in values) {
        if (v.isFinite()) {
            finiteCount++
            sum += v
        } else {
            nonFinite++
        }
    }
    if (finiteCount == 0) {
        return ScalarStats(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, nonFinite)
    }
    val mean = sum / finiteCount
    val finite = DoubleArray(finiteCount)
    var k = 0
    var varianceSum = 0.0
    for (v in values) {
        if (v.isFinite()) {
            finite[k] = v
            k++
            val d = v - mean
            varianceSum += d * d
        }
    }
    val sorted = finite.copyOf()
    sorted.sort()
    val absSorted = DoubleArray(finiteCount)
    for (i in finite.indices) absSorted[i] = abs(finite[i])
    absSorted.sort()
    return ScalarStats(
        count = finiteCount,
        mean = mean,
        stdDev = sqrt(varianceSum / finiteCount),
        median = StatsUtil.percent(sorted, 50.0),
        p95Abs = StatsUtil.percent(absSorted, 95.0),
        min = sorted.first(),
        max = sorted.last(),
        nonFinite = nonFinite,
    )
}

/** C/N0 statistics over the rows with a finite and strictly positive C/N0 value. */
internal fun cn0StatsOf(values: DoubleArray): Cn0Stats? {
    var count = 0
    for (v in values) if (v.isFinite() && v > 0.0) count++
    if (count == 0) return null
    val filtered = DoubleArray(count)
    var k = 0
    var sum = 0.0
    for (v in values) {
        if (v.isFinite() && v > 0.0) {
            filtered[k] = v
            k++
            sum += v
        }
    }
    filtered.sort()
    return Cn0Stats(
        count = count,
        meanDbHz = sum / count,
        medianDbHz = StatsUtil.percent(filtered, 50.0),
        p95DbHz = StatsUtil.percent(filtered, 95.0),
        minDbHz = filtered.first(),
        maxDbHz = filtered.last(),
    )
}

/** Locale independent number formatting; NaN/infinite values are reported as not available. */
internal fun fmtNumber(value: Double?, decimals: Int = 3): String {
    if (value == null) return "--"
    if (value.isNaN() || value.isInfinite()) return "--"
    val pattern = "%." + decimals + "f"
    return String.format(java.util.Locale.ROOT, pattern, value)
}

internal fun fmtNanosAsMillis(nanos: Long?): String {
    if (nanos == null) return "-- ms"
    return fmtNumber(nanos / 1_000_000.0, 3) + " ms"
}

internal fun fmtNanosAsMillis(nanos: Double?): String {
    if (nanos == null || nanos.isNaN()) return "-- ms"
    return fmtNumber(nanos / 1_000_000.0, 3) + " ms"
}

internal fun fmtRateHz(hz: Double?): String {
    if (hz == null || hz.isNaN() || hz.isInfinite()) return "-- Hz"
    return fmtNumber(hz, 2) + " Hz"
}

internal fun isDigitName(name: String): Boolean {
    if (name.length < 2) return false
    if (name[0] != 'v' && name[0] != 'b') return false
    for (i in 1 until name.length) {
        val c = name[i]
        if (c < '0' || c > '9') return false
    }
    return true
}

/** Rejects absolute paths and any parent traversal so the UI can never read outside a session. */
internal fun normalizeRelPath(relPath: String): String? {
    val trimmed = relPath.trim().trimStart('/').trimEnd('/')
    if (trimmed.isEmpty()) return null
    for (part in trimmed.split('/')) {
        if (part.isEmpty()) return null
        if (part == "." || part == "..") return null
    }
    return trimmed
}

/** Writes a UTF-8 text file through a temporary file so a crash cannot leave half a report. */
internal fun writeTextAtomic(file: File, content: String): Boolean {
    return try {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (file.exists() && !file.delete()) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
            return file.isFile
        }
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
        file.isFile
    } catch (t: Throwable) {
        false
    }
}
