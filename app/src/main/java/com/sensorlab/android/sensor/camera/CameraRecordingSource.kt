package com.sensorlab.android.sensor.camera

import android.content.Context
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.CameraFrameRecord
import com.sensorlab.android.core.model.EventCode
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingContext
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.recorder.RecordingSource
import com.sensorlab.android.recorder.SourceStartResult
import com.sensorlab.android.recorder.SourceStopResult
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Records JPEG frames (plus matched CaptureResult metadata) into the session (owner: Vision module).
 * Must return started=false when CAMERA permission is missing or no camera can be opened.
 *
 * Images are written to <sessionRoot>/camera/images/frame_<imageTimestamp>.jpg and the CSV row is
 * produced by [CameraFrameRecord] through the shared session writer.
 *
 * Camera selection: the single-argument constructor used by RecordingEngine performs runtime
 * auto selection (first back-facing camera, else the first enumerated one). A camera id, period and
 * preferred size can optionally be supplied by the owner through the extended constructor.
 *
 * Session directory: derived from the public [SessionStorage] layout plus [RecordingContext.sessionId]
 * (the engine has already created that directory before starting the source), so no extra common
 * interface is required.
 */
class CameraRecordingSource(
    private val context: Context,
    private val requestedCameraId: String? = null,
    private val periodMs: Long = DEFAULT_PERIOD_MS,
    private val preferredWidth: Int = DEFAULT_CAPTURE_WIDTH,
    private val preferredHeight: Int = DEFAULT_CAPTURE_HEIGHT,
    /** 录制固定相机参数（曝光/ISO/对焦/3A 锁定）；null = 全部自动。 */
    private val manualRequest: CameraManualRequest? = null,
) : RecordingSource {

    companion object {
        private const val TAG = "CameraRecordingSource"

        const val DEFAULT_PERIOD_MS = 1_000L
        const val DEFAULT_CAPTURE_WIDTH = 1280
        const val DEFAULT_CAPTURE_HEIGHT = 720

        /** Below this period single frame JPEG is unlikely to keep up on most devices. */
        const val MIN_PERIOD_WARN_MS = 150L

        private const val ERROR_EVENT_INTERVAL_MS = 3_000L
    }

    private val controller = CameraController(context)

    @Volatile
    private var active = false

    private var recordingContext: RecordingContext? = null
    private var sink: ((LabRecord) -> Unit)? = null
    private var eventSink: ((severity: String, code: String, detail: String) -> Unit)? = null

    @Volatile
    private var cameraId: String? = null

    @Volatile
    private var timestampSource = "UNKNOWN"

    @Volatile
    private var timestampSourceKnown = false

    private var captureWidth = 0
    private var captureHeight = 0

    private val framesWritten = AtomicLong(0)
    private val framesFailed = AtomicLong(0)
    private val errors = AtomicInteger(0)

    @Volatile
    private var lastError: String? = null

    /** Rate limit for camera error events so a disconnected camera cannot flood events.csv. */
    @Volatile
    private var lastErrorEventAtMillis = 0L

    override val modality: Modality get() = Modality.CAMERA

    override val displayName: String get() = "Camera2 视觉"

    override fun start(
        context: RecordingContext,
        sink: (LabRecord) -> Unit,
        eventSink: (severity: String, code: String, detail: String) -> Unit,
    ): SourceStartResult {
        if (active) {
            return SourceStartResult(false, "相机采集已在运行，忽略重复启动。")
        }
        if (!Permissions.hasCamera(this.context)) {
            return SourceStartResult(false, "缺少 CAMERA 权限：请在「数据采集」页授予相机权限后重试。")
        }
        val ids = CameraCatalog.cameraIds(this.context)
        if (ids.isEmpty()) {
            return SourceStartResult(false, "未检测到任何相机（CameraManager.cameraIdList 为空）。")
        }
        val sessionRoot = try {
            File(SessionStorage.rootDir(this.context), context.sessionId)
        } catch (t: Throwable) {
            Logx.e(TAG, "cannot resolve session directory", t)
            return SourceStartResult(
                false,
                "无法定位会话目录（sessionId=${context.sessionId}）：${t.javaClass.simpleName}: ${t.message}",
            )
        }
        if (!sessionRoot.exists() && !sessionRoot.mkdirs() && !sessionRoot.exists()) {
            return SourceStartResult(false, "无法创建会话目录：${sessionRoot.absolutePath}")
        }
        val chosen = requestedCameraId?.takeIf { it in ids }
            ?: CameraCatalog.defaultCameraId(this.context)
            ?: ids.first()
        val notes = ArrayList<String>()
        notes.add("camera_id=$chosen")
        notes.add(
            "camera_selection=" +
                if (requestedCameraId != null && requestedCameraId == chosen) {
                    "使用调用方指定的 cameraId（运行时校验存在）"
                } else {
                    "运行时自动选择（优先 LENS_FACING_BACK，否则 cameraIdList 第一个）"
                }
        )
        notes.add("camera_period_ms=$periodMs（上一帧完成后再计时，实际周期 ≥ 该值）")
        notes.add("camera_images_dir=camera/images")
        if (periodMs < MIN_PERIOD_WARN_MS) {
            notes.add(
                "camera_period_warning=周期 ${periodMs}ms 小于 ${MIN_PERIOD_WARN_MS}ms，" +
                    "超出多数设备单帧 JPEG 能力，实际周期会更长"
            )
        }
        val openError = controller.openForCapture(chosen, preferredWidth, preferredHeight)
        if (openError != null) {
            controller.close()
            notes.add("camera_open_error=$openError")
            return SourceStartResult(false, "打开相机 $chosen 失败：$openError", notes = notes)
        }
        val timestampInfo = CameraCatalog.timestampSource(this.context, chosen)
        cameraId = chosen
        timestampSource = timestampInfo.name
        timestampSourceKnown = timestampInfo.known
        notes.add("camera_timestamp_source=${timestampInfo.name}")
        notes.add("camera_timestamp_source_known=${timestampInfo.known}")
        if (!timestampInfo.known) {
            notes.add("camera_timestamp_warning=时间戳来源未知（SENSOR_INFO_TIMESTAMP_SOURCE 未上报），不得假设相机时间戳与 IMU 已对齐")
        } else if (timestampInfo.name != "REALTIME") {
            notes.add("camera_timestamp_warning=时间戳来源为 UNKNOWN(0)，与 CLOCK_BOOTTIME 的关系未定义，禁止假设已对齐")
        }
        val size = controller.stillCaptureSize()
        captureWidth = size?.width ?: 0
        captureHeight = size?.height ?: 0
        notes.add("camera_capture_size=${captureWidth}x${captureHeight}")
        if (size == null) {
            controller.close()
            return SourceStartResult(false, "相机 $chosen 未提供 JPEG 输出尺寸，无法进行图像采集。", notes = notes)
        }
        // 固定相机参数：按运行时能力生成计划，把请求值 / 实际生效值 / 降级说明写进 source notes。
        // 支持不了的参数只降级为自动，绝不中断录制；manifest config 记录的是用户请求值。
        if (manualRequest != null && manualRequest.hasAny) {
            val capabilities = controller.queryManualCapabilities(chosen)
            val awbSupported = controller.queryAwbLockSupported(chosen)
            val plan = CameraManualPlanner.plan(manualRequest, capabilities, awbSupported)
            notes.add("camera_manual_requested=" + describeManualRequest(manualRequest))
            if (capabilities != null) {
                notes.add(
                    "camera_manual_capabilities=exposure_ns=[" + capabilities.exposureTimeMinNs + "," +
                        capabilities.exposureTimeMaxNs + "],iso=[" + capabilities.isoMin + "," + capabilities.isoMax +
                        "],min_focus_diopters=" + CameraManualPlanner.formatDiopters(capabilities.minimumFocusDistanceDiopters) +
                        ",manual_exposure=" + capabilities.manualExposureAvailable +
                        ",manual_focus=" + capabilities.manualFocusAvailable +
                        ",ae_lock=" + capabilities.aeLockAvailable +
                        ",af_lock=" + capabilities.afLockAvailable +
                        ",awb_lock=" + (awbSupported?.toString() ?: "unknown")
                )
            }
            plan.appliedNotes.forEach { notes.add("camera_manual_applied=" + it) }
            plan.warningNotes.forEach { notes.add("camera_manual_warning=" + it) }
            if (!plan.hasAnyApplied && plan.warningNotes.isEmpty()) {
                notes.add("camera_manual_warning=未应用任何手动参数（相机能力不足或请求为空）")
            }
        }
        this.recordingContext = context
        this.sink = sink
        this.eventSink = eventSink
        lastError = null
        active = true
        val started = try {
            controller.startPeriodicCapture(
                targetDir = sessionRoot,
                periodMs = periodMs,
                onFrame = { frame -> handleFrame(frame) },
                onError = { message -> handleError(message) },
                manual = manualRequest,
            )
        } catch (t: Throwable) {
            Logx.e(TAG, "periodic capture start threw", t)
            false
        }
        if (!started) {
            active = false
            this.recordingContext = null
            this.sink = null
            this.eventSink = null
            controller.close()
            return SourceStartResult(
                false,
                "启动周期 JPEG 采集失败：请确认相机 $chosen 支持 JPEG 输出且未被其他应用占用。",
                notes = notes,
            )
        }
        controller.warning()?.let { notes.add("camera_warning=$it") }
        notes.add("camera_frames_dir=${File(sessionRoot, CameraController.IMAGES_REL_DIR).absolutePath}")
        return SourceStartResult(
            started = true,
            message = null,
            activeChannels = listOf("image"),
            notes = notes,
        )
    }

    override fun stop(): SourceStopResult {
        val wasActive = active
        active = false
        controller.stopPeriodicCapture()
        controller.close()
        val notes = ArrayList<String>()
        notes.add("camera_timestamp_source=$timestampSource")
        notes.add("camera_timestamp_source_known=$timestampSourceKnown")
        if (captureWidth > 0 && captureHeight > 0) {
            notes.add("camera_capture_size=${captureWidth}x${captureHeight}")
        }
        notes.add("camera_frames_written=${framesWritten.get()}")
        notes.add("camera_frames_failed=${framesFailed.get()}")
        notes.add("camera_errors=${errors.get()}")
        lastError?.let { notes.add("camera_last_error=$it") }
        if (!timestampSourceKnown) {
            notes.add("camera_timestamp_warning=时间戳来源未知，不得假设相机时间戳与 IMU 已对齐")
        }
        recordingContext = null
        sink = null
        eventSink = null
        val message = if (wasActive) {
            null
        } else {
            "相机采集未在运行（可能启动失败或已经停止）。"
        }
        return SourceStopResult(stopped = wasActive, message = message, notes = notes)
    }

    // ---------------------------------------------------------------------------------------------
    // Frame / error plumbing
    // ---------------------------------------------------------------------------------------------

    private fun handleFrame(frame: CameraFrameRecord) {
        val context = recordingContext
        val sink = this.sink
        if (!active || context == null || sink == null) {
            framesFailed.incrementAndGet()
            return
        }
        val receiveNanos = frame.receiveNanos
        val restamped = frame.copy(
            seq = context.sequencer.next(),
            sessionElapsedNanos = context.elapsedNanos(receiveNanos),
        )
        try {
            sink(restamped)
            framesWritten.incrementAndGet()
        } catch (t: Throwable) {
            framesFailed.incrementAndGet()
            lastError = "写入会话记录失败：${t.javaClass.simpleName}: ${t.message}"
            Logx.e(TAG, "sink rejected camera frame", t)
            emitEvent("ERROR", EventCode.WRITE_ERROR, lastError ?: "camera frame write failed")
        }
    }

    private fun handleError(message: String) {
        if (!active) return
        errors.incrementAndGet()
        lastError = message
        val now = System.currentTimeMillis()
        if (now - lastErrorEventAtMillis >= ERROR_EVENT_INTERVAL_MS) {
            lastErrorEventAtMillis = now
            emitEvent("ERROR", EventCode.CAMERA_ERROR, message)
        }
    }

    private fun emitEvent(severity: String, code: String, detail: String) {
        val eventSink = this.eventSink ?: return
        try {
            eventSink(severity, code, detail)
        } catch (t: Throwable) {
            Logx.w(TAG, "eventSink threw", t)
        }
    }

    /** 固定相机参数请求的可读描述（写入 source notes，便于离线核对 manifest）。 */
    private fun describeManualRequest(request: CameraManualRequest): String {
        val parts = ArrayList<String>(6)
        request.exposureTimeNs?.let { parts.add("exposure_ns=" + it) }
        request.iso?.let { parts.add("iso=" + it) }
        request.focusDistanceDiopters?.let { parts.add("focus_diopters=" + CameraManualPlanner.formatDiopters(it)) }
        if (request.aeLock) parts.add("ae_lock=true")
        if (request.afLock) parts.add("af_lock=true")
        if (request.awbLock) parts.add("awb_lock=true")
        return if (parts.isEmpty()) "none" else parts.joinToString(",")
    }
}
