package com.sensorlab.android.ui.fusion

import android.content.Context
import android.os.SystemClock
import android.view.Surface
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.sensor.camera.CameraCatalog
import com.sensorlab.android.sensor.camera.CameraController
import com.sensorlab.android.sensor.environment.EnvironmentLabController
import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import com.sensorlab.android.sensor.gnss.GnssRepository
import com.sensorlab.android.sensor.imu.AttitudeIntegrator
import com.sensorlab.android.sensor.imu.ImuLabController

/**
 * 融合视图（任务书 D）控制器：把相机 / IMU / GNSS / 环境传感器聚合为**单一 80 ms ticker** 快照。
 *
 * 设计要点（与硬约束一致）：
 *  - 相机、IMU、GNSS、环境全部复用现有控制器（[CameraController] 只调用不改，
 *    [ImuLabController] / [GnssRepository] / [EnvironmentLabController] 只做增量扩展），
 *    本类不重新实现任何传感器访问。
 *  - 唯一的刷新节拍是 [tickIntervalMs]≈80 ms（约 12.5 Hz）：UI 只在一个 LaunchedEffect 里
 *    调 [tick] 并把不可变快照写入 Compose state；所有面板同帧更新，不再各自轮询。
 *  - 实测刷新率由 tick 时间戳滑动窗口计算（[FusionSnapshot.tickHz]），不是把 80 ms 反算成
 *    12.5 Hz 充数；设备卡顿时显示的会是真的降低值。
 *  - 能力缺失逐面板降级：权限 / provider / 相机 / 陀螺缺失只影响对应面板，说明文案由 UI 展示，
 *    绝不伪造数据。
 *  - [start] / [stop] / [release] 生命周期明确：停止时注销所有传感器回调并关闭相机会话。
 *
 * 线程模型：start/stop/tick 约定在主线程调用；[openCameraPreview] 阻塞（需在 IO 线程调用），
 * 相机回调由 CameraController 自己切回主线程。所有对外状态为 @Volatile 或仅在主线程读写。
 */
class FusionController(private val context: Context) {

    companion object {
        private const val TAG = "FusionController"

        /** 统一 ticker 周期（50–100 ms 区间内取 80 ms）。 */
        const val TICK_INTERVAL_MS: Long = 80L

        /** 本地 ENU 轨迹最多保留的点数（GNSS 1 Hz 下约 10 分钟）。 */
        const val TRACK_CAPACITY: Int = 600

        private const val TICK_RATE_WINDOW = 32
        private const val IMU_RATE_HZ = 100
        private const val ENV_RATE_HZ = 10
        private const val GNSS_INTERVAL_MS = 1_000L
    }

    /**
     * 一个 tick 的不可变快照。所有可空字段表示"该面板数据源不可用/尚未出数"，
     * UI 必须按可空处理并显示降级说明，而不是显示 0。
     */
    data class FusionSnapshot(
        val running: Boolean,
        /** 实测 ticker 刷新频率（Hz，滑动窗口）。 */
        val tickHz: Double,
        val tickCount: Long,
        val startedAtNanos: Long,
        val cameraPermission: Boolean,
        val locationPermission: Boolean,
        val cameraIds: List<String>,
        val cameraRequested: Boolean,
        val cameraError: String?,
        val cameraWarning: String?,
        val camera: CameraController.PreviewState?,
        val imu: ImuLabController.LiveState?,
        val attitude: AttitudeIntegrator.State,
        val gyroChannel: String?,
        val gyroDropped: Long,
        val gnss: GnssRepository.LiveState?,
        val gnssTrack: List<EnuTrackPoint>,
        val gnssOrigin: EnuOrigin?,
        val gnssCurrent: EnuTrackPoint?,
        val gnssAccuracyM: Double?,
        val env: EnvironmentLabController.LiveState?,
        /** 启动阶段的降级/错误提示（只增不删，逐条可读）。 */
        val notes: List<String>,
    )

    private val imuController = ImuLabController(context)
    private val gnssRepository = GnssRepository(context)
    private val environmentController = EnvironmentLabController(context)
    private val cameraController = CameraController(context)
    private val integrator = AttitudeIntegrator()

    private val track = ArrayList<EnuTrackPoint>()
    private var origin: EnuOrigin? = null
    private var lastGnssSeq: Long = -1L
    private var wasImuRunning = false
    private var attitudeSeedTimestampNanos = 0L

    private val tickTimestamps = LongArray(TICK_RATE_WINDOW)
    private var tickIndex = 0
    private var tickSize = 0
    private var tickCount = 0L

    @Volatile private var running = false
    @Volatile private var cameraRequested = false
    @Volatile private var cameraError: String? = null
    @Volatile private var startedAtNanos = 0L
    private var cachedCameraIds: List<String> = emptyList()
    private val notes = ArrayList<String>()

    // ---------------------------------------------------------------------------------------------
    // 生命周期
    // ---------------------------------------------------------------------------------------------

    fun isRunning(): Boolean = running

    /** 启动所有可用数据源；单个失败只记录降级提示，不影响其它面板。 */
    fun start() {
        if (running) return
        notes.clear()
        track.clear()
        origin = null
        lastGnssSeq = -1L
        cameraError = null
        cameraRequested = false
        integrator.reset()
        wasImuRunning = false
        attitudeSeedTimestampNanos = 0L
        resetTickWindow()
        startedAtNanos = SystemClock.elapsedRealtimeNanos()

        // ---- IMU（含旋转矢量参考源与陀螺积分源：由 ImuLabController 自动注册） ----
        try {
            val available = imuController.refreshChannels().filter { it.available }.map { it.channelKey }
            val wantedOrder = listOf("gyro", "gyro_uncal", "accel", "rotation_vector")
            val selection = ArrayList<String>()
            for (key in wantedOrder) if (key in available) selection.add(key)
            if (selection.isEmpty()) selection.addAll(available.take(2))
            if (selection.isEmpty()) {
                notes.add("本机没有可用 IMU 传感器：IMU 3D 面板降级（不提供模拟姿态）。")
            } else {
                val error = imuController.start(selection, IMU_RATE_HZ)
                if (error != null) notes.add("IMU 启动失败：$error")
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "IMU start failed", t)
            notes.add("IMU 启动异常：${t.javaClass.simpleName}: ${t.message}")
        }

        // ---- 环境传感器（环境光 / 接近等） ----
        try {
            val channels = environmentController.refreshChannels().filter { it.available }.map { it.channelKey }
            val preferred = listOf("light", "proximity", "pressure")
            val selection = preferred.filter { it in channels }.ifEmpty { channels.take(2) }
            if (selection.isEmpty()) {
                notes.add("本机没有可用环境传感器：环境光/接近面板降级。")
            } else {
                val error = environmentController.start(selection, ENV_RATE_HZ)
                if (error != null) notes.add("环境传感器启动失败：$error")
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "environment start failed", t)
            notes.add("环境传感器启动异常：${t.javaClass.simpleName}: ${t.message}")
        }

        // ---- GNSS（无权限/无 provider 时明确降级，不伪造定位） ----
        try {
            if (!Permissions.hasFineLocation(context)) {
                notes.add("缺少 ACCESS_FINE_LOCATION（精确定位）权限：GNSS 本地地图与卫星面板降级。")
            } else {
                val error = gnssRepository.start(
                    includeMeasurements = false,
                    includeNmea = false,
                    minIntervalMs = GNSS_INTERVAL_MS,
                    minDistanceMeters = 0f,
                    onLocation = {},
                )
                if (error != null) notes.add("GNSS 启动失败：$error")
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "GNSS start failed", t)
            notes.add("GNSS 启动异常：${t.javaClass.simpleName}: ${t.message}")
        }

        // ---- 相机能力（预览在 Surface 就绪后由 UI 调用 openCameraPreview 打开） ----
        cachedCameraIds = runCatching { cameraController.availableCameras() }.getOrElse { t ->
            Logx.w(TAG, "camera enumeration failed", t)
            notes.add("相机枚举失败：${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }
        if (!Permissions.hasCamera(context)) {
            notes.add("缺少 CAMERA 权限：相机预览面板降级（其它面板不受影响）。")
        } else if (cachedCameraIds.isEmpty()) {
            notes.add("本机未枚举到相机：相机预览面板降级。")
        }

        running = true
        Logx.i(TAG, "fusion started notes=${notes.size}")
    }

    /** 停止所有数据源并关闭相机；可重复调用。 */
    fun stop() {
        running = false
        cameraRequested = false
        cameraError = null
        runCatching { imuController.stop() }
        runCatching { environmentController.stop() }
        runCatching { gnssRepository.stop() }
        runCatching { cameraController.close() }
        wasImuRunning = false
        integrator.reset()
        Logx.i(TAG, "fusion stopped")
    }

    /** 页面销毁时调用：停止全部采集并释放控制器资源。 */
    fun release() {
        stop()
        track.clear()
        notes.clear()
    }

    // ---------------------------------------------------------------------------------------------
    // 单一 ticker 快照
    // ---------------------------------------------------------------------------------------------

    /** UI 唯一轮询入口：采集/更新所有面板并返回不可变快照；单面板异常不影响其它面板。 */
    fun tick(): FusionSnapshot {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        recordTick(nowNanos)

        val imuSnapshot = runCatching { imuController.snapshot() }.getOrElse { t ->
            Logx.w(TAG, "imu snapshot failed", t)
            null
        }
        val gyroSamples = runCatching { imuController.drainAttitudeGyroSamples() }.getOrDefault(emptyList())
        if (imuSnapshot != null) updateIntegrator(imuSnapshot, gyroSamples)

        val gnssSnapshot = updateGnss()

        val envSnapshot = runCatching { environmentController.snapshot() }.getOrElse { t ->
            Logx.w(TAG, "environment snapshot failed", t)
            null
        }
        val cameraSnapshot = runCatching { cameraController.snapshot() }.getOrElse { t ->
            Logx.w(TAG, "camera snapshot failed", t)
            null
        }
        val cameraWarning = runCatching { cameraController.warning() }.getOrNull()

        val current = track.lastOrNull()
        return FusionSnapshot(
            running = running,
            tickHz = measuredTickHz(),
            tickCount = tickCount,
            startedAtNanos = startedAtNanos,
            cameraPermission = Permissions.hasCamera(context),
            locationPermission = Permissions.hasFineLocation(context),
            cameraIds = cachedCameraIds,
            cameraRequested = cameraRequested,
            cameraError = cameraError,
            cameraWarning = cameraWarning,
            camera = cameraSnapshot,
            imu = imuSnapshot,
            attitude = integrator.state(),
            gyroChannel = imuSnapshot?.attitudeIntegrationChannel,
            gyroDropped = imuSnapshot?.attitudeIntegrationDropped ?: 0L,
            gnss = gnssSnapshot,
            gnssTrack = ArrayList(track),
            gnssOrigin = origin,
            gnssCurrent = current,
            gnssAccuracyM = current?.accuracyM,
            env = envSnapshot,
            notes = ArrayList(notes),
        )
    }

    private fun updateIntegrator(
        imuSnapshot: ImuLabController.LiveState,
        samples: List<ImuLabController.AttitudeGyroSample>,
    ) {
        if (!imuSnapshot.running) {
            if (wasImuRunning) {
                wasImuRunning = false
                integrator.reset()
            }
            return
        }
        wasImuRunning = true
        val reference = imuSnapshot.attitude?.quaternion
        if (!integrator.isSeeded()) {
            val initial = imuSnapshot.initialAttitude ?: return
            attitudeSeedTimestampNanos = initial.timestampNanos
            integrator.seed(initial.quaternion, attitudeSeedTimestampNanos)
        }
        for (sample in samples) {
            if (sample.timestampNanos < attitudeSeedTimestampNanos) continue
            integrator.update(sample.valuesRadPerSec, sample.timestampNanos, reference)
        }
        if (reference != null) integrator.setReference(reference)
    }

    private fun updateGnss(): GnssRepository.LiveState? {
        val snapshot = runCatching { gnssRepository.snapshot() }.getOrElse { t ->
            Logx.w(TAG, "gnss snapshot failed", t)
            return null
        }
        val location = snapshot.lastLocation
        if (location != null && location.seq != lastGnssSeq) {
            lastGnssSeq = location.seq
            appendGnssTrackPoint(location)
        }
        return snapshot
    }

    private fun appendGnssTrackPoint(location: GnssLocationRecord) {
        val latDeg = location.latitudeDeg
        val lonDeg = location.longitudeDeg
        if (!isValidLatLon(latDeg, lonDeg)) return
        val altitudeM = if (location.hasAltitude && location.altitudeEllipsoidM.isFinite()) {
            location.altitudeEllipsoidM
        } else {
            origin?.altM ?: 0.0
        }
        if (origin == null) origin = EnuProjection.originOf(latDeg, lonDeg, altitudeM)
        val localOrigin = origin ?: return
        val accuracy = if (location.hasHorizontalAccuracy && location.horizontalAccuracyM.isFinite()) {
            location.horizontalAccuracyM
        } else {
            null
        }
        val point = EnuProjection.toEnu(
            origin = localOrigin,
            latDeg = latDeg,
            lonDeg = lonDeg,
            altM = altitudeM,
            accuracyM = accuracy,
            utcMillis = location.utcTimeMillis,
        )
        if (!point.eastM.isFinite() || !point.northM.isFinite() || !point.upM.isFinite()) return
        track.add(point)
        if (track.size > TRACK_CAPACITY) track.removeAt(0)
    }

    /** 经纬度是否物理有效（EnuProjection 对非法输入返回非有限值，这里先做一次范围过滤）。 */
    private fun isValidLatLon(latDeg: Double, lonDeg: Double): Boolean =
        latDeg.isFinite() && lonDeg.isFinite() &&
            latDeg >= -90.0 && latDeg <= 90.0 &&
            lonDeg >= -180.0 && lonDeg <= 180.0

    // ---------------------------------------------------------------------------------------------
    // 相机预览（Surface 由 UI 提供；本类只调用 CameraController 的公开 API）
    // ---------------------------------------------------------------------------------------------

    fun cameraIds(): List<String> = cachedCameraIds

    /** 选择离目标尺寸最近的受支持预览尺寸；无相机返回 null。 */
    fun pickPreviewSize(targetWidth: Int, targetHeight: Int): android.util.Size? {
        val cameraId = cachedCameraIds.firstOrNull() ?: return null
        return runCatching {
            val sizes = CameraCatalog.supportedPreviewSizes(context, cameraId)
            CameraCatalog.nearestSize(sizes, targetWidth, targetHeight)
        }.getOrNull()
    }

    /**
     * 打开第一个可用相机的预览会话。**阻塞**：必须在 IO 线程调用（UI 用 withContext(Dispatchers.IO)）。
     * @return null 表示请求已提交（异步 open 的最终结果通过 tick 的 camera.opened / cameraError 显示），
     *         否则为中文错误。
     */
    fun openCameraPreview(surface: Surface, targetWidth: Int, targetHeight: Int): String? {
        if (!Permissions.hasCamera(context)) {
            cameraError = "缺少 CAMERA 权限：相机预览面板降级。"
            return cameraError
        }
        val cameraId = cachedCameraIds.firstOrNull() ?: run {
            cameraError = "本机未枚举到相机：相机预览面板降级。"
            return cameraError
        }
        val width = if (targetWidth > 0) targetWidth else 1280
        val height = if (targetHeight > 0) targetHeight else 720
        val error = runCatching {
            cameraController.openForPreview(cameraId, surface, width, height)
        }.getOrElse { t ->
            Logx.w(TAG, "open camera preview failed", t)
            "打开相机预览失败：${t.javaClass.simpleName}: ${t.message}"
        }
        cameraRequested = error == null
        cameraError = error
        return error
    }

    fun isCameraOpen(): Boolean = runCatching { cameraController.isOpen() }.getOrDefault(false)

    fun closeCamera() {
        cameraRequested = false
        runCatching { cameraController.close() }
    }

    // ---------------------------------------------------------------------------------------------
    // 实测 ticker 刷新率
    // ---------------------------------------------------------------------------------------------

    private fun resetTickWindow() {
        tickIndex = 0
        tickSize = 0
        tickCount = 0L
        for (i in tickTimestamps.indices) tickTimestamps[i] = 0L
    }

    private fun recordTick(nowNanos: Long) {
        tickTimestamps[tickIndex] = nowNanos
        tickIndex = (tickIndex + 1) % TICK_RATE_WINDOW
        if (tickSize < TICK_RATE_WINDOW) tickSize++
        tickCount++
    }

    /** 滑动窗口实测刷新率；样本不足 3 个返回 0（不是把请求值当实测值）。 */
    private fun measuredTickHz(): Double {
        if (tickSize < 3) return 0.0
        val start = if (tickSize == TICK_RATE_WINDOW) tickIndex else 0
        val first = tickTimestamps[start]
        val last = tickTimestamps[(start + tickSize - 1) % TICK_RATE_WINDOW]
        val span = last - first
        return if (span <= 0L) 0.0 else (tickSize - 1) * 1_000_000_000.0 / span.toDouble()
    }
}
