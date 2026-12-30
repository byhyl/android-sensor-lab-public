package com.sensorlab.android.transfer.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LanHttpTest {

    private fun okParse(text: String): LanHttpRequest =
        when (val result = LanHttpParser.parse(text)) {
            is LanHttpParseResult.Ok -> result.request
            is LanHttpParseResult.Invalid -> throw AssertionError("expected Ok: " + result.reason)
        }

    private fun invalidParse(text: String): String =
        when (val result = LanHttpParser.parse(text)) {
            is LanHttpParseResult.Invalid -> result.reason
            is LanHttpParseResult.Ok -> throw AssertionError("expected Invalid, got " + result.request)
        }

    @Test
    fun parsesRequestLinePathQueryAndHeaders() {
        val request = okParse(
            "GET /api/datasets?since=1&x=2 HTTP/1.1\r\n" +
                "Host: 192.168.1.7:8787\r\n" +
                "X-SensorLab-Token: 123456\r\n" +
                "\r\n"
        )
        assertEquals("GET", request.method)
        assertEquals("/api/datasets", request.path)
        assertEquals("since=1&x=2", request.query)
        assertEquals("HTTP/1.1", request.version)
        assertEquals("123456", request.header("X-SensorLab-Token"))
        assertEquals("123456", request.header("x-sensorlab-token"))
        assertNull(request.header("absent"))
    }

    @Test
    fun acceptsLfOnlyLineEndings() {
        val request = okParse("GET /api/info HTTP/1.1\nHost: test\n\n")
        assertEquals("/api/info", request.path)
        assertNull(request.query)
    }

    @Test
    fun rejectsMalformedRequests() {
        invalidParse("")
        invalidParse("GET /api/info HTTP/1.1 extra")
        invalidParse("get /api/info HTTP/1.1")
        invalidParse("GET http://evil/api/info HTTP/1.1")
        invalidParse("GET /api/info HTTP/2.0")
        invalidParse("BROKEN")
        invalidParse("GET /x#frag HTTP/1.1")
        invalidParse("GET /api/info HTTP/1.1\r\nBadHeader\r\n\r\n")
    }

    @Test
    fun readsHeaderBlockAndLeavesBodyUntouched() {
        val raw = "GET /api/info HTTP/1.1\r\nHost: x\r\n\r\nBODY"
        val input = ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1))
        val header = LanHttpParser.readHeaderBlock(input)
        assertTrue(header!!.startsWith("GET /api/info"))
        assertTrue(header.endsWith("\r\n\r\n"))
        val rest = input.readBytes().toString(Charsets.ISO_8859_1)
        assertEquals("BODY", rest)
    }

    @Test
    fun jsonResponseHasStatusHeadersAndBody() {
        val response = LanHttpResponse.error(401, "unauthorized")
        val headerText = response.headerBytes().toString(Charsets.ISO_8859_1)
        assertTrue(headerText.startsWith("HTTP/1.1 401 Unauthorized\r\n"))
        assertTrue(headerText.contains("Content-Type: application/json; charset=utf-8"))
        assertTrue(headerText.contains("Content-Length: " + response.body.size))
        assertTrue(headerText.contains("Connection: close"))
        val body = String(response.body, Charsets.UTF_8)
        assertEquals("{\"error\":\"unauthorized\"}", body)

        val out = ByteArrayOutputStream()
        response.writeTo(out)
        val all = out.toByteArray()
        assertTrue(all.size > response.body.size)
    }

    @Test
    fun chunkedStreamFramesEveryChunk() {
        val out = ByteArrayOutputStream()
        val chunked = LanChunkedOutputStream(out, chunkSize = 4)
        chunked.write("abcdef".toByteArray(Charsets.US_ASCII))
        chunked.close()
        val encoded = out.toString(Charsets.ISO_8859_1.name())
        assertEquals("4\r\nabcd\r\n2\r\nef\r\n0\r\n\r\n", encoded)
    }

    @Test
    fun infoAndDatasetJsonUseProtocolSchema() {
        val info = LanProtocol.infoJson("TestDevice", "1.3.0-test", 8787)
        val parsedInfo = com.sensorlab.android.core.util.JsonValue.parse(info)
        assertEquals("sensorlab.lan/v1", parsedInfo["schema"]?.asStringOrNull())
        assertEquals("TestDevice", parsedInfo["device"]?.asStringOrNull())
        assertEquals(8787L, parsedInfo["port"]?.asLongOrNull() ?: -1L)
        assertEquals("android", parsedInfo["platform"]?.asStringOrNull())

        val datasets = LanProtocol.datasetsJson(
            listOf(LanDatasetInfo("S_20261204_101500_123", LanDatasetKind.SESSION, 10L, 2, 0L))
        )
        val parsedDatasets = com.sensorlab.android.core.util.JsonValue.parse(datasets)
        assertEquals("sensorlab.lan/v1", parsedDatasets["schema"]?.asStringOrNull())
        assertEquals(
            "S_20261204_101500_123",
            parsedDatasets["datasets"]?.asArrayOrNull()?.firstOrNull()?.get("id")?.asStringOrNull(),
        )
        assertEquals(
            "session",
            parsedDatasets["datasets"]?.asArrayOrNull()?.firstOrNull()?.get("kind")?.asStringOrNull(),
        )
    }
}
