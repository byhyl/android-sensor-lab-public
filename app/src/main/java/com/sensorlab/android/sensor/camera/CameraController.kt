package com.sensorlab.android.sensor.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.CameraFrameRecord
import com.sensorlab.android.core.util.Logx
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Camera2 preview + still capture controller (owner: Vision module).
 *
 * Timestamp integrity:
 *  - The saved frame timestamp must be the real Image.getTimestamp() (SENSOR_TIMESTAMP) and its
 *    SENSOR_INFO_TIMESTAMP_SOURCE must be recorded with the frame.
 *  - CaptureResult (exposure / ISO / frame duration) must be matched to the image through a
 *    serialised request pipeline, never guessed.
 *
 * Threading contract:
 *  - [openForPreview] / [openForCapture] block until the session is configured (up to 6 s) when
 *    called from a background thread; on the main thread they only start the request and return
 *    null immediately (the final state is visible through [snapshot]).
 *  - [captureJpeg] / [startPeriodicCapture] / [stopPeriodicCapture] / [close] never block on the
 *    camera and are safe on any thread.
 *  - All frame and error callbacks are delivered on the main thread; heavy file IO happens on an
 *    internal single thread executor, never inside a Camera2 callback.
 */
class CameraController(private val context: Context) {

    data class PreviewState(
        val cameraId: String?,
        val opened: Boolean,
        val previewWidth: Int,
        val previewHeight: Int,
        val previewFormat: String,
        val fps: Double?,
        val timestampSource: String,
        val timestampSourceKnown: Boolean,
        val errorMessage: String?,
        val framesDelivered: Long,
        val stillsSaved: Long,
        val lastStillPath: String?,
    )

    companion object {
        private const val TAG = "CameraController"

        /** Relative directory (inside a session root) that holds captured JPEGs. */
        const val IMAGES_REL_DIR = "camera/images"

        const val DEFAULT_STILL_WIDTH = 1280
        const val DEFAULT_STILL_HEIGHT = 720

        private const val STILL_TIMEOUT_MS = 6_000L
        private const val STILL_RESULT_GRACE_MS = 2_000L
        private const val OPEN_TIMEOUT_MS = 6_000L
        private const val OPEN_RETRIES = 2
        private const val RETRY_DELAY_MS = 300L
        private const val PERIOD_WARN_MS = 150L
        private const val FORMAT_JPEG_NAME = "JPEG"
        private val JPEG_QUALITY_VALUE: Byte = 95
    }

    private val lock = Any()

    /** Serialises open/configure requests so two rapid lens switches cannot race the CameraService. */
    private val openLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var manager: CameraManager? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var ioExecutor: ExecutorService? = null

    private var generation = 0

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var cameraId: String? = null
    private var lensFacing = "unknown"
    private var hardwareLevel = "UNKNOWN"
    private var timestampSource = "UNKNOWN"
    private var timestampSourceKnown = false
    private var sensorOrientation = 0
    private var previewWidth = 0
    private var previewHeight = 0
    private var stillWidth = 0
    private var stillHeight = 0
    private var opened = false
    private var previewRunning = false
    private var errorMessage: String? = null
    private var warningMessage: String? = null

    private val previewFrameCount = AtomicLong(0)
    private val previewFrameTimestamps = LongArray(60)
    private var previewTimestampCount = 0
    private var previewTimestampIndex = 0
    private var fpsValue: Double? = null

    private val stillSubmitCount = AtomicInteger(0)
    private val stillsSaved = AtomicLong(0)
    private val stillsCaptured = AtomicLong(0)
    private var lastStillPath: String? = null
    private var pendingStill: PendingStill? = null

    private var periodicActive = false
    private var periodicPeriodMs = 1_000L
    private var periodicImagesDir: File? = null

    /** 录制固定相机参数的实际执行计划；null = 全部自动。只在 writer 提交请求时读取。 */
    @Volatile
    private var periodicManualPlan: CameraManualPlan? = null
    private var periodicRelPrefix = IMAGES_REL_DIR
    private var periodicOnFrame: ((CameraFrameRecord) -> Unit)? = null
    private var periodicOnError: ((String) -> Unit)? = null

    private class StillTarget(
        val device: CameraDevice,
        val session: CameraCaptureSession,
        val reader: ImageReader,
    )

    private enum class StillReject { NONE, NOT_OPEN, NO_JPEG, BUSY }

    private class Resources(
        val session: CameraCaptureSession?,
        val reader: ImageReader?,
        val device: CameraDevice?,
    )

    /**
     * One in-flight still capture. Only one may exist at a time, which makes the
     * requestId -> CaptureResult mapping unambiguous. The image timestamp is the real
     * Image.getTimestamp(); the CaptureResult is attached when onCaptureCompleted fires.
     */
    private class PendingStill(
        val id: Int,
        val imagesDir: File?,
        val relPrefix: String,
        val minAcceptableImageTimestampNanos: Long,
        val onFrame: (CameraFrameRecord) -> Unit,
        val onError: (String) -> Unit,
    ) {
        var result: TotalCaptureResult? = null
        var resultMatched = false
        var imageBytes: ByteArray? = null
        var imageTimestampNanos = 0L
        var imageWidth = 0
        var imageHeight = 0
        var receiveNanos = 0L
        var finished = false
        var timeoutRunnable: Runnable? = null
        var graceRunnable: Runnable? = null
    }

    // ---------------------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------------------

    /** Camera IDs currently exposed by CameraManager (never hardcoded). */
    fun availableCameras(): List<String> = CameraCatalog.cameraIds(context)

    /**
     * Opens [cameraId] and binds preview to [surface].
     *
     * @return null when the request was accepted/configured, otherwise a Chinese error string.
     *         On the main thread the method only starts the asynchronous open and returns null;
     *         the outcome is then reported by [snapshot] (opened / errorMessage).
     */
    fun openForPreview(cameraId: String, surface: Surface, width: Int, height: Int): String? =
        openForPreview(cameraId, surface, width, height, DEFAULT_STILL_WIDTH, DEFAULT_STILL_HEIGHT)

    /** Same as [openForPreview] but explicitly selects the preferred JPEG still size. */
    fun openForPreview(
        cameraId: String,
        surface: Surface,
        width: Int,
        height: Int,
        stillWidth: Int,
        stillHeight: Int,
    ): String? = openInternal(cameraId, surface, width, height, stillWidth, stillHeight)

    /**
     * Opens [cameraId] without a preview surface, used by the session recorder. Only the JPEG
     * ImageReader is configured; periodic/single still captures then run on this session.
     */
    fun openForCapture(
        cameraId: String,
        preferredWidth: Int = DEFAULT_STILL_WIDTH,
        preferredHeight: Int = DEFAULT_STILL_HEIGHT,
    ): String? = openInternal(cameraId, null, 0, 0, preferredWidth, preferredHeight)

    /** Releases every camera resource: session, ImageReader, CameraDevice, HandlerThread, executor. */
    fun close(): Unit {
        stopPeriodicCapture()
        invalidateGeneration()
        failPending("相机已关闭，本帧采集被取消。")
        val resources = detachResources()
        releaseResources(resources)
        val thread = synchronized(lock) {
            val t = cameraThread
            cameraThread = null
            cameraHandler = null
            t
        }
        try {
            thread?.quitSafely()
        } catch (t: Throwable) {
            Logx.w(TAG, "camera thread quit failed", t)
        }
        val executor = synchronized(lock) {
            val e = ioExecutor
            ioExecutor = null
            e
        }
        try {
            executor?.shutdown()
        } catch (t: Throwable) {
            Logx.w(TAG, "io executor shutdown failed", t)
        }
        synchronized(lock) {
            opened = false
            previewRunning = false
            previewSurface = null
            previewWidth = 0
            previewHeight = 0
            fpsValue = null
            previewFrameCount.set(0)
            previewTimestampCount = 0
            previewTimestampIndex = 0
        }
    }

    /** Live runtime state; every field is measured, never estimated. */
    fun snapshot(): PreviewState = synchronized(lock) {
        PreviewState(
            cameraId = cameraId,
            opened = opened && session != null,
            previewWidth = previewWidth,
            previewHeight = previewHeight,
            previewFormat = if (previewWidth > 0 && previewHeight > 0) "PRIVATE(SurfaceView)" else "NONE(仅采集会话)",
            fps = fpsValue,
            timestampSource = timestampSource,
            timestampSourceKnown = timestampSourceKnown,
            errorMessage = errorMessage,
            framesDelivered = previewFrameCount.get(),
            stillsSaved = stillsSaved.get(),
            lastStillPath = lastStillPath,
        )
    }

    /**
     * Captures one JPEG. When [targetDir] is not null the image is persisted under
     * targetDir/camera/images/frame_<imageTimestamp>.jpg and reported through [onFrame];
     * otherwise it is only counted.
     *
     * The saved timestamp is the real sensor timestamp of the image, never the file save time.
     * The returned record is meant to be re-stamped with the session sequence number by the
     * recorder (CameraRecordingSource).
     */
    fun captureJpeg(
        targetDir: File?,
        onFrame: (CameraFrameRecord) -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        val imagesDir: File? = if (targetDir == null) null else File(targetDir, IMAGES_REL_DIR)
        return requestStill(imagesDir, IMAGES_REL_DIR, onFrame, onError, reportBusyAsError = true)
    }

    /**
     * Captures one JPEG into an explicit directory. [relPrefix] is prepended to the record's
     * fileRelPath (e.g. "photos" for the standalone Vision Lab photo directory).
     */
    fun captureJpegTo(
        imagesDir: File,
        relPrefix: String,
        onFrame: (CameraFrameRecord) -> Unit,
        onError: (String) -> Unit,
    ): Boolean = requestStill(imagesDir, relPrefix, onFrame, onError, reportBusyAsError = true)

    /**
     * Periodic JPEG capture at [periodMs], used by the multi sensor recorder.
     *
     * Requests are serialised: the next capture is only submitted after the previous frame has
     * been fully received, so a slow device can never accumulate a request backlog. The actual
     * period is "capture duration + periodMs" and is measured from real image timestamps.
     */
    fun startPeriodicCapture(
        targetDir: File,
        periodMs: Long,
        onFrame: (CameraFrameRecord) -> Unit,
        onError: (String) -> Unit,
        manual: CameraManualRequest? = null,
    ): Boolean {
        if (!Permissions.hasCamera(context)) {
            onError("缺少 CAMERA 权限：无法启动周期图像采集。")
            return false
        }
        val (isOpen, hasJpeg) = synchronized(lock) { (opened && session != null) to (jpegReader != null) }
        if (!isOpen) {
            onError("相机会话未打开，无法启动周期采集。")
            return false
        }
        if (!hasJpeg) {
            onError("当前相机不支持 JPEG 输出，无法周期采集图像。")
            return false
        }
        if (periodMs <= 0L) {
            onError("采集周期必须大于 0 ms。")
            return false
        }
        stopPeriodicCapture()
        val imagesDir = File(targetDir, IMAGES_REL_DIR)
        // 手动参数按“运行时能力 + 纯函数计划”决定：不支持就不写对应键，绝不因手动请求失败而中断录制。
        val activeCameraId = synchronized(lock) { cameraId }
        val capabilities = activeCameraId?.let { CameraCatalog.manualCapabilities(context, it) }
        val awbSupported = activeCameraId?.let { CameraCatalog.awbLockSupported(context, it) }
        val manualPlan = CameraManualPlanner.plan(manual, capabilities, awbSupported)
        synchronized(lock) {
            periodicActive = true
            periodicPeriodMs = periodMs
            periodicImagesDir = imagesDir
            periodicRelPrefix = IMAGES_REL_DIR
            periodicOnFrame = onFrame
            periodicOnError = onError
            periodicManualPlan = manualPlan.takeIf { it.hasAnyApplied }
            if (periodMs < PERIOD_WARN_MS) {
                warningMessage =
                    "周期 ${periodMs} ms 小于 ${PERIOD_WARN_MS} ms：超出多数设备单帧 JPEG 能力，实际周期会更长。"
            }
        }
        mainHandler.removeCallbacks(periodicTick)
        mainHandler.post(periodicTick)
        return true
    }

    fun stopPeriodicCapture(): Unit {
        synchronized(lock) {
            periodicActive = false
            periodicOnFrame = null
            periodicOnError = null
            periodicImagesDir = null
            periodicManualPlan = null
        }
        mainHandler.removeCallbacks(periodicTick)
    }

    /** The JPEG stream size that was actually selected, or null when the camera has no JPEG output. */
    fun stillCaptureSize(): android.util.Size? = synchronized(lock) {
        if (stillWidth > 0 && stillHeight > 0) android.util.Size(stillWidth, stillHeight) else null
    }

    fun currentCameraId(): String? = synchronized(lock) { cameraId }

    /** 当前/指定相机的录制手动能力（供配置页显示范围）；读取失败返回 null。 */
    fun queryManualCapabilities(cameraIdArg: String? = currentCameraId()): ManualCapabilities? =
        cameraIdArg?.let { CameraCatalog.manualCapabilities(context, it) }

    /** CONTROL_AWB_LOCK_AVAILABLE；null = 未上报/读取失败（未知）。 */
    fun queryAwbLockSupported(cameraIdArg: String? = currentCameraId()): Boolean? =
        cameraIdArg?.let { CameraCatalog.awbLockSupported(context, it) }

    /** 当前周期采集实际生效的手动计划；null = 全部自动 / 不支持。 */
    fun activeManualPlan(): CameraManualPlan? = periodicManualPlan

    fun isOpen(): Boolean = synchronized(lock) { opened && session != null }

    fun lastError(): String? = synchronized(lock) { errorMessage }

    fun warning(): String? = synchronized(lock) { warningMessage }

    fun clearError(): Unit = synchronized(lock) { errorMessage = null }

    /** Total still frames that produced a valid image (saved or counted). */
    fun capturedStills(): Long = stillsCaptured.get()


    // ---------------------------------------------------------------------------------------------
    // Open / configure pipeline
    // ---------------------------------------------------------------------------------------------

    private fun precheck(): String? {
        if (!Permissions.hasCamera(context)) {
            return "缺少 CAMERA 权限：无法打开相机。请先在本页授予相机权限。"
        }
        val mgr = try {
            context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        } catch (t: Throwable) {
            Logx.w(TAG, "CameraManager unavailable", t)
            null
        } ?: return "系统未提供 CameraManager：设备可能没有相机。"
        manager = mgr
        return null
    }

    private fun ensureThreads(): String? {
        synchronized(lock) {
            if (cameraHandler == null || cameraThread?.isAlive != true) {
                val thread = HandlerThread("sensorlab-camera", android.os.Process.THREAD_PRIORITY_DISPLAY)
                thread.start()
                val looper = thread.looper
                if (looper == null) {
                    thread.quitSafely()
                    return "相机后台线程启动失败。"
                }
                cameraThread = thread
                cameraHandler = Handler(looper)
            }
            if (ioExecutor == null) {
                ioExecutor = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "sensorlab-camera-io").apply { isDaemon = true }
                }
            }
        }
        return null
    }

    private fun invalidateGeneration(): Int = synchronized(lock) { ++generation }

    private fun isCurrentGeneration(gen: Int): Boolean = synchronized(lock) { generation == gen }

    private fun detachResources(): Resources = synchronized(lock) {
        val resources = Resources(session, jpegReader, device)
        session = null
        jpegReader = null
        device = null
        opened = false
        previewRunning = false
        resources
    }

    private fun releaseResources(resources: Resources) {
        resources.session?.let { s ->
            try {
                s.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "capture session close failed", t)
            }
        }
        resources.reader?.let { r ->
            try {
                r.setOnImageAvailableListener(null, null)
            } catch (t: Throwable) {
                Logx.w(TAG, "ImageReader listener detach failed", t)
            }
            try {
                r.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "ImageReader close failed", t)
            }
        }
        resources.device?.let { d ->
            try {
                d.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "CameraDevice close failed", t)
            }
        }
    }

    @SuppressLint("MissingPermission") // CAMERA permission is verified by precheck() first.
    private fun openInternal(
        cameraIdArg: String,
        surface: Surface?,
        requestedPreviewWidth: Int,
        requestedPreviewHeight: Int,
        requestedStillWidth: Int,
        requestedStillHeight: Int,
    ): String? {
        synchronized(openLock) {
        precheck()?.let { return it }
        val mgr = manager ?: return "系统未提供 CameraManager。"
        if (surface != null && !surface.isValid) {
            return "预览 Surface 无效（已销毁），无法打开预览。"
        }
        val knownIds = CameraCatalog.cameraIds(context)
        if (knownIds.isNotEmpty() && cameraIdArg !in knownIds) {
            return "相机 ${cameraIdArg} 不存在（当前可用：${knownIds.joinToString(", ")}）。"
        }
        val characteristics: CameraCharacteristics = try {
            mgr.getCameraCharacteristics(cameraIdArg)
        } catch (t: Throwable) {
            return "读取相机 ${cameraIdArg} 特性失败：${describeThrowable(t)}"
        }
        val streamMap = try {
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        } catch (t: Throwable) {
            null
        }
        val jpegSizes: List<android.util.Size> = try {
            streamMap?.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        val stillSize = CameraCatalog.nearestSize(jpegSizes, requestedStillWidth, requestedStillHeight)
        if (stillSize == null && surface == null) {
            return "相机 ${cameraIdArg} 不支持 JPEG 输出（无 JPEG 输出尺寸），无法建立图像采集会话。"
        }
        val facing = try {
            characteristics.get(CameraCharacteristics.LENS_FACING)
        } catch (t: Throwable) {
            null
        } ?: -1
        val level = try {
            characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        } catch (t: Throwable) {
            null
        } ?: -1
        val tsInfo = CameraCatalog.timestampSourceOf(characteristics)
        val orientation = try {
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
        } catch (t: Throwable) {
            null
        } ?: 0

        ensureThreads()?.let { return it }
        invalidateGeneration()
        failPending("相机重新打开，上一帧采集被取消。")
        releaseResources(detachResources())
        synchronized(lock) {
            cameraId = cameraIdArg
            lensFacing = CameraCatalog.lensFacingName(facing)
            hardwareLevel = CameraCatalog.hardwareLevelName(level)
            timestampSource = tsInfo.name
            timestampSourceKnown = tsInfo.known
            sensorOrientation = orientation
            previewSurface = surface
            previewWidth = if (surface != null) requestedPreviewWidth else 0
            previewHeight = if (surface != null) requestedPreviewHeight else 0
            stillWidth = stillSize?.width ?: 0
            stillHeight = stillSize?.height ?: 0
            opened = false
            previewRunning = false
            errorMessage = null
            warningMessage = null
            previewFrameCount.set(0)
            previewTimestampCount = 0
            previewTimestampIndex = 0
            fpsValue = null
        }
        if (stillSize != null) {
            val handler = synchronized(lock) { cameraHandler }
            if (handler == null) {
                resetAfterOpenFailure()
                return "相机后台线程未就绪，无法创建 JPEG ImageReader。"
            }
            var readerError: String? = null
            val reader = try {
                ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2).also { r ->
                    r.setOnImageAvailableListener({ imageReader -> onJpegImageAvailable(imageReader) }, handler)
                }
            } catch (t: Throwable) {
                readerError = describeThrowable(t)
                Logx.w(TAG, "JPEG ImageReader creation failed", t)
                null
            }
            if (reader == null) {
                synchronized(lock) {
                    stillWidth = 0
                    stillHeight = 0
                }
                if (surface == null) {
                    resetAfterOpenFailure()
                    return "创建 JPEG ImageReader 失败：${readerError ?: "未知错误"}"
                }
                synchronized(lock) {
                    warningMessage = "创建 JPEG ImageReader 失败，本次仅预览、无法采集静态图像：${readerError ?: "未知错误"}"
                }
            } else {
                synchronized(lock) { jpegReader = reader }
            }
        }

        val handler = synchronized(lock) { cameraHandler } ?: return "相机后台线程未就绪。"
        val blocking = Looper.myLooper() != Looper.getMainLooper()
        var lastError: String? = null
        for (attempt in 0 until OPEN_RETRIES) {
            if (attempt > 0) {
                try {
                    Thread.sleep(RETRY_DELAY_MS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return "打开相机被中断。"
                }
            }
            val gen = invalidateGeneration()
            val latch = CountDownLatch(1)
            val errorRef = AtomicReference<String?>(null)
            val callback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isCurrentGeneration(gen)) {
                        try {
                            camera.close()
                        } catch (t: Throwable) {
                            Logx.w(TAG, "stale CameraDevice close failed", t)
                        }
                        errorRef.compareAndSet(null, "相机打开过程中被关闭（会话已切换或已释放）。")
                        latch.countDown()
                        return
                    }
                    synchronized(lock) { device = camera }
                    configureSession(camera, surface, gen, errorRef, latch)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    try {
                        camera.close()
                    } catch (t: Throwable) {
                        Logx.w(TAG, "disconnected CameraDevice close failed", t)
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
                        Logx.w(TAG, "errored CameraDevice close failed", t)
                    }
                    val message = "打开相机失败（onError code=$error${cameraErrorHint(error)}）。"
                    synchronized(lock) { errorMessage = message }
                    errorRef.compareAndSet(null, message)
                    latch.countDown()
                }

                override fun onClosed(camera: CameraDevice) {
                    // Nothing to release here: the device field is cleared by detachResources().
                }
            }
            try {
                mgr.openCamera(cameraIdArg, callback, handler)
            } catch (se: SecurityException) {
                resetAfterOpenFailure()
                return "缺少 CAMERA 权限（SecurityException）：${se.message ?: "请先授予相机权限。"}"
            } catch (ae: CameraAccessException) {
                lastError = cameraAccessMessage(ae, cameraIdArg)
                resetAfterOpenFailure()
                if (!isRetryableOpenError(lastError) || attempt == OPEN_RETRIES - 1) return lastError
                continue
            } catch (t: Throwable) {
                resetAfterOpenFailure()
                return "打开相机失败：${describeThrowable(t)}"
            }
            if (!blocking) return null
            val completed = try {
                latch.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            val asyncError = errorRef.get()
            if (completed && asyncError == null) return null
            lastError = asyncError ?: "打开/配置相机超时（${OPEN_TIMEOUT_MS} ms），相机可能被其他应用占用。"
            invalidateGeneration()
            releaseResources(detachResources())
            if (!isRetryableOpenError(lastError) || attempt == OPEN_RETRIES - 1) return lastError
        }
        return lastError ?: "打开相机失败（未知原因）。"
        }
    }

    private fun configureSession(
        camera: CameraDevice,
        surface: Surface?,
        gen: Int,
        errorRef: AtomicReference<String?>,
        latch: CountDownLatch,
    ) {
        val handler = synchronized(lock) { cameraHandler }
        if (handler == null) {
            errorRef.compareAndSet(null, "相机后台线程未就绪。")
            latch.countDown()
            return
        }
        val surfaces = ArrayList<Surface>(2)
        surface?.let { surfaces.add(it) }
        synchronized(lock) { jpegReader }?.let { surfaces.add(it.surface) }
        if (surfaces.isEmpty()) {
            errorRef.compareAndSet(null, "没有可用的相机输出 Surface。")
            latch.countDown()
            return
        }
        try {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(captureSession: CameraCaptureSession) {
                    if (!isCurrentGeneration(gen)) {
                        try {
                            captureSession.close()
                        } catch (t: Throwable) {
                            Logx.w(TAG, "stale capture session close failed", t)
                        }
                        latch.countDown()
                        return
                    }
                    synchronized(lock) { session = captureSession }
                    val previewError = if (surface != null) startPreviewRepeating(captureSession, surface, camera) else null
                    if (previewError != null) {
                        synchronized(lock) {
                            opened = false
                            errorMessage = previewError
                        }
                        errorRef.compareAndSet(null, previewError)
                    } else {
                        synchronized(lock) { opened = true }
                    }
                    latch.countDown()
                }

                override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                    val message = "相机会话配置失败（onConfigureFailed）：输出尺寸可能不受支持。"
                    synchronized(lock) {
                        opened = false
                        errorMessage = message
                    }
                    errorRef.compareAndSet(null, message)
                    latch.countDown()
                }
            }, handler)
        } catch (t: Throwable) {
            val message = "创建相机会话失败：${describeThrowable(t)}"
            synchronized(lock) {
                opened = false
                errorMessage = message
            }
            errorRef.compareAndSet(null, message)
            latch.countDown()
        }
    }

    private fun startPreviewRepeating(
        captureSession: CameraCaptureSession,
        surface: Surface,
        camera: CameraDevice,
    ): String? {
        val handler = synchronized(lock) { cameraHandler } ?: return "相机后台线程未就绪。"
        return try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            try {
                builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            } catch (t: Throwable) {
                Logx.w(TAG, "CONTROL_MODE not accepted", t)
            }
            val request = builder.build()
            captureSession.setRepeatingRequest(request, previewCaptureCallback, handler)
            synchronized(lock) {
                previewRunning = true
                previewFrameCount.set(0)
                previewTimestampCount = 0
                previewTimestampIndex = 0
                fpsValue = null
            }
            null
        } catch (t: Throwable) {
            "启动预览请求失败：${describeThrowable(t)}"
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long,
        ) {
            recordPreviewFrame(timestamp)
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            // Transient preview failures (3A / pipeline) must not abort the session; still
            // captures report their own failures. Only logged for diagnosis.
            Logx.w(TAG, "preview capture failed: reason=${failure.reason} frame=${failure.frameNumber}")
        }
    }

    private fun recordPreviewFrame(timestampNanos: Long) {
        synchronized(lock) {
            previewFrameCount.incrementAndGet()
            previewFrameTimestamps[previewTimestampIndex] = timestampNanos
            previewTimestampIndex = (previewTimestampIndex + 1) % previewFrameTimestamps.size
            if (previewTimestampCount < previewFrameTimestamps.size) previewTimestampCount++
            if (previewTimestampCount >= 5) {
                val oldest = if (previewTimestampCount < previewFrameTimestamps.size) 0 else previewTimestampIndex
                val first = previewFrameTimestamps[oldest]
                val last = timestampNanos
                if (last > first) {
                    fpsValue = (previewTimestampCount - 1) * 1_000_000_000.0 / (last - first)
                }
            }
        }
    }


    // ---------------------------------------------------------------------------------------------
    // Still capture pipeline (serialised: at most one request in flight)
    // ---------------------------------------------------------------------------------------------

    /**
     * 把纯函数计划写进 CaptureRequest。每个键单独 try/catch：
     * 个别 OEM 相机可能声明能力却拒绝某个键，此时只记录并继续，不影响本帧录制。
     */
    private fun applyManualPlan(builder: CaptureRequest.Builder, plan: CameraManualPlan) {
        fun setSafe(key: CaptureRequest.Key<*>?, value: Any?, name: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                Logx.w(TAG, "manual camera key $name rejected: " + (t.message ?: t.javaClass.simpleName))
            }
        }
        if (plan.controlAeModeOff) {
            setSafe(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF, "CONTROL_AE_MODE") {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            }
        }
        plan.exposureTimeNs?.let { value ->
            setSafe(CaptureRequest.SENSOR_EXPOSURE_TIME, value, "SENSOR_EXPOSURE_TIME") {
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, value)
            }
        }
        plan.iso?.let { value ->
            setSafe(CaptureRequest.SENSOR_SENSITIVITY, value, "SENSOR_SENSITIVITY") {
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, value)
            }
        }
        if (plan.aeLock) {
            setSafe(CaptureRequest.CONTROL_AE_LOCK, true, "CONTROL_AE_LOCK") {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            }
        }
        if (plan.controlAfModeOff) {
            setSafe(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF, "CONTROL_AF_MODE") {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            }
        }
        plan.focusDistanceDiopters?.let { value ->
            setSafe(CaptureRequest.LENS_FOCUS_DISTANCE, value, "LENS_FOCUS_DISTANCE") {
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, value)
            }
        }
        if (plan.awbLock) {
            setSafe(CaptureRequest.CONTROL_AWB_LOCK, true, "CONTROL_AWB_LOCK") {
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
        }
    }

    private fun requestStill(
        imagesDir: File?,
        relPrefix: String,
        onFrame: (CameraFrameRecord) -> Unit,
        onError: (String) -> Unit,
        reportBusyAsError: Boolean,
    ): Boolean {
        if (!Permissions.hasCamera(context)) {
            onError("缺少 CAMERA 权限：无法采集静态图像。")
            return false
        }
        var target: StillTarget? = null
        var reject = StillReject.NONE
        synchronized(lock) {
            val dev = device
            val sess = session
            val reader = jpegReader
            if (!opened || dev == null || sess == null) {
                reject = StillReject.NOT_OPEN
            } else if (reader == null) {
                reject = StillReject.NO_JPEG
            } else if (pendingStill != null) {
                reject = StillReject.BUSY
            } else {
                target = StillTarget(dev, sess, reader)
            }
        }
        val ready = target
        if (ready == null) {
            when (reject) {
                StillReject.NOT_OPEN -> onError("相机未打开：请先开启预览后再采集静态图像。")
                StillReject.NO_JPEG -> onError("当前相机不支持 JPEG 输出，无法采集静态图像。")
                StillReject.BUSY -> if (reportBusyAsError) onError("上一帧仍在采集（串行化管线），本次请求已忽略。")
                StillReject.NONE -> onError("相机未就绪，无法采集静态图像。")
            }
            return false
        }
        val id = stillSubmitCount.incrementAndGet()
        val pending = PendingStill(
            id = id,
            imagesDir = imagesDir,
            relPrefix = relPrefix,
            minAcceptableImageTimestampNanos = SystemClock.elapsedRealtimeNanos(),
            onFrame = onFrame,
            onError = onError,
        )
        val accepted = synchronized(lock) {
            if (pendingStill != null) {
                false
            } else {
                pendingStill = pending
                true
            }
        }
        if (!accepted) {
            if (reportBusyAsError) onError("上一帧仍在采集（串行化管线），本次请求已忽略。")
            return false
        }
        val timeoutRunnable = Runnable { onStillTimeout(id) }
        pending.timeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, STILL_TIMEOUT_MS)
        val handler = synchronized(lock) { cameraHandler }
        if (handler == null) {
            cancelPending(pending, "相机后台线程已关闭，无法采集静态图像。")
            return false
        }
        return try {
            val builder = ready.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(ready.reader.surface)
            try {
                builder.set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY_VALUE)
            } catch (t: Throwable) {
                Logx.w(TAG, "JPEG_QUALITY not accepted", t)
            }
            try {
                builder.set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())
            } catch (t: Throwable) {
                Logx.w(TAG, "JPEG_ORIENTATION not accepted", t)
            }
            try {
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
            } catch (t: Throwable) {
                Logx.w(TAG, "CONTROL_CAPTURE_INTENT not accepted", t)
            }
            // 录制固定相机参数（曝光/ISO/对焦/3A 锁定）：只写计划里明确可用的键。
            periodicManualPlan?.let { plan -> applyManualPlan(builder, plan) }
            builder.setTag(id)
            val request = builder.build()
            ready.session.capture(
                request,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        handleStillResult(id, result)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        onStillFailed(
                            id,
                            "静态图像请求失败（reason=${failure.reason}${captureFailureHint(failure.reason)}）。",
                        )
                    }
                },
                handler,
            )
            true
        } catch (t: Throwable) {
            cancelPending(pending, "提交静态图像请求失败：${describeThrowable(t)}")
            false
        }
    }

    private fun handleStillResult(id: Int, result: TotalCaptureResult) {
        synchronized(lock) {
            val pending = pendingStill
            if (pending == null || pending.id != id) return
            pending.result = result
            pending.resultMatched = try {
                result.request?.tag == id
            } catch (t: Throwable) {
                false
            }
            if (pending.imageBytes != null) completeStillLocked(pending)
        }
    }

    /**
     * Camera callback: copy the JPEG plane into memory (no file IO here), pair it with the
     * CaptureResult and hand the write job to the IO executor.
     */
    private fun onJpegImageAvailable(reader: ImageReader) {
        val receiveNanos = SystemClock.elapsedRealtimeNanos()
        val image: Image? = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            Logx.w(TAG, "acquireNextImage failed", t)
            null
        }
        if (image == null) return
        try {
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
            val buffer = try {
                image.planes?.getOrNull(0)?.buffer
            } catch (t: Throwable) {
                null
            }
            if (buffer == null) {
                failCurrentStill("JPEG 图像 Plane[0] 为空，无法读取图像数据。")
                return
            }
            buffer.rewind()
            val length = buffer.remaining()
            if (length <= 0) {
                failCurrentStill("JPEG 图像数据为空（0 字节）。")
                return
            }
            val bytes = ByteArray(length)
            buffer.get(bytes)

            var stale = false
            var finishedNow: PendingStill? = null
            var needGrace: PendingStill? = null
            synchronized(lock) {
                val pending = pendingStill
                if (pending == null) {
                    stale = true
                } else {
                    val realtimeDomain = timestampSourceKnown && timestampSource == "REALTIME"
                    val tooOld = realtimeDomain && timestamp > 0L &&
                        pending.minAcceptableImageTimestampNanos > 0L &&
                        timestamp < pending.minAcceptableImageTimestampNanos - 50_000_000L
                    if (tooOld) {
                        stale = true
                    } else {
                        pending.imageBytes = bytes
                        pending.imageTimestampNanos = timestamp
                        pending.imageWidth = width
                        pending.imageHeight = height
                        pending.receiveNanos = receiveNanos
                        if (pending.result != null) {
                            finishedNow = pending
                        } else if (pending.graceRunnable == null) {
                            needGrace = pending
                        }
                    }
                }
            }
            if (stale) {
                Logx.w(TAG, "dropping stale JPEG image (timestamp=$timestamp)")
                return
            }
            if (finishedNow != null) {
                synchronized(lock) { completeStillLocked(finishedNow) }
                return
            }
            val gracePending = needGrace
            if (gracePending != null) {
                val grace = Runnable {
                    val shouldFinish = synchronized(lock) {
                        pendingStill === gracePending && !gracePending.finished
                    }
                    if (shouldFinish) {
                        synchronized(lock) { completeStillLocked(gracePending) }
                    }
                }
                synchronized(lock) {
                    if (pendingStill === gracePending) gracePending.graceRunnable = grace
                }
                mainHandler.postDelayed(grace, STILL_RESULT_GRACE_MS)
            }
        } finally {
            try {
                image.close()
            } catch (t: Throwable) {
                Logx.w(TAG, "Image close failed", t)
            }
        }
    }

    private fun failCurrentStill(message: String) {
        val id = synchronized(lock) { pendingStill?.id } ?: return
        onStillFailed(id, message)
    }

    /** Requires [lock] to be held. Marks the frame finished and schedules the file write. */
    private fun completeStillLocked(pending: PendingStill) {
        if (pending.finished) return
        if (pending.imageBytes == null) return
        pending.finished = true
        if (pendingStill === pending) pendingStill = null
        removePendingCallbacks(pending)
        val executor = ioExecutor
        if (executor == null || executor.isShutdown) {
            mainHandler.post { runCatching { pending.onError("图像写入线程不可用，本帧未保存。") } }
            return
        }
        try {
            executor.execute { writeStillAndReport(pending) }
        } catch (t: Throwable) {
            mainHandler.post { runCatching { pending.onError("提交图像写入任务失败：${describeThrowable(t)}") } }
        }
    }

    /** Runs on the internal single thread executor: writes the JPEG and builds the record. */
    private fun writeStillAndReport(pending: PendingStill) {
        val bytes = pending.imageBytes
        if (bytes == null) {
            mainHandler.post { runCatching { pending.onError("JPEG 图像数据为空，本帧未保存。") } }
            return
        }
        stillsCaptured.incrementAndGet()
        var relPath = ""
        var fileBytes = 0L
        var writeError: String? = null
        val imagesDir = pending.imagesDir
        if (imagesDir != null) {
            try {
                if (!imagesDir.exists() && !imagesDir.mkdirs() && !imagesDir.exists()) {
                    throw java.io.IOException("无法创建目录 ${imagesDir.absolutePath}")
                }
                val fileName = "frame_${pending.imageTimestampNanos}.jpg"
                val file = File(imagesDir, fileName)
                FileOutputStream(file).use { out -> out.write(bytes) }
                fileBytes = file.length()
                val absolutePath = file.absolutePath
                relPath = if (pending.relPrefix.isEmpty()) fileName else "${pending.relPrefix}/$fileName"
                stillsSaved.incrementAndGet()
                synchronized(lock) { lastStillPath = absolutePath }
            } catch (t: Throwable) {
                writeError = "写入 JPEG 文件失败：${describeThrowable(t)}"
            }
        }
        val error = writeError
        if (error != null) {
            mainHandler.post { runCatching { pending.onError(error) } }
            return
        }
        if (imagesDir == null) return // Only counted, never reported as a persisted frame.
        val record = buildFrameRecord(pending, relPath, fileBytes)
        mainHandler.post {
            try {
                pending.onFrame(record)
            } catch (t: Throwable) {
                Logx.e(TAG, "onFrame callback threw", t)
            }
        }
    }

    private fun buildFrameRecord(pending: PendingStill, relPath: String, fileBytes: Long): CameraFrameRecord {
        val result = pending.result
        val frameContext = synchronized(lock) {
            FrameContext(
                cameraId = cameraId ?: "unknown",
                lensFacing = lensFacing,
                hardwareLevel = hardwareLevel,
                timestampSource = timestampSource,
                timestampSourceKnown = timestampSourceKnown,
            )
        }
        val exposureTime = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val sensitivity = result?.get(CaptureResult.SENSOR_SENSITIVITY)
        val frameDuration = result?.get(CaptureResult.SENSOR_FRAME_DURATION)
        val rollingShutter = result?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)
        val resultTimestamp = result?.get(CaptureResult.SENSOR_TIMESTAMP)
        val aeState = result?.get(CaptureResult.CONTROL_AE_STATE)
        val afState = result?.get(CaptureResult.CONTROL_AF_STATE)
        return CameraFrameRecord(
            seq = 0L,
            receiveNanos = pending.receiveNanos,
            sessionElapsedNanos = 0L,
            cameraId = frameContext.cameraId,
            imageTimestampNanos = pending.imageTimestampNanos,
            timestampSource = frameContext.timestampSource,
            timestampSourceKnown = frameContext.timestampSourceKnown,
            lensFacing = frameContext.lensFacing,
            hardwareLevel = frameContext.hardwareLevel,
            format = FORMAT_JPEG_NAME,
            width = pending.imageWidth,
            height = pending.imageHeight,
            fileRelPath = relPath,
            fileBytes = fileBytes,
            captureResultTimestampNanos = resultTimestamp ?: 0L,
            captureResultTimestampAvailable = resultTimestamp != null,
            captureResultMatched = pending.resultMatched,
            exposureTimeNanos = exposureTime ?: 0L,
            exposureTimeAvailable = exposureTime != null,
            sensitivityIso = sensitivity ?: 0,
            sensitivityAvailable = sensitivity != null,
            frameDurationNanos = frameDuration ?: 0L,
            frameDurationAvailable = frameDuration != null,
            rollingShutterSkewNanos = rollingShutter ?: 0L,
            rollingShutterSkewAvailable = rollingShutter != null,
            aeState = aeState ?: -1,
            afState = afState ?: -1,
            requestId = pending.id,
        )
    }

    private class FrameContext(
        val cameraId: String,
        val lensFacing: String,
        val hardwareLevel: String,
        val timestampSource: String,
        val timestampSourceKnown: Boolean,
    )

    private fun onStillTimeout(id: Int) {
        val pending = takePending(id) ?: return
        mainHandler.post {
            runCatching {
                pending.onError("静态图像采集超时（${STILL_TIMEOUT_MS} ms）：未收到完整 JPEG 图像与 CaptureResult。")
            }
        }
    }

    private fun onStillFailed(id: Int, message: String) {
        val pending = takePending(id) ?: return
        mainHandler.post { runCatching { pending.onError(message) } }
    }

    private fun takePending(id: Int): PendingStill? {
        val pending = synchronized(lock) {
            val p = pendingStill
            if (p == null || p.id != id) {
                null
            } else {
                pendingStill = null
                p.finished = true
                p
            }
        } ?: return null
        removePendingCallbacks(pending)
        return pending
    }

    private fun cancelPending(pending: PendingStill, message: String) {
        val removed = synchronized(lock) {
            if (pendingStill === pending) {
                pendingStill = null
                pending.finished = true
                true
            } else {
                false
            }
        }
        removePendingCallbacks(pending)
        if (removed) mainHandler.post { runCatching { pending.onError(message) } }
    }

    private fun failPending(message: String) {
        val pending = synchronized(lock) {
            val p = pendingStill
            if (p == null) {
                null
            } else {
                pendingStill = null
                p.finished = true
                p
            }
        } ?: return
        removePendingCallbacks(pending)
        mainHandler.post { runCatching { pending.onError(message) } }
    }

    private fun removePendingCallbacks(pending: PendingStill) {
        pending.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pending.graceRunnable?.let { mainHandler.removeCallbacks(it) }
        pending.timeoutRunnable = null
        pending.graceRunnable = null
    }

    // ---------------------------------------------------------------------------------------------
    // Periodic capture (timer driven, serialised through the still pipeline)
    // ---------------------------------------------------------------------------------------------

    private val periodicTick: Runnable = Runnable { runPeriodicTick() }

    private fun runPeriodicTick() {
        var imagesDir: File? = null
        var frameCallback: ((CameraFrameRecord) -> Unit)? = null
        var errorCallback: ((String) -> Unit)? = null
        var period = 1_000L
        var relPrefix = IMAGES_REL_DIR
        synchronized(lock) {
            if (!periodicActive) return
            imagesDir = periodicImagesDir
            frameCallback = periodicOnFrame
            errorCallback = periodicOnError
            period = periodicPeriodMs
            relPrefix = periodicRelPrefix
        }
        val dir = imagesDir
        val onFrame = frameCallback
        val onError = errorCallback
        if (dir == null || onFrame == null || onError == null) return
        val started = requestStill(
            imagesDir = dir,
            relPrefix = relPrefix,
            onFrame = { record ->
                try {
                    onFrame(record)
                } catch (t: Throwable) {
                    Logx.e(TAG, "periodic onFrame threw", t)
                }
                scheduleNextPeriodic(period)
            },
            onError = { message ->
                try {
                    onError(message)
                } catch (t: Throwable) {
                    Logx.e(TAG, "periodic onError threw", t)
                }
                scheduleNextPeriodic(period)
            },
            reportBusyAsError = false,
        )
        if (!started) scheduleNextPeriodic(minOf(period, 100L))
    }

    private fun scheduleNextPeriodic(delayMs: Long) {
        if (!synchronized(lock) { periodicActive }) return
        mainHandler.removeCallbacks(periodicTick)
        mainHandler.postDelayed(periodicTick, delayMs.coerceAtLeast(0L))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun resetAfterOpenFailure() {
        invalidateGeneration()
        releaseResources(detachResources())
        synchronized(lock) {
            opened = false
            previewRunning = false
        }
    }

    private fun describeThrowable(t: Throwable): String =
        "${t.javaClass.simpleName}${t.message?.let { ": $it" } ?: ""}"

    private fun cameraAccessMessage(e: CameraAccessException, cameraIdArg: String): String {
        val reason = when (e.reason) {
            CameraAccessException.CAMERA_IN_USE -> "CAMERA_IN_USE（相机被其他应用占用）"
            CameraAccessException.MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE（已达最大并发相机数）"
            CameraAccessException.CAMERA_DISABLED -> "CAMERA_DISABLED（相机被系统策略禁用）"
            CameraAccessException.CAMERA_DISCONNECTED -> "CAMERA_DISCONNECTED（相机已断开）"
            CameraAccessException.CAMERA_ERROR -> "CAMERA_ERROR（相机服务错误）"
            else -> "CAMERA_ACCESS_ERROR(${e.reason})"
        }
        return "打开相机 $cameraIdArg 失败：$reason${e.message?.let { "（$it）" } ?: ""}"
    }

    private fun isRetryableOpenError(message: String): Boolean =
        message.contains("CAMERA_IN_USE") || message.contains("MAX_CAMERAS") ||
            message.contains("占用") || message.contains("超时")

    private fun cameraErrorHint(code: Int): String = when (code) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "，相机被占用"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "，相机数量已达上限"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "，相机被禁用"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "，相机设备错误"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "，相机服务错误"
        else -> ""
    }

    private fun captureFailureHint(reason: Int): String = when (reason) {
        CaptureFailure.REASON_ERROR -> "，传感器/管线错误"
        CaptureFailure.REASON_FLUSHED -> "，请求队列被冲刷"
        else -> ""
    }

    private fun computeJpegOrientation(): Int {
        return try {
            val rotation = displayRotationDegrees()
            val sensor = ((sensorOrientation % 360) + 360) % 360
            val oriented = if (lensFacing == "front") {
                (sensor + rotation) % 360
            } else {
                (sensor - rotation + 360) % 360
            }
            ((oriented % 360) + 360) % 360
        } catch (t: Throwable) {
            0
        }
    }

    private fun displayRotationDegrees(): Int {
        return try {
            val displayManager =
                context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
            @Suppress("DEPRECATION")
            val display = displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            when (display?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (t: Throwable) {
            0
        }
    }
}
