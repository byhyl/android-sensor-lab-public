package com.sensorlab.android.recorder

import android.content.Context
import android.content.pm.PackageManager
import com.sensorlab.android.core.capability.DeviceInfoProvider
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.ChannelCounters
import com.sensorlab.android.core.model.EventCode
import com.sensorlab.android.core.model.EventRecord
import com.sensorlab.android.core.model.EventSeverity
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.RecordingContext
import com.sensorlab.android.core.model.RecordingState
import com.sensorlab.android.core.model.RecordingStatus
import com.sensorlab.android.core.model.Sequencer
import com.sensorlab.android.core.model.SessionContract
import com.sensorlab.android.core.model.SessionManifest
import com.sensorlab.android.core.model.SessionProfileRef
import com.sensorlab.android.core.model.SessionSummary
import com.sensorlab.android.core.storage.SessionRepository
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.time.TimebaseManager
import com.sensorlab.android.core.time.TimebaseSnapshot
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.JsonValue
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.inspector.HardwareInspector
import com.sensorlab.android.quality.QualityAnalyzer
import com.sensorlab.android.sensor.camera.CameraManualRequest
import com.sensorlab.android.sensor.camera.CameraRecordingSource
import com.sensorlab.android.sensor.camera.VideoRecordingSource
import com.sensorlab.android.sensor.environment.EnvironmentRecordingSource
import com.sensorlab.android.sensor.gnss.GnssRecordingSource
import com.sensorlab.android.sensor.imu.ImuRecordingSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class StartOutcome(
    val started: Boolean,
    val sessionId: String?,
    val message: String?,
    val warnings: List<String> = emptyList(),
    val activeChannels: Set<String> = emptySet(),
    val videoStarted: Boolean = false,
)

data class StopOutcome(
    val stopped: Boolean,
    val sessionId: String?,
    val summary: SessionSummary?,
    val qualityReportGenerated: Boolean,
    val message: String?,
)

/**
 * Owns the whole capture session lifecycle: directory creation, time base, capabilities snapshot,
 * provider start/stop, bounded async writing, live counters, manifest and post session quality pass.
 *
 * Behaviour contract (V1.0):
 *  - Acquisition only while the app is in the foreground. The recording screen keeps the screen on;
 *    when the activity is paused the engine records an explicit WARN event and stops, it never claims
 *    background/locked-screen support.
 *  - Every provider failure degrades to a partial session instead of aborting everything.
 */
class RecordingEngine(private val appContext: Context) {

    companion object {
        private const val TAG = "RecordingEngine"
        const val APP_VERSION = "1.0"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val statusFlow = MutableStateFlow(RecordingStatus(RecordingState.IDLE))
    val status: StateFlow<RecordingStatus> = statusFlow.asStateFlow()

    /** 旁路实时监看（相机预览 / 姿态 / 定位）；由 sink 更新，UI 通过 StateFlow 观察。 */
    private val liveTelemetry = LiveTelemetry()
    val live: StateFlow<RecordingLiveState> = liveTelemetry.state

    private val lock = Any()
    private var writer: SessionWriter? = null
    private var sessionDir: File? = null
    private var sessionId: String? = null
    private var config: RecordingConfig? = null
    private var profileRef: SessionProfileRef? = null
    private var timebase: TimebaseSnapshot? = null
    private var recordingContext: RecordingContext? = null
    private val sources = ArrayList<RecordingSource>()
    private var tickerJob: Job? = null
    private var startElapsedRealtimeNanos = 0L
    private var startUtcMillis = 0L
    private var eventCount = AtomicInteger(0)

    /** 启动阶段各 source 返回的 notes（含相机手动参数实际生效/降级说明），写入 manifest.notes。 */
    private var videoFailed = false
    private var startupNotes: List<String> = emptyList()
    private var lastBytes = 0L
    private var lastBytesAt = 0L
    private var writeRate = 0.0
    private var durationLimitJob: Job? = null

    fun isRecording(): Boolean = statusFlow.value.state == RecordingState.RECORDING ||
        statusFlow.value.state == RecordingState.PREPARING

    fun currentSessionDir(): File? = sessionDir

    /**
     * Starts a capture session. Returns [StartOutcome] with explicit warnings for partial success.
     *
     * @param profile 采集方案引用（用户从「采集配置」选择了内置 profile 时传入）；仅用于写入
     *        session_manifest.json 的 profile_id / profile_name / profile_schema，自定义配置传 null。
     *        该参数保持默认值，既有调用方（首页快捷采集 / 验收 Harness）源码兼容。
     */
    private fun permits(config: RecordingConfig): Boolean =
        com.sensorlab.android.account.AccountManager.hasFeature("core") &&
            (!config.enableGnss || com.sensorlab.android.account.AccountManager.hasFeature("gnss_ppk"))

    fun canContinueRecording(): Boolean = synchronized(lock) {
        config?.let(::permits) ?: true
    }

    fun start(
        requested: RecordingConfig,
        profile: SessionProfileRef? = null,
        videoPreview: android.view.Surface? = null,
    ): StartOutcome = synchronized(lock) {
        if (isRecording() || writer != null) {
            return StartOutcome(false, sessionId, "已有采集会话正在进行或尚未完成收尾，请先停止并确认会话关闭。")
        }
        if (!permits(requested)) return StartOutcome(false, null, "没有录制或所选定位通道的授权。")
        val storage = StorageMonitor.snapshot(appContext)
        if (storage.lowSpace) {
            return StartOutcome(false, null, "存储空间不足（剩余 ${Fmt.bytes(storage.freeBytes)}），已拒绝启动采集。")
        }
        val warnings = ArrayList<String>()
        val manager = TimebaseManager()
        val id = SessionStorage.newSessionId()
        val dir = try {
            SessionStorage.createSessionDirectory(appContext, id)
        } catch (t: Throwable) {
            Logx.e(TAG, "create session dir failed", t)
            return StartOutcome(false, null, "无法创建会话目录：${t.message}")
        }
        statusFlow.value = RecordingStatus(state = RecordingState.PREPARING, sessionId = id, sessionDir = dir.absolutePath)
        val base = manager.captureSessionStart(id)
        val newWriter = SessionWriter(dir)
        newWriter.start()
        writer = newWriter
        sessionDir = dir
        sessionId = id
        config = requested.copy(cameraId = requested.cameraId)
        profileRef = profile
        timebase = base
        startElapsedRealtimeNanos = base.startElapsedRealtimeNanos
        startUtcMillis = base.startUtcMillis
        lastBytes = 0L
        lastBytesAt = System.currentTimeMillis()
        writeRate = 0.0
        eventCount = AtomicInteger(0)
        val seq = Sequencer()
        val ctx = RecordingContext(
            sessionId = id,
            sessionStartElapsedRealtimeNanos = base.startElapsedRealtimeNanos,
            sequencer = seq,
        )
        recordingContext = ctx
        val videoMode = requested.enableCamera && requested.cameraFormat == RecordingConfig.CAMERA_VIDEO_FORMAT
        videoFailed = false
        liveTelemetry.startSession(dir, cameraEnabled = requested.enableCamera, gnssEnabled = requested.enableGnss, videoMode = videoMode)

        // Persist the time base and the capability snapshot before any sample is written.
        runCatching { SessionStorage.writeText(File(dir, SessionContract.TIMEBASE_FILE), base.toJson().toJsonString()) }
            .onFailure { warnings.add("${SessionContract.TIMEBASE_FILE} 写入失败: ${it.message}") }
        runCatching { SessionStorage.writeText(File(dir, SessionContract.METADATA_FILE), buildMetadata(id, base, requested).toJsonString()) }
            .onFailure { warnings.add("${SessionContract.METADATA_FILE} 写入失败: ${it.message}") }
        runCatching {
            val report = HardwareInspector.inspect(appContext, probeSensors = false)
            SessionStorage.writeText(File(dir, SessionContract.DEVICE_CAPABILITIES_FILE), report.toJson().toJsonString())
        }.onFailure { warnings.add("${SessionContract.DEVICE_CAPABILITIES_FILE} 写入失败: ${it.message}") }

        writeEvent(EventSeverity.INFO, EventCode.RECORDING_STARTED, "session started, config=${requested.toJson().toJsonString(pretty = false)}")

        // 写入优先：先入有界队列，再旁路更新实时监看（LiveTelemetry 内部不阻塞、不解码大图到当前线程）。
        val sink: (LabRecord) -> Unit = { record ->
            writer?.offer(record)
            liveTelemetry.onRecord(record)
        }
        val eventSink: (String, String, String) -> Unit = { severity, code, detail ->
            if (videoPreview != null && code == EventCode.CAMERA_ERROR && statusFlow.value.sessionId == id) {
                statusFlow.value = statusFlow.value.copy(errorMessage = detail)
            }
            writeEvent(parseSeverity(severity), code, detail)
        }
        val catalogue = SensorCatalog.enumerate(appContext).associateBy { it.channelKey }

        sources.clear()
        if (requested.imuChannels.isNotEmpty()) {
            sources.add(
                ImuRecordingSource(
                    context = appContext,
                    channels = requested.imuChannels,
                    requestedRateHz = requested.imuRequestedRateHz,
                    maxReportLatencyUs = requested.imuMaxReportLatencyUs,
                )
            )
        }
        if (requested.environmentChannels.isNotEmpty()) {
            sources.add(
                EnvironmentRecordingSource(
                    context = appContext,
                    channels = requested.environmentChannels,
                    requestedRateHz = requested.environmentRequestedRateHz,
                )
            )
        }
        if (requested.enableGnss) {
            sources.add(GnssRecordingSource(context = appContext, config = requested))
        }
        if (requested.enableCamera) {
            sources.add(
                if (videoMode) VideoRecordingSource(appContext, requested.cameraId, videoPreview) else CameraRecordingSource(
                    context = appContext,
                    requestedCameraId = requested.cameraId,
                    periodMs = requested.cameraJpegPeriodMs,
                    preferredWidth = requested.cameraCaptureWidth,
                    preferredHeight = requested.cameraCaptureHeight,
                    manualRequest = CameraManualRequest.from(requested),
                )
            )
        }

        val activeChannels = mutableSetOf<String>()
        for (source in sources) {
            try {
                val result = source.start(ctx, sink, eventSink)
                if (!result.started) {
                    if (source is VideoRecordingSource) videoFailed = true
                    warnings.add("${source.displayName} 未启动：${result.message ?: "unknown"}")
                    writeEvent(EventSeverity.WARN, EventCode.SENSOR_REGISTER_FAILED, "${source.displayName}: ${result.message ?: "unknown"}")
                } else {
                    activeChannels.addAll(result.activeChannels)
                    warnings.addAll(result.notes)
                }
            } catch (t: Throwable) {
                if (source is VideoRecordingSource) videoFailed = true
                Logx.e(TAG, "source ${source.displayName} start threw", t)
                warnings.add("${source.displayName} 启动异常：${t.javaClass.simpleName}: ${t.message}")
                writeEvent(EventSeverity.ERROR, EventCode.SENSOR_REGISTER_FAILED, "${source.displayName}: ${t.message}")
            }
        }
        SessionStorage.writeText(File(dir, SessionContract.SENSOR_CATALOGUE_FILE), buildChannelCatalogue(catalogue).toJsonString())
        startupNotes = warnings.toList()

        statusFlow.value = RecordingStatus(
            state = RecordingState.RECORDING,
            sessionId = id,
            sessionDir = dir.absolutePath,
            startUtcMillis = startUtcMillis,
            startElapsedRealtimeNanos = startElapsedRealtimeNanos,
            queueCapacity = newWriter.queueCapacity(),
        )
        startTicker()
        startDurationWatchdog(requested.maxDurationSec)
        Logx.i(TAG, "session $id started at ${Fmt.utcIsoTime(startUtcMillis)} warnings=$warnings")
        StartOutcome(true, id, null, warnings, activeChannels, videoMode && !videoFailed)
    }

    /** Stops the session, closes files, writes manifest, and runs the offline quality pass. */
    fun stop(expectedSessionId: String? = statusFlow.value.sessionId): StopOutcome = synchronized(lock) {
        val id = sessionId
        val dir = sessionDir
        val w = writer
        if (w == null || dir == null || id == null || id != expectedSessionId) {
            return StopOutcome(false, null, null, false, "当前没有进行中的采集会话。")
        }
        statusFlow.value = statusFlow.value.copy(state = RecordingState.STOPPING)
        tickerJob?.cancel()
        durationLimitJob?.cancel()
        val notes = ArrayList<String>()
        for (source in sources.reversed()) {
            try {
                val r = source.stop()
                notes.addAll(r.notes)
                if (!r.stopped && source is VideoRecordingSource) videoFailed = true
                if (!r.stopped) notes.add("${source.displayName} 停止异常：${r.message}")
            } catch (t: Throwable) {
                if (source is VideoRecordingSource) videoFailed = true
                notes.add("${source.displayName} 停止异常：${t.message}")
            }
        }
        sources.clear()
        // 相机源已停止：清空预览并停止遥测发布（保留最后姿态/GNSS 摘要供页面回看）。
        liveTelemetry.stopSession()
        writeEvent(EventSeverity.INFO, EventCode.RECORDING_STOPPED, "session stopped by user or duration limit")
        val close = w.close()
        notes.addAll(close.notes)
        if (!close.finalized) {
            liveTelemetry.stopSession()
            val message = "写入线程尚未安全结束；会话文件未封存，请稍后重试停止。"
            statusFlow.value = statusFlow.value.copy(
                state = RecordingState.ERROR,
                warningMessage = close.notes.firstOrNull() ?: message,
            )
            return StopOutcome(false, id, null, false, message)
        }
        val cfg = config ?: RecordingConfig()
        val tb = timebase
        val stopElapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val stopUtc = System.currentTimeMillis()
        val videoFiles = if (cfg.cameraFormat == RecordingConfig.CAMERA_VIDEO_FORMAT) {
            listOf("camera/video.mp4", "camera/video_capture.csv").filter { File(dir, it).isFile }
        } else emptyList()
        val sizes = close.bytesPerFile + videoFiles.associateWith { File(dir, it).length() }
        val hashes = close.fileSha256 + videoFiles.filter { sizes.getValue(it) <= 64L * 1024L * 1024L }
            .mapNotNull { rel ->
                runCatching { rel to SessionStorage.sha256(File(dir, rel)) }
                    .onFailure { notes.add("无法计算 $rel 的 SHA-256：${it.message}") }.getOrNull()
            }.toMap()
        val completedCleanly = close.completedCleanly && !videoFailed
        val cameraSources = notes.filter { it.contains("camera_timestamp_source") }
        val manifest = SessionManifest(
            schemaVersion = SessionContract.MANIFEST_SCHEMA_VERSION,
            appVersion = APP_VERSION,
            sessionId = id,
            label = cfg.label,
            startUtcMillis = startUtcMillis,
            stopUtcMillis = stopUtc,
            startElapsedRealtimeNanos = startElapsedRealtimeNanos,
            stopElapsedRealtimeNanos = stopElapsed,
            durationSeconds = (stopElapsed - startElapsedRealtimeNanos) / 1_000_000_000.0,
            config = cfg,
            counters = close.counters,
            rowsPerFile = close.rowsPerFile,
            bytesPerFile = sizes,
            fileSha256 = hashes,
            clockDomains = listOf("CLOCK_BOOTTIME", "CLOCK_MONOTONIC", "UTC", "GNSS_TIME", "CAMERA_SENSOR_TIMESTAMP"),
            gnssTimebaseSummary = if (cfg.enableGnss) "见 gnss/clock.csv 与 timebase.json；GNSS→BOOTTIME 偏移仅作诊断。" else null,
            cameraTimestampSources = cameraSources,
            integrityEvents = eventCount.get(),
            completedCleanly = completedCleanly,
            notes = notes + (tb?.notes ?: emptyList()) + startupNotes,
            schema = SessionContract.MANIFEST_SCHEMA,
            appVersionName = installedVersionName(),
            device = runCatching { DeviceInfoProvider.collect(appContext).toJson() }.getOrNull(),
            profileId = profileRef?.id,
            profileName = profileRef?.name,
            profileSchema = profileRef?.schema,
        )
        try {
            writeSchema(dir, close.rowsPerFile.keys + videoFiles.filter { it.endsWith(".csv") })
            SessionStorage.writeText(File(dir, SessionContract.MANIFEST_FILE), manifest.toJson().toJsonString())
        } catch (e: java.io.IOException) {
            val message = "会话封存失败，原始文件已保留。请检查存储空间后重试保存：${e.message}"
            statusFlow.value = statusFlow.value.copy(state = RecordingState.ERROR, warningMessage = message)
            return StopOutcome(false, id, null, false, message)
        }

        var qualityGenerated = false
        if (com.sensorlab.android.account.AccountManager.hasFeature("quality")) try {
            val report = QualityAnalyzer.analyze(dir)
            qualityGenerated = QualityAnalyzer.writeReport(dir, report)
            if (!qualityGenerated) notes.add("质量报告写入失败，可在历史数据中重试。")
        } catch (t: Throwable) {
            Logx.e(TAG, "quality analysis failed", t)
            notes.add("质量分析失败：${t.javaClass.simpleName}: ${t.message}")
        }

        val summary = SessionRepository.summarise(dir)
        writer = null
        sessionDir = null
        sessionId = null
        config = null
        profileRef = null
        startupNotes = emptyList()
        timebase = null
        recordingContext = null
        statusFlow.value = RecordingStatus(
            state = if (completedCleanly) RecordingState.COMPLETED else RecordingState.ERROR,
            sessionId = id,
            sessionDir = dir.absolutePath,
            startUtcMillis = startUtcMillis,
            startElapsedRealtimeNanos = startElapsedRealtimeNanos,
            elapsedSeconds = manifest.durationSeconds,
            counters = close.counters,
            bytesWritten = sizes.values.sum(),
            storageFreeBytes = StorageMonitor.snapshot(appContext).freeBytes,
            storageTotalBytes = StorageMonitor.snapshot(appContext).totalBytes,
            warningMessage = if (notes.isEmpty()) null else notes.first(),
        )
        Logx.i(TAG, "session $id stopped rows=${close.rowsPerFile.values.sum()} quality=$qualityGenerated")
        StopOutcome(completedCleanly, id, summary, qualityGenerated,
            if (completedCleanly) null else "采集写入不完整，请查看会话详情。")
    }

    /** Stops the session because the UI left the foreground; records the reason explicitly. */
    fun stopForForegroundLoss() {
        if (!isRecording()) return
        val id = statusFlow.value.sessionId ?: return
        scope.launch(Dispatchers.IO) {
            synchronized(lock) {
                if (sessionId != id || !isRecording()) return@launch
                writeEvent(EventSeverity.WARN, EventCode.SESSION_ABNORMAL_END, "App 进入后台，会话已停止。")
                stop(id)
            }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (true) {
                delay(500L)
                val w = writer ?: break
                val now = System.currentTimeMillis()
                val bytes = w.bytesOnDisk()
                val dt = (now - lastBytesAt).coerceAtLeast(1L)
                if (bytes >= lastBytes) {
                    writeRate = (bytes - lastBytes) * 1000.0 / dt
                }
                lastBytes = bytes
                lastBytesAt = now
                val storage = StorageMonitor.snapshot(appContext)
                val elapsed = (android.os.SystemClock.elapsedRealtimeNanos() - startElapsedRealtimeNanos) / 1_000_000_000.0
                statusFlow.value = statusFlow.value.copy(
                    elapsedSeconds = elapsed,
                    counters = w.counterSnapshot(),
                    queueDepth = w.queueDepth(),
                    queueCapacity = w.queueCapacity(),
                    bytesWritten = bytes,
                    writeRateBytesPerSec = writeRate,
                    storageFreeBytes = storage.freeBytes,
                    storageTotalBytes = storage.totalBytes,
                    warningMessage = when {
                        storage.lowSpace -> StorageMonitor.LOW_SPACE_WARNING
                        statusFlow.value.warningMessage == StorageMonitor.LOW_SPACE_WARNING -> null
                        else -> statusFlow.value.warningMessage
                    },
                )
                if (storage.lowSpace && statusFlow.value.state == RecordingState.RECORDING) {
                    writeEvent(EventSeverity.ERROR, EventCode.STORAGE_LOW, "free=${storage.freeBytes} bytes")
                }
            }
        }
    }

    private fun startDurationWatchdog(maxDurationSec: Int?) {
        durationLimitJob?.cancel()
        if (maxDurationSec == null || maxDurationSec <= 0) return
        val id = sessionId ?: return
        durationLimitJob = scope.launch(Dispatchers.IO) {
            delay(maxDurationSec * 1000L)
            synchronized(lock) {
                if (sessionId != id || !isRecording()) return@launch
                writeEvent(EventSeverity.INFO, EventCode.DURATION_LIMIT_REACHED, "duration limit $maxDurationSec s reached")
                stop(id)
            }
        }
    }

    private fun writeEvent(severity: EventSeverity, code: String, detail: String) {
        val w = writer ?: return
        val ctx = recordingContext ?: return
        val receive = android.os.SystemClock.elapsedRealtimeNanos()
        val record = EventRecord(
            seq = ctx.sequencer.next(),
            receiveNanos = receive,
            sessionElapsedNanos = ctx.elapsedNanos(receive),
            severity = severity,
            code = code,
            detail = detail,
        )
        eventCount.incrementAndGet()
        w.offer(record)
    }

    private fun parseSeverity(raw: String): EventSeverity =
        EventSeverity.entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: EventSeverity.INFO

    private fun buildMetadata(id: String, base: TimebaseSnapshot, config: RecordingConfig): JsonValue {
        val device = DeviceInfoProvider.collect(appContext)
        return JsonValue.obj(
            "schema_version" to JsonValue.of(SessionContract.SIDECAR_SCHEMA_VERSION),
            "session_id" to JsonValue.of(id),
            "app_name" to JsonValue.of("Android Sensor Lab"),
            "app_version" to JsonValue.of(APP_VERSION),
            "app_version_name" to JsonValue.of(installedVersionName()),
            "start_utc_millis" to JsonValue.of(base.startUtcMillis),
            "start_utc_iso" to JsonValue.of(Fmt.utcIsoTime(base.startUtcMillis)),
            "start_elapsed_realtime_nanos" to JsonValue.of(base.startElapsedRealtimeNanos),
            "device" to device.toJson(),
            "config" to config.toJson(),
            "capture_mode" to JsonValue.of("foreground_only"),
            "capture_mode_note" to JsonValue.of("V1.0 前台采集：App 进入后台时显式停止会话，不宣称锁屏持续采集。"),
            "data_policy" to JsonValue.obj(
                "local_only" to JsonValue.of(true),
                "network_upload" to JsonValue.of(false),
                "collects_identifiers" to JsonValue.of(false),
            ),
        )
    }

    private fun installedVersionName(): String = try {
        val pm = appContext.packageManager
        @Suppress("DEPRECATION")
        pm.getPackageInfo(appContext.packageName, 0).versionName ?: "unknown"
    } catch (t: Throwable) { "unknown" }

    private fun buildChannelCatalogue(catalogue: Map<String, com.sensorlab.android.core.model.SensorDescriptor>): JsonValue {
        val entries = LinkedHashMap<String, JsonValue>()
        for ((key, d) in catalogue) {
            entries[key] = JsonValue.obj(
                "sensor_name" to JsonValue.of(d.name),
                "vendor" to JsonValue.of(d.vendor),
                "type" to JsonValue.of(d.type),
                "type_name" to JsonValue.of(d.typeName),
                "unit" to JsonValue.of(d.unit),
                "value_count" to JsonValue.of(d.valueCount),
                "reporting_mode" to JsonValue.of(d.reportingMode),
                "is_on_change" to JsonValue.of(d.isOnChange),
                "declared_max_rate_hz" to JsonValue.of(d.declaredMaxRateHz ?: 0.0),
                "resolution" to JsonValue.of(d.resolution),
                "max_range" to JsonValue.of(d.maxRange),
            )
        }
        return JsonValue.obj(
            "schema_version" to JsonValue.of(SessionContract.SIDECAR_SCHEMA_VERSION),
            "sensors" to JsonValue.obj(entries),
        )
    }

    /** Writes `quality/schema.json`: one entry per CSV file with its real header. */
    private fun writeSchema(dir: File, relPaths: Collection<String>) {
        val files = LinkedHashMap<String, JsonValue>()
        for (rel in relPaths.sorted()) {
            val file = File(dir, rel)
            if (!file.exists()) continue
            val header = runCatching { file.bufferedReader(Charsets.UTF_8).use { it.readLine() } }.getOrNull() ?: continue
            val columns = com.sensorlab.android.core.util.Csv.parseLine(header)
            files[rel] = JsonValue.obj(
                "header" to JsonValue.of(header),
                "columns" to JsonValue.arrOfStrings(columns),
                "bytes" to JsonValue.of(file.length()),
            )
        }
        val json = JsonValue.obj(
            "schema_version" to JsonValue.of(SessionContract.SIDECAR_SCHEMA_VERSION),
            "csv_conventions" to JsonValue.obj(
                "encoding" to JsonValue.of("UTF-8"),
                "delimiter" to JsonValue.of(","),
                "line_ending" to JsonValue.of("LF"),
                "double_format" to JsonValue.of("Java Double.toString (round-trip safe, locale independent)"),
                "non_finite" to JsonValue.of("NaN | Infinity | -Infinity"),
                "timestamps" to JsonValue.of("integers, nanoseconds unless the column name says otherwise"),
            ),
            "files" to JsonValue.obj(files),
        )
        SessionStorage.writeText(File(dir, SessionContract.QUALITY_SCHEMA_FILE), json.toJsonString())
    }

    fun shutdown() {
        tickerJob?.cancel()
        durationLimitJob?.cancel()
        liveTelemetry.shutdown()
        scope.cancel()
    }

    /** Snapshot of channel counters for a completed or running session. */
    fun countersSnapshot(): List<ChannelCounters> = writer?.counterSnapshot() ?: emptyList()

    fun modalityLabel(modality: Modality): String = modality.labelZh
}
