package com.sensorlab.android.calibration

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.sensor.camera.CameraCatalog
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * 标定采集控制器（Camera2 采集会话 + IMU/GNSS 同步记录 + 数据集落盘）。
 *
 * 设计要点：
 *  - 只做"采集"，不做视觉跟踪/角点检测；角点由 PC 侧工具离线检测。
 *  - 每帧使用全分辨率 YUV_420_888 → 8-bit RGB 无损 PNG（见 [CalibImage]）。
 *  - 手动曝光/ISO/对焦仅在 Camera2 报告 MANUAL_SENSOR 能力时使用；否则降级为
 *    AE 锁定 / 单帧 AF 触发，并把实际回读值写进 manifest（不可回读则写 null，绝不伪造）。
 *  - 数据集写入 <external-files>/calibration/<datasetId>/（无需存储权限）：
 *    capture_manifest.json（契约冻结）、images/IMG_0001.png ...、imu.csv、gnss.csv。
 *  - 无 IMU / 无定位权限时对应字段如实写 null 并写 notes 说明。
 *
 * 线程模型：open/close/capture 在调用线程发起，Camera2 回调统一投递到内部 camera HandlerThread；
 * IMU/GNSS 回调投递到内部 sensor HandlerThread。UI 通过 [snapshot] 轮询，不直接读内部状态。
 *
 * 本机无 Android 设备 / 模拟器：所有 Camera2 路径只经过编译验证，运行时行为"待真机验证"。
 */
data class CalibrationCameraOption(
    val cameraId: String,
    val lensFacing: String,
    val sensorOrientationDeg: Int,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val fullResolutionYuvWidth: Int,
    val fullResolutionYuvHeight: Int,
    val supportsManualSensor: Boolean,
    val exposureRangeNs: LongRange?,
    val isoRange: IntRange?,
    val minFocusDistanceDiopters: Float?,
    val afModes: List<Int>,
    val aeModes: List<Int>,
    val maxDigitalZoom: Float,
    val hasFlash: Boolean,
) {
    val afAvailable: Boolean get() = afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF }
    val aeAvailable: Boolean get() = aeModes.any { it != CameraMetadata.CONTROL_AE_MODE_OFF }
    val captureSizeText: String get() = "${fullResolutionYuvWidth}×${fullResolutionYuvHeight}"
    val manualText: String get() = if (supportsManualSensor) "支持 MANUAL_SENSOR" else "不支持 MANUAL_SENSOR"
}

/** 手动参数请求；null 表示该参数交给自动算法。 */
data class ManualCaptureSettings(
    val exposureNs: Long? = null,
    val iso: Int? = null,
    val focusDistanceDiopters: Float? = null,
    val lockAe: Boolean = false,
    val triggerAfOnce: Boolean = false,
    val zoomRatio: Float? = null,
)

/** 一次采集会话的请求。 */
data class CaptureSessionRequest(
    val cameraId: String,
    val board: CaptureBoardSpec,
    val manual: ManualCaptureSettings = ManualCaptureSettings(),
)

/** 已采集帧摘要（UI 列表展示，字段与 manifest 对应）。 */
data class CapturedFrameSummary(
    val index: Int,
    val file: String,
    val width: Int,
    val height: Int,
    val exposureNs: Long?,
    val iso: Int?,
    val focusMode: String,
    val focusDistanceDiopters: Double?,
    val imuSampleIndex: Long?,
)

/** UI 轮询用的不可变状态快照。 */
data class CalibrationCaptureState(
    val running: Boolean,
    val busy: Boolean,
    val cameraId: String?,
    val datasetId: String?,
    val datasetPath: String?,
    val imageCount: Int,
    val frames: List<CapturedFrameSummary>,
    val imuAvailable: Boolean,
    val imuSampleCount: Long,
    val gnssAvailable: Boolean,
    val gnssFixCount: Int,
    val hasGnssFix: Boolean,
    val accumulatedRotationRad: Double,
    val warnings: List<String>,
    val lastError: String?,
    val statusTextZh: String,
)

sealed class CaptureStartResult {
    data object Started : CaptureStartResult()
    data class Failed(val messageZh: String) : CaptureStartResult()
}

sealed class CaptureTriggerResult {
    data object Accepted : CaptureTriggerResult()
    data class Rejected(val messageZh: String) : CaptureTriggerResult()
}

class CalibrationCaptureController(context: Context) {

    companion object {
        private const val TAG = "CalibCapture"
        private const val OPEN_TIMEOUT_SECONDS = 10L
        private const val SESSION_TIMEOUT_SECONDS = 8L
        private const val CAPTURE_TIMEOUT_MS = 15_000L
        private const val IMU_PERIOD_US = 10_000
        private const val MAX_WARNINGS = 30
        private const val GNSS_MIN_INTERVAL_MS = 1_000L
    }

    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- 相机资源（只在 start/stop 时创建/释放） ----
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var device: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    // ---- 传感器资源 ----
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var sensorManager: SensorManager? = null
    private var locationManager: LocationManager? = null

    // ---- 会话状态 ----
    @Volatile private var running: Boolean = false
    @Volatile private var busy: Boolean = false
    @Volatile private var cameraOption: CalibrationCameraOption? = null
    @Volatile private var datasetId: String? = null
    @Volatile private var datasetDir: File? = null
    @Volatile private var imuAvailable: Boolean = false
    @Volatile private var imuSampleCount: Long = 0L
    @Volatile private var gnssAvailable: Boolean = false
    @Volatile private var gnssFixCount: Int = 0
    @Volatile private var hasGnssFix: Boolean = false
    @Volatile private var accumulatedRotationRad: Double = 0.0
    @Volatile private var lastError: String? = null
    @Volatile private var statusTextZh: String = "未开始采集"
    private var sessionRuntime: SessionRuntime? = null
    private val frames = ArrayList<CapturedFrameSummary>()
    private val sessionWarnings = ArrayList<String>()
    private var pendingCapture: PendingCapture? = null

    private class ResolvedControls(
        val manualExposureIso: Boolean,
        val exposureNs: Long?,
        val iso: Int?,
        val manualFocus: Boolean,
        val focusDistance: Float?,
        val aeLock: Boolean,
        val afTriggerOnce: Boolean,
        val zoomRatio: Double,
        val focusModeLabel: String,
        val warnings: List<String>,
    )

    private class SessionRuntime(
        val datasetDir: File,
        val datasetId: String,
        val createdAtUtcMillis: Long,
        val cameraOption: CalibrationCameraOption,
        val captureSize: Size,
        val board: CaptureBoardSpec,
        val resolved: ResolvedControls,
    ) {
        val imagesDir: File = File(datasetDir, CalibDatasetLayout.IMAGES_DIR)
        val images = ArrayList<CaptureImageEntry>()
        val notes = ArrayList<String>()
        val csvLock = Any()
        var imageCounter: Int = 0
        var imuWriter: BufferedWriter? = null
        var gnssWriter: BufferedWriter? = null
        var lastAccel: List<Double>? = null
        var lastGyroTimestampNanos: Long = 0L
        var imuSamples: Long = 0L
        var gyroAvailable: Boolean = false
        var accelAvailable: Boolean = false
        var gnssFixes: Int = 0
        var rotationRad: Double = 0.0
    }

    private class PendingCapture(
        val submittedUtcMillis: Long,
        val submittedElapsedRealtimeNanos: Long,
        val imuSampleIndex: Long?,
        val runtimeDir: File,
    ) {
        var result: TotalCaptureResult? = null
        var imageReady: Boolean = false
        var imageWidth: Int = 0
        var imageHeight: Int = 0
        var imageSensorTimestampNs: Long = 0L
        var imageElapsedRealtimeNs: Long = 0L
        var imageRelPath: String? = null
        var finalized: Boolean = false
    }

    private val captureTimeoutRunnable = Runnable {
        failPending("相机拍摄超时（${CAPTURE_TIMEOUT_MS / 1000} s 内未收到完整图像/元数据）。")
    }

    // ---------------------------------------------------------------------------------------------
    // 公开 API
    // ---------------------------------------------------------------------------------------------

    /** 运行时枚举相机及采集能力；无 CAMERA 权限时返回空表（UI 负责提示授权）。 */
    fun listCameras(): List<CalibrationCameraOption> {
        if (!Permissions.hasCamera(appContext)) return emptyList()
        val ids = try { CameraCatalog.cameraIds(appContext) } catch (t: Throwable) { emptyList() }
        val out = ArrayList<CalibrationCameraOption>(ids.size)
        for (id in ids) {
            val characteristics = CameraCatalog.characteristics(appContext, id) ?: continue
            val option = try { buildCameraOption(id, characteristics) } catch (t: Throwable) {
                Logx.w(TAG, "读取相机 $id 能力失败", t)
                null
            }
            if (option != null) out.add(option)
        }
        return out
    }

    fun snapshot(): CalibrationCaptureState = synchronized(lock) {
        CalibrationCaptureState(
            running = running,
            busy = busy,
            cameraId = cameraOption?.cameraId,
            datasetId = datasetId,
            datasetPath = datasetDir?.absolutePath,
            imageCount = frames.size,
            frames = frames.toList(),
            imuAvailable = imuAvailable,
            imuSampleCount = imuSampleCount,
            gnssAvailable = gnssAvailable,
            gnssFixCount = gnssFixCount,
            hasGnssFix = hasGnssFix,
            accumulatedRotationRad = accumulatedRotationRad,
            warnings = sessionWarnings.toList(),
            lastError = lastError,
            statusTextZh = statusTextZh,
        )
    }

    /**
     * 开始一次采集会话：校验棋盘规格 → 创建数据集目录 → 打开相机并配置全分辨率 YUV 会话 → 启动 IMU/GNSS。
     * 阻塞（相机打开等约 10 s），必须从后台线程调用。失败时返回中文原因且不留下半成品目录。
     */
    fun startSession(request: CaptureSessionRequest): CaptureStartResult {
        if (!Permissions.hasCamera(appContext)) {
            return CaptureStartResult.Failed("缺少 CAMERA 权限：请先授予相机权限再开始采集。")
        }
        val board = request.board
        if (board.cols < 2 || board.rows < 2) return CaptureStartResult.Failed("棋盘内角点列/行数必须 >= 2。")
        if (!board.squareSizeMm.isFinite() || board.squareSizeMm <= 0.0) return CaptureStartResult.Failed("方格边长必须为正的有限值（毫米）。")
        synchronized(lock) {
            if (running) return CaptureStartResult.Failed("采集已在进行中，请先停止当前会话。")
            if (busy) return CaptureStartResult.Failed("上一帧仍在处理中，请稍候。")
            running = true
            busy = false
            lastError = null
            statusTextZh = "正在打开相机…"
        }
        val option = listCameras().firstOrNull { it.cameraId == request.cameraId }
            ?: return failStart("未找到相机 ${request.cameraId}（可能已被系统回收或缺少权限）。")
        val captureSize = Size(option.fullResolutionYuvWidth, option.fullResolutionYuvHeight)
        if (captureSize.width <= 0 || captureSize.height <= 0) return failStart("相机 ${request.cameraId} 未提供可用的 YUV_420_888 全分辨率输出。")
        val resolved = resolveControls(option, request.manual)
        val now = System.currentTimeMillis()
        val newDatasetId = CalibStorage.newDatasetId(appContext, now)
        val newDatasetDir = CalibStorage.createDatasetDir(appContext, newDatasetId)
            ?: return failStart("无法创建数据集目录（外部私有目录不可写）。")
        val runtime = SessionRuntime(
            datasetDir = newDatasetDir,
            datasetId = newDatasetId,
            createdAtUtcMillis = now,
            cameraOption = option,
            captureSize = captureSize,
            board = board,
            resolved = resolved,
        )
        // notes：把合并规则与采集语义写进 manifest，避免 PC 端误读。
        runtime.notes.add("单相机模式：本版本 App 不支持同时/顺序多相机同步采集，多摄相对外参需 PC 侧用其他数据集求解。")
        runtime.notes.add("全分辨率 YUV_420_888 → 8-bit RGB 无损 PNG（filter=None，zlib 无损压缩），未做任何有损压缩。")
        runtime.notes.add("imu.csv 行按陀螺仪事件时间戳合并，加速度列为最近一次加速度计样本（零阶保持）；若仅加速度计可用，则按加速度事件写行且陀螺列为空。")
        runtime.notes.add("images[].imu_sample_index 为拍照请求提交时刻之前最近一条 IMU 行（0 基行号）；无 IMU 时为 null。")
        runtime.notes.add("会话建立后先提交 2 帧预热请求（丢弃、不写盘），用于避免部分机型首帧全黑。")
        runtime.notes.add("captured_utc_millis 为提交拍照请求时的系统墙钟时间（可跳变，仅作粗略对应）；传感器时间戳保留设备原值。")
        runtime.notes.add("手动参数仅在 Camera2 报告 MANUAL_SENSOR 时使用；否则降级为自动曝光 + AE 锁定 / 单帧 AF 触发，实际值以 CaptureResult 回读为准，不可回读写 null。")
        synchronized(lock) {
            sessionRuntime = runtime
            frames.clear()
            sessionWarnings.clear()
            frames.addAll(emptyList())
        }
        resolved.warnings.forEach { addWarning(it) }
        if (resolved.manualFocus) {
            runtime.notes.add("对焦：手动对焦距离 ${Fmt.number(resolved.focusDistance ?: 0f)} diopters（LENS_FOCUS_DISTANCE）。")
        } else if (option.afAvailable) {
            addWarning("未使用手动对焦：拍摄时发送单帧 AF 触发，不等待收敛；请确认画面合焦。对焦值以 CaptureResult 回读，可能为 null。")
            runtime.notes.add("对焦：自动对焦（单帧 AF 触发，未等待收敛）。")
        } else {
            runtime.notes.add("对焦：设备未声明可用 AF，使用固定对焦。")
        }
        if (resolved.zoomRatio > 1.0) runtime.notes.add("数码变焦：${Fmt.number(resolved.zoomRatio)}x（缩放不改变内参标定有效性，但会改变图像有效视场）。")
        addWarning("无实时预览：采集使用全分辨率 YUV 流，界面仅显示统计信息；取景请使用系统相机的同一设备姿态。")

        val openError = openCameraBlocking(option, captureSize)
        if (openError != null) {
            cleanupFailedStart(runtime)
            return failStart(openError)
        }
        // 预热：部分机型在全分辨率单帧会话刚建立时前几帧可能全黑（3A/传感器模式未收敛），
        // 先提交 2 帧丢弃的预热请求，避免把这些黑帧写入用户数据集。
        warmUpCaptureSession(runtime)
        startImu(runtime)
        startGnss(runtime)
        synchronized(lock) {
            running = true
            busy = false
            cameraOption = option
            datasetId = newDatasetId
            datasetDir = newDatasetDir
            statusTextZh = "采集中：相机 ${option.cameraId}，等待拍摄"
        }
        writeManifest()
        Logx.i(TAG, "capture session started: $newDatasetId camera=${option.cameraId} size=${captureSize.width}x${captureSize.height}")
        return CaptureStartResult.Started
    }

    /**
     * 触发一次拍照（非阻塞）。必须在会话运行且没有其他帧正在处理时调用。
     * 真正的失败（图像/元数据异常）通过 [snapshot] 的 lastError / warnings 暴露。
     */
    fun captureFrame(): CaptureTriggerResult {
        val currentSession: CameraCaptureSession
        val currentDevice: CameraDevice
        val currentReader: ImageReader
        val runtime: SessionRuntime
        val handler: Handler
        synchronized(lock) {
            if (!running || sessionRuntime == null) return CaptureTriggerResult.Rejected("尚未开始采集，请先开始采集会话。")
            if (busy) return CaptureTriggerResult.Rejected("上一帧仍在处理中，请稍候。")
            runtime = sessionRuntime ?: return CaptureTriggerResult.Rejected("采集会话已失效，请重新开始。")
            currentSession = captureSession ?: return CaptureTriggerResult.Rejected("相机会话未就绪，请重新开始采集。")
            currentDevice = device ?: return CaptureTriggerResult.Rejected("相机设备未就绪，请重新开始采集。")
            currentReader = imageReader ?: return CaptureTriggerResult.Rejected("图像读取器未就绪，请重新开始采集。")
            handler = cameraHandler ?: return CaptureTriggerResult.Rejected("相机后台线程未就绪，请重新开始采集。")
            busy = true
            statusTextZh = "正在拍照…"
            pendingCapture = PendingCapture(
                submittedUtcMillis = System.currentTimeMillis(),
                submittedElapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                imuSampleIndex = if (imuAvailable && imuSampleCount > 0L) imuSampleCount - 1L else null,
                runtimeDir = runtime.datasetDir,
            )
        }
        val request = try {
            buildCaptureRequest(currentSession, currentDevice, currentReader, runtime)
        } catch (t: Throwable) {
            failPending("构建拍照请求失败：${describeThrowable(t)}")
            return CaptureTriggerResult.Rejected(lastError ?: "构建拍照请求失败。")
        } ?: return CaptureTriggerResult.Rejected(lastError ?: "构建拍照请求失败。")
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val pending = synchronized(lock) { pendingCapture } ?: return
                pending.result = result
                tryFinalizePending()
            }

            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                failPending("相机拍摄失败（reason=${failure.reason}）：设备可能不支持该参数组合。")
            }
        }
        handler.post {
            try {
                currentSession.capture(request, callback, handler)
            } catch (t: Throwable) {
                failPending("提交拍照请求失败：${describeThrowable(t)}")
            }
        }
        mainHandler.postDelayed(captureTimeoutRunnable, CAPTURE_TIMEOUT_MS)
        return CaptureTriggerResult.Accepted
    }

    /**
     * 停止采集并写最终 manifest（阻塞，需从后台线程调用）。
     * 返回 null 表示成功；否则为需要展示给用户的中文错误/警告。
     */
    fun stopSession(): String? {
        val runtime: SessionRuntime?
        synchronized(lock) {
            runtime = sessionRuntime
            if (!running && runtime == null) return null
            running = false
            busy = false
            pendingCapture = null
            statusTextZh = "正在停止并保存…"
        }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        val problems = ArrayList<String>()
        // 先停传感器回调，再关文件，避免关闭后仍有回调写入。
        try {
            sensorManager?.unregisterListener(imuListener)
        } catch (t: Throwable) {
            Logx.w(TAG, "unregister IMU listener failed", t)
        }
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (t: Throwable) {
            Logx.w(TAG, "removeUpdates failed", t)
        }
        runtime?.let { closeCsvWriters(it, problems) }
        // 传感器已注册但一条样本都没收到时，删除只有表头的 imu.csv 并把 imu.file 写成 null，
        // 避免 manifest 指向一个没有数据的文件（契约允许缺失=无 IMU 数据）。
        if (runtime != null && imuAvailable && imuSampleCount <= 0L) {
            try {
                File(runtime.datasetDir, CalibDatasetLayout.IMU_FILE).delete()
            } catch (t: Throwable) {
                Logx.w(TAG, "删除空 imu.csv 失败", t)
            }
            synchronized(lock) {
                imuAvailable = false
                runtime.notes.add("IMU 传感器已注册但未收到任何样本：imu.csv 已删除，manifest 中 imu.file=null。")
            }
        }
        closeCameraResources(problems)
        sensorThread?.let { thread ->
            try {
                thread.quitSafely()
                thread.join(1_000)
            } catch (t: Throwable) {
                Logx.w(TAG, "sensor thread stop failed", t)
            }
        }
        sensorThread = null
        sensorHandler = null
        sensorManager = null
        locationManager = null
        val finalError = writeManifest()
        if (finalError != null) problems.add(finalError)
        synchronized(lock) {
            sessionRuntime = null
            lastError = null
            statusTextZh = if (problems.isEmpty()) {
                "已停止：保存 ${frames.size} 帧到 ${datasetDir?.absolutePath ?: "数据集目录"}"
            } else {
                "已停止（有警告）：${problems.joinToString("；")}"
            }
        }
        problems.forEach { Logx.w(TAG, "stop warning: $it") }
        return if (problems.isEmpty()) null else problems.joinToString("；")
    }

    /** 释放全部资源；屏幕销毁时调用。 */
    fun dispose() {
        try {
            stopSession()
        } catch (t: Throwable) {
            Logx.w(TAG, "dispose 时停止采集失败", t)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 能力探测与参数解析
    // ---------------------------------------------------------------------------------------------

    private fun buildCameraOption(cameraId: String, characteristics: CameraCharacteristics): CalibrationCameraOption? {
        val capabilities: IntArray = try {
            characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        } catch (t: Throwable) {
            intArrayOf()
        }
        val supportsManualSensor = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val lensFacing = try { CameraCatalog.lensFacingName(characteristics.get(CameraCharacteristics.LENS_FACING) ?: -1) } catch (t: Throwable) { "unknown" }
        val sensorOrientation = try { characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0 } catch (t: Throwable) { 0 }
        val activeArray = try { characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) } catch (t: Throwable) { null }
        val activeWidth = activeArray?.width() ?: 0
        val activeHeight = activeArray?.height() ?: 0
        val streamMap = try { characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) } catch (t: Throwable) { null }
        val yuvSizes: List<Size> = try {
            streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val fullSize = yuvSizes.maxByOrNull { it.width.toLong() * it.height } ?: return null
        val exposureRange: Range<Long>? = try { characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) } catch (t: Throwable) { null }
        val isoRange: Range<Int>? = try { characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) } catch (t: Throwable) { null }
        val minFocus = try { characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) } catch (t: Throwable) { null }
        val afModes = try {
            characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val aeModes = try {
            characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val maxZoom = try { characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f } catch (t: Throwable) { 1f }
        val flash = try { characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false } catch (t: Throwable) { false }
        return CalibrationCameraOption(
            cameraId = cameraId,
            lensFacing = lensFacing,
            sensorOrientationDeg = sensorOrientation,
            activeArrayWidth = activeWidth,
            activeArrayHeight = activeHeight,
            fullResolutionYuvWidth = fullSize.width,
            fullResolutionYuvHeight = fullSize.height,
            supportsManualSensor = supportsManualSensor,
            exposureRangeNs = exposureRange?.let { it.lower..it.upper },
            isoRange = isoRange?.let { it.lower..it.upper },
            minFocusDistanceDiopters = minFocus,
            afModes = afModes,
            aeModes = aeModes,
            maxDigitalZoom = if (maxZoom.isFinite() && maxZoom > 0f) maxZoom else 1f,
            hasFlash = flash,
        )
    }

    private fun resolveControls(option: CalibrationCameraOption, manual: ManualCaptureSettings): ResolvedControls {
        val warnings = ArrayList<String>()
        var manualExposureIso = false
        var exposureNs: Long? = null
        var iso: Int? = null
        val wantsExposure = manual.exposureNs != null || manual.iso != null
        if (wantsExposure) {
            if (!option.supportsManualSensor) {
                warnings.add("相机 ${option.cameraId} 不支持 MANUAL_SENSOR：已忽略手动曝光/ISO，回退自动曝光。")
            } else if (manual.exposureNs == null || manual.iso == null) {
                warnings.add("手动曝光需要同时提供曝光时间与 ISO：已回退自动曝光。")
            } else {
                val exposureRange = option.exposureRangeNs
                val isoRange = option.isoRange
                if (exposureRange == null || isoRange == null) {
                    warnings.add("相机未上报曝光/ISO 可用范围：已回退自动曝光。")
                } else {
                    val clampedExposure = manual.exposureNs.coerceIn(exposureRange.first, exposureRange.last)
                    val clampedIso = manual.iso.coerceIn(isoRange.first, isoRange.last)
                    if (clampedExposure != manual.exposureNs) {
                        warnings.add("曝光请求 ${manual.exposureNs} ns 超出 [${exposureRange.first}, ${exposureRange.last}]，已钳位到 $clampedExposure ns。")
                    }
                    if (clampedIso != manual.iso) {
                        warnings.add("ISO 请求 ${manual.iso} 超出 [${isoRange.first}, ${isoRange.last}]，已钳位到 $clampedIso。")
                    }
                    manualExposureIso = true
                    exposureNs = clampedExposure
                    iso = clampedIso
                }
            }
        }
        var manualFocus = false
        var focusDistance: Float? = null
        if (manual.focusDistanceDiopters != null) {
            if (!option.supportsManualSensor) {
                warnings.add("相机 ${option.cameraId} 不支持 MANUAL_SENSOR：已忽略手动对焦，改用单帧 AF 触发。")
            } else if (option.minFocusDistanceDiopters == null || option.minFocusDistanceDiopters <= 0f) {
                warnings.add("相机 ${option.cameraId} 为固定焦距或未上报最小对焦距离：已忽略手动对焦。")
            } else {
                val requested = manual.focusDistanceDiopters
                val clamped = requested.coerceIn(0f, option.minFocusDistanceDiopters)
                if (clamped != requested) {
                    warnings.add("对焦距离请求 ${Fmt.number(requested)} diopters 超出 [0, ${Fmt.number(option.minFocusDistanceDiopters)}]，已钳位到 ${Fmt.number(clamped)}。")
                }
                manualFocus = true
                focusDistance = clamped
            }
        }
        if (!manualExposureIso && !option.aeAvailable) {
            warnings.add("相机 ${option.cameraId} 未声明可用 AE：自动曝光行为由设备实现决定。")
        }
        val aeLock = manual.lockAe && !manualExposureIso
        if (aeLock && manualExposureIso) warnings.add("手动曝光时忽略 AE 锁定请求。")
        val afTriggerOnce = manual.triggerAfOnce && !manualFocus
        if (manualFocus && manual.triggerAfOnce) warnings.add("手动对焦时忽略 AF 触发请求。")
        val requestedZoom = manual.zoomRatio
        var zoom = (if (requestedZoom != null && requestedZoom.isFinite() && requestedZoom > 0f) requestedZoom else 1f)
            .coerceIn(1f, option.maxDigitalZoom.coerceAtLeast(1f))
        if (requestedZoom != null && requestedZoom.isFinite() && zoom != requestedZoom) {
            warnings.add("数码变焦请求 ${Fmt.number(requestedZoom)}x 超出 [1, ${Fmt.number(option.maxDigitalZoom)}]，已钳位到 ${Fmt.number(zoom)}x。")
        }
        val focusLabel = when {
            manualFocus -> "MANUAL"
            option.afAvailable -> "AUTO"
            else -> "FIXED"
        }
        return ResolvedControls(
            manualExposureIso = manualExposureIso,
            exposureNs = exposureNs,
            iso = iso,
            manualFocus = manualFocus,
            focusDistance = focusDistance,
            aeLock = aeLock,
            afTriggerOnce = afTriggerOnce,
            zoomRatio = zoom.toDouble(),
            focusModeLabel = focusLabel,
            warnings = warnings,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 相机打开 / 关闭 / 拍照
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun openCameraBlocking(option: CalibrationCameraOption, size: Size): String? {
        val manager = try {
            appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        } catch (t: Throwable) {
            null
        } ?: return "系统未提供 CameraManager。"
        val thread = HandlerThread("calib-camera")
        thread.start()
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler
        var openedDevice: CameraDevice? = null
        var openError: String? = null
        val openLatch = CountDownLatch(1)
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                openedDevice = camera
                openLatch.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) {
                openError = "相机已被其他应用占用或已断开（onDisconnected）。"
                try { camera.close() } catch (t: Throwable) { }
                openLatch.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                openError = "打开相机失败（onError code=$error）。"
                try { camera.close() } catch (t: Throwable) { }
                openLatch.countDown()
            }
        }
        try {
            manager.openCamera(option.cameraId, callback, handler)
        } catch (t: Throwable) {
            closeCameraResources(ArrayList())
            return "打开相机失败：${describeThrowable(t)}"
        }
        if (!openLatch.await(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            closeCameraResources(ArrayList())
            return "打开相机超时（${OPEN_TIMEOUT_SECONDS} s）：请检查相机是否被其他应用占用。"
        }
        val captureDevice = openedDevice ?: run {
            closeCameraResources(ArrayList())
            return openError ?: "打开相机失败：设备未回调 onOpened。"
        }
        val reader = try {
            ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        } catch (t: Throwable) {
            try { captureDevice.close() } catch (e: Throwable) { }
            closeCameraResources(ArrayList())
            return "创建全分辨率 YUV 图像读取器失败（${size.width}×${size.height}）：${describeThrowable(t)}"
        }
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        var createdSession: CameraCaptureSession? = null
        var sessionError: String? = null
        val sessionLatch = CountDownLatch(1)
        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                createdSession = session
                sessionLatch.countDown()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                sessionError = "相机会话配置失败：全分辨率 YUV（${size.width}×${size.height}）可能不被该相机支持。"
                sessionLatch.countDown()
            }
        }
        try {
            @Suppress("DEPRECATION")
            captureDevice.createCaptureSession(listOf(reader.surface), sessionCallback, handler)
        } catch (t: Throwable) {
            try { reader.close() } catch (e: Throwable) { }
            try { captureDevice.close() } catch (e: Throwable) { }
            closeCameraResources(ArrayList())
            return "创建相机会话失败：${describeThrowable(t)}"
        }
        if (!sessionLatch.await(SESSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            try { reader.close() } catch (e: Throwable) { }
            try { captureDevice.close() } catch (e: Throwable) { }
            closeCameraResources(ArrayList())
            return "配置相机会话超时（${SESSION_TIMEOUT_SECONDS} s）。"
        }
        val session = createdSession ?: run {
            try { reader.close() } catch (e: Throwable) { }
            try { captureDevice.close() } catch (e: Throwable) { }
            closeCameraResources(ArrayList())
            return sessionError ?: "相机会话配置失败（未知原因）。"
        }
        this.device = captureDevice
        this.captureSession = session
        this.imageReader = reader
        return null
    }

    /**
     * 预热相机会话：提交 2 帧 TEMPLATE_PREVIEW 请求让 3A/传感器模式收敛；
     * 图像会被 [onImageAvailable] 作为“无待处理请求”丢弃，不写盘、不计入帧数。
     */
    private fun warmUpCaptureSession(runtime: SessionRuntime) {
        val session: CameraCaptureSession
        val device: CameraDevice
        val reader: ImageReader
        val handler: Handler
        synchronized(lock) {
            session = captureSession ?: return
            device = this.device ?: return
            reader = imageReader ?: return
            handler = cameraHandler ?: return
        }
        for (index in 0 until 2) {
            val latch = CountDownLatch(1)
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                builder.addTarget(reader.surface)
                try {
                    if (runtime.cameraOption.aeAvailable) {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    }
                } catch (t: Throwable) {
                    // 非致命：部分设备不支持在预览模板设置 AE。
                }
                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            latch.countDown()
                        }

                        override fun onCaptureFailed(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: android.hardware.camera2.CaptureFailure,
                        ) {
                            latch.countDown()
                        }
                    },
                    handler,
                )
                latch.await(2, TimeUnit.SECONDS)
            } catch (t: Throwable) {
                Logx.w(TAG, "warm-up capture ${index + 1} failed", t)
            }
            try {
                Thread.sleep(250)
            } catch (t: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        Logx.i(TAG, "capture session warmed up (2 discarded frames)")
    }

    private fun closeCameraResources(problems: MutableList<String>) {
        try {
            imageReader?.setOnImageAvailableListener(null, null)
        } catch (t: Throwable) {
            Logx.w(TAG, "clear ImageReader listener failed", t)
        }
        try { captureSession?.close() } catch (t: Throwable) { Logx.w(TAG, "session close failed", t) }
        captureSession = null
        try { imageReader?.close() } catch (t: Throwable) { Logx.w(TAG, "reader close failed", t) }
        imageReader = null
        try { device?.close() } catch (t: Throwable) { Logx.w(TAG, "device close failed", t) }
        device = null
        val thread = cameraThread
        cameraThread = null
        cameraHandler = null
        if (thread != null) {
            try {
                thread.quitSafely()
                if (thread != Thread.currentThread()) thread.join(1_500)
            } catch (t: Throwable) {
                Logx.w(TAG, "camera thread stop failed", t)
            }
        }
    }

    private fun buildCaptureRequest(
        session: CameraCaptureSession,
        device: CameraDevice,
        reader: ImageReader,
        runtime: SessionRuntime,
    ): CaptureRequest? {
        val builder = try {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        } catch (t: Throwable) {
            lastError = "创建拍照请求模板失败：${describeThrowable(t)}"
            return null
        }
        builder.addTarget(reader.surface)
        val option = runtime.cameraOption
        val resolved = runtime.resolved
        try {
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
        } catch (t: Throwable) {
            // 非致命：部分老设备忽略该键。
        }
        // AE
        try {
            if (resolved.manualExposureIso) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                resolved.exposureNs?.let { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, it) }
                resolved.iso?.let { builder.set(CaptureRequest.SENSOR_SENSITIVITY, it) }
            } else if (option.aeAvailable) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                if (resolved.aeLock) builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            }
        } catch (t: Throwable) {
            addWarning("设置曝光参数失败（设备可能不支持）：${describeThrowable(t)}")
        }
        // AF
        try {
            if (resolved.manualFocus) {
                if (option.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                }
                resolved.focusDistance?.let { builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
            } else if (option.afAvailable) {
                val afMode = if (option.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)) {
                    CameraMetadata.CONTROL_AF_MODE_AUTO
                } else {
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                }
                builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
                if (resolved.afTriggerOnce) builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
        } catch (t: Throwable) {
            addWarning("设置对焦参数失败（设备可能不支持）：${describeThrowable(t)}")
        }
        // 数码变焦
        try {
            if (resolved.zoomRatio > 1.0) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, resolved.zoomRatio.toFloat())
                } else if (option.activeArrayWidth > 0 && option.activeArrayHeight > 0) {
                    val aw = option.activeArrayWidth
                    val ah = option.activeArrayHeight
                    val cropW = (aw / resolved.zoomRatio).toInt().coerceIn(1, aw)
                    val cropH = (ah / resolved.zoomRatio).toInt().coerceIn(1, ah)
                    val left = (aw - cropW) / 2
                    val top = (ah - cropH) / 2
                    builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
                }
            }
        } catch (t: Throwable) {
            addWarning("设置数码变焦失败（设备可能不支持）：${describeThrowable(t)}")
        }
        return try {
            builder.build()
        } catch (t: Throwable) {
            lastError = "构建拍照请求失败：${describeThrowable(t)}"
            null
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image: Image? = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            Logx.w(TAG, "acquireNextImage failed", t)
            null
        }
        if (image == null) {
            failPending("读取相机图像失败（acquireNextImage 返回 null）。")
            return
        }
        try {
            val pending = synchronized(lock) { pendingCapture }
            val runtime = synchronized(lock) { sessionRuntime }
            if (pending == null || runtime == null) {
                Logx.w(TAG, "收到图像但无待处理拍摄请求，已丢弃")
                return
            }
            val index = synchronized(lock) {
                runtime.imageCounter += 1
                runtime.imageCounter
            }
            val relPath = CalibDatasetLayout.imageRelPath(index)
            val file = File(runtime.datasetDir, relPath)
            val planes = image.planes
            if (planes.size < 3) {
                failPending("YUV_420_888 平面数不足（${planes.size}），无法转换。")
                return
            }
            val yPlane = planes[0]
            val uPlane = planes[1]
            val vPlane = planes[2]
            val planesData = Yuv420Planes(
                width = image.width,
                height = image.height,
                y = copyPlane(yPlane.buffer),
                u = copyPlane(uPlane.buffer),
                v = copyPlane(vPlane.buffer),
                yRowStride = yPlane.rowStride,
                yPixelStride = yPlane.pixelStride,
                uRowStride = uPlane.rowStride,
                uPixelStride = uPlane.pixelStride,
                vRowStride = vPlane.rowStride,
                vPixelStride = vPlane.pixelStride,
            )
            FileOutputStream(file).use { out -> CalibImage.writeYuv420Png(out, planesData) }
            if (synchronized(lock) { pendingCapture } !== pending) {
                // 编码期间超时/失败已经清理了 pending：删除孤儿文件，避免 manifest 之外的残留 PNG。
                try { file.delete() } catch (e: Throwable) { }
                return
            }
            pending.imageWidth = image.width
            pending.imageHeight = image.height
            pending.imageSensorTimestampNs = try { image.timestamp } catch (t: Throwable) { 0L }
            pending.imageElapsedRealtimeNs = SystemClock.elapsedRealtimeNanos()
            pending.imageRelPath = relPath
            pending.imageReady = true
            tryFinalizePending()
        } catch (t: Throwable) {
            failPending("保存全分辨率 PNG 失败：${describeThrowable(t)}")
        } finally {
            try { image.close() } catch (t: Throwable) { }
        }
    }

    private fun tryFinalizePending() {
        val pending = synchronized(lock) { pendingCapture } ?: return
        if (!pending.imageReady) return
        val result = pending.result ?: return
        val runtime = synchronized(lock) { sessionRuntime } ?: return
        if (pending.finalized) return
        pending.finalized = true
        val frame = buildFrameEntry(pending, result, runtime)
        synchronized(lock) {
            runtime.images.add(frame)
            frames.add(
                CapturedFrameSummary(
                    index = frame.index,
                    file = frame.file,
                    width = frame.widthPx,
                    height = frame.heightPx,
                    exposureNs = frame.exposureNs,
                    iso = frame.iso,
                    focusMode = frame.focusMode,
                    focusDistanceDiopters = frame.focusDistanceDiopters,
                    imuSampleIndex = frame.imuSampleIndex,
                )
            )
            pendingCapture = null
            busy = false
            lastError = null
            statusTextZh = "采集中：已采集 ${frames.size} 帧"
        }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        writeManifest()
        Logx.i(TAG, "frame captured index=${frame.index} file=${frame.file} exposure=${frame.exposureNs} iso=${frame.iso}")
    }

    private fun buildFrameEntry(pending: PendingCapture, result: TotalCaptureResult, runtime: SessionRuntime): CaptureImageEntry {
        val exposureNs = try { result.get(CaptureResult.SENSOR_EXPOSURE_TIME) } catch (t: Throwable) { null }
        val iso = try { result.get(CaptureResult.SENSOR_SENSITIVITY) } catch (t: Throwable) { null }
        val focusDistance = try { result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.toDouble() } catch (t: Throwable) { null }
        val afMode = try { result.get(CaptureResult.CONTROL_AF_MODE) } catch (t: Throwable) { null }
        val focusMode = when {
            runtime.resolved.manualFocus -> "MANUAL"
            afMode == null -> "UNKNOWN"
            afMode == CameraMetadata.CONTROL_AF_MODE_OFF -> "OFF"
            afMode == CameraMetadata.CONTROL_AF_MODE_AUTO -> "AUTO"
            afMode == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "CONTINUOUS_PICTURE"
            afMode == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "CONTINUOUS_VIDEO"
            afMode == CameraMetadata.CONTROL_AF_MODE_MACRO -> "MACRO"
            afMode == CameraMetadata.CONTROL_AF_MODE_EDOF -> "EDOF"
            else -> "MODE_$afMode"
        }
        val note = buildString {
            append("manual_exposure_iso=${runtime.resolved.manualExposureIso}")
            append("; ae_lock=${runtime.resolved.aeLock}")
            append("; manual_focus=${runtime.resolved.manualFocus}")
            append("; af_trigger_once=${runtime.resolved.afTriggerOnce}")
            append("; zoom=${Fmt.number(runtime.resolved.zoomRatio, 3)}x")
            append("; submit_to_image_ms=${Fmt.number((pending.imageElapsedRealtimeNs - pending.submittedElapsedRealtimeNanos) / 1_000_000.0, 3)}")
        }
        return CaptureImageEntry(
            index = synchronized(lock) { runtime.imageCounter },
            file = pending.imageRelPath ?: "",
            cameraId = runtime.cameraOption.cameraId,
            pairId = null,
            widthPx = pending.imageWidth,
            heightPx = pending.imageHeight,
            sensorTimestampNs = if (pending.imageSensorTimestampNs > 0L) pending.imageSensorTimestampNs else null,
            capturedElapsedRealtimeNs = pending.imageElapsedRealtimeNs,
            capturedUtcMillis = pending.submittedUtcMillis,
            exposureNs = exposureNs,
            iso = iso,
            focusMode = focusMode,
            focusDistanceDiopters = focusDistance,
            zoomRatio = runtime.resolved.zoomRatio,
            imuSampleIndex = pending.imuSampleIndex,
            note = note,
        )
    }

    private fun failPending(message: String) {
        val pending = synchronized(lock) {
            val captured = pendingCapture
            pendingCapture = null
            busy = false
            lastError = message
            statusTextZh = "拍摄失败：$message"
            captured
        }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        pending?.imageRelPath?.let { relPath ->
            try {
                File(pending.runtimeDir, relPath).delete()
            } catch (t: Throwable) {
                Logx.w(TAG, "删除失败帧文件失败", t)
            }
        }
        addWarningSafe(message)
        Logx.e(TAG, "capture failed: $message")
    }

    // ---------------------------------------------------------------------------------------------
    // IMU / GNSS
    // ---------------------------------------------------------------------------------------------

    private fun ensureSensorThread(): Handler? {
        sensorThread?.let { thread ->
            if (thread.isAlive) return sensorHandler
        }
        val thread = HandlerThread("calib-sensors")
        thread.start()
        sensorThread = thread
        val handler = Handler(thread.looper)
        sensorHandler = handler
        return handler
    }

    private fun startImu(runtime: SessionRuntime) {
        val manager = try {
            appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        } catch (t: Throwable) {
            null
        }
        if (manager == null) {
            addWarning("系统未提供 SensorManager：本次采集不记录 IMU（imu.csv 不生成）。")
            runtime.notes.add("IMU 不可用：SensorManager 缺失，本次采集无 imu.csv。")
            return
        }
        sensorManager = manager
        val gyro = try { manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) } catch (t: Throwable) { null }
        val accel = try { manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } catch (t: Throwable) { null }
        if (gyro == null && accel == null) {
            addWarning("设备未提供陀螺仪/加速度计：本次采集不记录 IMU（imu.csv 不生成）。")
            runtime.notes.add("IMU 不可用：getDefaultSensor(TYPE_GYROSCOPE/TYPE_ACCELEROMETER) 返回 null。")
            return
        }
        try {
            val writer = BufferedWriter(OutputStreamWriter(FileOutputStream(File(runtime.datasetDir, CalibDatasetLayout.IMU_FILE)), Charsets.UTF_8))
            writer.write(ImuCsvCodec.headerLine())
            writer.newLine()
            writer.flush()
            synchronized(runtime.csvLock) { runtime.imuWriter = writer }
        } catch (t: Throwable) {
            addWarning("创建 imu.csv 失败：${describeThrowable(t)}；本次采集不记录 IMU。")
            return
        }
        val handler = ensureSensorThread() ?: run {
            addWarning("IMU 后台线程未就绪：本次采集不记录 IMU。")
            closeImuWriter(runtime)
            return
        }
        var registered = 0
        if (gyro != null) {
            try {
                if (manager.registerListener(imuListener, gyro, IMU_PERIOD_US, handler)) {
                    registered += 1
                    runtime.gyroAvailable = true
                } else {
                    addWarning("陀螺仪注册失败（registerListener 返回 false）。")
                }
            } catch (t: Throwable) {
                addWarning("陀螺仪注册失败：${describeThrowable(t)}")
            }
        }
        if (accel != null) {
            try {
                if (manager.registerListener(imuListener, accel, IMU_PERIOD_US, handler)) {
                    registered += 1
                    runtime.accelAvailable = true
                } else {
                    addWarning("加速度计注册失败（registerListener 返回 false）。")
                }
            } catch (t: Throwable) {
                addWarning("加速度计注册失败：${describeThrowable(t)}")
            }
        }
        if (registered == 0) {
            addWarning("IMU 传感器全部注册失败：本次采集不记录 IMU。")
            closeImuWriter(runtime)
            return
        }
        synchronized(lock) { imuAvailable = true }
        val sensorsText = buildString {
            if (runtime.gyroAvailable) append("陀螺仪")
            if (runtime.accelAvailable) {
                if (runtime.gyroAvailable) append("+")
                append("加速度计")
            }
        }
        runtime.notes.add("IMU 传感器：$sensorsText；请求 ${IMU_PERIOD_US / 1000.0} ms 周期（实际速率由设备决定）。")
    }

    private val imuListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val runtime = synchronized(lock) { sessionRuntime } ?: return
            val values = event.values
            if (values.size < 3) return
            try {
                when (event.sensor.type) {
                    Sensor.TYPE_GYROSCOPE -> {
                        val gx = values[0].toDouble()
                        val gy = values[1].toDouble()
                        val gz = values[2].toDouble()
                        if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) return
                        var wrote = false
                        synchronized(runtime.csvLock) {
                            val writer = runtime.imuWriter
                            if (writer != null) {
                                writer.write(ImuCsvCodec.row(ImuCsvRow(event.timestamp, listOf(gx, gy, gz), runtime.lastAccel)))
                                writer.newLine()
                                wrote = true
                            }
                            if (wrote) {
                                runtime.imuSamples += 1
                                val last = runtime.lastGyroTimestampNanos
                                if (last > 0L) {
                                    val dt = (event.timestamp - last) / 1_000_000_000.0
                                    if (dt > 0.0 && dt < 1.0) {
                                        runtime.rotationRad += sqrt(gx * gx + gy * gy + gz * gz) * dt
                                    }
                                }
                                runtime.lastGyroTimestampNanos = event.timestamp
                            }
                        }
                        if (wrote) {
                            synchronized(lock) {
                                imuSampleCount = runtime.imuSamples
                                accumulatedRotationRad = runtime.rotationRad
                            }
                        }
                    }

                    Sensor.TYPE_ACCELEROMETER -> {
                        val ax = values[0].toDouble()
                        val ay = values[1].toDouble()
                        val az = values[2].toDouble()
                        if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return
                        synchronized(runtime.csvLock) { runtime.lastAccel = listOf(ax, ay, az) }
                        if (!runtime.gyroAvailable) {
                            var wrote = false
                            synchronized(runtime.csvLock) {
                                val writer = runtime.imuWriter
                                if (writer != null) {
                                    writer.write(ImuCsvCodec.row(ImuCsvRow(event.timestamp, null, listOf(ax, ay, az))))
                                    writer.newLine()
                                    wrote = true
                                }
                                if (wrote) runtime.imuSamples += 1
                            }
                            if (wrote) synchronized(lock) { imuSampleCount = runtime.imuSamples }
                        }
                    }
                }
            } catch (t: Throwable) {
                addWarning("IMU 写盘失败：${describeThrowable(t)}")
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @SuppressLint("MissingPermission")
    private fun startGnss(runtime: SessionRuntime) {
        if (!Permissions.hasFineLocation(appContext) && !Permissions.hasCoarseLocation(appContext)) {
            addWarning("未授予位置权限：本次采集不记录 GNSS（gnss.csv 不生成，has_fix=false）。")
            runtime.notes.add("GNSS 不可用：未授予 ACCESS_FINE_LOCATION/ACCESS_COARSE_LOCATION，本次采集无 gnss.csv。")
            return
        }
        val manager = try {
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        } catch (t: Throwable) {
            null
        }
        if (manager == null) {
            addWarning("系统未提供 LocationManager：本次采集不记录 GNSS。")
            runtime.notes.add("GNSS 不可用：LocationManager 缺失，本次采集无 gnss.csv。")
            return
        }
        locationManager = manager
        try {
            val writer = BufferedWriter(OutputStreamWriter(FileOutputStream(File(runtime.datasetDir, CalibDatasetLayout.GNSS_FILE)), Charsets.UTF_8))
            writer.write(GnssCsvCodec.headerLine())
            writer.newLine()
            writer.flush()
            synchronized(runtime.csvLock) { runtime.gnssWriter = writer }
        } catch (t: Throwable) {
            addWarning("创建 gnss.csv 失败：${describeThrowable(t)}；本次采集不记录 GNSS。")
            return
        }
        val handler = ensureSensorThread()
        if (handler == null) {
            addWarning("GNSS 后台线程未就绪：本次采集不记录 GNSS。")
            closeGnssWriter(runtime)
            return
        }
        val providers = ArrayList<String>()
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (manager.isProviderEnabled(provider)) providers.add(provider)
            } catch (t: Throwable) {
                addWarning("查询定位提供者 $provider 状态失败：${describeThrowable(t)}")
            }
        }
        if (providers.isEmpty()) {
            addWarning("GPS/网络定位均未启用：gnss.csv 仅写表头（has_fix=false）。")
            runtime.notes.add("GNSS：GPS/NETWORK 提供者均未启用，gnss.csv 仅含表头。")
            synchronized(lock) { gnssAvailable = true }
            return
        }
        var registered = 0
        for (provider in providers) {
            try {
                manager.requestLocationUpdates(provider, GNSS_MIN_INTERVAL_MS, 0f, locationListener, handler.looper)
                registered += 1
            } catch (t: Throwable) {
                addWarning("注册 $provider 定位回调失败：${describeThrowable(t)}")
            }
        }
        if (registered == 0) {
            addWarning("定位回调全部注册失败：本次采集不记录 GNSS。")
            closeGnssWriter(runtime)
            return
        }
        synchronized(lock) { gnssAvailable = true }
        runtime.notes.add("GNSS：已注册 ${providers.joinToString("+")}，最小间隔 ${GNSS_MIN_INTERVAL_MS} ms；未知字段按契约留空。")
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val runtime = synchronized(lock) { sessionRuntime } ?: return
            try {
                val hasLatLon = location.latitude.isFinite() && location.longitude.isFinite()
                val row = GnssCsvRow(
                    utcMillis = location.time,
                    latDeg = if (hasLatLon) location.latitude else null,
                    lonDeg = if (hasLatLon) location.longitude else null,
                    altM = if (location.hasAltitude()) location.altitude else null,
                    accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
                    speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
                    bearingDeg = if (location.hasBearing()) location.bearing.toDouble() else null,
                )
                var wrote = false
                synchronized(runtime.csvLock) {
                    val writer = runtime.gnssWriter
                    if (writer != null) {
                        writer.write(GnssCsvCodec.row(row))
                        writer.newLine()
                        wrote = true
                    }
                }
                if (wrote) {
                    synchronized(lock) {
                        runtime.gnssFixes += 1
                        gnssFixCount = runtime.gnssFixes
                        if (hasLatLon) {
                            hasGnssFix = true
                            runtime.notes.add("GNSS 首个定位解时间：UTC ${location.time} ms（provider=${location.provider ?: "unknown"}）。")
                        }
                    }
                }
            } catch (t: Throwable) {
                addWarning("GNSS 写盘失败：${describeThrowable(t)}")
            }
        }

        override fun onProviderDisabled(provider: String) {
            addWarning("定位提供者 $provider 被系统关闭。")
        }

        override fun onProviderEnabled(provider: String) = Unit

        @Deprecated("Android API 30 起该回调已废弃，为兼容旧系统仍保留。")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private fun closeImuWriter(runtime: SessionRuntime) {
        synchronized(runtime.csvLock) {
            try { runtime.imuWriter?.flush(); runtime.imuWriter?.close() } catch (t: Throwable) { Logx.w(TAG, "关闭 imu.csv 失败", t) }
            runtime.imuWriter = null
        }
        try {
            File(runtime.datasetDir, CalibDatasetLayout.IMU_FILE).takeIf { it.isFile && it.length() <= (ImuCsvCodec.headerLine().length + 2) }?.delete()
        } catch (t: Throwable) {
            Logx.w(TAG, "清理空 imu.csv 失败", t)
        }
    }

    private fun closeGnssWriter(runtime: SessionRuntime) {
        synchronized(runtime.csvLock) {
            try { runtime.gnssWriter?.flush(); runtime.gnssWriter?.close() } catch (t: Throwable) { Logx.w(TAG, "关闭 gnss.csv 失败", t) }
            runtime.gnssWriter = null
        }
    }

    private fun closeCsvWriters(runtime: SessionRuntime, problems: MutableList<String>) {
        synchronized(runtime.csvLock) {
            try {
                runtime.imuWriter?.flush()
                runtime.imuWriter?.close()
            } catch (t: Throwable) {
                problems.add("关闭 imu.csv 失败：${describeThrowable(t)}")
            }
            runtime.imuWriter = null
            try {
                runtime.gnssWriter?.flush()
                runtime.gnssWriter?.close()
            } catch (t: Throwable) {
                problems.add("关闭 gnss.csv 失败：${describeThrowable(t)}")
            }
            runtime.gnssWriter = null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // manifest 写盘
    // ---------------------------------------------------------------------------------------------

    private fun writeManifest(): String? {
        val runtime = synchronized(lock) { sessionRuntime } ?: return null
        val images = synchronized(lock) { runtime.images.toList() }
        val notes = ArrayList<String>()
        synchronized(lock) { notes.addAll(runtime.notes) }
        if (imuAvailable) {
            notes.add("IMU 样本行数（截至写盘时刻）：${imuSampleCount}")
        } else {
            notes.add("本次采集无 IMU 数据（imu.file = null）。")
        }
        notes.add("GNSS 定位行数（截至写盘时刻）：${gnssFixCount}，has_fix=$hasGnssFix")
        notes.add("陀螺积分累计转动量（仅采集引导参考，非真实角度覆盖证明）：${Fmt.number(accumulatedRotationRad, 3)} rad")
        val deviceInfo = CaptureDeviceInfo(
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            androidSdk = Build.VERSION.SDK_INT,
        )
        val option = runtime.cameraOption
        val manifest = CaptureManifest(
            datasetId = runtime.datasetId,
            createdUtcMillis = runtime.createdAtUtcMillis,
            createdUtcIso = Fmt.utcIsoTime(runtime.createdAtUtcMillis),
            device = deviceInfo,
            board = runtime.board,
            cameraIds = listOf(option.cameraId),
            cameras = mapOf(
                option.cameraId to CaptureCameraInfo(
                    cameraId = option.cameraId,
                    lensFacing = option.lensFacing,
                    activeArrayWidth = option.activeArrayWidth,
                    activeArrayHeight = option.activeArrayHeight,
                    sensorOrientationDeg = option.sensorOrientationDeg,
                )
            ),
            pairing = CapturePairing(
                mode = "single_camera",
                note = "single_camera=单相机采集；本版本 App 未实现 simultaneous/sequential_static 多相机采集，多摄相对外参需 PC 侧用独立数据集求解。",
                pairs = emptyList(),
            ),
            images = images,
            imuFile = if (imuAvailable) CalibDatasetLayout.IMU_FILE else null,
            imuHeader = CaptureManifestCodec.IMU_HEADER,
            gnssFile = if (gnssAvailable) CalibDatasetLayout.GNSS_FILE else null,
            gnssHasFix = hasGnssFix,
            notes = notes,
        )
        return try {
            SessionStorage.writeText(
                File(runtime.datasetDir, CalibDatasetLayout.MANIFEST_FILE),
                CaptureManifestCodec.toJsonString(manifest, pretty = true),
            )
            null
        } catch (t: Throwable) {
            val message = "写入 capture_manifest.json 失败：${describeThrowable(t)}"
            synchronized(lock) { lastError = message }
            addWarningSafe(message)
            message
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 辅助
    // ---------------------------------------------------------------------------------------------

    private fun addWarning(message: String) {
        addWarningSafe(message)
    }

    private fun addWarningSafe(message: String) {
        synchronized(lock) {
            if (sessionWarnings.size >= MAX_WARNINGS) return
            if (sessionWarnings.contains(message)) return
            sessionWarnings.add(message)
        }
        Logx.w(TAG, message)
    }

    private fun failStart(message: String): CaptureStartResult {
        synchronized(lock) {
            running = false
            busy = false
            lastError = message
            statusTextZh = "启动失败：$message"
        }
        addWarningSafe(message)
        Logx.e(TAG, "startSession failed: $message")
        return CaptureStartResult.Failed(message)
    }

    private fun cleanupFailedStart(runtime: SessionRuntime) {
        closeImuWriter(runtime)
        closeGnssWriter(runtime)
        closeCameraResources(ArrayList())
        sensorThread?.let { thread ->
            try { thread.quitSafely() } catch (t: Throwable) { }
        }
        sensorThread = null
        sensorHandler = null
        sensorManager = null
        locationManager = null
        synchronized(lock) {
            sessionRuntime = null
            imuAvailable = false
            gnssAvailable = false
        }
        // 只有空目录/空 images 时才删除，避免误删任何已写入数据。
        try {
            val imagesDir = File(runtime.datasetDir, CalibDatasetLayout.IMAGES_DIR)
            val imageFiles = imagesDir.listFiles()
            if (imageFiles == null || imageFiles.isEmpty()) {
                runtime.datasetDir.deleteRecursively()
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "清理失败的数据集目录失败", t)
        }
    }

    private fun copyPlane(buffer: ByteBuffer): ByteArray {
        val duplicate = buffer.duplicate()
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        return bytes
    }

    private fun describeThrowable(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"
}
