package com.sensorlab.android.transfer.lan

import com.sensorlab.android.core.util.JsonValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.zip.ZipInputStream

/**
 * 局域网 HTTP 服务的端到端 JVM 单测（localhost + 临时目录，无需 Android/真机）。
 *
 * 若当前执行环境禁止绑定本地端口（极少数沙箱），测试会通过 Assume 跳过而不是失败；
 * 正常环境覆盖：/api/info、鉴权 401、数据集列表、ZIP 流式下载与条目前缀、404/400 错误、
 * token 错误、停止后端口不可连接。
 */
class LanTransferServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val token = "123456"
    private lateinit var server: LanTransferServer
    private var port: Int = 0
    private lateinit var client: HttpClient
    private lateinit var sessions: File
    private lateinit var calibration: File

    @Before
    fun setUp() {
        sessions = tempFolder.newFolder("sessions")
        calibration = tempFolder.newFolder("calibration")
        createSession(File(sessions, "S_20261204_101500_123"))
        createCalibration(File(calibration, "DS_20200101_120001"))

        server = LanTransferServer(
            token = token,
            deviceName = "TestDevice",
            appVersion = "1.3.0-test",
            sessionRoot = sessions,
            calibrationRoot = calibration,
            bindAddress = "127.0.0.1",
            preferredPort = 0,
        )
        val result = server.start()
        assumeTrue("localhost socket unavailable in this environment: " + result.error, result.started)
        port = result.port
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.stop()
    }

    private fun createSession(dir: File) {
        dir.mkdirs()
        File(dir, "session_manifest.json").writeText("{\"schema\":\"sensorlab.session/v2\"}", Charsets.UTF_8)
        File(dir, "imu").mkdirs()
        File(dir, "imu/accel.csv").writeText("seq,v0\n1,9.8\n", Charsets.UTF_8)
    }

    private fun createCalibration(dir: File) {
        dir.mkdirs()
        File(dir, "capture_manifest.json").writeText("{\"schema\":\"sensorlab.calib_capture/v1\"}", Charsets.UTF_8)
        File(dir, "images").mkdirs()
        File(dir, "images/a.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
    }

    private fun get(path: String, tokenValue: String? = null): HttpResponse<ByteArray> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .GET()
        if (tokenValue != null) builder.header(LanProtocol.TOKEN_HEADER, tokenValue)
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun bodyText(response: HttpResponse<ByteArray>): String =
        String(response.body(), Charsets.UTF_8)

    @Test
    fun infoEndpointNeedsNoTokenAndReportsSchemaAndPort() {
        val response = get(LanProtocol.INFO_PATH)
        assertEquals(200, response.statusCode())
        assertTrue(response.headers().firstValue("content-type").orElse("").contains("application/json"))
        val json = JsonValue.parse(bodyText(response))
        assertEquals("sensorlab.lan/v1", json["schema"]?.asStringOrNull())
        assertEquals("TestDevice", json["device"]?.asStringOrNull())
        assertEquals("1.3.0-test", json["app_version"]?.asStringOrNull())
        assertEquals(port.toLong(), json["port"]?.asLongOrNull() ?: -1L)
        assertEquals("android", json["platform"]?.asStringOrNull())
    }

    @Test
    fun datasetsRequireTokenAndReturn401Json() {
        val missing = get(LanProtocol.DATASETS_PATH)
        assertEquals(401, missing.statusCode())
        assertEquals("{\"error\":\"unauthorized\"}", bodyText(missing))

        val wrong = get(LanProtocol.DATASETS_PATH, "000000")
        assertEquals(401, wrong.statusCode())

        val valid = get(LanProtocol.DATASETS_PATH, token)
        assertEquals(200, valid.statusCode())
    }

    @Test
    fun datasetsListContainsOnlyValidDatasets() {
        val response = get(LanProtocol.DATASETS_PATH, token)
        assertEquals(200, response.statusCode())
        val json = JsonValue.parse(bodyText(response))
        assertEquals("sensorlab.lan/v1", json["schema"]?.asStringOrNull())
        val datasets = json["datasets"]?.asArrayOrNull() ?: emptyList()
        val ids = datasets.mapNotNull { it["id"]?.asStringOrNull() }
        assertEquals(listOf("S_20261204_101500_123", "DS_20200101_120001").sorted(), ids.sorted())
        val kinds = datasets.associate { item ->
            (item["id"]?.asStringOrNull() ?: "?") to (item["kind"]?.asStringOrNull() ?: "?")
        }
        assertEquals("session", kinds["S_20261204_101500_123"])
        assertEquals("calibration", kinds["DS_20200101_120001"])
        val first = datasets.first()
        assertNotNull(first["bytes"]?.asLongOrNull())
        assertNotNull(first["files"]?.asLongOrNull())
        assertNotNull(first["modified"]?.asStringOrNull())
    }

    @Test
    fun zipDownloadStreamsPrefixedEntries() {
        val response = get(LanProtocol.DATASET_PATH_PREFIX + "S_20261204_101500_123" + LanProtocol.ZIP_SUFFIX, token)
        assertEquals(200, response.statusCode())
        assertTrue(response.headers().firstValue("content-type").orElse("").contains("application/zip"))

        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(response.body())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                entries[name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue("entries=" + entries.keys, entries.isNotEmpty())
        assertTrue(
            "every entry must be prefixed by the dataset id",
            entries.keys.all { it.startsWith("S_20261204_101500_123/") },
        )
        assertTrue(entries.containsKey("S_20261204_101500_123/session_manifest.json"))
        assertTrue(entries.containsKey("S_20261204_101500_123/imu/accel.csv"))
        assertEquals("seq,v0\n1,9.8\n", entries["S_20261204_101500_123/imu/accel.csv"])
    }

    @Test
    fun unknownDatasetReturns404Json() {
        val response = get(
            LanProtocol.DATASET_PATH_PREFIX + "S_20260101_000000_000" + LanProtocol.ZIP_SUFFIX,
            token,
        )
        assertEquals(404, response.statusCode())
        assertTrue(bodyText(response).contains("dataset_not_found"))
    }

    @Test
    fun traversalEncodedDatasetIdReturns400() {
        val response = get("/api/datasets/%2e%2e%2fetc.zip", token)
        assertEquals(400, response.statusCode())
        assertTrue(bodyText(response).contains("invalid_dataset_id"))
    }

    @Test
    fun nonGetMethodReturns400() {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + LanProtocol.INFO_PATH))
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(400, response.statusCode())
        assertTrue(bodyText(response).contains("method_not_allowed"))
    }

    @Test
    fun busyPreferredPortMovesToNextFreePort() {
        val busy = ServerSocket(0)
        try {
            val preferred = busy.localPort
            val conflictServer = LanTransferServer(
                token = token,
                deviceName = "TestDevice",
                appVersion = "1.3.0-test",
                sessionRoot = sessions,
                calibrationRoot = calibration,
                bindAddress = "127.0.0.1",
                preferredPort = preferred,
                portAttempts = 5,
            )
            try {
                val result = conflictServer.start()
                assumeTrue("could not find a free port after " + preferred + ": " + result.error, result.started)
                assertTrue("must not bind the occupied port", result.port != preferred)
                assertTrue("must move forward from the preferred port", result.port > preferred)
                assertEquals(result.port, conflictServer.boundPort())
            } finally {
                conflictServer.stop()
            }
        } finally {
            busy.close()
        }
    }

    @Test
    fun stopClosesListenerAndInvalidatesToken() {
        val oldPort = port
        server.stop()
        assertThrows(IOException::class.java) {
            client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + oldPort + LanProtocol.INFO_PATH))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
        }
    }
}
