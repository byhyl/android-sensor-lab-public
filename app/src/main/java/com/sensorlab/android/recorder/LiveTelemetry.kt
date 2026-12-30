package com.sensorlab.android.recorder

import android.graphics.Bitmap
import android.os.SystemClock
import com.sensorlab.android.core.model.CameraFrameRecord
import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.SensorSample
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.sensor.imu.Quaternion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 录制中的实时监看状态（只读快照，由 [RecordingEngine] 在 sink 旁路更新）。
 *
 * - 相机预览：从录制相机源写出的 JPEG 文件按 1–2 fps 节流解码并降采样，**不会另开相机**；
 * - 姿态：rotation_vector 的原生四元数 + Z-Y-X 欧拉角（与 IMU Lab 同一套约定）；
 * - 加速度/陀螺：最新一帧原始值（单位沿用传感器：m/s^2、rad/s）；
 * - 定位：GnssLocationRecord 的 lat/lon/alt/speed/satellites/精度。
 *
 * 停止会话时 [previewActive] 变 false 且 cameraPreview 清空，但保留最后的姿态/GNSS 摘要供页面回看。
 */
data class RecordingLiveState(
    val cameraPreview: Bitmap? = null,
    val cameraFrameCount: Long = 0L,
    val cameraPreviewUpdatedAtMillis: Long = 0L,
    val quaternion: Quaternion? = null,
    val rollDeg: Double? = null,
    val pitchDeg: Double? = null,
    val yawDeg: Double? = null,
    val accel: LiveVector3? = null,
    val gyro: LiveVector3? = null,
    val gnss: LiveGnssFix? = null,
    val imuUpdatedAtMillis: Long = 0L,
    val gnssUpdatedAtMillis: Long = 0L,
    /** 采集是否仍在进行；false 时 preview 已清空，姿态/GNSS 为最后摘要。 */
    val previewActive: Boolean = false,
    /** 本次会话是否启用相机（未启用时显示占位而不是一直等帧）。 */
    val cameraEnabled: Boolean = false,
    val videoMode: Boolean = false,
    /** 本次会话是否启用 GNSS（未启用时定位卡显示未启用说明）。 */
    val gnssEnabled: Boolean = false,
) {
    val hasAttitude: Boolean get() = quaternion != null
    val hasGnss: Boolean get() = gnss != null
    val hasAnyData: Boolean get() = cameraPreview != null || quaternion != null || gnss != null
}

/**
 * 录音旁路的实时遥测采集器（Android 边界）。
 *
 * 线程模型：
 *  - [onRecord] 由采集线程（writer 入队之前）调用，只做纯内存合并/调度，绝不阻塞写盘；
 *  - 姿态/GNSS 每 [PUBLISH_INTERVAL_MS] 合并发布一次（默认 10 Hz），避免 100 Hz IMU 触发 UI 重组；
 *  - 相机预览解码在单独守护线程执行，最多一个在途任务，节流 [PREVIEW_MIN_INTERVAL_MS]（默认 2 fps），
 *    失败静默忽略（日志一条），不影响录制。
 */
class LiveTelemetry {

    companion object {
        private const val TAG = "LiveTelemetry"

        /** 相机预览解码最小间隔（2 fps）。 */
        const val PREVIEW_MIN_INTERVAL_MS = 500L

        /** UI 状态发布间隔（10 Hz）。 */
        const val PUBLISH_INTERVAL_MS = 100L

        /** 预览降采样目标宽度上限。 */
        const val PREVIEW_MAX_WIDTH = 640
    }

    private val lock = Any()
    private val aggregator = LiveTelemetryAggregator()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(RecordingLiveState())
    val state: StateFlow<RecordingLiveState> = _state.asStateFlow()

    private val previewExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sensorlab-live-preview").apply { isDaemon = true }
    }
    private val previewThrottle = PreviewThrottle(PREVIEW_MIN_INTERVAL_MS)
    private val previewDecoding = AtomicBoolean(false)

    private var publishJob: Job? = null

    @Volatile
    private var sessionDir: File? = null

    @Volatile
    private var active = false

    @Volatile
    private var preview: Bitmap? = null

    @Volatile
    private var previewFrameCount = 0L

    @Volatile
    private var previewUpdatedAtMillis = 0L

    @Volatile
    private var imuUpdatedAtMillis = 0L

    @Volatile
    private var gnssUpdatedAtMillis = 0L

    @Volatile
    private var cameraEnabled = false
    private var videoMode = false

    @Volatile
    private var gnssEnabled = false

    /** 会话开始：重置遥测与预览。[cameraEnabled]/[gnssEnabled] 仅用于 UI 占位文案，不伪造数据。 */
    fun startSession(dir: File, cameraEnabled: Boolean, gnssEnabled: Boolean, videoMode: Boolean = false) {
        synchronized(lock) { aggregator.resetSession() }
        sessionDir = dir
        this.cameraEnabled = cameraEnabled
        this.videoMode = videoMode
        this.gnssEnabled = gnssEnabled
        preview = null
        previewFrameCount = 0L
        previewUpdatedAtMillis = 0L
        imuUpdatedAtMillis = 0L
        gnssUpdatedAtMillis = 0L
        previewThrottle.reset()
        previewDecoding.set(false)
        active = true
        publish()
        publishJob?.cancel()
        publishJob = scope.launch {
            while (isActive) {
                delay(PUBLISH_INTERVAL_MS)
                if (!active) break
                publish()
            }
        }
    }

    /** 旁路消费一条已写入排队的记录；必须快速返回。 */
    fun onRecord(record: LabRecord) {
        if (!active) return
        when (record) {
            is SensorSample -> {
                val changed = synchronized(lock) { aggregator.onSensorSample(record) }
                if (changed) imuUpdatedAtMillis = System.currentTimeMillis()
            }
            is GnssLocationRecord -> {
                val changed = synchronized(lock) { aggregator.onGnssRecord(record) }
                if (changed) gnssUpdatedAtMillis = System.currentTimeMillis()
            }
            is CameraFrameRecord -> schedulePreviewDecode(record)
            else -> Unit
        }
    }

    /** 会话停止：停止发布与解码，清空 preview，保留最后姿态/GNSS 摘要。 */
    fun stopSession() {
        active = false
        publishJob?.cancel()
        publishJob = null
        sessionDir = null
        preview = null
        previewThrottle.reset()
        previewDecoding.set(false)
        publish()
    }

    fun shutdown() {
        stopSession()
        scope.cancel()
        previewExecutor.shutdownNow()
    }

    // ---------------------------------------------------------------------------------------------
    // Camera preview (throttled decode, never blocks the writer)
    // ---------------------------------------------------------------------------------------------

    private fun schedulePreviewDecode(frame: CameraFrameRecord) {
        val dir = sessionDir ?: return
        if (!active) return
        if (!previewThrottle.shouldAccept(SystemClock.elapsedRealtime())) return
        if (!previewDecoding.compareAndSet(false, true)) return
        val file = File(dir, frame.fileRelPath)
        try {
            previewExecutor.execute {
                try {
                    val bitmap = decodePreview(file)
                    if (bitmap != null && active) {
                        preview = bitmap
                        previewFrameCount += 1
                        previewUpdatedAtMillis = System.currentTimeMillis()
                    }
                } catch (t: Throwable) {
                    Logx.w(TAG, "preview decode failed: " + (t.message ?: t.javaClass.simpleName))
                } finally {
                    previewDecoding.set(false)
                }
            }
        } catch (t: Throwable) {
            previewDecoding.set(false)
            Logx.w(TAG, "preview executor rejected", t)
        }
    }

    private fun decodePreview(file: File): Bitmap? =
        com.sensorlab.android.sensor.camera.decodeCameraJpegPreview(file, PREVIEW_MAX_WIDTH, Bitmap.Config.RGB_565)

    // ---------------------------------------------------------------------------------------------
    // Publish
    // ---------------------------------------------------------------------------------------------

    private fun publish() {
        val snapshot = synchronized(lock) { aggregator.snapshot() }
        val euler = snapshot.euler
        _state.value = RecordingLiveState(
            cameraPreview = preview,
            cameraFrameCount = previewFrameCount,
            cameraPreviewUpdatedAtMillis = previewUpdatedAtMillis,
            quaternion = snapshot.quaternion,
            rollDeg = euler?.rollDeg,
            pitchDeg = euler?.pitchDeg,
            yawDeg = euler?.azimuthDeg,
            accel = snapshot.accel,
            gyro = snapshot.gyro,
            gnss = snapshot.gnss,
            imuUpdatedAtMillis = imuUpdatedAtMillis,
            gnssUpdatedAtMillis = gnssUpdatedAtMillis,
            previewActive = active,
            cameraEnabled = cameraEnabled,
            videoMode = videoMode,
            gnssEnabled = gnssEnabled,
        )
    }
}
