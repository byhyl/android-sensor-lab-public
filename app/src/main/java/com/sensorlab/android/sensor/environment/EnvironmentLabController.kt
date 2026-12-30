package com.sensorlab.android.sensor.environment

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.ClockDomain
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.SensorSample
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.core.viz.ChartBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Live environment lab engine (owner: Environment module).
 *
 * Same threading model as the IMU lab: callbacks only update ring buffers / volatile fields, the UI
 * polls [snapshot] at display rate. Continuous sensors expose a real observed sampling rate; on-change
 * sensors (typically proximity) do not have a sampling rate at all, so the UI must label their
 * frequency as "event driven (not a sampling rate)" and only show the measured event rate.
 */
class EnvironmentLabController(private val context: Context) {

    companion object {
        private const val TAG = "EnvironmentLabController"
        private const val CHART_CAPACITY = 2048
        private const val RATE_WINDOW = 128
    }

    data class ChannelState(
        val channelKey: String,
        val labelZh: String,
        val available: Boolean,
        val sensorName: String?,
        val vendor: String?,
        val unit: String,
        val isOnChange: Boolean,
        val reportingMode: String,
        val declaredMaxRateHz: Double?,
        val maxRange: Float,
        val resolution: Float,
        val lastValue: Double,
        val lastTimestampNanos: Long,
        val sampleCount: Long,
        val observedRateHz: Double,
        val note: String?,
    )

    data class LiveState(
        val running: Boolean,
        val channels: List<ChannelState>,
        val requestedRateHz: Int,
        val errorMessage: String?,
        /** Rate clamping and on-change notes produced by the last start. */
        val notes: List<String> = emptyList(),
    )

    private val appContext: Context = context.applicationContext
    private val manager: SensorManager? = SensorCatalog.sensorManager(appContext)
    private val lock = Any()

    private val runtimes = LinkedHashMap<String, ChannelRuntime>()
    private val activeListeners = ArrayList<SensorEventListener>()
    private var discovered: List<DiscoveredEnvironmentChannel> = emptyList()

    @Volatile private var running: Boolean = false
    @Volatile private var requestedRateHz: Int = 0
    @Volatile private var errorMessage: String? = null
    @Volatile private var notes: List<String> = emptyList()
    @Volatile private var sink: ((SensorSample) -> Unit)? = null
    @Volatile private var liveStartElapsedNanos: Long = 0L

    private val sequencer = AtomicLong(0)

    private class ChannelRuntime(chartCapacity: Int, rateWindowCapacity: Int) {
        val chart = ChartBuffer(chartCapacity)
        val rateWindow = RateWindow(rateWindowCapacity)
        val sampleCount = AtomicLong(0)
        @Volatile var lastValue: Double = Double.NaN
        @Volatile var lastAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
        @Volatile var lastTimestampNanos: Long = 0L
        @Volatile var lastReceiveNanos: Long = 0L
    }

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

        /** Measured events/seconds over the window (0.0 until at least 3 events exist). */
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

    // ---------------------------------------------------------------------------------------------
    // Discovery / lifecycle
    // ---------------------------------------------------------------------------------------------

    /** All 5 supported channels resolved against this device (no registration is performed). */
    fun availableChannels(): List<ChannelState> {
        val all = ensureDiscovered()
        val runtimeSnapshot = synchronized(lock) { LinkedHashMap(runtimes) }
        return all.map { channel -> buildChannelState(channel, runtimeSnapshot[channel.spec.channelKey]) }
    }

    /** Re-enumerates the platform environment sensors (dynamic sensors may appear / disappear). */
    fun refreshChannels(): List<ChannelState> {
        synchronized(lock) {
            discovered = runCatching { EnvironmentChannels.discover(appContext) }.getOrElse { t ->
                Logx.w(TAG, "refreshChannels failed", t)
                discovered
            }
        }
        return availableChannels()
    }

    private fun ensureDiscovered(): List<DiscoveredEnvironmentChannel> {
        synchronized(lock) {
            if (discovered.isEmpty()) {
                discovered = runCatching { EnvironmentChannels.discover(appContext) }.getOrElse { t ->
                    Logx.e(TAG, "environment discovery failed", t)
                    emptyList()
                }
            }
            return ArrayList(discovered)
        }
    }

    fun isRunning(): Boolean = running

    /**
     * Starts streaming the selected environment channels.
     * @return null on success, otherwise a human readable error (also stored in [snapshot]).
     */
    fun start(selectedChannels: List<String>, requestedRateHz: Int): String? {
        stopInternal()
        synchronized(lock) { runtimes.clear() }
        val manager = this.manager ?: return fail("SensorManager 不可用，无法启动环境传感器采集")
        val selection = selectedChannels.distinct()
        if (selection.isEmpty()) return fail("未选择任何环境传感器通道")
        val all = ensureDiscovered()
        val byKey = all.associateBy { it.spec.channelKey }
        val resolved = selection.mapNotNull { key -> byKey[key]?.takeIf { it.available && it.sensor != null } }
        if (resolved.isEmpty()) {
            return fail("所选环境通道在本机均不可用：${selection.joinToString("、")}")
        }
        val rate = requestedRateHz.coerceAtLeast(0)
        val startNotes = ArrayList<String>()
        val skipped = selection.filterNot { key -> resolved.any { it.spec.channelKey == key } }
        if (skipped.isNotEmpty()) {
            startNotes.add("以下通道在本机不可用，已跳过：${skipped.joinToString("、")}")
        }
        startNotes.add(
            if (rate <= 0) "请求周期：最快（samplingPeriodUs=0）" else "连续型通道请求 $rate Hz；on-change 通道仅按事件上报。",
        )
        this.requestedRateHz = rate
        this.errorMessage = null
        this.liveStartElapsedNanos = SystemClock.elapsedRealtimeNanos()

        val startRuntimes = LinkedHashMap<String, ChannelRuntime>()
        val newListeners = ArrayList<SensorEventListener>()
        var failureCount = 0

        for (channel in resolved) {
            val sensor = channel.sensor ?: continue
            val key = channel.spec.channelKey
            val runtime = ChannelRuntime(CHART_CAPACITY, RATE_WINDOW)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    handleEvent(channel.spec, event, runtime)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    // Accuracy travels on every sample.
                }
            }
            val (periodUs, clampNote) = samplingPeriodUs(rate, sensor, channel.isOnChange)
            if (clampNote != null) startNotes.add("$key: $clampNote")
            val ok = try {
                manager.registerListener(listener, sensor, periodUs, 0)
            } catch (t: Throwable) {
                Logx.e(TAG, "registerListener failed for $key", t)
                startNotes.add("$key 注册异常：${t.javaClass.simpleName}: ${t.message}")
                false
            }
            if (ok) {
                newListeners.add(listener)
                startRuntimes[key] = runtime
            } else {
                failureCount++
                startNotes.add("$key 注册失败")
            }
        }
        if (newListeners.isEmpty()) {
            this.notes = startNotes
            return fail("所有环境通道注册失败，实时采集未启动")
        }
        synchronized(lock) {
            activeListeners.clear()
            activeListeners.addAll(newListeners)
            runtimes.clear()
            runtimes.putAll(startRuntimes)
        }
        running = true
        if (failureCount > 0) startNotes.add("注册失败通道数：$failureCount")
        notes = startNotes
        Logx.i(TAG, "live environment started rate=$rate channels=${startRuntimes.keys}")
        return null
    }

    /** Stops streaming. Last values / waveform are kept so the UI can show the final state. */
    fun stop() {
        stopInternal()
    }

    private fun stopInternal() {
        val toUnregister: List<SensorEventListener>
        synchronized(lock) {
            toUnregister = ArrayList(activeListeners)
            activeListeners.clear()
        }
        running = false
        for (listener in toUnregister) {
            try {
                manager?.unregisterListener(listener)
            } catch (t: Throwable) {
                Logx.w(TAG, "unregisterListener failed", t)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Sampling
    // ---------------------------------------------------------------------------------------------

    private fun handleEvent(spec: EnvironmentChannelSpec, event: SensorEvent, runtime: ChannelRuntime) {
        val receiveNanos = SystemClock.elapsedRealtimeNanos()
        val timestampNanos = event.timestamp
        val rawValues = event.values ?: return
        val copy = DoubleArray(rawValues.size) { rawValues[it].toDouble() }
        val first = copy.firstOrNull() ?: Double.NaN
        runtime.lastValue = first
        runtime.lastAccuracy = event.accuracy
        runtime.lastTimestampNanos = timestampNanos
        runtime.lastReceiveNanos = receiveNanos
        runtime.sampleCount.incrementAndGet()
        runtime.rateWindow.add(receiveNanos)
        runtime.chart.add(timestampNanos, first)

        val target = sink ?: return
        val sensor = event.sensor
        val sample = SensorSample(
            seq = sequencer.incrementAndGet(),
            channelKey = spec.channelKey,
            modality = Modality.ENVIRONMENT,
            sensorType = sensor.type,
            typeName = SensorCatalog.typeName(sensor.type),
            sensorName = sensor.name ?: "unknown",
            timestampNanos = timestampNanos,
            clockDomain = ClockDomain.BOOTTIME,
            receiveNanos = receiveNanos,
            sessionElapsedNanos = receiveNanos - liveStartElapsedNanos,
            values = copy,
            biasEstimate = null,
            accuracy = event.accuracy,
            flags = 0,
        )
        try {
            target(sample)
        } catch (t: Throwable) {
            Logx.e(TAG, "live sink failed for ${spec.channelKey}", t)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Snapshot / chart / sink
    // ---------------------------------------------------------------------------------------------

    /** Poll a fresh immutable snapshot; call from a LaunchedEffect ticking at display rate. */
    fun snapshot(): LiveState {
        val all = ensureDiscovered()
        val runtimeSnapshot = synchronized(lock) { LinkedHashMap(runtimes) }
        return LiveState(
            running = running,
            channels = all.map { channel -> buildChannelState(channel, runtimeSnapshot[channel.spec.channelKey]) },
            requestedRateHz = requestedRateHz,
            errorMessage = errorMessage,
            notes = notes,
        )
    }

    private fun buildChannelState(
        channel: DiscoveredEnvironmentChannel,
        runtime: ChannelRuntime?,
    ): ChannelState {
        val spec = channel.spec
        return ChannelState(
            channelKey = spec.channelKey,
            labelZh = spec.labelZh,
            available = channel.available,
            sensorName = channel.sensorName,
            vendor = channel.vendor,
            unit = spec.unit,
            isOnChange = channel.isOnChange,
            reportingMode = channel.reportingMode,
            declaredMaxRateHz = channel.declaredMaxRateHz,
            maxRange = channel.maxRange,
            resolution = channel.resolution,
            lastValue = runtime?.lastValue ?: Double.NaN,
            lastTimestampNanos = runtime?.lastTimestampNanos ?: 0L,
            sampleCount = runtime?.sampleCount?.get() ?: 0L,
            observedRateHz = runtime?.rateWindow?.rateHz() ?: 0.0,
            note = if (channel.available) spec.note else channel.unavailableReason ?: "本机不可用",
        )
    }

    /** Ring buffer used by the light waveform view (single series per channel). */
    fun chartBuffer(channelKey: String): ChartBuffer? {
        val runtime = synchronized(lock) { runtimes[channelKey] } ?: return null
        return runtime.chart
    }

    /** Forwards raw samples to a recording sink when recording is active. */
    fun setSink(sink: ((SensorSample) -> Unit)?) {
        this.sink = sink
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
     * samplingPeriodUs for one channel. On-change sensors have no sampling rate (0); continuous
     * sensors use round(1e6 / rate) clamped to sensor.minDelay, with a note when clamped.
     */
    private fun samplingPeriodUs(
        rateHz: Int,
        sensor: Sensor,
        isOnChange: Boolean,
    ): Pair<Int, String?> {
        if (isOnChange) {
            return 0 to "on-change 传感器：注册周期不构成采样率，仅在数值变化时上报"
        }
        if (rateHz <= 0) return 0 to null
        val raw = (1_000_000.0 / rateHz.toDouble()).roundToInt().coerceAtLeast(1)
        return if (sensor.minDelay > 0 && raw < sensor.minDelay) {
            sensor.minDelay to "请求 $rateHz Hz 快于传感器 minDelay=${sensor.minDelay} us，已按 minDelay 限幅"
        } else {
            raw to null
        }
    }
}
