package com.sensorlab.android.transfer.lan

import java.io.OutputStream
import java.util.Locale

/**
 * 极简 HTTP/1.1 请求解析与响应编码（纯 Kotlin，可 JVM 单测）。
 *
 * 只实现协议 MVP 需要的子集：GET + 少量请求头 + Content-Length 响应；ZIP 下载走 chunked。
 * 解析严格但容错（忽略空行/未知请求头），任何畸形输入都返回 [LanHttpParseResult.Invalid]，
 * 由服务器统一回 400，绝不把畸形请求交给路由。
 */
data class LanHttpRequest(
    val method: String,
    val target: String,
    val path: String,
    val query: String?,
    val version: String,
    /** 请求头名统一小写，重复头取最后一个。 */
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
}

sealed class LanHttpParseResult {
    data class Ok(val request: LanHttpRequest) : LanHttpParseResult()
    data class Invalid(val reason: String) : LanHttpParseResult()
}

object LanHttpParser {

    /** 请求头最大字节数，防止恶意超长头占满内存。 */
    const val MAX_HEADER_BYTES = 16 * 1024

    const val MAX_HEADERS = 64

    private val METHOD = Regex("^[A-Z]{1,16}$")
    private val VERSION = Regex("^HTTP/1\\.[01]$")

    /** 解析请求头文本（含请求行 + 头字段；不包含请求体）。 */
    fun parse(headerBlock: String): LanHttpParseResult {
        if (headerBlock.isEmpty()) return LanHttpParseResult.Invalid("empty request")
        if (headerBlock.toByteArray(Charsets.ISO_8859_1).size > MAX_HEADER_BYTES) {
            return LanHttpParseResult.Invalid("request headers too large")
        }
        val lines = headerBlock.lines()
        val requestLine = lines.firstOrNull()?.trimEnd() ?: return LanHttpParseResult.Invalid("missing request line")
        val parts = requestLine.split(' ')
        if (parts.size != 3) return LanHttpParseResult.Invalid("malformed request line")
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        if (!METHOD.matches(method)) return LanHttpParseResult.Invalid("unsupported method token")
        if (!VERSION.matches(version)) return LanHttpParseResult.Invalid("unsupported HTTP version")
        if (!target.startsWith('/')) return LanHttpParseResult.Invalid("target must be origin-form")
        if (target.length > 2048) return LanHttpParseResult.Invalid("target too long")
        if (target.contains('#')) return LanHttpParseResult.Invalid("fragment not allowed")

        val queryIndex = target.indexOf('?')
        val path = if (queryIndex >= 0) target.substring(0, queryIndex) else target
        val query = if (queryIndex >= 0) target.substring(queryIndex + 1) else null
        if (path.isEmpty()) return LanHttpParseResult.Invalid("empty path")

        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) return LanHttpParseResult.Invalid("malformed header")
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            if (name.isEmpty() || name.contains(' ')) return LanHttpParseResult.Invalid("malformed header name")
            if (headers.size >= MAX_HEADERS && !headers.containsKey(name)) {
                return LanHttpParseResult.Invalid("too many headers")
            }
            headers[name] = line.substring(colon + 1).trim()
        }

        return LanHttpParseResult.Ok(
            LanHttpRequest(
                method = method,
                target = target,
                path = path,
                query = query,
                version = version,
                headers = headers,
            )
        )
    }

    /** 从字节流中读取请求头（读到空行为止，兼容 CRLF / LF）。返回 null 表示连接已断开。 */
    fun readHeaderBlock(input: java.io.InputStream): String? {
        val buffer = java.io.ByteArrayOutputStream(1024)
        var state = 0 // 0=普通, 1=收到 CR, 2=收到 LF, 3=收到 CRLF, 4=收到 CRLFCR
        while (true) {
            val value = input.read()
            if (value < 0) return if (buffer.size() == 0) null else String(buffer.toByteArray(), Charsets.ISO_8859_1)
            buffer.write(value)
            if (buffer.size() > MAX_HEADER_BYTES) return String(buffer.toByteArray(), Charsets.ISO_8859_1)
            val b = value.toChar()
            state = when {
                state == 0 && b == '\r' -> 1
                state == 0 && b == '\n' -> 2
                state == 1 && b == '\n' -> 3
                state == 2 && b == '\n' -> 4
                state == 3 && b == '\r' -> 5
                state == 5 && b == '\n' -> 6
                else -> 0
            }
            // 头结束：CRLFCRLF（state 6）或 LFLF（state 4）
            if (state == 6 || state == 4) return String(buffer.toByteArray(), Charsets.ISO_8859_1)
        }
    }
}

/** 一个已编码的 HTTP 响应（小响应体一次性写出；ZIP 下载不用它，走 chunked）。 */
class LanHttpResponse(
    val status: Int,
    val contentType: String,
    val body: ByteArray,
    val extraHeaders: List<Pair<String, String>> = emptyList(),
) {

    fun headerBytes(): ByteArray {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        for ((name, value) in extraHeaders) sb.append(name).append(": ").append(value).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    fun writeTo(output: OutputStream) {
        output.write(headerBytes())
        output.write(body)
        output.flush()
    }

    companion object {
        fun json(status: Int, json: String): LanHttpResponse =
            LanHttpResponse(status, LanProtocol.JSON_CONTENT_TYPE, json.toByteArray(Charsets.UTF_8))

        fun error(status: Int, code: String): LanHttpResponse =
            json(status, LanProtocol.errorJson(code))

        fun statusText(status: Int): String = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Unknown"
        }
    }
}

/**
 * HTTP/1.1 chunked 编码输出流：用于「边遍历数据集边压缩边发送」的 ZIP 下载，
 * 避免把整个会话复制到临时文件或一次性读进内存。
 */
class LanChunkedOutputStream(
    private val output: OutputStream,
    private val chunkSize: Int = 64 * 1024,
) : OutputStream() {

    private val buffer = ByteArray(chunkSize.coerceAtLeast(1))
    private var count = 0
    private var closed = false

    override fun write(b: Int) {
        if (closed) throw java.io.IOException("chunked stream closed")
        if (count == buffer.size) flushChunk()
        buffer[count++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed) throw java.io.IOException("chunked stream closed")
        var offset = off
        var remaining = len
        while (remaining > 0) {
            val room = buffer.size - count
            if (room == 0) {
                flushChunk()
                continue
            }
            val take = if (remaining < room) remaining else room
            System.arraycopy(b, offset, buffer, count, take)
            count += take
            offset += take
            remaining -= take
        }
    }

    private fun flushChunk() {
        if (count == 0) return
        output.write(Integer.toHexString(count).toByteArray(Charsets.US_ASCII))
        output.write(CRLF)
        output.write(buffer, 0, count)
        output.write(CRLF)
        count = 0
    }

    override fun flush() {
        if (closed) return
        flushChunk()
        output.flush()
    }

    override fun close() {
        if (closed) return
        flushChunk()
        output.write(FINAL_CHUNK)
        output.flush()
        closed = true
    }

    private companion object {
        val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        val FINAL_CHUNK = "0\r\n\r\n".toByteArray(Charsets.US_ASCII)
    }
}
