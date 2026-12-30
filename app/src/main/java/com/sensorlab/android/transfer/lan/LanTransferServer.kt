package com.sensorlab.android.transfer.lan

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 局域网传输 HTTP 服务引擎（纯 Kotlin/JVM，无 android.* 依赖，可 JVM 单测）。
 *
 * 只负责：
 *  - ServerSocket 监听与端口冲突顺延（默认 8787，实际端口通过 [boundPort] 暴露）；
 *  - 协议路由 GET /api/info、GET /api/datasets、GET /api/datasets/{id}.zip；
 *  - token 鉴权（除 /api/info 外全部要求 X-SensorLab-Token）；
 *  - 数据集 ZIP 的流式打包（chunked，条目统一 `{id}/` 前缀，禁止路径逃逸）。
 *
 * 前台服务、通知、权限、Wi-Fi IP 采集在 Android 侧 [LanTransferService] 中完成。
 */
class LanTransferServer(
    private val token: String,
    private val deviceName: String,
    private val appVersion: String,
    private val sessionRoot: File?,
    private val calibrationRoot: File?,
    private val bindAddress: String = "0.0.0.0",
    private val preferredPort: Int = LanProtocol.DEFAULT_PORT,
    private val portAttempts: Int = LanProtocol.MAX_PORT_ATTEMPTS,
    private val datasetScanner: (File?, File?) -> List<LanDatasetInfo> = { sessions, calibration ->
        LanDatasetScanner.scan(sessions, calibration)
    },
    private val onDatasetsScanned: (Int) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val authorized: () -> Boolean = { true },
) {

    /** 启动结果：started=false 时 error 为可读原因（例如端口全部被占用）。 */
    data class StartResult(val started: Boolean, val port: Int, val error: String?)

    private val running = AtomicBoolean(false)
    private val bindLock = Any()

    @Volatile
    private var socket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var boundPort: Int = 0

    /** 当前实际监听端口；未运行时为 0。 */
    fun boundPort(): Int = boundPort

    fun isRunning(): Boolean = running.get()

    /**
     * 绑定端口并启动接受循环。端口被占用时自动向后顺延（最多 [portAttempts] 次）；
     * preferredPort == 0 时使用系统临时端口（仅供单测）。
     */
    fun start(): StartResult = synchronized(bindLock) {
        if (running.get()) return@synchronized StartResult(true, boundPort, null)
        var lastError: String? = null
        val attempts = if (preferredPort <= 0) 1 else portAttempts.coerceAtLeast(1)
        for (offset in 0 until attempts) {
            val candidatePort = if (preferredPort <= 0) 0 else preferredPort + offset
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(bindAddress, candidatePort))
                socket = server
                boundPort = server.localPort
                lastError = null
                break
            } catch (t: Throwable) {
                lastError = "端口 " + candidatePort + " 不可用：" + (t.message ?: t.javaClass.simpleName)
                if (preferredPort > 0) {
                    log("bind failed on port " + candidatePort + ": " + (t.message ?: t.javaClass.simpleName))
                }
            }
        }
        val server = socket
            ?: return@synchronized StartResult(false, 0, lastError ?: "无法监听局域网端口")
        running.set(true)
        val thread = Thread({ acceptLoop(server) }, "sensorlab-lan-server")
        thread.isDaemon = true
        thread.start()
        acceptThread = thread
        log("LAN server started on " + bindAddress + ":" + boundPort)
        StartResult(true, boundPort, null)
    }

    /** 停止监听并失效：关闭 ServerSocket 后新连接一律失败，token 不再可用。 */
    fun stop() {
        synchronized(bindLock) {
            if (!running.get() && socket == null) return
            running.set(false)
            try {
                socket?.close()
            } catch (t: Throwable) {
                log("close server socket failed: " + (t.message ?: t.javaClass.simpleName))
            }
            socket = null
            val thread = acceptThread
            acceptThread = null
            if (thread != null && thread !== Thread.currentThread()) {
                try {
                    thread.join(2_000L)
                } catch (t: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            boundPort = 0
            log("LAN server stopped")
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (t: Throwable) {
                if (running.get()) {
                    log("accept failed: " + (t.message ?: t.javaClass.simpleName))
                }
                break
            }
            try {
                client.use { handleClient(it) }
            } catch (t: Throwable) {
                log("connection failed: " + (t.message ?: t.javaClass.simpleName))
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val output = BufferedOutputStream(client.getOutputStream())
        val headerBlock = LanHttpParser.readHeaderBlock(input) ?: return
        when (val parsed = LanHttpParser.parse(headerBlock)) {
            is LanHttpParseResult.Invalid -> {
                LanHttpResponse.error(400, "bad_request").writeTo(output)
            }
            is LanHttpParseResult.Ok -> route(parsed.request, output)
        }
        output.flush()
    }

    private fun route(request: LanHttpRequest, output: OutputStream) {
        if (!authorized()) {
            LanHttpResponse.error(403, "license_required").writeTo(output)
            return
        }
        if (request.method != "GET") {
            LanHttpResponse.error(400, "method_not_allowed").writeTo(output)
            return
        }
        // /api/info 无需鉴权（PC 用来校验 schema 与端口）。
        if (request.path == LanProtocol.INFO_PATH) {
            val body = LanProtocol.infoJson(deviceName, appVersion, boundPort)
            LanHttpResponse.json(200, body).writeTo(output)
            return
        }
        // 其余路径全部要求 token；缺失/错误统一 401。
        if (!LanToken.matches(token, request.header(LanProtocol.TOKEN_HEADER))) {
            LanHttpResponse.error(401, "unauthorized").writeTo(output)
            return
        }
        when {
            request.path == LanProtocol.DATASETS_PATH -> respondDatasets(output)
            request.path.startsWith(LanProtocol.DATASET_PATH_PREFIX) -> respondDatasetZip(request.path, output)
            else -> LanHttpResponse.error(404, "not_found").writeTo(output)
        }
    }

    private fun respondDatasets(output: OutputStream) {
        val datasets = try {
            datasetScanner(sessionRoot, calibrationRoot)
        } catch (t: Throwable) {
            log("dataset scan failed: " + (t.message ?: t.javaClass.simpleName))
            LanHttpResponse.error(500, "internal_error").writeTo(output)
            return
        }
        try {
            onDatasetsScanned(datasets.size)
        } catch (t: Throwable) {
            log("dataset count callback failed: " + (t.message ?: t.javaClass.simpleName))
        }
        LanHttpResponse.json(200, LanProtocol.datasetsJson(datasets)).writeTo(output)
    }

    private fun respondDatasetZip(rawPath: String, output: OutputStream) {
        val remainder = rawPath.substring(LanProtocol.DATASET_PATH_PREFIX.length)
        if (!remainder.endsWith(LanProtocol.ZIP_SUFFIX) || remainder.length <= LanProtocol.ZIP_SUFFIX.length) {
            LanHttpResponse.error(404, "not_found").writeTo(output)
            return
        }
        val datasetId = remainder.dropLast(LanProtocol.ZIP_SUFFIX.length)
        if (!LanPathPolicy.isValidDatasetId(datasetId)) {
            LanHttpResponse.error(400, "invalid_dataset_id").writeTo(output)
            return
        }
        val kind = if (LanPathPolicy.isValidSessionId(datasetId)) {
            LanDatasetKind.SESSION
        } else {
            LanDatasetKind.CALIBRATION
        }
        val root = if (kind == LanDatasetKind.SESSION) sessionRoot else calibrationRoot
        val dir = LanPathPolicy.resolveDatasetDir(root, datasetId)
        val manifest = if (dir == null) null else File(dir, LanDatasetScanner.manifestName(kind))
        if (dir == null || manifest == null || !manifest.isFile) {
            LanHttpResponse.error(404, "dataset_not_found").writeTo(output)
            return
        }
        streamZip(datasetId, dir, output)
    }

    /**
     * 边遍历边压缩边发送。响应头使用 Transfer-Encoding: chunked，因此不需要事先知道 ZIP 大小，
     * 也不会在手机上产生临时 ZIP 副本。
     */
    private fun streamZip(datasetId: String, datasetDir: File, output: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(LanProtocol.ZIP_CONTENT_TYPE).append("\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("X-SensorLab-Schema: ").append(LanProtocol.SCHEMA).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        output.write(header)
        output.flush()

        val chunked = LanChunkedOutputStream(output)
        var fileCount = 0
        try {
            ZipOutputStream(BufferedOutputStream(chunked, 64 * 1024)).use { zip ->
                val rootPath = datasetDir.toPath()
                var tooMany = false
                Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        fileCount += 1
                        if (fileCount > LanDatasetScanner.MAX_FILES_PER_DATASET) {
                            tooMany = true
                            return FileVisitResult.TERMINATE
                        }
                        val relative = rootPath.relativize(path).toString().replace(File.separatorChar, '/')
                        val entryName = LanPathPolicy.zipEntryName(datasetId, relative)
                            ?: return FileVisitResult.CONTINUE
                        zip.putNextEntry(ZipEntry(entryName))
                        Files.newInputStream(path).use { input -> input.copyTo(zip, 64 * 1024) }
                        zip.closeEntry()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(path: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                })
                if (tooMany) {
                    throw IOException(
                        "数据集文件数超过上限 " + LanDatasetScanner.MAX_FILES_PER_DATASET
                    )
                }
            }
            log("zip streamed: " + datasetId + " files=" + fileCount)
        } catch (t: Throwable) {
            // 响应头已发送，无法再改 500 JSON；关闭连接让 PC 收到截断的 ZIP 并显式报错。
            log("zip stream failed for " + datasetId + ": " + (t.message ?: t.javaClass.simpleName))
            try {
                chunked.close()
            } catch (ignored: Throwable) {
                // 连接已断开
            }
        }
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 15_000
    }
}
