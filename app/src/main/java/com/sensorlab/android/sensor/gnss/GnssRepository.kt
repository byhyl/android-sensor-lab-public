package com.sensorlab.android.sensor.gnss

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssClock
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.GnssClockRecord
import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.model.GnssMeasurementRecord
import com.sensorlab.android.core.model.GnssSatelliteRecord
import com.sensorlab.android.core.time.TimebaseMath
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.Logx
import java.util.concurrent.atomic.AtomicLong

/**
 * 原生 LocationManager 的 GNSS 访问层（owner: GNSS 模块）。不依赖 GMS、不使用隐藏 API。
 *
 * 线程模型：
 *  - 所有 framework 回调都在本类私有的 HandlerThread 上执行，绝不占用主线程；
 *  - 对 UI 暴露的 [snapshot] 只读取 @Volatile 字段与 AtomicLong，主线程可安全高频轮询；
 *  - 记录模块通过 [bindSession] / [setMeasurementListener] 注入会话序号与 sink，回调线程直接喂给
 *    SessionWriter 的有界队列（线程安全），不做任何主线程转发。
 *
 * 数据诚实性：
 *  - 没有权限/没有 provider 时 start() 返回明确的中文错误，绝不返回假数据；
 *  - 室内无星时状态文本就是"等待室外天空视野"，不会伪造定位；
 *  - 可选字段缺失时写 NaN / null 并保留 has* 标志。
 */
class GnssRepository(private val context: Context) {

    companion object {
        private const val TAG = "GnssRepository"

        /** 默认定位间隔（ms），与 RecordingConfig.gnssMinIntervalMs 默认值一致。 */
        const val DEFAULT_MIN_INTERVAL_MS = 1_000L

        /** 记录中表示"未知"的计数（卫星数等），绝不写 0 冒充真实值。 */
        const val UNKNOWN_COUNT = -1
    }

    /** 一次 GnssStatus 快照对应的卫星列表。 */
    data class SkySnapshot(
        val satellites: List<GnssSatelliteRecord>,
        val satelliteCount: Int,
        val usedInFixCount: Int,
        val maxCn0DbHz: Double?,
        val statusUpdateNanos: Long,
    )

    /**
     * UI 轮询用的不可变状态快照。
     *
     * 前 13 个字段是既有契约；后面的扩展字段全部带默认值，只增不改，供 GNSS 界面显示原始观测统计。
     */
    data class LiveState(
        val hasPermission: Boolean,
        val providerEnabled: Boolean,
        val providerPresent: Boolean,
        val lastLocation: GnssLocationRecord?,
        val sky: SkySnapshot?,
        val measurementCount: Long,
        val clockCount: Long,
        val nmeaCount: Long,
        val lastClock: GnssClockRecord?,
        val clockDiagnostics: String?,
        val running: Boolean,
        val statusTextZh: String,
        val errorMessage: String?,
        // ---- 以下为扩展字段（只增不改，带默认值） ----
        val locationCount: Long = 0L,
        val measurementAdrValidCount: Long = 0L,
        val measurementPseudorangeValidCount: Long = 0L,
        val clockDiscontinuityCount: Long = 0L,
        val satelliteStatusUpdateCount: Long = 0L,
        val lastMeasurementSatelliteCount: Int = 0,
        val measurementStatusNote: String? = null,
        val fixAgeSeconds: Double? = null,
        val locationSatelliteCount: Int = UNKNOWN_COUNT,
        val locationSatellitesUsedInFix: Int = UNKNOWN_COUNT,
        val supportsMeasurements: Boolean = false,
        val lastTtffMillis: Int? = null,
        val startWarnings: List<String> = emptyList(),
    )

    private data class CallbackSet(
        val onLocation: (GnssLocationRecord) -> Unit,
        val onClock: (GnssClockRecord) -> Unit,
        val onSky: (SkySnapshot) -> Unit,
        val onNmea: (utcMillis: Long, sentence: String, receiveNanos: Long) -> Unit,
        val onError: (String) -> Unit,
    )

    private val locationManager: LocationManager? = try {
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    } catch (t: Throwable) {
        Logx.w(TAG, "getSystemService(LOCATION_SERVICE) failed", t)
        null
    }

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var lastError: String? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var locationListener: LocationListener? = null
    private var statusCallback: GnssStatus.Callback? = null
    private var measurementCallback: GnssMeasurementsEvent.Callback? = null
    private var nmeaListener: OnNmeaMessageListener? = null
    private var singleUpdateListener: LocationListener? = null
    private var callbacks: CallbackSet? = null
    private val startWarningsBuffer = ArrayList<String>()

    // ---- 计数器（回调线程写、UI 线程读） ----
    private val locationCount = AtomicLong(0L)
    private val measurementCount = AtomicLong(0L)
    private val measurementAdrValidCount = AtomicLong(0L)
    private val measurementPseudorangeValidCount = AtomicLong(0L)
    private val measurementSeq = AtomicLong(0L)
    private val clockCount = AtomicLong(0L)
    private val clockDiscontinuityChanges = AtomicLong(0L)
    private val nmeaCount = AtomicLong(0L)
    private val skyUpdateSeq = AtomicLong(0L)
    private val fallbackSeq = AtomicLong(0L)

    // ---- 会话写入约定（记录模块注入） ----
    @Volatile private var sequencerSource: (() -> Long)? = null
    @Volatile private var sessionStartElapsedRealtimeNanos = 0L
    @Volatile private var measurementListener: ((GnssMeasurementRecord) -> Unit)? = null

    // ---- 最近一次状态（@Volatile 发布，UI 无锁读取） ----
    @Volatile private var lastLocation: GnssLocationRecord? = null
    @Volatile private var skySnapshot: SkySnapshot? = null
    @Volatile private var lastClock: GnssClockRecord? = null
    @Volatile private var clockDiagnostics: String? = null
    @Volatile private var lastMeasurementSatelliteCount = 0
    @Volatile private var measurementStatusNote: String? = null
    @Volatile private var lastDiscontinuityCount = Int.MIN_VALUE
    @Volatile private var lastTtffMillis: Int? = null
    @Volatile private var measurementCapabilityCache: Boolean? = null

    // ==================================================================================
    // 能力 / 权限 / provider 查询
    // ==================================================================================

    /**
     * 是否支持 GnssMeasurement 原始观测。
     *
     * API 31+ 用 GnssCapabilities.hasMeasurements()；更低版本（或能力查询失败时）在已授权的情况下
     * 用一次真实注册探测，结果缓存；权限/能力变化后调用 [invalidateCapabilityCache]。
     */
    fun supportsMeasurements(): Boolean {
        val cached = measurementCapabilityCache
        if (cached != null) return cached
        val lm = locationManager ?: return false
        val declared = GnssProbes.declaredMeasurements(lm)
        if (declared != null) {
            measurementCapabilityCache = declared
            return declared
        }
        if (!hasPermission()) return false
        val probed = GnssProbes.probeMeasurements(context, lm)
        measurementCapabilityCache = probed
        return probed
    }

    /** 清除能力缓存（权限变化、ACTION_GNSS_CAPABILITIES_CHANGED 后由 UI 调用）。 */
    fun invalidateCapabilityCache() {
        measurementCapabilityCache = null
    }

    fun hasPermission(): Boolean = Permissions.hasFineLocation(context)

    fun isGpsProviderPresent(): Boolean {
        val lm = locationManager ?: return false
        return try {
            lm.allProviders?.contains(LocationManager.GPS_PROVIDER) == true
        } catch (t: Throwable) {
            Logx.w(TAG, "getAllProviders failed", t)
            false
        }
    }

    fun isGpsProviderEnabled(): Boolean {
        val lm = locationManager ?: return false
        return try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
        } catch (t: Throwable) {
            Logx.w(TAG, "isProviderEnabled(GPS) failed", t)
            false
        }
    }

    // ==================================================================================
    // 记录模块注入接口（start() 契约未包含这些，作为扩展方法提供）
    // ==================================================================================

    /**
     * 绑定会话写入约定：seq 由会话共享 [com.sensorlab.android.core.model.Sequencer] 分配，
     * sessionElapsedNanos 以会话启动时刻为原点。未绑定时使用内部计数器，仅用于 UI 展示。
     */
    fun bindSession(sequencer: (() -> Long)?, sessionStartElapsedRealtimeNanos: Long) {
        sequencerSource = sequencer
        this.sessionStartElapsedRealtimeNanos = sessionStartElapsedRealtimeNanos
        lastDiscontinuityCount = Int.MIN_VALUE
    }

    /** 解除会话绑定（记录停止时调用）。 */
    fun clearSessionBinding() {
        sequencerSource = null
        sessionStartElapsedRealtimeNanos = 0L
    }

    /** 每条 GnssMeasurementRecord 的消费者（记录模块使用）。在 GNSS 回调线程上调用，必须线程安全。 */
    fun setMeasurementListener(listener: ((GnssMeasurementRecord) -> Unit)?) {
        measurementListener = listener
    }

    /** start() 期间的非致命注册警告（卫星状态/原始观测/NMEA 回调注册失败等），启动后可读取。 */
    fun startWarnings(): List<String> = synchronized(lock) { ArrayList(startWarningsBuffer) }

    // ==================================================================================
    // 启动 / 停止
    // ==================================================================================

    /**
     * 订阅 GPS 位置 + 卫星状态 +（可选）原始观测 +（可选）NMEA。
     *
     * 权限：本函数开头用 ContextCompat.checkSelfPermission(ACCESS_FINE_LOCATION) 做运行时校验，
     * 所有框架注册调用同时被 try/catch(Throwable) 包住（含 SecurityException）。
     * lint 的 MissingPermission 需要调用点直接可见权限检查，而这里的注册分散在 synchronized 块内，
     * 因此显式标注 SuppressLint 并在此说明依据，不掩盖任何真实的运行时风险。
     *
     * @return null 表示启动成功；否则为明确的中文错误原因。
     */
    @SuppressLint("MissingPermission")
    fun start(
        includeMeasurements: Boolean,
        includeNmea: Boolean,
        minIntervalMs: Long,
        minDistanceMeters: Float,
        onLocation: (GnssLocationRecord) -> Unit,
        onClock: (GnssClockRecord) -> Unit = {},
        onSky: (SkySnapshot) -> Unit = {},
        onNmea: (utcMillis: Long, sentence: String, receiveNanos: Long) -> Unit = { _, _, _ -> },
        onError: (String) -> Unit = {},
    ): String? {
        synchronized(lock) {
            if (running) return "GNSS 订阅已在运行中：如需更改参数请先停止。"
            val lm = locationManager
            if (lm == null) {
                lastError = "本机没有 LocationManager 服务：不支持 GNSS。"
                return lastError
            }
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                lastError = "缺少 ACCESS_FINE_LOCATION（精确定位）权限：无法订阅 GNSS 数据。"
                return lastError
            }
            val providers = try {
                lm.allProviders
            } catch (t: Throwable) {
                Logx.w(TAG, "getAllProviders failed", t)
                null
            }
            if (providers == null || !providers.contains(LocationManager.GPS_PROVIDER)) {
                lastError = "本机没有 GPS Provider：不支持卫星定位。"
                return lastError
            }

            startWarningsBuffer.clear()
            lastError = null
            measurementStatusNote = null
            lastTtffMillis = null
            // 新一次订阅从干净的计数开始；旧的状态快照同时清空，避免把上一次定位当成当前结果。
            resetLiveCounters()
            lastLocation = null
            skySnapshot = null
            lastClock = null
            clockDiagnostics = null
            lastMeasurementSatelliteCount = 0
            lastDiscontinuityCount = Int.MIN_VALUE

            val thread = HandlerThread("sensorlab-gnss")
            thread.start()
            val threadHandler = Handler(thread.looper)
            handlerThread = thread
            handler = threadHandler
            callbacks = CallbackSet(onLocation, onClock, onSky, onNmea, onError)

            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    handleLocation(location)
                }

                override fun onProviderDisabled(provider: String) {
                    if (provider == LocationManager.GPS_PROVIDER) {
                        reportError("GPS Provider 被系统关闭：等待用户重新开启系统定位。")
                    }
                }

                override fun onProviderEnabled(provider: String) {
                    if (provider == LocationManager.GPS_PROVIDER) Logx.i(TAG, "GPS provider enabled")
                }

                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            }
            locationListener = listener
            try {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    minIntervalMs.coerceAtLeast(0L),
                    minDistanceMeters.coerceAtLeast(0f),
                    listener,
                    thread.looper,
                )
            } catch (t: Throwable) {
                Logx.e(TAG, "requestLocationUpdates failed", t)
                stopLocked()
                return "注册 GPS 位置回调失败：${t.javaClass.simpleName}: ${t.message}"
            }

            // ---- 卫星状态（天空图 / C/N0 / 表格） ----
            val statusCb = object : GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(status: GnssStatus) {
                    handleSky(status)
                }

                override fun onFirstFix(ttffMillis: Int) {
                    lastTtffMillis = ttffMillis
                    Logx.i(TAG, "GNSS first fix, ttff=${ttffMillis} ms")
                }

                override fun onStarted() = Unit

                override fun onStopped() = Unit
            }
            val statusRegistered = try {
                lm.registerGnssStatusCallback(statusCb, threadHandler)
            } catch (t: Throwable) {
                Logx.w(TAG, "registerGnssStatusCallback failed", t)
                false
            }
            if (statusRegistered) {
                statusCallback = statusCb
            } else {
                startWarningsBuffer += "卫星状态回调注册失败：无法显示天空图 / C/N0 / 卫星列表。"
            }

            // ---- 原始观测（GnssClock + GnssMeasurement） ----
            if (includeMeasurements) {
                val supported = supportsMeasurements()
                if (!supported) {
                    startWarningsBuffer += "系统/设备未声明也未能探测到 GnssMeasurement 原始观测：仅记录定位结果与卫星状态。"
                } else {
                    @Suppress("DEPRECATION")
                    val cb = object : GnssMeasurementsEvent.Callback() {
                        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
                            handleMeasurements(event)
                        }

                        override fun onStatusChanged(status: Int) {
                            measurementStatusNote = measurementStatusText(status)
                        }
                    }
                    val ok = try {
                        lm.registerGnssMeasurementsCallback(cb, threadHandler)
                    } catch (t: Throwable) {
                        Logx.w(TAG, "registerGnssMeasurementsCallback failed", t)
                        false
                    }
                    if (ok) {
                        measurementCallback = cb
                    } else {
                        startWarningsBuffer += "原始观测回调注册失败（设备可能未开放 GnssMeasurement）：不产生观测行。"
                    }
                }
            }

            // ---- NMEA（可选） ----
            if (includeNmea) {
                val nmea = OnNmeaMessageListener { message, timestamp -> handleNmea(message, timestamp) }
                val ok = try {
                    lm.addNmeaListener(nmea, threadHandler)
                } catch (t: Throwable) {
                    Logx.w(TAG, "addNmeaListener failed", t)
                    false
                }
                if (ok) {
                    nmeaListener = nmea
                } else {
                    startWarningsBuffer += "NMEA 回调注册失败（系统/厂商未开放 NMEA）：不记录 gnss/nmea.csv。"
                }
            }

            running = true
            Logx.i(TAG, "GNSS started interval=${minIntervalMs}ms distance=${minDistanceMeters}m warnings=${startWarningsBuffer.size}")
            return null
        }
    }

    /** 注销全部回调并停止后台线程；可安全重复调用。 */
    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        running = false
        val lm = locationManager
        try {
            locationListener?.let { lm?.removeUpdates(it) }
        } catch (t: Throwable) {
            Logx.w(TAG, "removeUpdates failed", t)
        }
        try {
            statusCallback?.let { lm?.unregisterGnssStatusCallback(it) }
        } catch (t: Throwable) {
            Logx.w(TAG, "unregisterGnssStatusCallback failed", t)
        }
        try {
            measurementCallback?.let { lm?.unregisterGnssMeasurementsCallback(it) }
        } catch (t: Throwable) {
            Logx.w(TAG, "unregisterGnssMeasurementsCallback failed", t)
        }
        try {
            nmeaListener?.let { lm?.removeNmeaListener(it) }
        } catch (t: Throwable) {
            Logx.w(TAG, "removeNmeaListener failed", t)
        }
        try {
            singleUpdateListener?.let { lm?.removeUpdates(it) }
        } catch (t: Throwable) {
            Logx.w(TAG, "removeUpdates(single) failed", t)
        }
        locationListener = null
        statusCallback = null
        measurementCallback = null
        nmeaListener = null
        singleUpdateListener = null
        callbacks = null
        measurementListener = null
        handler?.removeCallbacksAndMessages(null)
        try {
            handlerThread?.quitSafely()
        } catch (t: Throwable) {
            Logx.w(TAG, "quitSafely failed", t)
        }
        handlerThread = null
        handler = null
        Logx.i(TAG, "GNSS stopped")
    }

    /** 清空本次订阅的计数器；stop 后保留上一次统计，下次 start 时归零。 */
    private fun resetLiveCounters() {
        locationCount.set(0L)
        measurementCount.set(0L)
        measurementAdrValidCount.set(0L)
        measurementPseudorangeValidCount.set(0L)
        measurementSeq.set(0L)
        clockCount.set(0L)
        clockDiscontinuityChanges.set(0L)
        nmeaCount.set(0L)
        skyUpdateSeq.set(0L)
    }

    // ==================================================================================
    // 单次定位
    // ==================================================================================

    /**
     * 请求一次新的定位（实验室界面的"单次定位"按钮）。返回 false 时 errorMessage 说明原因。
     *
     * 权限：函数开头用 ContextCompat.checkSelfPermission(ACCESS_FINE_LOCATION) 做运行时校验，
     * 请求调用整体 try/catch(Throwable)（含 SecurityException）；lint 的 MissingPermission 需要
     * 调用点直接可见权限检查，而这里分 API 30/30- 两条分支，故显式标注 SuppressLint 并说明依据。
     */
    @SuppressLint("MissingPermission")
    fun requestSingleUpdate(): Boolean {
        val lm = locationManager
        if (lm == null) {
            lastError = "本机没有 LocationManager 服务：不支持 GNSS。"
            return false
        }
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            lastError = "缺少 ACCESS_FINE_LOCATION（精确定位）权限：无法请求单次定位。"
            return false
        }
        if (!isGpsProviderPresent()) {
            lastError = "本机没有 GPS Provider：不支持卫星定位。"
            return false
        }
        if (!isGpsProviderEnabled()) {
            lastError = "系统定位/GPS 开关已关闭：单次定位请求不会返回结果，请先在系统设置中开启位置信息。"
            return false
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lm.getCurrentLocation(
                    LocationManager.GPS_PROVIDER,
                    null,
                    ContextCompat.getMainExecutor(context),
                ) { location ->
                    if (location != null) {
                        lastError = null
                        handleLocation(location)
                    } else {
                        lastError = "单次定位请求已发出但系统未返回位置（仍在搜星，或系统缓存为空）。"
                    }
                }
                true
            } else {
                @Suppress("DEPRECATION")
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        singleUpdateListener = null
                        try {
                            lm.removeUpdates(this)
                        } catch (t: Throwable) {
                            Logx.w(TAG, "removeUpdates after single update failed", t)
                        }
                        lastError = null
                        handleLocation(location)
                    }

                    override fun onProviderDisabled(provider: String) {
                        singleUpdateListener = null
                        lastError = "GPS Provider 被系统关闭：单次定位未完成。"
                    }

                    override fun onProviderEnabled(provider: String) = Unit

                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                }
                singleUpdateListener = listener
                lm.requestSingleUpdate(LocationManager.GPS_PROVIDER, listener, Looper.getMainLooper())
                true
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "requestSingleUpdate failed", t)
            lastError = "单次定位请求失败：${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    // ==================================================================================
    // UI 快照
    // ==================================================================================

    /** 不可变状态快照；只读 @Volatile 字段与原子计数，主线程可安全调用。 */
    fun snapshot(): LiveState {
        val permitted = hasPermission()
        val present = isGpsProviderPresent()
        val enabled = isGpsProviderEnabled()
        val location = lastLocation
        val sky = skySnapshot
        val fixAge = location?.let {
            (SystemClock.elapsedRealtimeNanos() - it.timestampNanos) / 1_000_000_000.0
        }
        return LiveState(
            hasPermission = permitted,
            providerEnabled = enabled,
            providerPresent = present,
            lastLocation = location,
            sky = sky,
            measurementCount = measurementCount.get(),
            clockCount = clockCount.get(),
            nmeaCount = nmeaCount.get(),
            lastClock = lastClock,
            clockDiagnostics = clockDiagnostics,
            running = running,
            statusTextZh = statusTextZh(permitted, present, enabled, location, sky, fixAge),
            errorMessage = lastError,
            locationCount = locationCount.get(),
            measurementAdrValidCount = measurementAdrValidCount.get(),
            measurementPseudorangeValidCount = measurementPseudorangeValidCount.get(),
            clockDiscontinuityCount = clockDiscontinuityChanges.get(),
            satelliteStatusUpdateCount = skyUpdateSeq.get(),
            lastMeasurementSatelliteCount = lastMeasurementSatelliteCount,
            measurementStatusNote = measurementStatusNote,
            fixAgeSeconds = fixAge,
            locationSatelliteCount = location?.satelliteCount ?: UNKNOWN_COUNT,
            locationSatellitesUsedInFix = location?.satellitesUsedInFix ?: UNKNOWN_COUNT,
            supportsMeasurements = supportsMeasurements(),
            lastTtffMillis = lastTtffMillis,
            startWarnings = startWarnings(),
        )
    }

    private fun statusTextZh(
        permitted: Boolean,
        present: Boolean,
        enabled: Boolean,
        location: GnssLocationRecord?,
        sky: SkySnapshot?,
        fixAgeSeconds: Double?,
    ): String {
        if (!permitted) return "缺少精确定位权限：暂无 GNSS 数据"
        if (!present) return "本机没有 GPS Provider：不支持卫星定位"
        if (!enabled) return "系统定位/GPS 开关已关闭：请在系统设置中开启位置信息"
        if (!running) return "未订阅：点击“开始监测”后接收 GNSS 数据（前台采集）"
        if (location == null) {
            val visible = sky?.satelliteCount ?: 0
            return if (visible <= 0) {
                "等待室外天空视野，暂无定位（室内无星属正常，请到室外复测）"
            } else {
                "已见 $visible 颗卫星，尚未定位（等待星历与首次定位）"
            }
        }
        val used = when {
            location.satellitesUsedInFix >= 0 -> location.satellitesUsedInFix
            sky != null -> sky.usedInFixCount
            else -> UNKNOWN_COUNT
        }
        val usedText = if (used >= 0) used.toString() else "未知"
        val ageText = if (fixAgeSeconds != null) "${Fmt.number(fixAgeSeconds, 1)} s 前" else "未知"
        return "已定位，参与解算卫星 $usedText 颗（最近更新 $ageText）"
    }

    // ==================================================================================
    // 回调处理（全部在 GNSS HandlerThread 上执行）
    // ==================================================================================

    private fun handleLocation(location: Location) {
        try {
            val receive = SystemClock.elapsedRealtimeNanos()
            val record = toLocationRecord(location, receive)
            lastLocation = record
            locationCount.incrementAndGet()
            lastError = null
            callbacks?.onLocation?.invoke(record)
        } catch (t: Throwable) {
            reportError("定位回调处理异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun handleSky(status: GnssStatus) {
        try {
            val receive = SystemClock.elapsedRealtimeNanos()
            val statusNanos = SystemClock.elapsedRealtimeNanos()
            val updateSeq = skyUpdateSeq.incrementAndGet()
            val count = status.satelliteCount
            val records = ArrayList<GnssSatelliteRecord>(count)
            var usedInFix = 0
            var maxCn0 = Double.NaN
            for (index in 0 until count) {
                val constellation = status.getConstellationType(index)
                val cn0 = status.getCn0DbHz(index).toDouble()
                val elevation = status.getElevationDegrees(index)
                val azimuth = status.getAzimuthDegrees(index)
                // AOSP GnssStatus 没有 elevation/azimuth 的 has* 标志：以"数值是否落在物理区间"作为
                // 可用性判据，越界即标 available=false，绝不把缺省 0 当成真实观测。
                val elevationAvailable = elevation.isFinite() && elevation >= -90f && elevation <= 90f
                val azimuthAvailable = azimuth.isFinite() && azimuth >= -360f && azimuth <= 360f
                val hasCarrier = try {
                    status.hasCarrierFrequencyHz(index)
                } catch (t: Throwable) {
                    false
                }
                val carrier = if (hasCarrier) status.getCarrierFrequencyHz(index) else Float.NaN
                val used = try {
                    status.usedInFix(index)
                } catch (t: Throwable) {
                    false
                }
                if (used) usedInFix++
                if (cn0.isFinite() && (maxCn0.isNaN() || cn0 > maxCn0)) maxCn0 = cn0
                // GnssStatus.getBasebandCn0DbHz / hasBasebandCn0DbHz 自 API 30 起：
                // SDK 守卫、has 判断与 getter 写在同一分支内（lint NewApi 可见）。
                var hasBaseband = false
                var baseband: Float? = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    hasBaseband = try {
                        status.hasBasebandCn0DbHz(index)
                    } catch (t: Throwable) {
                        false
                    }
                    if (hasBaseband) {
                        baseband = try {
                            status.getBasebandCn0DbHz(index)
                        } catch (t: Throwable) {
                            Float.NaN
                        }
                    }
                }
                val hasEphemeris = try {
                    status.hasEphemerisData(index)
                } catch (t: Throwable) {
                    false
                }
                val hasAlmanac = try {
                    status.hasAlmanacData(index)
                } catch (t: Throwable) {
                    false
                }
                val svid = try {
                    status.getSvid(index)
                } catch (t: Throwable) {
                    UNKNOWN_COUNT
                }
                records += GnssSatelliteRecord(
                    seq = nextSeq(),
                    receiveNanos = receive,
                    sessionElapsedNanos = sessionElapsed(receive),
                    statusUpdateSeq = updateSeq,
                    statusElapsedRealtimeNanos = statusNanos,
                    constellationType = constellation,
                    constellationName = GnssMeasurementParser.constellationName(constellation),
                    svid = svid,
                    cn0DbHz = cn0.toFloat(),
                    elevationDeg = elevation,
                    elevationAvailable = elevationAvailable,
                    azimuthDeg = azimuth,
                    azimuthAvailable = azimuthAvailable,
                    carrierFrequencyHz = carrier,
                    carrierFrequencyAvailable = hasCarrier,
                    usedInFix = used,
                    hasEphemeris = hasEphemeris,
                    hasAlmanac = hasAlmanac,
                    basebandCn0DbHz = baseband,
                    hasBasebandCn0 = hasBaseband,
                )
            }
            val snapshot = SkySnapshot(
                satellites = records,
                satelliteCount = count,
                usedInFixCount = usedInFix,
                maxCn0DbHz = if (maxCn0.isNaN()) null else maxCn0,
                statusUpdateNanos = statusNanos,
            )
            skySnapshot = snapshot
            callbacks?.onSky?.invoke(snapshot)
        } catch (t: Throwable) {
            reportError("卫星状态回调处理异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun handleMeasurements(event: GnssMeasurementsEvent) {
        try {
            val receive = SystemClock.elapsedRealtimeNanos()
            val clock = event.clock
            val previous = lastClock
            val discontinuity = clock.hardwareClockDiscontinuityCount
            val clockChanged = previous == null ||
                previous.timeNanos != clock.timeNanos ||
                previous.hardwareClockDiscontinuityCount != discontinuity
            val currentCallbacks = callbacks
            if (clockChanged) {
                val previousDiscontinuity = lastDiscontinuityCount
                if (previousDiscontinuity != Int.MIN_VALUE && discontinuity != previousDiscontinuity) {
                    clockDiscontinuityChanges.incrementAndGet()
                }
                lastDiscontinuityCount = discontinuity
                val clockRecord = GnssMeasurementParser.parseClock(clock, nextSeq(), receive, sessionElapsed(receive))
                clockCount.incrementAndGet()
                lastClock = clockRecord
                updateClockDiagnostics(clock, receive)
                currentCallbacks?.onClock?.invoke(clockRecord)
            }
            val listener = measurementListener
            var count = 0
            for (measurement in event.measurements) {
                count++
                val record = GnssMeasurementParser.parseMeasurement(
                    measurement = measurement,
                    clock = clock,
                    seq = nextSeq(),
                    receiveNanos = receive,
                    sessionElapsedNanos = sessionElapsed(receive),
                    measurementSeq = measurementSeq.incrementAndGet(),
                )
                measurementCount.incrementAndGet()
                if (record.hasAccumulatedDeltaRangeMeters) measurementAdrValidCount.incrementAndGet()
                if (record.pseudorangeValid) measurementPseudorangeValidCount.incrementAndGet()
                listener?.invoke(record)
            }
            lastMeasurementSatelliteCount = count
        } catch (t: Throwable) {
            reportError("原始观测回调处理异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun handleNmea(message: String, timestampMillis: Long) {
        try {
            val receive = SystemClock.elapsedRealtimeNanos()
            nmeaCount.incrementAndGet()
            // 框架文档：OnNmeaMessageListener 的 timestamp 是 GNSS 芯片上报的定位时刻，
            // 单位 Unix 毫秒（UTC，自 1970-01-01 起）。这里原样写入，不改写、不推断。
            callbacks?.onNmea?.invoke(timestampMillis, message, receive)
        } catch (t: Throwable) {
            reportError("NMEA 回调处理异常：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun updateClockDiagnostics(clock: GnssClock, receiveElapsedRealtimeNanos: Long) {
        clockDiagnostics = try {
            val hasBias = clock.hasBiasNanos()
            val hasLeap = clock.hasLeapSecond()
            val offset = TimebaseMath.gnssToBoottimeOffsetNanos(
                receiveElapsedRealtimeNanos,
                clock.timeNanos,
                clock.fullBiasNanos,
                hasBias,
                if (hasBias) clock.biasNanos else 0.0,
                hasLeap,
                if (hasLeap) clock.leapSecond else 0,
            )
            if (!offset.valid) {
                "GNSS→BOOTTIME 诊断不可用：${offset.note}"
            } else {
                "GNSS→BOOTTIME 诊断偏移 = ${Fmt.number(offset.offsetNanos, 1)} ns" +
                    "（method=${offset.method}，uncertainty=±∞）：该值同时包含 GPS 纪元与 BOOTTIME 纪元的" +
                    "固定差以及 GNSS 回调延迟，只用于同步诊断，未用于改写任何原始时间戳。"
            }
        } catch (t: Throwable) {
            "GNSS→BOOTTIME 诊断计算失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun reportError(message: String) {
        lastError = message
        Logx.w(TAG, message)
        try {
            callbacks?.onError?.invoke(message)
        } catch (t: Throwable) {
            Logx.w(TAG, "onError callback failed", t)
        }
    }

    private fun measurementStatusText(status: Int): String = when (status) {
        GnssMeasurementsEvent.Callback.STATUS_READY -> "原始观测回调就绪（STATUS_READY）"
        GnssMeasurementsEvent.Callback.STATUS_NOT_SUPPORTED -> "设备不支持原始观测（STATUS_NOT_SUPPORTED）"
        GnssMeasurementsEvent.Callback.STATUS_NOT_ALLOWED -> "原始观测未被允许（STATUS_NOT_ALLOWED：缺权限或系统限制）"
        GnssMeasurementsEvent.Callback.STATUS_LOCATION_DISABLED -> "系统定位已关闭（STATUS_LOCATION_DISABLED）"
        else -> "原始观测回调状态未知（$status）"
    }

    // ==================================================================================
    // Location -> GnssLocationRecord
    // ==================================================================================

    private fun toLocationRecord(location: Location, receiveNanos: Long): GnssLocationRecord {
        val hasAltitude = try {
            location.hasAltitude()
        } catch (t: Throwable) {
            false
        }
        val hasSpeed = try {
            location.hasSpeed()
        } catch (t: Throwable) {
            false
        }
        val hasBearing = try {
            location.hasBearing()
        } catch (t: Throwable) {
            false
        }
        val hasAccuracy = try {
            location.hasAccuracy()
        } catch (t: Throwable) {
            false
        }
        // hasVerticalAccuracy / hasSpeedAccuracy / hasBearingAccuracy 自 API 26 起（minSdk 26 满足）。
        val hasVerticalAccuracy = try {
            location.hasVerticalAccuracy()
        } catch (t: Throwable) {
            false
        }
        val hasSpeedAccuracy = try {
            location.hasSpeedAccuracy()
        } catch (t: Throwable) {
            false
        }
        val hasBearingAccuracy = try {
            location.hasBearingAccuracy()
        } catch (t: Throwable) {
            false
        }
        // MSL 高度自 API 34 起；SDK 守卫、has 判断与 getter 写在同一分支内（lint NewApi 可见），
        // 低版本如实标记不可用，不伪造 0。
        var hasMslAltitude = false
        var mslAltitude: Double? = null
        var mslAccuracy: Float? = null
        if (Build.VERSION.SDK_INT >= 34) {
            hasMslAltitude = try {
                location.hasMslAltitude()
            } catch (t: Throwable) {
                false
            }
            if (hasMslAltitude) {
                mslAltitude = try {
                    location.mslAltitudeMeters
                } catch (t: Throwable) {
                    Double.NaN
                }
            }
            val hasMslAccuracy = try {
                location.hasMslAltitudeAccuracy()
            } catch (t: Throwable) {
                false
            }
            if (hasMslAccuracy) {
                mslAccuracy = try {
                    location.mslAltitudeAccuracyMeters
                } catch (t: Throwable) {
                    Float.NaN
                }
            }
        }
        val isMock = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                location.isMock
            } else {
                @Suppress("DEPRECATION")
                location.isFromMockProvider
            }
        } catch (t: Throwable) {
            false
        }
        val extras: Bundle? = try {
            location.extras
        } catch (t: Throwable) {
            null
        }
        val satellitesExtra = readIntExtra(extras, "satellites", UNKNOWN_COUNT)
        val ttffExtra = readIntExtra(extras, "ttff", UNKNOWN_COUNT)
        val sky = skySnapshot
        val satelliteCount = sky?.satelliteCount ?: UNKNOWN_COUNT
        val usedInFix = when {
            satellitesExtra >= 0 -> satellitesExtra
            sky != null -> sky.usedInFixCount
            else -> UNKNOWN_COUNT
        }
        val provider = try {
            location.provider ?: "unknown"
        } catch (t: Throwable) {
            "unknown"
        }
        return GnssLocationRecord(
            seq = nextSeq(),
            timestampNanos = try {
                location.elapsedRealtimeNanos
            } catch (t: Throwable) {
                receiveNanos
            },
            clockDomain = com.sensorlab.android.core.model.ClockDomain.BOOTTIME,
            receiveNanos = receiveNanos,
            sessionElapsedNanos = sessionElapsed(receiveNanos),
            provider = provider,
            utcTimeMillis = try {
                location.time
            } catch (t: Throwable) {
                0L
            },
            elapsedRealtimeNanosNative = try {
                location.elapsedRealtimeNanos
            } catch (t: Throwable) {
                receiveNanos
            },
            latitudeDeg = try {
                location.latitude
            } catch (t: Throwable) {
                Double.NaN
            },
            longitudeDeg = try {
                location.longitude
            } catch (t: Throwable) {
                Double.NaN
            },
            altitudeEllipsoidM = if (hasAltitude) {
                try {
                    location.altitude
                } catch (t: Throwable) {
                    Double.NaN
                }
            } else {
                Double.NaN
            },
            hasAltitude = hasAltitude,
            mslAltitudeM = mslAltitude,
            hasMslAltitude = hasMslAltitude,
            mslAltitudeAccuracyM = mslAccuracy,
            speedMps = if (hasSpeed) {
                try {
                    location.speed.toDouble()
                } catch (t: Throwable) {
                    Double.NaN
                }
            } else {
                Double.NaN
            },
            hasSpeed = hasSpeed,
            bearingDeg = if (hasBearing) {
                try {
                    location.bearing.toDouble()
                } catch (t: Throwable) {
                    Double.NaN
                }
            } else {
                Double.NaN
            },
            hasBearing = hasBearing,
            bearingAccuracyDeg = if (hasBearingAccuracy) {
                try {
                    location.bearingAccuracyDegrees
                } catch (t: Throwable) {
                    Float.NaN
                }
            } else {
                null
            },
            hasBearingAccuracy = hasBearingAccuracy,
            horizontalAccuracyM = if (hasAccuracy) {
                try {
                    location.accuracy.toDouble()
                } catch (t: Throwable) {
                    Double.NaN
                }
            } else {
                Double.NaN
            },
            hasHorizontalAccuracy = hasAccuracy,
            verticalAccuracyM = if (hasVerticalAccuracy) {
                try {
                    location.verticalAccuracyMeters.toDouble()
                } catch (t: Throwable) {
                    null
                }
            } else {
                null
            },
            hasVerticalAccuracy = hasVerticalAccuracy,
            speedAccuracyMps = if (hasSpeedAccuracy) {
                try {
                    location.speedAccuracyMetersPerSecond
                } catch (t: Throwable) {
                    null
                }
            } else {
                null
            },
            hasSpeedAccuracy = hasSpeedAccuracy,
            isMock = isMock,
            satelliteCount = satelliteCount,
            satellitesUsedInFix = usedInFix,
            ttffMillis = if (ttffExtra >= 0) ttffExtra else null,
        )
    }

    private fun readIntExtra(extras: Bundle?, key: String, default: Int): Int {
        if (extras == null) return default
        return try {
            if (!extras.containsKey(key)) default else extras.getInt(key, default)
        } catch (t: Throwable) {
            default
        }
    }

    // ==================================================================================
    // 会话序号 / 时间戳辅助
    // ==================================================================================

    private fun nextSeq(): Long = sequencerSource?.invoke() ?: fallbackSeq.incrementAndGet()

    private fun sessionElapsed(receiveNanos: Long): Long {
        val start = sessionStartElapsedRealtimeNanos
        return if (start == 0L) receiveNanos else receiveNanos - start
    }
}
