package com.sensorlab.android.sensor.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.util.Logx
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * 专业采集控制器（Camera2）：全分辨率 YUV_420_888 → 无损 PNG、RAW_SENSOR → DNG、JPEG 单帧，
 * 以及手动曝光 / ISO / 对焦 / AE-AF 锁定 / 数码变焦。
 *
 * 与 V1.0 的 [CameraController] 完全独立（不修改其 public API）：专业采集使用**自己的 Camera2 会话**，
 * 每次采集只配置一个 ImageReader（无预览 Surface、无重复请求），采集完成后会话保留可复用，
 * 切换格式/分辨率时重建。因为同一台相机同一时刻只能有一个 open 的 CameraDevice，
 * 进入“专业采集”页签时 UI 必须先释放预览会话（VisionScreen 负责）。
 *
 * 线程契约：
 *  - [probe] 只读 CameraCharacteristics，可在任意线程调用（UI 放 Dispatchers.IO）。
 *  - [open] / [captureBlocking] 会阻塞等待相机回调，**禁止在主线程调用**（检测到主线程直接返回中文错误）。
 *  - 结果回调（onCaptured/onError）统一 post 到主线程。
 *  - 所有 Camera2 调用与缓冲区读取都 try/catch；失败一律返回中文错误并放弃本次采集，绝不伪造结果。
 *
 * 诚实边界：
 *  - PNG 的“不压缩”指**无有损压缩**：PNG 内部使用 DEFLATE 无损压缩，像素值零损失。
 *  - RAW/DNG 由系统 DngCreator 直写，不做去马赛克、降噪或色彩增强。
 *  - 单帧采集时 3A 是否已收敛以 CaptureResult 的 AE/AF state 为准，不假设也不伪称。
 */
class ProCaptureController(private val context: Context) {

    companion object {
        private const val TAG = "ProCaptureController"

        /** App 私有目录下的专业采集根目录名。 */
        const val PRO_CAPTURE_DIR_NAME = "pro_capture"

        private const val OPEN_TIMEOUT_MS = 6_000L
        private const val CONFIGURE_TIMEOUT_MS = 6_000L
        private const val CAPTURE_TIMEOUT_MS = 15_000L
        private const val MAX_IMAGES = 2
        private const val JPEG_QUALITY: Byte = 100
        private const val PNG_STRIP_ROWS = 64

        /** 专业采集根目录（App 私有 filesDir，无需存储权限）。 */
        fun defaultOutputRoot(context: Context): File = File(context.filesDir, PRO_CAPTURE_DIR_NAME)
    }

    /** 专业采集支持的输出格式。 */
    enum class ProFormat(val displayName: String, val formatName: String, val imageFormat: Int) {
        YUV("YUV_420_888", ProCaptureFormatNames.YUV_420_888, ImageFormat.YUV_420_888),
        RAW("RAW_SENSOR", ProCaptureFormatNames.RAW_SENSOR, ImageFormat.RAW_SENSOR),
        JPEG("JPEG", ProCaptureFormatNames.JPEG, ImageFormat.JPEG),
    }

    /** 对焦模式（降级由控制器按 CameraCharacteristics 决定）。 */
    enum class FocusMode(val label: String) {
        AUTO("自动"),
        CONTINUOUS_PICTURE("连续"),
        MANUAL("手动 MF"),
    }

    /** UI 传入的手动参数（原始请求值；实际生效值由 [clampManual] 钳位后写入 sidecar）。 */
    data class ManualSettings(
        val exposureTimeNs: Long? = null,
        val iso: Int? = null,
        val focusMode: FocusMode = FocusMode.AUTO,
        val focusDistanceDiopters: Float? = null,
        val aeLock: Boolean = false,
        val afLock: Boolean = false,
        val zoom: Float = 1f,
    )

    /** 钳位后的手动参数与降级说明。 */
    data class ClampedManual(val settings: ManualSettings, val notes: List<String>)

    /** 一台相机的专业采集能力快照（全部来自运行时读取）。 */
    data class Capabilities(
        val cameraId: String,
        val lensFacing: String,
        val hardwareLevel: String,
        val manual: ManualCapabilities,
        val timestampSource: String,
        val timestampSourceKnown: Boolean,
        val sensorOrientationDeg: Int,
        val focusDistanceCalibration: String,
        val yuvSizes: List<Size>,
        val rawSizes: List<Size>,
        val jpegSizes: List<Size>,
    ) {
        fun sizesFor(format: ProFormat): List<Size> = when (format) {
            ProFormat.YUV -> yuvSizes
            ProFormat.RAW -> rawSizes
            ProFormat.JPEG -> jpegSizes
        }

        /** 该格式支持的最大输出尺寸（即“全分辨率”）。 */
        fun fullSizeFor(format: ProFormat): Size? =
            sizesFor(format).maxByOrNull { it.width.toLong() * it.height }

        /** 是否可采集该格式（RAW 还需 RAW 能力；其它格式只要求有输出尺寸）。 */
        fun supports(format: ProFormat): Boolean = when (format) {
            ProFormat.RAW -> manual.rawAvailable && rawSizes.isNotEmpty()
            else -> sizesFor(format).isNotEmpty()
        }
    }

    /** 一次成功采集的结果（record 同时写进 sidecar）。 */
    data class ProCaptureResult(
        val record: ProCaptureRecord,
        val imageFile: File,
        val sidecarFile: File,
    )

    /** [openAndCapture] 的返回值：二选一，二者必有其一。 */
    data class CaptureOutcome(val result: ProCaptureResult?, val errorMessage: String?)

    /** 对外可见的运行状态。 */
    data class State(
        val cameraId: String?,
        val opened: Boolean,
        val busy: Boolean,
        val lastError: String?,
        val warning: String?,
        val capturesSaved: Long,
        val capturesFailed: Long,
        val lastResult: ProCaptureResult?,
        val capabilities: Capabilities?,
    )

    private val lock = Any()
    private val openLock = ReentrantLock()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var manager: CameraManager? = null
    private var device: CameraDevice? = null
    private var characteristics: CameraCharacteristics? = null

    @Volatile
    private var cameraId: String? = null

    @Volatile
    private var lensFacing: String = "unknown"

    @Volatile
    private var hardwareLevel: String = "UNKNOWN"

    @Volatile
    private var timestampSource: String = "UNKNOWN"

    @Volatile
    private var timestampSourceKnown: Boolean = false

    @Volatile
    private var sensorOrientationDeg: Int = 0

    private var capabilities: Capabilities? = null
    private var opened = false
    private var busy = false
    private var errorMessage: String? = null
    private var warningMessage: String? = null
    private var generation = 0
    private var slot: SessionSlot? = null
    private var pending: PendingCapture? = null

    private val captureSeq = AtomicInteger(0)
    private val pendingId = AtomicInteger(0)
    private val capturesSaved = AtomicLong(0)
    private val capturesFailed = AtomicLong(0)
    private var lastResult: ProCaptureResult? = null

    // ---------------------------------------------------------------------------------------------
    // 私有持有类型
    // ---------------------------------------------------------------------------------------------

    private class SessionSlot(
        val session: CameraCaptureSession,
        val reader: ImageReader,
        val size: Size,
        val imageFormat: Int,
    )

    private class PendingCapture(val id: Int) {
        @Volatile
        var result: TotalCaptureResult? = null

        @Volatile
        var resultMatched: Boolean = false

        @Volatile
        var done: Boolean = false

        @Volatile
        var error: String? = null

        val latch = CountDownLatch(1)

        // 以下图像负载只在 lock 内读写；RAW 的 Image 需保持打开直到 DNG 写完。
        var rawImage: Image? = null
        var jpegBytes: ByteArray? = null
        var yuv: YuvFrame? = null
        var imageTimestampNanos: Long = 0L
        var receiveNanos: Long = 0L
        var imageWidth: Int = 0
        var imageHeight: Int = 0
    }

    private class YuvFrame(
        val width: Int,
        val height: Int,
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
        val yRowStride: Int,
        val yPixelStride: Int,
        val uRowStride: Int,
        val uPixelStride: Int,
        val vRowStride: Int,
        val vPixelStride: Int,
    )

    private data class BuiltRequest(
        val request: CaptureRequest,
        val applied: AppliedManualSettings,
        val cropRegion: CropRect?,
        val notes: List<String>,
    )

    // ---------------------------------------------------------------------------------------------
    // 能力探测
    // ---------------------------------------------------------------------------------------------

    /**
     * 读取并解析一台相机的专业采集能力。失败返回 null（不抛异常）。
     * 只读 CameraCharacteristics，不需要 CAMERA 权限，也不会打开相机。
     */
    fun probe(cameraIdArg: String): Capabilities? {
        val mgr = cameraManager() ?: return null
        return try {
            val chars = mgr.getCameraCharacteristics(cameraIdArg)
            buildCapabilities(cameraIdArg, chars)
        } catch (t: Throwable) {
            Logx.w(TAG, "probe($cameraIdArg) failed", t)
            null
        }
    }

    /** 当前已打开相机的能力快照。 */
    fun currentCapabilities(): Capabilities? = synchronized(lock) { capabilities }

    private fun cameraManager(): CameraManager? = try {
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    } catch (t: Throwable) {
        Logx.w(TAG, "CameraManager unavailable", t)
        null
    }

    private fun buildCapabilities(cameraIdArg: String, chars: CameraCharacteristics): Capabilities {
        val map: StreamConfigurationMap? = safeGet { chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) }
        val yuvSizes = outputSizes(map, ImageFormat.YUV_420_888)
        val rawSizes = outputSizes(map, ImageFormat.RAW_SENSOR)
        val jpegSizes = outputSizes(map, ImageFormat.JPEG)

        val capabilityValues: IntArray = safeGet { chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) } ?: intArrayOf()
        val aeModes: IntArray = safeGet { chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) } ?: intArrayOf()
        val afModes: IntArray = safeGet { chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) } ?: intArrayOf()
        val exposureRange = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }
        val isoRange = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }
        val minimumFocusDistance: Float = safeGet { chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) } ?: 0f
        val activeArray = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) }
        val maxDigitalZoom: Float = safeGet { chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) } ?: 1f
        val focusCalibration: Int? = safeGet { chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) }
        val timestampInfo = CameraCatalog.timestampSourceOf(chars)

        val manual = CaptureMath.manualCapabilities(
            capabilities = capabilityValues,
            aeModes = aeModes,
            afModes = afModes,
            exposureTimeRangeAvailable = exposureRange != null,
            exposureTimeMinNs = exposureRange?.lower ?: 0L,
            exposureTimeMaxNs = exposureRange?.upper ?: 0L,
            isoRangeAvailable = isoRange != null,
            isoMin = isoRange?.lower ?: 0,
            isoMax = isoRange?.upper ?: 0,
            minimumFocusDistanceDiopters = minimumFocusDistance,
            activeArrayWidth = activeArray?.width() ?: 0,
            activeArrayHeight = activeArray?.height() ?: 0,
            maxDigitalZoom = maxDigitalZoom,
            rawSizeCount = rawSizes.size,
        )
        return Capabilities(
            cameraId = cameraIdArg,
            lensFacing = CameraCatalog.lensFacingName(safeGet { chars.get(CameraCharacteristics.LENS_FACING) } ?: -1),
            hardwareLevel = CameraCatalog.hardwareLevelName(safeGet { chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) } ?: -1),
            manual = manual,
            timestampSource = timestampInfo.name,
            timestampSourceKnown = timestampInfo.known,
            sensorOrientationDeg = safeGet { chars.get(CameraCharacteristics.SENSOR_ORIENTATION) } ?: 0,
            focusDistanceCalibration = CameraCatalog.focusDistanceCalibrationName(focusCalibration),
            yuvSizes = yuvSizes,
            rawSizes = rawSizes,
            jpegSizes = jpegSizes,
        )
    }

    private fun outputSizes(map: StreamConfigurationMap?, format: Int): List<Size> {
        if (map == null) return emptyList()
        return try {
            map.getOutputSizes(format)?.toList()
                ?.sortedByDescending { it.width.toLong() * it.height }
                ?: emptyList()
        } catch (t: Throwable) {
            Logx.w(TAG, "getOutputSizes(format=$format) failed", t)
            emptyList()
        }
    }

    private inline fun <T> safeGet(block: () -> T?): T? = try {
        block()
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------------------------------------------
    // 打开 / 关闭
    // ---------------------------------------------------------------------------------------------

    /**
     * 打开 [cameraIdArg] 的相机设备。成功返回 null，失败返回中文错误。
     * 阻塞等待 onOpened（最长 [OPEN_TIMEOUT_MS]），只能在后台线程调用。
     */
    @SuppressLint("MissingPermission") // CAMERA 权限在上方 precheck 中已校验。
    fun open(cameraIdArg: String): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return "专业采集必须在后台线程执行（避免阻塞相机回调）。"
        }
        if (!Permissions.hasCamera(context)) {
            return "缺少 CAMERA 权限：无法打开专业采集会话。"
        }
        if (!openLock.tryLock(OPEN_TIMEOUT_MS + 2_000L, TimeUnit.MILLISECONDS)) {
            return "上一个专业采集会话仍在关闭中，请稍后重试。"
        }
        try {
            if (isOpen() && synchronized(lock) { cameraId } == cameraIdArg) return null
            closeInternal()
            val mgr = cameraManager() ?: return "系统未提供 CameraManager：设备可能没有相机。"
            manager = mgr
            val knownIds = CameraCatalog.cameraIds(context)
            if (knownIds.isNotEmpty() && cameraIdArg !in knownIds) {
                return "相机 $cameraIdArg 不存在（当前可用：${knownIds.joinToString(", ")}）。"
            }
            val chars = try {
                mgr.getCameraCharacteristics(cameraIdArg)
            } catch (t: Throwable) {
                return "读取相机 $cameraIdArg 特性失败：${describe(t)}"
            }
            val caps = try {
                buildCapabilities(cameraIdArg, chars)
            } catch (t: Throwable) {
                return "解析相机 $cameraIdArg 能力失败：${describe(t)}"
            }
            val handler = ensureThreads() ?: return "相机后台线程启动失败。"
            val gen = synchronized(lock) { ++generation }
            val latch = CountDownLatch(1)
            val errorRef = AtomicReference<String?>(null)
            val callback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    val isCurrent = synchronized(lock) { generation == gen }
                    if (!isCurrent) {
                        try {
                            camera.close()
                        } catch (t: Throwable) {
                            Logx.w(TAG, "stale pro camera close failed", t)
                        }
                        errorRef.compareAndSet(null, "相机打开过程中会话已被关闭。")
                        latch.countDown()
                        return
                    }
                    synchronized(lock) { device = camera }
                    latch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    try {
                        camera.close()
                    } catch (t: Throwable) {
                        Logx.w(TAG, "disconnected pro camera close failed", t)
                    }
                    val message = "相机已被其他应用占用或已断开（onDisconnected）。"
                    synchronized(lock) { errorMessage = message }
                    errorRef.compareAndSet(null, message)
                    latch.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    try {
                        camera.close()
                    } catch (t: Throwable) {
                        Logx.w(TAG, "errored pro camera close failed", t)
                    }
                    val message = "打开相机失败（onError code=$error）。"
                    synchronized(lock) { errorMessage = message }
                    errorRef.compareAndSet(null, message)
                    latch.countDown()
                }
            }
            try {
                mgr.openCamera(cameraIdArg, callback, handler)
            } catch (se: SecurityException) {
                return "缺少 CAMERA 权限（SecurityException）：${se.message ?: "请先授予相机权限。"}"
            } catch (t: Throwable) {
                return "打开相机失败：${describe(t)}"
            }
            val completed = try {
                latch.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            val asyncError = errorRef.get()
            val currentGeneration = synchronized(lock) { generation == gen }
            if (!completed || asyncError != null || !currentGeneration) {
                releaseDeviceQuietly()
                return asyncError ?: if (!completed) {
                    "打开相机超时（${OPEN_TIMEOUT_MS} ms），相机可能被其他应用占用。"
                } else {
                    "相机会话在打开过程中被关闭。"
                }
            }
            val installed = synchronized(lock) {
                if (generation != gen) {
                    false
                } else {
                    cameraId = cameraIdArg
                    characteristics = chars
                    capabilities = caps
                    lensFacing = caps.lensFacing
                    hardwareLevel = caps.hardwareLevel
                    timestampSource = caps.timestampSource
                    timestampSourceKnown = caps.timestampSourceKnown
                    sensorOrientationDeg = caps.sensorOrientationDeg
                    opened = true
                    errorMessage = null
                    warningMessage = null
                    true
                }
            }
            if (!installed) {
                // 打开完成前会话已被关闭（close() 的取消分支）：释放设备，避免相机被长期占用。
                releaseDeviceQuietly()
                return "相机会话在打开过程中被关闭。"
            }
            return null
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            return "等待相机打开被中断。"
        } catch (t: Throwable) {
            Logx.e(TAG, "open failed", t)
            synchronized(lock) { errorMessage = "打开专业采集会话失败：${describe(t)}" }
            return "打开专业采集会话失败：${describe(t)}"
        } finally {
            openLock.unlock()
        }
    }

    /** 释放相机会话与后台线程。幂等；可在任意线程调用（不会长时间阻塞）。 */
    fun close() {
        if (openLock.tryLock()) {
            try {
                closeInternal()
                quitThreads()
            } finally {
                openLock.unlock()
            }
        } else {
            // open() 正在后台线程执行：只发取消信号，由 open() 的失败路径负责释放资源，避免阻塞 UI。
            synchronized(lock) {
                generation++
                opened = false
                val current = pending
                pending = null
                if (current != null) {
                    current.done = true
                    current.error = "相机会话已关闭，本次专业采集被取消。"
                    current.latch.countDown()
                }
            }
        }
    }

    private fun closeInternal() {
        val slotToClose: SessionSlot?
        val deviceToClose: CameraDevice?
        val pendingToCancel: PendingCapture?
        synchronized(lock) {
            generation++
            opened = false
            slotToClose = slot
            slot = null
            deviceToClose = device
            device = null
            characteristics = null
            capabilities = null
            pendingToCancel = pending
            pending = null
        }
        pendingToCancel?.let { p ->
            p.done = true
            p.error = "相机会话已关闭，本次专业采集被取消。"
            closeRawImage(p)
            p.latch.countDown()
        }
        slotToClose?.let { closeSlot(it) }
        if (deviceToClose != null) {
            try {
                deviceToClose.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "pro camera device close failed", t)
            }
        }
    }

    private fun releaseDeviceQuietly() {
        val deviceToClose: CameraDevice?
        synchronized(lock) {
            generation++
            opened = false
            deviceToClose = device
            device = null
            characteristics = null
            capabilities = null
        }
        if (deviceToClose != null) {
            try {
                deviceToClose.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "pro camera device release failed", t)
            }
        }
    }

    private fun quitThreads() {
        val thread = synchronized(lock) {
            val t = cameraThread
            cameraThread = null
            cameraHandler = null
            t
        }
        try {
            thread?.quitSafely()
        } catch (t: Throwable) {
            Logx.w(TAG, "pro camera thread quit failed", t)
        }
    }

    private fun ensureThreads(): Handler? {
        synchronized(lock) {
            if (cameraHandler == null || cameraThread?.isAlive != true) {
                val thread = HandlerThread("sensorlab-pro-camera", android.os.Process.THREAD_PRIORITY_DISPLAY)
                thread.start()
                val looper = thread.looper
                if (looper == null) {
                    try {
                        thread.quitSafely()
                    } catch (t: Throwable) {
                        Logx.w(TAG, "pro camera thread quit failed", t)
                    }
                    return null
                }
                cameraThread = thread
                cameraHandler = Handler(looper)
            }
            return cameraHandler
        }
    }

    fun isOpen(): Boolean = synchronized(lock) { opened && device != null }

    fun isBusy(): Boolean = synchronized(lock) { busy }

    fun lastError(): String? = synchronized(lock) { errorMessage }

    fun warning(): String? = synchronized(lock) { warningMessage }

    fun clearError() {
        synchronized(lock) { errorMessage = null }
    }

    fun snapshot(): State = synchronized(lock) {
        State(
            cameraId = cameraId,
            opened = opened && device != null,
            busy = busy,
            lastError = errorMessage,
            warning = warningMessage,
            capturesSaved = capturesSaved.get(),
            capturesFailed = capturesFailed.get(),
            lastResult = lastResult,
            capabilities = capabilities,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 参数钳位
    // ---------------------------------------------------------------------------------------------

    /**
     * 把 UI 的原始请求钳位到本机真实能力范围，并收集降级说明。
     * 纯计算（[CaptureMath] + 能力快照），不触碰 Camera2。
     */
    fun clampManual(manualRequest: ManualSettings, caps: Capabilities): ClampedManual {
        val manual = caps.manual
        val notes = ArrayList<String>(6)

        var exposureNs: Long? = null
        if (manualRequest.exposureTimeNs != null) {
            if (manual.manualExposureAvailable) {
                val clamped = CaptureMath.clampExposureNanos(manualRequest.exposureTimeNs, manual)
                exposureNs = clamped
                if (clamped != manualRequest.exposureTimeNs) {
                    notes.add(
                        "曝光时间已钳位：请求 ${manualRequest.exposureTimeNs} ns → 实际 $clamped ns" +
                            "（范围 ${manual.exposureTimeMinNs}..${manual.exposureTimeMaxNs} ns）。"
                    )
                }
            } else {
                notes.add("该相机不支持手动曝光，曝光时间请求已忽略（保持自动曝光）。")
            }
        }

        var iso: Int? = null
        if (manualRequest.iso != null) {
            if (manual.manualIsoAvailable) {
                val clamped = CaptureMath.clampIso(manualRequest.iso, manual)
                iso = clamped
                if (clamped != manualRequest.iso) {
                    notes.add("ISO 已钳位：请求 ${manualRequest.iso} → 实际 $clamped（范围 ${manual.isoMin}..${manual.isoMax}）。")
                }
            } else {
                notes.add("该相机不支持手动 ISO，ISO 请求已忽略（保持自动 ISO）。")
            }
        }

        val requestedAfMode = when (manualRequest.focusMode) {
            FocusMode.MANUAL -> CameraAfModeBits.OFF
            FocusMode.CONTINUOUS_PICTURE -> CameraAfModeBits.CONTINUOUS_PICTURE
            FocusMode.AUTO -> CameraAfModeBits.AUTO
        }
        val resolvedAfMode = CaptureMath.resolveAfMode(requestedAfMode, manual.afModes, manual.manualFocusAvailable)
        val resolvedFocusMode = when (resolvedAfMode) {
            CameraAfModeBits.OFF -> FocusMode.MANUAL
            CameraAfModeBits.CONTINUOUS_PICTURE -> FocusMode.CONTINUOUS_PICTURE
            null -> manualRequest.focusMode
            else -> FocusMode.AUTO
        }
        if (resolvedAfMode != requestedAfMode) {
            notes.add(
                "对焦模式已降级：请求 ${manualRequest.focusMode.label} → 实际 ${resolvedFocusMode.label}" +
                    "（该相机可用 AF 模式：${afModeLabels(manual.afModes)}）。"
            )
        }

        var focusDistance: Float? = null
        if (resolvedFocusMode == FocusMode.MANUAL) {
            val requested = manualRequest.focusDistanceDiopters ?: 0f
            val clamped = CaptureMath.clampFocusDistanceDiopters(requested, manual.minimumFocusDistanceDiopters)
            focusDistance = clamped
            if (kotlin.math.abs(clamped - requested) > 1e-6f) {
                notes.add(
                    "对焦距离已钳位：请求 ${formatFloat(requested)} diopter → 实际 ${formatFloat(clamped)} diopter" +
                        "（范围 0..${formatFloat(manual.minimumFocusDistanceDiopters)}，0 表示无穷远）。"
                )
            }
        }

        val manualExposureActive = exposureNs != null || iso != null
        var aeLock = false
        if (manualRequest.aeLock) {
            if (manualExposureActive) {
                notes.add("手动曝光/ISO 生效时 AE 已关闭，AE 锁定请求本无必要，已忽略。")
            } else if (manual.aeLockAvailable) {
                aeLock = true
            } else {
                notes.add("该相机没有可用的 AE 自动模式，AE 锁定已忽略。")
            }
        }

        var afLock = false
        if (manualRequest.afLock) {
            if (resolvedFocusMode == FocusMode.MANUAL) {
                notes.add("手动 MF 模式下 AF 已关闭（AF_MODE_OFF），AF 锁定请求已忽略。")
            } else if (manual.afLockAvailable) {
                afLock = true
            } else {
                notes.add("该相机没有可用的 AF 自动模式，AF 锁定已忽略。")
            }
        }

        var zoom = 1f
        if (manualRequest.zoom.isFinite() && manualRequest.zoom > 1.0001f) {
            if (manual.zoomAvailable) {
                zoom = CaptureMath.clampZoom(manualRequest.zoom, manual.maxDigitalZoom)
                if (kotlin.math.abs(zoom - manualRequest.zoom) > 1e-3f) {
                    notes.add(
                        "数码变焦已钳位：请求 ${formatFloat(manualRequest.zoom)}× → 实际 ${formatFloat(zoom)}×" +
                            "（上限 ${formatFloat(manual.maxDigitalZoom)}×）。"
                    )
                }
            } else {
                notes.add("该相机不支持数码变焦，变焦请求已忽略（1.0×）。")
            }
        }

        // 不需要的手动参数直接丢弃，避免误导 sidecar 的 applied_settings。
        if (!manual.manualExposureAvailable) exposureNs = null
        if (!manual.manualIsoAvailable) iso = null

        val clampedSettings = ManualSettings(
            exposureTimeNs = exposureNs,
            iso = iso,
            focusMode = resolvedFocusMode,
            focusDistanceDiopters = focusDistance,
            aeLock = aeLock,
            afLock = afLock,
            zoom = zoom,
        )
        return ClampedManual(clampedSettings, notes)
    }

    private fun afModeLabels(afModes: List<Int>): String {
        if (afModes.isEmpty()) return "未上报"
        return afModes.map { mode ->
            when (mode) {
                CameraAfModeBits.OFF -> "OFF"
                CameraAfModeBits.AUTO -> "AUTO"
                CameraAfModeBits.MACRO -> "MACRO"
                CameraAfModeBits.CONTINUOUS_VIDEO -> "CONTINUOUS_VIDEO"
                CameraAfModeBits.CONTINUOUS_PICTURE -> "CONTINUOUS_PICTURE"
                CameraAfModeBits.EDOF -> "EDOF"
                else -> "AF_" + mode
            }
        }.joinToString(", ")
    }

    // ---------------------------------------------------------------------------------------------
    // 采集主流程
    // ---------------------------------------------------------------------------------------------

    /** 打开会话并立即采集一帧；一次 IO 线程调用完成全部阻塞工作。 */
    fun openAndCapture(
        cameraIdArg: String,
        format: ProFormat,
        manualRequest: ManualSettings,
        outputRoot: File,
        onCaptured: ((ProCaptureResult) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
    ): CaptureOutcome {
        val openError = open(cameraIdArg)
        if (openError != null) {
            postError(onError, openError)
            return CaptureOutcome(null, openError)
        }
        val result = captureBlocking(format, manualRequest, outputRoot, onCaptured, onError)
        return CaptureOutcome(result, if (result == null) lastError() else null)
    }

    /**
     * 采集一帧并落盘。成功返回 [ProCaptureResult]，失败返回 null（中文原因见 [lastError] 与 onError 回调）。
     * 阻塞等待图像 + CaptureResult（最长 [CAPTURE_TIMEOUT_MS]），只能在后台线程调用。
     */
    fun captureBlocking(
        format: ProFormat,
        manualRequest: ManualSettings,
        outputRoot: File,
        onCaptured: ((ProCaptureResult) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
    ): ProCaptureResult? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return failCapture("专业采集必须在后台线程执行（主线程会阻塞相机回调）。", onError, countFailure = false)
        }
        if (!Permissions.hasCamera(context)) {
            return failCapture("缺少 CAMERA 权限：无法进行专业采集。", onError, countFailure = false)
        }

        var rejection: String? = null
        synchronized(lock) {
            if (!opened || device == null) {
                rejection = "相机会话未打开：请先打开专业采集会话。"
            } else if (busy || pending != null) {
                rejection = "上一次专业采集仍在进行（串行化管线），本次请求已忽略。"
            } else {
                busy = true
            }
        }
        val rejectionMessage = rejection
        if (rejectionMessage != null) {
            return failCapture(rejectionMessage, onError, countFailure = false)
        }

        try {
            val caps = synchronized(lock) { capabilities }
                ?: return failCapture("相机能力快照不可用：请重新打开专业采集会话。", onError)
            val chars = synchronized(lock) { characteristics }
                ?: return failCapture("相机特性不可用：请重新打开专业采集会话。", onError)

            if (format == ProFormat.RAW && !caps.manual.rawAvailable) {
                return failCapture("该相机不支持 RAW/DNG（无 RAW 能力或 RAW_SENSOR 输出尺寸），本次采集已取消。", onError, countFailure = false)
            }
            val size = caps.fullSizeFor(format)
                ?: return failCapture("该相机不支持 ${format.displayName} 输出，本次采集已取消。", onError, countFailure = false)

            val clamped = clampManual(manualRequest, caps)
            synchronized(lock) {
                warningMessage = if (clamped.notes.isEmpty()) null else clamped.notes.joinToString("；")
            }

            val configureError = ensureSession(format, size)
            if (configureError != null) {
                return failCapture(configureError, onError)
            }
            val activeSlot = synchronized(lock) { slot }
                ?: return failCapture("相机输出通道未就绪（会话配置丢失），本次采集已取消。", onError)

            // 提交请求
            val id = pendingId.incrementAndGet()
            val current = PendingCapture(id)
            synchronized(lock) { pending = current }
            val timeoutRunnable = Runnable { onCaptureTimeout(id) }
            mainHandler.postDelayed(timeoutRunnable, CAPTURE_TIMEOUT_MS)
            val built: BuiltRequest
            try {
                built = buildCaptureRequest(activeSlot, caps, clamped.settings, format, id)
                val callbackHandler = synchronized(lock) { cameraHandler }
                    ?: return failCapture("相机后台线程未就绪，无法提交专业采集请求。", onError)
                activeSlot.session.capture(
                    built.request,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            handleCaptureResult(id, result)
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure,
                        ) {
                            failPendingCapture(
                                id,
                                "专业采集请求失败（reason=${failure.reason}${captureFailureHint(failure.reason)}）。",
                                closeSlotAfter = true,
                            )
                        }
                    },
                    callbackHandler,
                )
            } catch (t: Throwable) {
                mainHandler.removeCallbacks(timeoutRunnable)
                synchronized(lock) { if (pending === current) pending = null }
                current.done = true
                return failCapture("提交专业采集请求失败：${describe(t)}", onError)
            }

            // 等待图像与 CaptureResult（两者都要，缺一不保存）
            val completed = try {
                current.latch.await(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            mainHandler.removeCallbacks(timeoutRunnable)

            if (!completed) {
                failPendingCapture(id, "专业采集超时（${CAPTURE_TIMEOUT_MS} ms）：未同时收到图像与 CaptureResult。", closeSlotAfter = true)
            }
            val failure = synchronized(lock) { current.error } ?: synchronized(lock) { current.result?.let { null } }
            if (failure != null) {
                return failCapture(failure, onError)
            }
            if (synchronized(lock) { current.result } == null) {
                return failCapture("专业采集未收到 CaptureResult（拒绝在没有真实曝光/传感器元数据的情况下保存图像）。", onError)
            }
            // 接管 pending：之后到达的迟到图像会被忽略并关闭
            synchronized(lock) {
                if (pending === current) pending = null
                current.done = true
            }
            try {
                return processCapture(current, format, size, caps, chars, clamped, built, outputRoot, onCaptured, onError)
            } finally {
                closeRawImage(current)
            }
        } finally {
            val leftover = synchronized(lock) {
                val current = pending
                pending = null
                busy = false
                current
            }
            if (leftover != null) {
                leftover.done = true
                if (leftover.error == null) leftover.error = "本次专业采集已取消。"
                closeRawImage(leftover)
                leftover.latch.countDown()
            }
        }
    }

    private fun processCapture(
        pendingCapture: PendingCapture,
        format: ProFormat,
        size: Size,
        caps: Capabilities,
        chars: CameraCharacteristics,
        clamped: ClampedManual,
        built: BuiltRequest,
        outputRoot: File,
        onCaptured: ((ProCaptureResult) -> Unit)?,
        onError: ((String) -> Unit)?,
    ): ProCaptureResult? {
        val totalResult = synchronized(lock) { pendingCapture.result }
        if (totalResult == null) {
            return failCapture("专业采集未收到 CaptureResult，无法保存。", onError)
        }
        val captureId = newCaptureId(format)
        val createdAtUtcMillis = System.currentTimeMillis()
        val imageFileName = imageFileNameForFormat(format.formatName)
        val captureDir = File(outputRoot, captureId)
        if (!captureDir.exists() && !captureDir.mkdirs() && !captureDir.exists()) {
            return failCapture("无法创建专业采集目录：${captureDir.absolutePath}（请检查 App 私有存储空间）。", onError)
        }
        val imageFile = File(captureDir, imageFileName)

        // ---- 1) 写图像本体 ----
        try {
            when (format) {
                ProFormat.YUV -> {
                    val yuv = synchronized(lock) { pendingCapture.yuv }
                        ?: return failCapture("YUV 图像负载缺失，本次采集未保存。", onError)
                    writeYuvPng(imageFile, yuv)
                }
                ProFormat.RAW -> {
                    val raw = synchronized(lock) { pendingCapture.rawImage }
                        ?: return failCapture("RAW 图像负载缺失，本次采集未保存。", onError)
                    writeDng(imageFile, chars, totalResult, raw, captureId)
                }
                ProFormat.JPEG -> {
                    val bytes = synchronized(lock) { pendingCapture.jpegBytes }
                        ?: return failCapture("JPEG 图像负载缺失，本次采集未保存。", onError)
                    FileOutputStream(imageFile).use { out -> out.write(bytes) }
                }
            }
        } catch (t: Throwable) {
            Logx.e(TAG, "write capture image failed", t)
            try {
                if (imageFile.exists()) imageFile.delete()
            } catch (ignored: Throwable) {
                // 删除失败不影响错误上报
            }
            return failCapture("保存专业采集图像失败：${describe(t)}", onError)
        }

        val imageBytes = try {
            imageFile.length()
        } catch (t: Throwable) {
            0L
        }
        if (imageBytes <= 0L) {
            return failCapture("专业采集图像写入后为 0 字节（${imageFile.absolutePath}），已判定采集中止。", onError)
        }

        // ---- 2) 读取真实 CaptureResult 字段（缺失即标记不可用，不填默认值冒充） ----
        val exposureTime: Long? = safeGet { totalResult.get(CaptureResult.SENSOR_EXPOSURE_TIME) }
        val sensitivity: Int? = safeGet { totalResult.get(CaptureResult.SENSOR_SENSITIVITY) }
        val frameDuration: Long? = safeGet { totalResult.get(CaptureResult.SENSOR_FRAME_DURATION) }
        val focusDistance: Float? = safeGet { totalResult.get(CaptureResult.LENS_FOCUS_DISTANCE) }
        val resultTimestamp: Long? = safeGet { totalResult.get(CaptureResult.SENSOR_TIMESTAMP) }
        val afState = safeGet { totalResult.get(CaptureResult.CONTROL_AF_STATE) } ?: -1
        val aeState = safeGet { totalResult.get(CaptureResult.CONTROL_AE_STATE) } ?: -1
        val resultMatched = pendingCapture.resultMatched

        val notes = ArrayList<String>(clamped.notes.size + built.notes.size + 2)
        notes.addAll(clamped.notes)
        notes.addAll(built.notes)
        if (!resultMatched) {
            notes.add("CaptureResult 与本次请求的 request tag 未匹配：元数据可能来自相邻帧，已如实标注。")
        }
        if (clamped.settings.focusMode != FocusMode.MANUAL &&
            afState != CameraAfStateBits.FOCUSED_LOCKED &&
            afState != CameraAfStateBits.PASSIVE_FOCUSED
        ) {
            notes.add(
                "自动对焦在本帧未报 FOCUSED（AF_STATE=${CaptureMath.afStateName(afState)}）：" +
                    "单帧采集时 3A 可能未完全收敛，需要精确对焦请改用 MF 锁焦。"
            )
        }
        if (!caps.timestampSourceKnown) {
            notes.add("相机时间戳来源未上报（SENSOR_INFO_TIMESTAMP_SOURCE 未知），不得假设与 IMU/CLOCK_BOOTTIME 已对齐。")
        }

        val activeArrayWidth = caps.manual.activeArrayWidth
        val activeArrayHeight = caps.manual.activeArrayHeight
        val fullResolution = caps.fullSizeFor(format)?.let { it.width == size.width && it.height == size.height } ?: false
        val record = ProCaptureRecord(
            captureId = captureId,
            createdAtUtcMillis = createdAtUtcMillis,
            cameraId = caps.cameraId,
            lensFacing = caps.lensFacing,
            hardwareLevel = caps.hardwareLevel,
            format = format.formatName,
            width = size.width,
            height = size.height,
            fullResolution = fullResolution,
            sensorActiveArrayWidth = activeArrayWidth,
            sensorActiveArrayHeight = activeArrayHeight,
            timestampSource = caps.timestampSource,
            timestampSourceKnown = caps.timestampSourceKnown,
            imageTimestampNanos = pendingCapture.imageTimestampNanos,
            captureResultTimestampNanos = resultTimestamp ?: 0L,
            captureResultTimestampAvailable = resultTimestamp != null,
            captureResultMatched = resultMatched,
            exposureTimeNanos = exposureTime ?: 0L,
            exposureTimeAvailable = exposureTime != null,
            sensitivityIso = sensitivity ?: 0,
            sensitivityAvailable = sensitivity != null,
            frameDurationNanos = frameDuration ?: 0L,
            frameDurationAvailable = frameDuration != null,
            focusDistanceDiopters = focusDistance ?: 0f,
            focusDistanceAvailable = focusDistance != null,
            focusDistanceMeters = focusDistance?.let { CaptureMath.focusDioptersToMeters(it) },
            afState = afState,
            aeState = aeState,
            applied = built.applied,
            cropRegion = built.cropRegion,
            activeArray = if (activeArrayWidth > 0 && activeArrayHeight > 0) {
                CropRect.ofSize(activeArrayWidth, activeArrayHeight)
            } else {
                null
            },
            streamConfigurations = listOf(
                StreamConfiguration(
                    surface = "ImageReader",
                    format = format.formatName,
                    width = size.width,
                    height = size.height,
                    usage = "单帧静态采集（仅此一个输出 Surface；无预览 Surface、无重复请求）",
                )
            ),
            files = listOf(
                CaptureFile(
                    role = "image",
                    relativePath = "$captureId/$imageFileName",
                    absolutePath = imageFile.absolutePath,
                    bytes = imageBytes,
                    mimeType = mimeTypeForFormat(format.formatName),
                )
            ),
            postProcessing = postProcessingNotes(format),
            notes = notes,
        )

        // ---- 3) sidecar JSON 紧挨着图像保存 ----
        val sidecarFile = File(captureDir, PRO_CAPTURE_SIDECAR_NAME)
        try {
            val json = record.toJson().toJsonString(pretty = true)
            FileOutputStream(sidecarFile).use { out -> out.write(json.toByteArray(Charsets.UTF_8)) }
        } catch (t: Throwable) {
            Logx.e(TAG, "write sidecar failed", t)
            return failCapture(
                "图像已写入但 sidecar JSON 保存失败（${sidecarFile.absolutePath}）：${describe(t)}。本次采集标记为失败。",
                onError,
            )
        }

        val result = ProCaptureResult(record = record, imageFile = imageFile, sidecarFile = sidecarFile)
        synchronized(lock) {
            lastResult = result
            errorMessage = null
            warningMessage = if (notes.isEmpty()) null else notes.joinToString("；")
        }
        capturesSaved.incrementAndGet()
        val callback = onCaptured
        if (callback != null) {
            mainHandler.post { runCatching { callback(result) } }
        }
        return result
    }

    private fun postProcessingNotes(format: ProFormat): List<String> = when (format) {
        ProFormat.YUV -> listOf(
            "YUV_420_888 → RGB：BT.601 limited range（Y 16..235，U/V 以 128 为中心），未做色彩校正/锐化/降噪。",
            "RGB → PNG：Bitmap.compress(PNG) 无损 DEFLATE 编码；“不压缩”指无有损压缩，像素值零损失。",
        )
        ProFormat.RAW -> listOf(
            "RAW_SENSOR → DNG：android.hardware.camera2.DngCreator 直写，未去马赛克、未降噪、未做色彩增强。",
        )
        ProFormat.JPEG -> listOf(
            "JPEG 单帧：由相机设备内编码（JPEG_QUALITY=$JPEG_QUALITY），有损压缩，仅作为对照保存。",
        )
    }

    private fun newCaptureId(format: ProFormat): String {
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        formatter.timeZone = TimeZone.getTimeZone("UTC")
        val tag = when (format) {
            ProFormat.YUV -> "yuv"
            ProFormat.RAW -> "raw"
            ProFormat.JPEG -> "jpeg"
        }
        return formatter.format(Date()) + "_" + tag + "_" + captureSeq.incrementAndGet()
    }

    // ---------------------------------------------------------------------------------------------
    // 图像写盘
    // ---------------------------------------------------------------------------------------------

    /** YUV → 分块转 ARGB → PNG。分块控制内存峰值（全分辨率 12MP 时不一次性分配整帧 IntArray）。 */
    private fun writeYuvPng(file: File, yuv: YuvFrame) {
        val bitmap = Bitmap.createBitmap(yuv.width, yuv.height, Bitmap.Config.ARGB_8888)
        try {
            val strips = PNG_STRIP_ROWS.coerceAtMost(yuv.height).coerceAtLeast(1)
            val strip = IntArray(yuv.width * strips)
            var row = 0
            while (row < yuv.height) {
                val rows = minOf(strips, yuv.height - row)
                val argb = CaptureMath.yuv420ToArgb(
                    yPlane = yuv.y,
                    uPlane = yuv.u,
                    vPlane = yuv.v,
                    width = yuv.width,
                    height = yuv.height,
                    yRowStride = yuv.yRowStride,
                    yPixelStride = yuv.yPixelStride,
                    uRowStride = yuv.uRowStride,
                    uPixelStride = yuv.uPixelStride,
                    vRowStride = yuv.vRowStride,
                    vPixelStride = yuv.vPixelStride,
                    startRow = row,
                    rowCount = rows,
                    out = strip,
                ) ?: throw IOException("YUV 平面数据不完整（行跨距/缓冲区长度不匹配），已拒绝写出伪造图像。")
                bitmap.setPixels(argb, 0, yuv.width, 0, row, yuv.width, rows)
                row += rows
            }
            FileOutputStream(file).use { stream ->
                val out = BufferedOutputStream(stream, 256 * 1024)
                val compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.flush()
                if (!compressed) throw IOException("PNG 编码失败（Bitmap.compress 返回 false）。")
            }
        } finally {
            try {
                bitmap.recycle()
            } catch (t: Throwable) {
                Logx.w(TAG, "bitmap recycle failed", t)
            }
        }
    }

    /** RAW_SENSOR → DNG（DngCreator 直写，元数据来自本次 TotalCaptureResult）。 */
    private fun writeDng(
        file: File,
        chars: CameraCharacteristics,
        totalResult: TotalCaptureResult,
        rawImage: Image,
        captureId: String,
    ) {
        val creator = try {
            DngCreator(chars, totalResult)
        } catch (t: Throwable) {
            throw IOException("创建 DngCreator 失败（相机/元数据不满足 DNG 写入要求）：${describe(t)}")
        }
        try {
            creator.setDescription("SensorLab pro capture " + captureId)
            creator.setOrientation(exifOrientation())
            FileOutputStream(file).use { stream ->
                val out = BufferedOutputStream(stream, 512 * 1024)
                creator.writeImage(out, rawImage)
                out.flush()
            }
        } finally {
            try {
                creator.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "DngCreator close failed", t)
            }
        }
    }

    private fun exifOrientation(): Int = when (computeJpegOrientation()) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    // ---------------------------------------------------------------------------------------------
    // 会话与请求
    // ---------------------------------------------------------------------------------------------

    /** 确保当前 slot 与请求的格式/尺寸一致；不一致时重建会话。返回 null 表示就绪。 */
    private fun ensureSession(format: ProFormat, size: Size): String? {
        val existing = synchronized(lock) { slot }
        if (existing != null && existing.imageFormat == format.imageFormat &&
            existing.size.width == size.width && existing.size.height == size.height
        ) {
            return null
        }
        closeSlot()
        val dev = synchronized(lock) { device } ?: return "相机会话未打开。"
        val handler = synchronized(lock) { cameraHandler } ?: return "相机后台线程未就绪。"
        val reader = try {
            ImageReader.newInstance(size.width, size.height, format.imageFormat, MAX_IMAGES).also { r ->
                r.setOnImageAvailableListener({ imageReader -> onImageAvailable(imageReader) }, handler)
            }
        } catch (t: Throwable) {
            Logx.e(TAG, "ImageReader creation failed", t)
            return "创建 ${format.displayName} ImageReader 失败（${size.width}×${size.height}）：${describe(t)}"
        }
        val latch = CountDownLatch(1)
        val errorRef = AtomicReference<String?>(null)
        val gen = synchronized(lock) { generation }
        try {
            @Suppress("DEPRECATION")
            dev.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        val isCurrent = synchronized(lock) { generation == gen }
                        if (!isCurrent) {
                            try {
                                session.close()
                            } catch (t: Throwable) {
                                Logx.w(TAG, "stale pro capture session close failed", t)
                            }
                            errorRef.compareAndSet(null, "相机会话在配置过程中被关闭。")
                            latch.countDown()
                            return
                        }
                        synchronized(lock) {
                            slot = SessionSlot(session, reader, size, format.imageFormat)
                        }
                        latch.countDown()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        errorRef.compareAndSet(
                            null,
                            "相机会话配置失败：${format.displayName} 输出 ${size.width}×${size.height} 可能不受该设备支持。",
                        )
                        latch.countDown()
                    }
                },
                handler,
            )
        } catch (t: Throwable) {
            try {
                reader.close()
            } catch (closeError: Throwable) {
                Logx.w(TAG, "ImageReader close failed", closeError)
            }
            return "创建 ${format.displayName} 相机会话失败：${describe(t)}"
        }
        val completed = try {
            latch.await(CONFIGURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val configError = errorRef.get()
        if (!completed || configError != null) {
            // 迟到的 onConfigured 可能已写入 slot：只清理属于本次 reader 的 slot
            val created = synchronized(lock) {
                val current = slot
                if (current != null && current.reader === reader) {
                    slot = null
                    current
                } else {
                    null
                }
            }
            if (created != null) {
                closeSlot(created)
            } else {
                try {
                    reader.close()
                } catch (t: Throwable) {
                    Logx.w(TAG, "ImageReader close failed", t)
                }
            }
            return configError ?: "配置 ${format.displayName} 相机会话超时（${CONFIGURE_TIMEOUT_MS} ms）。"
        }
        return null
    }

    private fun closeSlot() {
        val current = synchronized(lock) {
            val s = slot
            slot = null
            s
        }
        if (current != null) closeSlot(current)
    }

    private fun closeSlot(target: SessionSlot) {
        try {
            target.reader.setOnImageAvailableListener(null, null)
        } catch (t: Throwable) {
            Logx.w(TAG, "detach image listener failed", t)
        }
        try {
            target.session.close()
        } catch (t: Throwable) {
            Logx.w(TAG, "pro capture session close failed", t)
        }
        try {
            target.reader.close()
        } catch (t: Throwable) {
            Logx.w(TAG, "pro capture ImageReader close failed", t)
        }
    }

    private fun buildCaptureRequest(
        activeSlot: SessionSlot,
        caps: Capabilities,
        settings: ManualSettings,
        format: ProFormat,
        id: Int,
    ): BuiltRequest {
        val dev = synchronized(lock) { device } ?: throw IllegalStateException("相机会话已关闭")
        val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(activeSlot.reader.surface)
        val notes = ArrayList<String>(4)
        setSafe(builder, CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO, notes, "CONTROL_MODE")
        setSafe(
            builder,
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE,
            notes,
            "CONTROL_CAPTURE_INTENT",
        )

        val manual = caps.manual
        var appliedExposure: Long? = null
        var appliedIso: Int? = null
        var appliedAeLock = false
        var appliedAfLock = false
        var cropRegion: CropRect? = null

        val wantManualExposure = settings.exposureTimeNs != null && manual.manualExposureAvailable
        val wantManualIso = settings.iso != null && manual.manualIsoAvailable
        if (wantManualExposure || wantManualIso) {
            if (setSafe(builder, CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF, notes, "CONTROL_AE_MODE")) {
                if (wantManualExposure) {
                    val value = CaptureMath.clampExposureNanos(settings.exposureTimeNs ?: 0L, manual)
                    if (setSafe(builder, CaptureRequest.SENSOR_EXPOSURE_TIME, value, notes, "SENSOR_EXPOSURE_TIME")) {
                        appliedExposure = value
                    }
                }
                if (wantManualIso) {
                    val value = CaptureMath.clampIso(settings.iso ?: 0, manual)
                    if (setSafe(builder, CaptureRequest.SENSOR_SENSITIVITY, value, notes, "SENSOR_SENSITIVITY")) {
                        appliedIso = value
                    }
                }
            }
        } else if (settings.aeLock) {
            if (manual.aeLockAvailable) {
                appliedAeLock = setSafe(builder, CaptureRequest.CONTROL_AE_LOCK, true, notes, "CONTROL_AE_LOCK")
            }
        }

        // 对焦：MANUAL → AF_MODE_OFF + LENS_FOCUS_DISTANCE；否则按可用模式降级
        val requestedAfMode = when (settings.focusMode) {
            FocusMode.MANUAL -> CameraAfModeBits.OFF
            FocusMode.CONTINUOUS_PICTURE -> CameraAfModeBits.CONTINUOUS_PICTURE
            FocusMode.AUTO -> CameraAfModeBits.AUTO
        }
        val resolvedAfMode = CaptureMath.resolveAfMode(requestedAfMode, manual.afModes, manual.manualFocusAvailable)
        var appliedFocusMode = settings.focusMode
        var appliedFocusDistance: Float? = null
        if (resolvedAfMode != null) {
            if (setSafe(builder, CaptureRequest.CONTROL_AF_MODE, resolvedAfMode, notes, "CONTROL_AF_MODE")) {
                appliedFocusMode = when (resolvedAfMode) {
                    CameraAfModeBits.OFF -> FocusMode.MANUAL
                    CameraAfModeBits.CONTINUOUS_PICTURE -> FocusMode.CONTINUOUS_PICTURE
                    else -> FocusMode.AUTO
                }
                if (resolvedAfMode == CameraAfModeBits.OFF) {
                    val value = CaptureMath.clampFocusDistanceDiopters(
                        settings.focusDistanceDiopters ?: 0f,
                        manual.minimumFocusDistanceDiopters,
                    )
                    if (setSafe(builder, CaptureRequest.LENS_FOCUS_DISTANCE, value, notes, "LENS_FOCUS_DISTANCE")) {
                        appliedFocusDistance = value
                    }
                }
            }
        } else {
            notes.add("该相机没有可设置的 AF 模式，AF 锁定/对焦请求已忽略（相机默认行为）。")
        }
        if (settings.afLock && appliedFocusMode != FocusMode.MANUAL && manual.afLockAvailable) {
            // Camera2 公共 API 没有独立的 AF 锁定键：AF_MODE_AUTO + CONTROL_AF_TRIGGER_START 单次触发后，
            // 镜头在 AF_MODE_AUTO（非连续模式）下保持当前对焦位置，单帧采集内等价于“对焦后锁定”。
            // 真正逐帧可控的锁定请使用 MF 锁焦（AF_MODE_OFF + LENS_FOCUS_DISTANCE）。
            appliedAfLock = setSafe(
                builder,
                CaptureRequest.CONTROL_AF_TRIGGER,
                CameraMetadata.CONTROL_AF_TRIGGER_START,
                notes,
                "CONTROL_AF_TRIGGER",
            )
        }

        // 数码变焦：SCALER_CROP_REGION（基于 activeArray 居中并钳位）
        if (settings.zoom > 1.0001f && manual.zoomAvailable) {
            val activeArray = CropRect.ofSize(manual.activeArrayWidth, manual.activeArrayHeight)
            val zoom = CaptureMath.clampZoom(settings.zoom, manual.maxDigitalZoom)
            val crop = CaptureMath.zoomToCropRegion(zoom, activeArray)
            val rect = Rect(crop.left, crop.top, crop.right, crop.bottom)
            if (setSafe(builder, CaptureRequest.SCALER_CROP_REGION, rect, notes, "SCALER_CROP_REGION")) {
                cropRegion = crop
            }
        }

        if (format == ProFormat.JPEG) {
            setSafe(builder, CaptureRequest.JPEG_QUALITY, JPEG_QUALITY, notes, "JPEG_QUALITY")
            setSafe(builder, CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation(), notes, "JPEG_ORIENTATION")
        }

        builder.setTag(id)
        val applied = AppliedManualSettings(
            exposureTimeNanos = appliedExposure,
            iso = appliedIso,
            focusMode = appliedFocusMode.name,
            focusDistanceDiopters = appliedFocusDistance,
            aeLocked = appliedAeLock,
            afLocked = appliedAfLock,
            zoomRatio = cropRegion?.let {
                CaptureMath.cropRegionToZoom(it, CropRect.ofSize(manual.activeArrayWidth, manual.activeArrayHeight))
            } ?: 1f,
        )
        return BuiltRequest(request = builder.build(), applied = applied, cropRegion = cropRegion, notes = notes)
    }

    private fun <T> setSafe(
        builder: CaptureRequest.Builder,
        key: CaptureRequest.Key<T>,
        value: T,
        notes: MutableList<String>,
        label: String,
    ): Boolean = try {
        builder.set(key, value)
        true
    } catch (t: Throwable) {
        notes.add("$label 被设备拒绝（${describe(t)}），该项已降级。")
        false
    }

    // ---------------------------------------------------------------------------------------------
    // 回调
    // ---------------------------------------------------------------------------------------------

    private fun onImageAvailable(reader: ImageReader) {
        val receiveNanos = SystemClock.elapsedRealtimeNanos()
        val image: Image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            Logx.w(TAG, "pro acquireNextImage failed", t)
            return
        } ?: return
        var keepOpen = false
        try {
            val current = synchronized(lock) { pending }
            if (current == null || current.done) return
            val imageFormat = synchronized(lock) { slot?.imageFormat } ?: -1
            val timestamp = try {
                image.timestamp
            } catch (t: Throwable) {
                0L
            }
            val width = try {
                image.width
            } catch (t: Throwable) {
                0
            }
            val height = try {
                image.height
            } catch (t: Throwable) {
                0
            }
            when (imageFormat) {
                ImageFormat.RAW_SENSOR -> {
                    synchronized(lock) {
                        if (pending !== current || current.done || current.rawImage != null) return
                        current.rawImage = image
                        keepOpen = true
                        current.imageTimestampNanos = timestamp
                        current.receiveNanos = receiveNanos
                        current.imageWidth = width
                        current.imageHeight = height
                    }
                }
                ImageFormat.JPEG -> {
                    val bytes = readPlaneBytes(safePlaneBuffer(image, 0))
                    if (bytes == null || bytes.isEmpty()) {
                        failPendingCapture(current.id, "JPEG 图像数据为空（0 字节），本次采集失败。")
                        return
                    }
                    synchronized(lock) {
                        if (pending !== current || current.done) return
                        current.jpegBytes = bytes
                        current.imageTimestampNanos = timestamp
                        current.receiveNanos = receiveNanos
                        current.imageWidth = width
                        current.imageHeight = height
                    }
                }
                else -> {
                    val planes = try {
                        image.planes
                    } catch (t: Throwable) {
                        null
                    }
                    if (planes == null || planes.size < 3) {
                        failPendingCapture(current.id, "YUV_420_888 图像平面数量异常（${planes?.size ?: 0} < 3）。")
                        return
                    }
                    val yPlane = planes[0]
                    val uPlane = planes[1]
                    val vPlane = planes[2]
                    val yBytes = readPlaneBytes(yPlane.buffer)
                    val uBytes = readPlaneBytes(uPlane.buffer)
                    val vBytes = readPlaneBytes(vPlane.buffer)
                    if (yBytes == null || uBytes == null || vBytes == null) {
                        failPendingCapture(current.id, "YUV_420_888 平面数据为空，无法转换 YUV→RGB。")
                        return
                    }
                    val yuv = YuvFrame(
                        width = width,
                        height = height,
                        y = yBytes,
                        u = uBytes,
                        v = vBytes,
                        yRowStride = yPlane.rowStride,
                        yPixelStride = yPlane.pixelStride,
                        uRowStride = uPlane.rowStride,
                        uPixelStride = uPlane.pixelStride,
                        vRowStride = vPlane.rowStride,
                        vPixelStride = vPlane.pixelStride,
                    )
                    if (yuv.width <= 0 || yuv.height <= 0) {
                        failPendingCapture(current.id, "YUV 图像尺寸无效（${yuv.width}×${yuv.height}）。")
                        return
                    }
                    synchronized(lock) {
                        if (pending !== current || current.done) return
                        current.yuv = yuv
                        current.imageTimestampNanos = timestamp
                        current.receiveNanos = receiveNanos
                        current.imageWidth = width
                        current.imageHeight = height
                    }
                }
            }
            maybeCountDown(current)
        } catch (t: Throwable) {
            Logx.w(TAG, "onImageAvailable failed", t)
            val id = synchronized(lock) { pending?.id }
            if (id != null) failPendingCapture(id, "读取相机图像失败：${describe(t)}")
        } finally {
            if (!keepOpen) {
                try {
                    image.close()
                } catch (t: Throwable) {
                    Logx.w(TAG, "pro Image close failed", t)
                }
            }
        }
    }

    private fun safePlaneBuffer(image: Image, index: Int): ByteBuffer? = try {
        image.planes?.getOrNull(index)?.buffer
    } catch (t: Throwable) {
        null
    }

    private fun readPlaneBytes(buffer: ByteBuffer?): ByteArray? {
        if (buffer == null) return null
        return try {
            buffer.rewind()
            val length = buffer.remaining()
            if (length <= 0) return null
            val bytes = ByteArray(length)
            buffer.get(bytes)
            bytes
        } catch (t: Throwable) {
            null
        }
    }

    private fun handleCaptureResult(id: Int, result: TotalCaptureResult) {
        val current = synchronized(lock) { pending?.takeIf { it.id == id && !it.done } } ?: return
        current.result = result
        current.resultMatched = try {
            result.request?.tag == id
        } catch (t: Throwable) {
            false
        }
        maybeCountDown(current)
    }

    /** 图像与 CaptureResult 都到齐才放行等待线程；否则继续等待（超时由 timeoutRunnable 兜底）。 */
    private fun maybeCountDown(current: PendingCapture) {
        val ready = synchronized(lock) {
            if (pending !== current || current.done) {
                false
            } else {
                current.result != null &&
                    (current.rawImage != null || current.yuv != null || current.jpegBytes != null)
            }
        }
        if (ready) current.latch.countDown()
    }

    private fun onCaptureTimeout(id: Int) {
        failPendingCapture(
            id,
            "专业采集超时（${CAPTURE_TIMEOUT_MS} ms）：未在限定时间内同时收到图像与 CaptureResult。",
            closeSlotAfter = true,
        )
    }

    private fun failPendingCapture(id: Int, message: String, closeSlotAfter: Boolean = false) {
        val current = synchronized(lock) {
            val p = pending
            if (p == null || p.id != id || p.done) {
                null
            } else {
                pending = null
                p.done = true
                p.error = message
                p
            }
        } ?: return
        closeRawImage(current)
        synchronized(lock) { errorMessage = message }
        current.latch.countDown()
        if (closeSlotAfter) closeSlot()
    }

    private fun closeRawImage(current: PendingCapture) {
        val image = synchronized(lock) {
            val img = current.rawImage
            current.rawImage = null
            img
        }
        if (image != null) {
            try {
                image.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "RAW Image close failed", t)
            }
        }
    }

    private fun postError(onError: ((String) -> Unit)?, message: String) {
        if (onError == null) return
        mainHandler.post { runCatching { onError(message) } }
    }

    private fun failCapture(
        message: String,
        onError: ((String) -> Unit)?,
        countFailure: Boolean = true,
    ): ProCaptureResult? {
        synchronized(lock) { errorMessage = message }
        if (countFailure) capturesFailed.incrementAndGet()
        postError(onError, message)
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // 方向 / 工具
    // ---------------------------------------------------------------------------------------------

    private fun computeJpegOrientation(): Int = try {
        val rotation = displayRotationDegrees()
        val sensor = ((sensorOrientationDeg % 360) + 360) % 360
        val oriented = if (lensFacing == "front") {
            (sensor + rotation) % 360
        } else {
            (sensor - rotation + 360) % 360
        }
        ((oriented % 360) + 360) % 360
    } catch (t: Throwable) {
        0
    }

    private fun displayRotationDegrees(): Int = try {
        val displayManager =
            context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
        @Suppress("DEPRECATION")
        val display = displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        when (display?.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
    } catch (t: Throwable) {
        0
    }

    private fun captureFailureHint(reason: Int): String = when (reason) {
        CaptureFailure.REASON_ERROR -> "，传感器/管线错误"
        CaptureFailure.REASON_FLUSHED -> "，请求队列被冲刷"
        else -> ""
    }

    private fun describe(t: Throwable): String =
        t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")

    private fun formatFloat(value: Float): String =
        if (!value.isFinite()) "NaN" else String.format(Locale.US, "%.3f", value)
}
