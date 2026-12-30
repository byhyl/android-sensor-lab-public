package com.sensorlab.android.sensor.imu

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.ClockDomain
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.SensorSample
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.core.viz.ChartBuffer
import com.sensorlab.android.core.viz.ChartSeries
import com.sensorlab.android.core.viz.MultiChartBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Live IMU Lab engine (owner: IMU module).
 *
 * Decouples acquisition from the Compose UI: sensor callbacks only write into per channel ring
 * buffers and volatile fields, and the UI polls [snapshot] from a LaunchedEffect at display rate
 * (about 20 Hz). A 400 Hz stream therefore never drives a recomposition per sample.
 *
 * Threading model:
 *  - Framework callbacks run on SensorManager's threads; they never touch Compose state.
 *  - [start], [stop], [snapshot] and [chartBuffer] are called from the main thread; the mutable
 *    collections are guarded by a monitor, the per channel payload fields are volatile.
 *  - Rate measurement uses a sliding window of receive timestamps (count / elapsed span), so the
 *    observed rate is always a measured value, never derived from the requested one.
 */
class ImuLabController(private val context: Context) {

    companion object {
        private const val TAG = "ImuLabController"
        private const val CHART_CAPACITY = 1024
        private const val CHART_SERIES = 3
        private const val RATE_WINDOW = 128

        /** Bounded gyro feed for the 3D attitude integrator (about 40 s at 100 Hz). */
        private const val INTEGRATION_QUEUE_CAPACITY = 4096
    }

    data class ChannelState(
        val channelKey: String,
        val labelZh: String,
        val available: Boolean,
        val sensorName: String?,
        val vendor: String?,
        val unit: String,
        val valueLabels: List<String>,
        val isUncalibrated: Boolean,
        val isOnChange: Boolean,
        val declaredMaxRateHz: Double?,
        val minDelayUs: Int,
        val requestedRateHz: Int,
        val observedRateHz: Double,
        val lastValues: DoubleArray,
        val lastBias: DoubleArray?,
        val lastAccuracy: Int,
        val lastTimestampNanos: Long,
        val lastReceiveNanos: Long,
        val sampleCount: Long,
    )

    /** Immutable snapshot polled by the UI (~20 Hz). */
    data class LiveState(
        val running: Boolean,
        val requestedRateHz: Int,
        val permissionWarning: String?,
        val channels: List<ChannelState>,
        val attitude: AttitudeSample?,
        val errorMessage: String?,
        /** Channel that feeds the attitude section (rotation vector family), null when unavailable. */
        val attitudeSourceChannel: String? = null,
        /** Why the attitude section has no sample yet; null once a quaternion is available. */
        val attitudeNote: String? = null,
        /** Number of sensor listeners currently registered (includes the attitude-only source). */
        val registeredChannelCount: Int = 0,
        /** Rate clamping / permission / registration notes produced by the last start. */
        val notes: List<String> = emptyList(),
        /** Gyroscope channel feeding the 3D attitude integrator; null when no gyro is available. */
        val attitudeIntegrationChannel: String? = null,
        /** Samples dropped from the integration feed because the UI polled too slowly. */
        val attitudeIntegrationDropped: Long = 0L,
        val initialAttitude: AttitudeSample? = null,
    )

    data class AttitudeSample(
        val quaternion: Quaternion,
        val euler: EulerAngles,
        val accuracyRad: Double?,
        val timestampNanos: Long,
        val sourceChannel: String,
    )

    /**
     * One gyroscope sample captured for the 3D attitude integrator (own feed; never mixed into the
     * channel charts or the recording sink).
     *
     * [valuesRadPerSec] is already calibrated: for TYPE_GYROSCOPE_UNCALIBRATED the framework bias
     * estimate is subtracted here, so the pure AttitudeIntegrator only has to remove residual
     * static bias. The bias is kept for diagnostics.
     */
    data class AttitudeGyroSample(
        val timestampNanos: Long,
        val valuesRadPerSec: DoubleArray,
        val frameworkBiasRadPerSec: DoubleArray?,
        val accuracy: Int,
    )

    /** Vendor private sensor (Sensor.TYPE_DEVICE_PRIVATE_BASE and above). Values are never interpreted. */
    data class VendorSensorInfo(
        val sensorType: Int,
        val stringType: String,
        val name: String,
        val vendor: String,
        val version: Int,
        val reportingMode: String,
        val minDelayUs: Int,
        val maxRange: Float,
        val resolution: Float,
    )

    /** Result of a real registration probe of a vendor private sensor. */
    data class VendorProbeResult(
        val info: VendorSensorInfo,
        val registerSucceeded: Boolean,
        val samplesReceived: Int,
        val lastValues: DoubleArray,
        val accuracy: Int,
        val elapsedMillis: Long,
        val error: String?,
    ) {
        /** Only "enabled" when the registration succeeded AND data actually arrived. */
        val hasData: Boolean get() = registerSucceeded && samplesReceived > 0
    }

    private val appContext: Context = context.applicationContext
    private val manager: SensorManager? = SensorCatalog.sensorManager(appContext)
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val runtimes = LinkedHashMap<String, ChannelRuntime>()
    private val activeListeners = ArrayList<SensorEventListener>()
    private var discovered: List<DiscoveredImuChannel> = emptyList()

    @Volatile private var running: Boolean = false
    @Volatile private var requestedRateHz: Int = 0
    @Volatile private var permissionWarning: String? = null
    @Volatile private var errorMessage: String? = null
    @Volatile private var notes: List<String> = emptyList()
    @Volatile private var registeredChannelCount: Int = 0
    @Volatile private var attitude: AttitudeSample? = null
    @Volatile private var initialAttitude: AttitudeSample? = null
    @Volatile private var attitudeSourceKey: String? = null
    @Volatile private var liveStartElapsedNanos: Long = 0L
    @Volatile private var sinkForward: ((SensorSample) -> Unit)? = null

    // ---- 3D 姿态积分器专用陀螺数据源（与通道选择解耦，只喂 AttitudeGyroSample） ----
    private val integrationLock = Any()
    private val integrationQueue = ArrayDeque<AttitudeGyroSample>()
    @Volatile private var integrationChannelKey: String? = null
    @Volatile private var integrationDroppedSamples: Long = 0L

    private val sequencer = AtomicLong(0)

    // Vendor custom sensor probe state (main thread + monitor).
    private var probeState: ProbeState? = null

    private class ChannelRuntime(
        val spec: ImuChannelSpec,
        seriesCount: Int,
        chartCapacity: Int,
        rateWindowCapacity: Int,
    ) {
        val chart = MultiChartBuffer(seriesCount, chartCapacity)
        val rateWindow = RateWindow(rateWindowCapacity)
        val sampleCount = AtomicLong(0)
        @Volatile var lastValues: DoubleArray = DoubleArray(0)
        @Volatile var lastBias: DoubleArray? = null
        @Volatile var lastAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
        @Volatile var lastTimestampNanos: Long = 0L
        @Volatile var lastReceiveNanos: Long = 0L
    }

    /** Fixed size sliding window of receive timestamps used to measure the observed rate. */
    private class RateWindow(private val capacity: Int) {
        private val timestamps = LongArray(capacity)
        private var head = 0
        private var size = 0

        fun add(timestampNanos: Long) {
            synchronized(this) {
                timestamps[head] = timestampNanos
                head = (head + 1) % capacity
                if (size < capacity) size++
            }
        }

        fun reset() {
            synchronized(this) {
                head = 0
                size = 0
            }
        }

        /** Measured samples per second over the window; 0.0 until at least 3 samples exist. */
        fun rateHz(): Double {
            synchronized(this) {
                if (size < 3) return 0.0
                val start = if (size == capacity) head else 0
                val first = timestamps[start]
                val last = timestamps[(start + size - 1) % capacity]
                val span = last - first
                if (span <= 0L) return 0.0
                return (size - 1) * 1_000_000_000.0 / span.toDouble()
            }
        }
    }

    private class ProbeState(val sensor: Sensor) {
        val samples = AtomicInteger(0)
        @Volatile var lastValues: DoubleArray = DoubleArray(0)
        @Volatile var lastAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
        @Volatile var startedAtNanos: Long = 0L
        @Volatile var listener: SensorEventListener? = null
        @Volatile var finishRunnable: Runnable? = null
    }

    // ---------------------------------------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------------------------------------

    /** All 11 supported channels resolved against this device (no registration is performed). */
    fun availableChannels(): List<ChannelState> {
        val discovered = ensureDiscovered()
        val runtimeSnapshot = synchronized(lock) { LinkedHashMap(runtimes) }
        return discovered.map { channel -> buildChannelState(channel, runtimeSnapshot[channel.spec.channelKey]) }
    }

    /** Re-enumerates the platform sensors (dynamic sensors may appear / disappear). */
    fun refreshChannels(): List<ChannelState> {
        synchronized(lock) {
            discovered = runCatching { ImuChannels.discover(appContext) }.getOrElse { t ->
                Logx.w(TAG, "refreshChannels failed", t)
                discovered
            }
        }
        return availableChannels()
    }

    private fun ensureDiscovered(): List<DiscoveredImuChannel> {
        synchronized(lock) {
            if (discovered.isEmpty()) {
                discovered = runCatching { ImuChannels.discover(appContext) }.getOrElse { t ->
                    Logx.e(TAG, "IMU discovery failed", t)
                    emptyList()
                }
            }
            return ArrayList(discovered)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    fun isRunning(): Boolean = running

    /**
     * Starts streaming the selected channels. [sink] receives live samples when non null (recording
     * forwarding); it is invoked on the sensor callback thread and must be non blocking.
     *
     * The best available rotation-vector-family sensor is also registered (even when the user did not
     * select it) so that the attitude section can work; its samples only reach [sink] when the channel
     * is part of [selectedChannels], so a recording selection is never widened silently.
     *
     * @return null on success, otherwise a human readable error (also stored in [snapshot]).
     */
    fun start(
        selectedChannels: List<String>,
        requestedRateHz: Int,
        sink: ((SensorSample) -> Unit)? = null,
    ): String? {
        stopInternal(keepRuntimeData = false)
        val manager = this.manager ?: return fail("SensorManager 不可用，无法启动 IMU 实时采集")
        val selection = selectedChannels.distinct()
        if (selection.isEmpty()) return fail("未选择任何 IMU 通道")
        val all = ensureDiscovered()
        val byKey = all.associateBy { it.spec.channelKey }
        val selectedResolved = selection.mapNotNull { key ->
            byKey[key]?.takeIf { it.available && it.sensor != null }
        }
        if (selectedResolved.isEmpty()) {
            return fail("所选通道在本机均不可用：${selection.joinToString("、")}")
        }
        val attitudeChannel = ImuChannels.ATTITUDE_CANDIDATES.firstNotNullOfOrNull { key ->
            byKey[key]?.takeIf { it.available && it.sensor != null }
        }
        // The 3D attitude integrator needs the raw gyro stream even when the user did not select it,
        // exactly like the attitude source above: registering it must never widen a recording
        // selection, so its samples only reach the sink when the channel is selected.
        val integrationChannel = ImuChannels.INTEGRATION_CANDIDATES.firstNotNullOfOrNull { key ->
            byKey[key]?.takeIf { it.available && it.sensor != null }
        }
        val toRegister = LinkedHashMap<String, DiscoveredImuChannel>()
        selectedResolved.forEach { toRegister[it.spec.channelKey] = it }
        if (attitudeChannel != null) toRegister.putIfAbsent(attitudeChannel.spec.channelKey, attitudeChannel)
        if (integrationChannel != null) toRegister.putIfAbsent(integrationChannel.spec.channelKey, integrationChannel)
        synchronized(integrationLock) {
            integrationQueue.clear()
            integrationDroppedSamples = 0L
        }
        integrationChannelKey = null

        val rate = requestedRateHz.coerceAtLeast(0)
        val startNotes = ArrayList<String>()
        val skipped = selection.filterNot { key -> selectedResolved.any { it.spec.channelKey == key } }
        if (skipped.isNotEmpty()) {
            startNotes.add("以下通道在本机不可用，已跳过：${skipped.joinToString("、")}")
        }
        startNotes.add(
            if (rate <= 0) "请求采样：最快（samplingPeriodUs=0，SENSOR_DELAY_FASTEST）"
            else "请求采样：$rate Hz（samplingPeriodUs=${(1_000_000.0 / rate).roundToInt()}）",
        )
        if (attitudeChannel != null && !selection.contains(attitudeChannel.spec.channelKey)) {
            startNotes.add("姿态源 ${attitudeChannel.spec.channelKey} 未在选择中，仅为姿态显示注册（不写入采集）。")
        }
        if (integrationChannel == null) {
            startNotes.add("本机没有可用陀螺仪：3D 姿态无法积分（不提供模拟积分）。")
        } else {
            if (!selection.contains(integrationChannel.spec.channelKey)) {
                startNotes.add(
                    "3D 姿态积分源 ${integrationChannel.spec.channelKey} 未在选择中，仅为积分注册（不写入采集）。",
                )
            }
            if (integrationChannel.spec.isUncalibrated) {
                startNotes.add("积分源为未校准陀螺：使用框架 bias 估计去偏，残余零偏可在 3D 姿态页静止校准。")
            }
        }
        this.requestedRateHz = rate
        val highRateWarning = if (rate > Permissions.HIGH_RATE_THRESHOLD_HZ && !Permissions.hasHighSamplingRate(appContext)) {
            Permissions.highRateNote(appContext, rate)
        } else {
            null
        }
        this.permissionWarning = highRateWarning
        if (highRateWarning != null) startNotes.add(highRateWarning)
        this.sinkForward = sink
        this.errorMessage = null
        this.attitude = null
        this.initialAttitude = null
        this.attitudeSourceKey = null
        this.liveStartElapsedNanos = SystemClock.elapsedRealtimeNanos()

        val startRuntimes = LinkedHashMap<String, ChannelRuntime>()
        val newListeners = ArrayList<SensorEventListener>()
        var failureCount = 0

        for ((key, channel) in toRegister) {
            val sensor = channel.sensor ?: continue
            val feedSink = selection.contains(key)
            val isAttitudeSource = attitudeChannel != null && key == attitudeChannel.spec.channelKey
            val isIntegrationSource = integrationChannel != null && key == integrationChannel.spec.channelKey
            val runtime = if (feedSink) ChannelRuntime(channel.spec, CHART_SERIES, CHART_CAPACITY, RATE_WINDOW) else null
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    handleEvent(channel.spec, event, runtime, feedSink, isAttitudeSource, isIntegrationSource)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    // Accuracy travels on every sample.
                }
            }
            val (periodUs, clampNote) = liveSamplingPeriodUs(rate, sensor.minDelay, channel.isOnChange)
            if (clampNote != null) startNotes.add("${channel.spec.channelKey}: $clampNote")
            val ok = try {
                manager.registerListener(listener, sensor, periodUs, 0)
            } catch (t: Throwable) {
                Logx.e(TAG, "registerListener failed for $key", t)
                startNotes.add("$key 注册异常：${t.javaClass.simpleName}: ${t.message}")
                false
            }
            if (ok) {
                newListeners.add(listener)
                if (runtime != null) startRuntimes[key] = runtime
                if (isAttitudeSource) {
                    attitudeSourceKey = key
                }
                if (isIntegrationSource) {
                    integrationChannelKey = key
                }
            } else {
                failureCount++
                startNotes.add("$key 注册失败")
            }
        }

        if (newListeners.isEmpty()) {
            this.sinkForward = null
            this.registeredChannelCount = 0
            this.notes = startNotes
            return fail("所有通道注册失败，实时 IMU 采集未启动")
        }
        synchronized(lock) {
            activeListeners.clear()
            activeListeners.addAll(newListeners)
            runtimes.clear()
            runtimes.putAll(startRuntimes)
        }
        registeredChannelCount = newListeners.size
        running = true
        if (failureCount > 0) startNotes.add("注册失败通道数：$failureCount（详见上方）")
        notes = startNotes
        Logx.i(TAG, "live IMU started channels=${startRuntimes.keys} attitude=$attitudeSourceKey")
        return null
    }

    /** Stops streaming. Last values / waveforms are kept so the UI can show the final state. */
    fun stop() {
        stopInternal(keepRuntimeData = true)
    }

    private fun stopInternal(keepRuntimeData: Boolean) {
        val toUnregister: List<SensorEventListener>
        synchronized(lock) {
            toUnregister = ArrayList(activeListeners)
            activeListeners.clear()
        }
        running = false
        sinkForward = null
        registeredChannelCount = 0
        synchronized(integrationLock) { integrationQueue.clear() }
        integrationChannelKey = null
        for (listener in toUnregister) {
            try {
                manager?.unregisterListener(listener)
            } catch (t: Throwable) {
                Logx.w(TAG, "unregisterListener failed", t)
            }
        }
        if (!keepRuntimeData) {
            synchronized(lock) { runtimes.clear() }
            attitude = null
            initialAttitude = null
            attitudeSourceKey = null
        }
        cancelVendorProbe()
    }

    // ---------------------------------------------------------------------------------------------
    // Sampling
    // ---------------------------------------------------------------------------------------------

    private fun handleEvent(
        spec: ImuChannelSpec,
        event: SensorEvent,
        runtime: ChannelRuntime?,
        feedSink: Boolean,
        isAttitudeSource: Boolean,
        isIntegrationSource: Boolean,
    ) {
        val receiveNanos = SystemClock.elapsedRealtimeNanos()
        val timestampNanos = event.timestamp
        val rawValues = event.values ?: return
        val copy = DoubleArray(rawValues.size) { rawValues[it].toDouble() }
        val values: DoubleArray
        val bias: DoubleArray?
        if (spec.isUncalibrated && copy.size >= 6) {
            values = copy.copyOfRange(0, 3)
            bias = copy.copyOfRange(3, 6)
        } else {
            values = copy
            bias = null
        }
        if (isIntegrationSource) {
            // Calibrate here (raw - framework bias for uncalibrated sensors) so the pure integrator
            // only removes residual static bias and stays trivially unit testable.
            val calibrated = DoubleArray(3) { axis ->
                val raw = values.getOrElse(axis) { Double.NaN }
                val biasValue = bias?.getOrNull(axis) ?: 0.0
                if (raw.isFinite() && biasValue.isFinite()) raw - biasValue else Double.NaN
            }
            enqueueIntegrationSample(
                AttitudeGyroSample(
                    timestampNanos = timestampNanos,
                    valuesRadPerSec = calibrated,
                    frameworkBiasRadPerSec = bias?.copyOf(),
                    accuracy = event.accuracy,
                ),
            )
        }
        if (runtime != null) {
            runtime.lastValues = values
            runtime.lastBias = bias
            runtime.lastAccuracy = event.accuracy
            runtime.lastTimestampNanos = timestampNanos
            runtime.lastReceiveNanos = receiveNanos
            runtime.sampleCount.incrementAndGet()
            runtime.rateWindow.add(receiveNanos)
            runtime.chart.add(timestampNanos, values)
        }
        if (isAttitudeSource) {
            val quaternion = AttitudeMath.fromRotationVector(values)
            if (quaternion != null) {
                val sample = AttitudeSample(
                    quaternion = quaternion,
                    euler = AttitudeMath.toEuler(quaternion),
                    accuracyRad = AttitudeMath.rotationVectorAccuracy(values),
                    timestampNanos = timestampNanos,
                    sourceChannel = spec.channelKey,
                )
                if (initialAttitude == null && timestampNanos >= liveStartElapsedNanos) {
                    initialAttitude = sample
                }
                attitude = sample
            }
        }
        val target = sinkForward
        if (target != null && feedSink) {
            val sensor = event.sensor
            val sample = SensorSample(
                seq = sequencer.incrementAndGet(),
                channelKey = spec.channelKey,
                modality = Modality.IMU,
                sensorType = sensor.type,
                typeName = SensorCatalog.typeName(sensor.type),
                sensorName = sensor.name ?: "unknown",
                timestampNanos = timestampNanos,
                clockDomain = ClockDomain.BOOTTIME,
                receiveNanos = receiveNanos,
                sessionElapsedNanos = receiveNanos - liveStartElapsedNanos,
                values = values,
                biasEstimate = bias,
                accuracy = event.accuracy,
                flags = 0,
            )
            try {
                target(sample)
            } catch (t: Throwable) {
                Logx.e(TAG, "live sink failed for ${spec.channelKey}", t)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Snapshot
    // ---------------------------------------------------------------------------------------------

    /** Poll a fresh immutable snapshot; call from a LaunchedEffect ticking at display rate. */
    fun snapshot(): LiveState {
        val all = ensureDiscovered()
        val runtimeSnapshot: Map<String, ChannelRuntime>
        synchronized(lock) { runtimeSnapshot = LinkedHashMap(runtimes) }
        val channels = all.map { channel -> buildChannelState(channel, runtimeSnapshot[channel.spec.channelKey]) }
        val attitudeSample = attitude
        val attitudeSource = attitudeSourceKey
        val attitudeAvailable = all.any { it.spec.channelKey in ImuChannels.ATTITUDE_CANDIDATES && it.available }
        val attitudeNote = when {
            attitudeSample != null -> null
            !attitudeAvailable -> "本机未枚举到旋转矢量类传感器：姿态不可用（不提供模拟姿态）。"
            attitudeSource != null -> "已注册姿态源 $attitudeSource，等待样本…"
            !running -> "旋转矢量传感器可用：开始采集后自动注册姿态源。"
            else -> "姿态源未注册，可能被系统限制；请检查通道状态。"
        }
        return LiveState(
            running = running,
            requestedRateHz = requestedRateHz,
            permissionWarning = permissionWarning,
            channels = channels,
            attitude = attitudeSample,
            errorMessage = errorMessage,
            attitudeSourceChannel = attitudeSource,
            attitudeNote = attitudeNote,
            registeredChannelCount = registeredChannelCount,
            notes = notes,
            attitudeIntegrationChannel = integrationChannelKey,
            attitudeIntegrationDropped = integrationDroppedSamples,
            initialAttitude = initialAttitude,
        )
    }

    private fun buildChannelState(channel: DiscoveredImuChannel, runtime: ChannelRuntime?): ChannelState {
        val spec = channel.spec
        return ChannelState(
            channelKey = spec.channelKey,
            labelZh = spec.labelZh,
            available = channel.available,
            sensorName = channel.sensorName,
            vendor = channel.vendor,
            unit = spec.unit,
            valueLabels = spec.valueLabels,
            isUncalibrated = spec.isUncalibrated,
            isOnChange = channel.isOnChange,
            declaredMaxRateHz = channel.declaredMaxRateHz,
            minDelayUs = channel.minDelayUs,
            requestedRateHz = requestedRateHz,
            observedRateHz = runtime?.rateWindow?.rateHz() ?: 0.0,
            lastValues = runtime?.lastValues?.copyOf() ?: DoubleArray(0),
            lastBias = runtime?.lastBias?.copyOf(),
            lastAccuracy = runtime?.lastAccuracy ?: SensorManager.SENSOR_STATUS_UNRELIABLE,
            lastTimestampNanos = runtime?.lastTimestampNanos ?: 0L,
            lastReceiveNanos = runtime?.lastReceiveNanos ?: 0L,
            sampleCount = runtime?.sampleCount?.get() ?: 0L,
        )
    }

    /** Ring buffer for the waveform view of one channel component (axis 0..2). */
    fun chartBuffer(channelKey: String, axis: Int): ChartBuffer? {
        val runtime = synchronized(lock) { runtimes[channelKey] } ?: return null
        return runtime.chart.buffers.getOrNull(axis)
    }

    /** Decimated x/y/z series of one channel; empty when the channel has no buffer (not running). */
    fun chartSeries(channelKey: String, maxPoints: Int = 240): List<ChartSeries> {
        val runtime = synchronized(lock) { runtimes[channelKey] } ?: return emptyList()
        return runtime.chart.snapshots(maxPoints.coerceIn(32, 2048))
    }

    // ---------------------------------------------------------------------------------------------
    // 3D 姿态积分数据源（陀螺仪专用；与通道图表 / 记录 sink 完全解耦）
    // ---------------------------------------------------------------------------------------------

    private fun enqueueIntegrationSample(sample: AttitudeGyroSample) {
        synchronized(integrationLock) {
            if (integrationQueue.size >= INTEGRATION_QUEUE_CAPACITY) {
                integrationQueue.removeFirst()
                integrationDroppedSamples++
            }
            integrationQueue.addLast(sample)
        }
    }

    /**
     * 取走自上次调用以来的陀螺样本（供 3D 姿态页签 / 融合视图的帧循环按传感器速率积分）。
     *
     * 传感器回调只负责入队；UI 以 50 ms 轮询，正常不会积压。若界面被阻塞导致积压超过
     * [INTEGRATION_QUEUE_CAPACITY]，最旧样本被丢弃并通过 [attitudeIntegrationDropped] 计数上报，
     * 绝不静默伪造。
     */
    fun drainAttitudeGyroSamples(maxSamples: Int = 1024): List<AttitudeGyroSample> {
        val limit = maxSamples.coerceIn(1, INTEGRATION_QUEUE_CAPACITY)
        synchronized(integrationLock) {
            if (integrationQueue.isEmpty()) return emptyList()
            val take = minOf(integrationQueue.size, limit)
            val out = ArrayList<AttitudeGyroSample>(take)
            repeat(take) { out.add(integrationQueue.removeFirst()) }
            return out
        }
    }

    /** 3D 姿态积分当前使用的陀螺通道；本机无陀螺为 null。 */
    fun attitudeIntegrationChannel(): String? = integrationChannelKey

    /** 因 UI 轮询过慢被丢弃的积分样本总数（只增不减，start 时清零）。 */
    fun attitudeIntegrationDropped(): Long = integrationDroppedSamples

    // ---------------------------------------------------------------------------------------------
    // Vendor private sensors (optional, real registration probe only)
    // ---------------------------------------------------------------------------------------------

    /**
     * Enumerates Sensor.TYPE_DEVICE_PRIVATE_BASE and above. Some vendors expose IMU temperature or
     * other calibration channels through private types; this app never guesses their units and never
     * maps them into the standard channels. They are listed only so a probe can be attempted.
     */
    fun vendorCustomSensors(): List<VendorSensorInfo> {
        val manager = this.manager ?: return emptyList()
        val sensors = try {
            manager.getSensorList(Sensor.TYPE_ALL)
        } catch (t: Throwable) {
            Logx.w(TAG, "getSensorList failed", t)
            return emptyList()
        }
        return sensors.asSequence()
            .filter { it.type >= Sensor.TYPE_DEVICE_PRIVATE_BASE }
            .map { sensor -> vendorInfo(sensor) }
            .sortedBy { it.sensorType }
            .toList()
    }

    private fun vendorInfo(sensor: Sensor): VendorSensorInfo = VendorSensorInfo(
        sensorType = sensor.type,
        stringType = runCatching { sensor.stringType ?: "" }.getOrDefault(""),
        name = sensor.name ?: "unknown",
        vendor = sensor.vendor ?: "unknown",
        version = sensor.version,
        reportingMode = runCatching { SensorCatalog.reportingModeName(sensor.reportingMode) }.getOrDefault("unknown"),
        minDelayUs = runCatching { sensor.minDelay }.getOrDefault(0),
        maxRange = runCatching { sensor.maximumRange }.getOrDefault(Float.NaN),
        resolution = runCatching { sensor.resolution }.getOrDefault(Float.NaN),
    )

    /**
     * Registers [sensorType] for [durationMs] and reports how many values actually arrived.
     * The callback runs on the main thread. Returns false when the sensor does not exist or the
     * registration call itself failed. Only a result with [VendorProbeResult.hasData] == true may be
     * shown as "可用"; registration alone is never treated as proof of data.
     */
    fun probeVendorSensor(
        sensorType: Int,
        durationMs: Long = 1500L,
        onResult: (VendorProbeResult) -> Unit,
    ): Boolean {
        val manager = this.manager ?: return false
        val sensors = try {
            manager.getSensorList(Sensor.TYPE_ALL)
        } catch (t: Throwable) {
            Logx.w(TAG, "getSensorList failed during probe", t)
            return false
        }
        val sensor = sensors.firstOrNull { it.type == sensorType } ?: return false
        val info = vendorInfo(sensor)
        synchronized(lock) { cancelProbeLocked() }
        val state = ProbeState(sensor)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                state.samples.incrementAndGet()
                val raw = event.values ?: return
                state.lastValues = DoubleArray(raw.size) { raw[it].toDouble() }
                state.lastAccuracy = event.accuracy
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // Accuracy is recorded on the next sample only.
            }
        }
        state.listener = listener
        state.startedAtNanos = SystemClock.elapsedRealtimeNanos()
        val registered = try {
            manager.registerListener(listener, sensor, 0, 0)
        } catch (t: Throwable) {
            Logx.w(TAG, "vendor probe register failed type=$sensorType", t)
            false
        }
        if (!registered) {
            onResult(
                VendorProbeResult(
                    info = info,
                    registerSucceeded = false,
                    samplesReceived = 0,
                    lastValues = DoubleArray(0),
                    accuracy = SensorManager.SENSOR_STATUS_UNRELIABLE,
                    elapsedMillis = 0L,
                    error = "registerListener 返回 false（注册失败）",
                ),
            )
            return false
        }
        val effectiveDuration = durationMs.coerceIn(300L, 5000L)
        val finish = Runnable {
            val elapsedMillis = (SystemClock.elapsedRealtimeNanos() - state.startedAtNanos) / 1_000_000L
            try {
                manager.unregisterListener(listener)
            } catch (t: Throwable) {
                Logx.w(TAG, "vendor probe unregister failed type=$sensorType", t)
            }
            val isCurrent = synchronized(lock) {
                if (probeState === state) {
                    probeState = null
                    true
                } else {
                    false
                }
            }
            if (isCurrent) {
                onResult(
                    VendorProbeResult(
                        info = info,
                        registerSucceeded = true,
                        samplesReceived = state.samples.get(),
                        lastValues = state.lastValues,
                        accuracy = state.lastAccuracy,
                        elapsedMillis = elapsedMillis,
                        error = null,
                    ),
                )
            }
        }
        state.finishRunnable = finish
        synchronized(lock) { probeState = state }
        handler.postDelayed(finish, effectiveDuration)
        return true
    }

    /** Cancels a running vendor probe (if any). */
    fun cancelVendorProbe() {
        synchronized(lock) { cancelProbeLocked() }
    }

    private fun cancelProbeLocked() {
        val state = probeState ?: return
        probeState = null
        state.finishRunnable?.let { runnable -> handler.removeCallbacks(runnable) }
        state.listener?.let { listener ->
            try {
                manager?.unregisterListener(listener)
            } catch (t: Throwable) {
                Logx.w(TAG, "cancel probe unregister failed", t)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun fail(message: String): String {
        errorMessage = message
        Logx.w(TAG, message)
        return message
    }

    /**
     * samplingPeriodUs for a requested rate:
     *  - rate <= 0 => 0 (SENSOR_DELAY_FASTEST, framework uses the sensor minDelay);
     *  - otherwise round(1e6 / rate), explicitly clamped to sensor.minDelay;
     *  - on-change sensors do not have a sampling rate, so 0 is registered.
     */
    private fun liveSamplingPeriodUs(rateHz: Int, minDelayUs: Int, isOnChange: Boolean): Pair<Int, String?> {
        if (isOnChange) {
            return 0 to "on-change 传感器：注册周期参数不构成采样率"
        }
        if (rateHz <= 0) return 0 to null
        val raw = (1_000_000.0 / rateHz.toDouble()).roundToInt().coerceAtLeast(1)
        return if (minDelayUs > 0 && raw < minDelayUs) {
            minDelayUs to "请求 ${rateHz} Hz 快于传感器 minDelay=${minDelayUs} us，已按 minDelay 限幅"
        } else {
            raw to null
        }
    }
}
