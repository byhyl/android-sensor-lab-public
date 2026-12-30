package com.sensorlab.android.core.util

/**
 * Minimal dependency-free JSON value model, writer and parser.
 *
 * The lab deliberately avoids Gson/Moshi/kotlinx-serialization so that (a) the JVM unit test
 * suite can exercise every encoder/decoder without an Android runtime, and (b) the application
 * has no network-fetched code. Numbers are kept round-trip safe: integral values are emitted as
 * integers, other values through [Double.toString] which is locale independent.
 */
sealed class JsonValue {
    data object Null : JsonValue()
    data class Bool(val value: Boolean) : JsonValue()
    data class Num(val value: Double) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class Arr(val items: List<JsonValue>) : JsonValue()
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue()

    fun toJsonString(pretty: Boolean = true): String = buildString { JsonWriter(this, pretty).write(this@JsonValue) }

    fun asStringOrNull(): String? = (this as? Str)?.value
    fun asDoubleOrNull(): Double? = (this as? Num)?.value
    fun asLongOrNull(): Long? = (this as? Num)?.value?.toLong()
    fun asBooleanOrNull(): Boolean? = (this as? Bool)?.value
    fun asArrayOrNull(): List<JsonValue>? = (this as? Arr)?.items
    fun asObjectOrNull(): Map<String, JsonValue>? = (this as? Obj)?.fields

    operator fun get(key: String): JsonValue? = (this as? Obj)?.fields?.get(key)
    operator fun get(index: Int): JsonValue? = (this as? Arr)?.items?.getOrNull(index)

    companion object {
        fun of(value: String?): JsonValue = if (value == null) Null else Str(value)
        fun of(value: Boolean): JsonValue = Bool(value)
        fun of(value: Int): JsonValue = Num(value.toDouble())
        fun of(value: Long): JsonValue = Num(value.toDouble())
        fun of(value: Double): JsonValue = if (value.isNaN() || value.isInfinite()) Null else Num(value)
        fun of(value: Float): JsonValue = of(value.toDouble())
        fun obj(vararg pairs: Pair<String, JsonValue?>): Obj {
            val map = LinkedHashMap<String, JsonValue>()
            for ((k, v) in pairs) map[k] = v ?: Null
            return Obj(map)
        }
        fun obj(map: Map<String, JsonValue>): Obj = Obj(LinkedHashMap(map))
        fun arr(items: List<JsonValue>): Arr = Arr(items)
        fun arrOfStrings(items: List<String>): Arr = Arr(items.map { Str(it) })
        fun parse(text: String): JsonValue = JsonParser(text).parseDocument()
    }
}

private class JsonWriter(private val sb: StringBuilder, private val pretty: Boolean, private var indent: Int = 0) {
    fun write(value: JsonValue) {
        when (value) {
            is JsonValue.Null -> sb.append("null")
            is JsonValue.Bool -> sb.append(if (value.value) "true" else "false")
            is JsonValue.Num -> sb.append(formatNumber(value.value))
            is JsonValue.Str -> writeString(value.value)
            is JsonValue.Arr -> writeArray(value.items)
            is JsonValue.Obj -> writeObject(value.fields)
        }
    }

    private fun formatNumber(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return "null"
        if (v == Math.floor(v) && Math.abs(v) < 1e15) return v.toLong().toString()
        return v.toString()
    }

    private fun newline() { if (pretty) { sb.append('\n'); repeat(indent) { sb.append("  ") } } }

    private fun writeString(s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch < ' ') sb.append("\\u").append(String.format(java.util.Locale.ROOT, "%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
    }

    private fun writeArray(items: List<JsonValue>) {
        if (items.isEmpty()) { sb.append("[]"); return }
        sb.append('[')
        indent++
        items.forEachIndexed { i, item ->
            if (i > 0) sb.append(',')
            newline(); write(item)
        }
        indent--
        newline(); sb.append(']')
    }

    private fun writeObject(fields: Map<String, JsonValue>) {
        if (fields.isEmpty()) { sb.append("{}"); return }
        sb.append('{')
        indent++
        var first = true
        for ((k, v) in fields) {
            if (!first) sb.append(',')
            first = false
            newline(); writeString(k); sb.append(':')
            if (pretty) sb.append(' ')
            write(v)
        }
        indent--
        newline(); sb.append('}')
    }
}

private class JsonParser(private val text: String) {
    private var pos = 0

    fun parseDocument(): JsonValue {
        val v = parseValue()
        skipWs()
        if (pos != text.length) throw IllegalArgumentException("Trailing characters at $pos")
        return v
    }

    private fun parseValue(): JsonValue {
        skipWs()
        if (pos >= text.length) throw IllegalArgumentException("Unexpected end of input")
        return when (val c = text[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> JsonValue.Str(parseString())
            't' -> { expect("true"); JsonValue.Bool(true) }
            'f' -> { expect("false"); JsonValue.Bool(false) }
            'n' -> { expect("null"); JsonValue.Null }
            else -> if (c == '-' || c.isDigit()) parseNumber() else throw IllegalArgumentException("Unexpected '$c' at $pos")
        }
    }

    private fun expect(literal: String) {
        if (!text.startsWith(literal, pos)) throw IllegalArgumentException("Expected $literal at $pos")
        pos += literal.length
    }

    private fun parseObject(): JsonValue.Obj {
        pos++ // {
        val fields = LinkedHashMap<String, JsonValue>()
        skipWs()
        if (pos < text.length && text[pos] == '}') { pos++; return JsonValue.Obj(fields) }
        while (true) {
            skipWs()
            val key = parseString()
            skipWs()
            if (pos >= text.length || text[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
            pos++
            fields[key] = parseValue()
            skipWs()
            if (pos >= text.length) throw IllegalArgumentException("Unterminated object")
            when (text[pos]) {
                ',' -> pos++
                '}' -> { pos++; return JsonValue.Obj(fields) }
                else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
            }
        }
    }

    private fun parseArray(): JsonValue.Arr {
        pos++ // [
        val items = ArrayList<JsonValue>()
        skipWs()
        if (pos < text.length && text[pos] == ']') { pos++; return JsonValue.Arr(items) }
        while (true) {
            items.add(parseValue())
            skipWs()
            if (pos >= text.length) throw IllegalArgumentException("Unterminated array")
            when (text[pos]) {
                ',' -> pos++
                ']' -> { pos++; return JsonValue.Arr(items) }
                else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
            }
        }
    }

    private fun parseString(): String {
        if (text[pos] != '"') throw IllegalArgumentException("Expected string at $pos")
        pos++
        val sb = StringBuilder()
        while (pos < text.length) {
            val c = text[pos++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (pos >= text.length) throw IllegalArgumentException("Bad escape")
                    when (val e = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) throw IllegalArgumentException("Bad unicode escape")
                            sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("Bad escape '\\$e'")
                    }
                }
                else -> sb.append(c)
            }
        }
        throw IllegalArgumentException("Unterminated string")
    }

    private fun parseNumber(): JsonValue.Num {
        val start = pos
        if (pos < text.length && text[pos] == '-') pos++
        while (pos < text.length && (text[pos].isDigit() || text[pos] == '.' || text[pos] == 'e' || text[pos] == 'E' || text[pos] == '+' || text[pos] == '-')) pos++
        val raw = text.substring(start, pos)
        return JsonValue.Num(raw.toDouble())
    }

    private fun skipWs() {
        while (pos < text.length && text[pos].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) pos++
    }
}
