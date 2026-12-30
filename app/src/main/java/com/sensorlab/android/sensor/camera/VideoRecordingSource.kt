package com.sensorlab.android.sensor.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.media.MediaExtractor
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.EventCode
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingContext
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.recorder.RecordingSource
import com.sensorlab.android.recorder.SourceStartResult
import com.sensorlab.android.recorder.SourceStopResult
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Silent MP4 capture with separate camera exposure timestamps; MP4 PTS are not assumed to match them. */
internal class VideoRecordingSource(
    private val appContext: Context,
    private val requestedCameraId: String?,
    private val preview: android.view.Surface? = null,
) : RecordingSource {
    override val modality = Modality.CAMERA
    override val displayName = "Camera2 视频"

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val stopping = AtomicBoolean()
    @Volatile private var failure: String? = null
    @Volatile private var started = false
    private var camera: CameraDevice? = null
    private var capture: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var csv: BufferedWriter? = null
    private var pendingVideo: File? = null
    private var pendingCsv: File? = null
    private var eventSink: ((String, String, String) -> Unit)? = null
    private var notes = emptyList<String>()

    override fun start(
        context: RecordingContext,
        sink: (LabRecord) -> Unit,
        eventSink: (String, String, String) -> Unit,
    ): SourceStartResult {
        if (!Permissions.hasCamera(appContext)) return SourceStartResult(false, "缺少相机权限")
        this.eventSink = eventSink
        val root = File(SessionStorage.rootDir(appContext), context.sessionId)
        val latch = CountDownLatch(1)
        val worker = HandlerThread("sensorlab-video").apply { start() }
        thread = worker
        handler = Handler(worker.looper)
        handler!!.post {
            try {
                open(root, handler!!, latch)
            } catch (e: Exception) {
                failure = e.message ?: "视频初始化失败"
                latch.countDown()
            }
        }
        val ready = try { latch.await(8, TimeUnit.SECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!ready || !started || failure != null) {
            val reason = failure ?: "等待相机视频会话超时"
            stop()
            return SourceStartResult(false, reason)
        }
        return SourceStartResult(true, activeChannels = listOf("video"), notes = notes)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun open(root: File, handler: Handler, latch: CountDownLatch) {
        if (stopping.get()) return
        val manager = appContext.getSystemService(CameraManager::class.java)
        val id = requestedCameraId ?: CameraCatalog.defaultCameraId(appContext) ?: error("未检测到相机")
        val characteristics = manager.getCameraCharacteristics(id)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("相机未提供视频流配置")
        val sizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        // Cap the initial recording profile to 720p. Use only sizes actually published by the camera.
        val size = sizes.filter { it.width in 320..1280 && it.height in 240..720 }
            .maxByOrNull { it.width.toLong() * it.height } ?: error("当前镜头未提供 720p 或以下的视频配置")
        val minFrameNs = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        val fps = if (minFrameNs > 0L) (1_000_000_000L / minFrameNs).toInt().coerceIn(1, 30) else 30
        val directory = File(root, "camera").apply { check(isDirectory || mkdirs()) }
        val file = File(directory, "video.partial.mp4")
        pendingVideo = file
        check(!file.exists() && !File(directory, "video.mp4").exists()) { "视频路径已经存在" }
        val timeSource = CameraCatalog.timestampSourceOf(characteristics)
        notes = listOf(
            "camera_id=$id",
            "camera_video_config=${size.width}x${size.height} @ ${fps}fps requested",
            "camera_timestamp_source=${timeSource.name}",
            "camera_video_sync=mp4 presentation time and camera exposure log are separate; pairing unverified",
        )
        val timingFile = File(directory, "video_capture.partial.csv")
        pendingCsv = timingFile
        csv = timingFile.bufferedWriter().apply {
            appendLine("camera_frame_number,sensor_timestamp_ns,received_boottime_ns,exposure_ns,sensitivity_iso")
        }
        val media = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(appContext) else MediaRecorder()
        recorder = media
        media.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        media.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        media.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        media.setVideoSize(size.width, size.height)
        media.setVideoFrameRate(fps)
        media.setVideoEncodingBitRate((size.width * size.height * fps / 6).coerceIn(500_000, 6_000_000))
        media.setOrientationHint(orientation(characteristics))
        media.setOutputFile(file.absolutePath)
        media.setOnErrorListener { _, what, extra -> reportFailure("视频编码器错误 $what/$extra") }
        media.prepare()
        val input = media.surface
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (stopping.get()) { device.close(); return }
                camera = device
                try {
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(listOfNotNull(input, preview), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (stopping.get()) { session.close(); return }
                            capture = session
                            try {
                                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                    addTarget(input)
                                    preview?.let { addTarget(it) }
                                }.build()
                                session.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                                    ) {
                                        if (!started || stopping.get() || failure != null) return
                                        try {
                                            csv?.appendLine(listOf(
                                                result.frameNumber, result.get(android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP),
                                                SystemClock.elapsedRealtimeNanos(),
                                                result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME),
                                                result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY),
                                            ).joinToString(",") { it?.toString().orEmpty() })
                                        } catch (e: Exception) {
                                            reportFailure("相机时间戳写入失败：${e.message}")
                                        }
                                    }
                                }, handler)
                                media.start()
                                started = true
                            } catch (e: Exception) {
                                failure = "视频无法开始：${e.message}"
                            } finally {
                                latch.countDown()
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            session.close()
                            failure = "设备无法配置视频相机会话"
                            latch.countDown()
                        }
                    }, handler)
                } catch (e: Exception) {
                    failure = e.message ?: "无法创建视频相机会话"
                    latch.countDown()
                }
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                reportFailure("相机已断开")
                latch.countDown()
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                reportFailure("相机错误 $error")
                latch.countDown()
            }

            override fun onClosed(device: CameraDevice) = Unit
        }, handler)
    }

    private fun orientation(characteristics: CameraCharacteristics): Int {
        val rotation = appContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.rotation
        val degrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val front = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return (sensor + if (front) degrees else -degrees).mod(360)
    }

    private fun reportFailure(reason: String) {
        if (failure != null || stopping.get()) return
        failure = reason
        eventSink?.invoke("ERROR", EventCode.CAMERA_ERROR, reason)
    }

    override fun stop(): SourceStopResult {
        val worker = handler ?: return SourceStopResult(failure == null, failure, notes)
        stopping.set(true)
        val stop = FutureTask {
            val wasStarted = started
            runCatching { capture?.stopRepeating() }
            val sealed = wasStarted && runCatching { recorder?.stop() }
                .onFailure { failure = "视频无法封存：${it.message}" }.isSuccess
            runCatching { capture?.close() }
            runCatching { camera?.close() }
            runCatching { recorder?.release() }
            val timingClosed = runCatching { csv?.close() }
                .onFailure { failure = "相机时间戳无法封存：${it.message}" }.isSuccess
            started = false
            sealed to timingClosed
        }
        try {
            check(worker.post(stop)) { "视频线程已停止" }
            val (sealed, timingClosed) = stop.get(8, TimeUnit.SECONDS)
            val file = pendingVideo
            if (sealed && file != null) {
                check(hasVideoSample(file)) { "视频中没有可读帧" }
                publish(file, "video.mp4")
                if (timingClosed) pendingCsv?.let { publish(it, "video_capture.csv") }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            failure = "视频收尾被中断"
        } catch (e: Exception) {
            failure = "视频无法封存：${e.message ?: e.javaClass.simpleName}"
        } finally {
            thread?.quitSafely()
            handler = null
            eventSink = null
        }
        return SourceStopResult(failure == null, failure, notes)
    }

    private fun publish(file: File, filename: String) {
        Files.move(file.toPath(), File(file.parentFile, filename).toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun hasVideoSample(file: File): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                if (extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    extractor.selectTrack(i)
                    return extractor.sampleTime >= 0
                }
            }
            return false
        } finally {
            extractor.release()
        }
    }
}
