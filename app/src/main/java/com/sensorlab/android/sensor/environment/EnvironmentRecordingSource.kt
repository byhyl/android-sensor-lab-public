package com.sensorlab.android.sensor.environment

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.SystemClock
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.ClockDomain
import com.sensorlab.android.core.model.EventCode
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingContext
import com.sensorlab.android.core.model.SensorSample
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.recorder.RecordingSource
import com.sensorlab.android.recorder.SourceStartResult
import com.sensorlab.android.recorder.SourceStopResult
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Feeds environment sensors (light / proximity / pressure / temperature / humidity) into the session
 * (owner: Environment module).
 *
 * Contract:
 *  - Continuous sensors are registered with the requested rate converted to samplingPeriodUs and an
 *    explicit clamp note when the request is faster than sensor.minDelay.
 *  - ON_CHANGE sensors (typically proximity, sometimes temperature/humidity) are registered with
 *    samplingPeriodUs = 0 and are documented as event driven: the registered period parameter does
 *    not define a sampling rate for them, so no "requested rate" is ever claimed for those events.
 *  - Every callback copies event.values into an immutable [SensorSample] (modality ENVIRONMENT).
 *  - Registration failures are reported per channel through eventSink; started=false only when no
 *    channel could be registered. The real sample counts stay visible in the session counters.
 *
 * Integration note: the optional constructor parameters mirror RecordingConfig.environmentChannels /
 * environmentRequestedRateHz. When the list is empty the source degrades to "all environment
 * channels available on this device" and states it in the returned notes; [configure] lets a caller
 * set the selection before start without changing the public RecordingSource interface.
 */
class EnvironmentRecordingSource(
    private val context: Context,
    channels: List<String> = emptyList(),
    requestedRateHz: Int = DEFAULT_RATE_HZ,
    maxReportLatencyUs: Int = 0,
) : RecordingSource {

    companion object {
        private const val TAG = "EnvironmentRecordingSource"
        const val DEFAULT_RATE_HZ = 10

        /** Rate sentinel meaning "register with samplingPeriodUs = 0 (SENSOR_DELAY_FASTEST)". */
        const val RATE_FASTEST = 0
        private const val CODE_RATE_CLAMPED = "SENSOR_RATE_CLAMPED"
    }

    private val appContext: Context = context.applicationContext

    @Volatile private var channelSelection: List<String> = channels.toList()
    @Volatile private var rateHz: Int = requestedRateHz
    @Volatile private var maxLatencyUs: Int = maxReportLatencyUs.coerceAtLeast(0)

    private val lock = Any()
    private val registrations = ArrayList<Registration>()
    @Volatile private var running = false
    @Volatile private var sessionContext: RecordingContext? = null
    @Volatile private var sinkRef: ((LabRecord) -> Unit)? = null

    override val modality: Modality get() = Modality.ENVIRONMENT
    override val displayName: String get() = "环境传感器"

    /** Updates channel selection / rate / batching before [start]; ignored while running. */
    fun configure(channels: List<String>, rateHz: Int, maxReportLatencyUs: Int = 0) {
        synchronized(lock) {
            if (running) {
                Logx.w(TAG, "configure() ignored while recording")
                return
            }
            channelSelection = channels.toList()
            this.rateHz = rateHz
            this.maxLatencyUs = maxReportLatencyUs.coerceAtLeast(0)
        }
    }

    private class Registration(
        val channelKey: String,
        val sensor: Sensor,
        val listener: SensorEventListener,
        val emitted: AtomicLong,
        val isOnChange: Boolean,
    )

    private class ResolvedChannel(
        val channel: DiscoveredEnvironmentChannel,
        val periodUs: Int,
    )

    private inner class ChannelListener(
        private val channelKey: String,
        private val emitted: AtomicLong,
    ) : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val ctx = sessionContext ?: return
            val sink = sinkRef ?: return
            val receiveNanos = SystemClock.elapsedRealtimeNanos()
            val rawValues = event.values ?: return
            val values = DoubleArray(rawValues.size) { rawValues[it].toDouble() }
            val sensor = event.sensor
            val sample = SensorSample(
                seq = ctx.sequencer.next(),
                channelKey = channelKey,
                modality = Modality.ENVIRONMENT,
                sensorType = sensor.type,
                typeName = SensorCatalog.typeName(sensor.type),
                sensorName = sensor.name ?: "unknown",
                timestampNanos = event.timestamp,
                clockDomain = ClockDomain.BOOTTIME,
                receiveNanos = receiveNanos,
                sessionElapsedNanos = ctx.elapsedNanos(receiveNanos),
                values = values,
                biasEstimate = null,
                accuracy = event.accuracy,
                flags = 0,
            )
            try {
                sink(sample)
                emitted.incrementAndGet()
            } catch (t: Throwable) {
                Logx.e(TAG, "sink failed for $channelKey", t)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            // Accuracy travels on every SensorSample.
        }
    }

    override fun start(
        context: RecordingContext,
        sink: (LabRecord) -> Unit,
        eventSink: (severity: String, code: String, detail: String) -> Unit,
    ): SourceStartResult {
        synchronized(lock) {
            if (running) {
                return SourceStartResult(
                    started = false,
                    message = "环境传感器采样源已在运行，拒绝重复启动",
                    activeChannels = registrations.map { it.channelKey },
                    notes = emptyList(),
                )
            }
        }
        val manager = SensorCatalog.sensorManager(appContext)
            ?: return SourceStartResult(false, "SensorManager 不可用，无法注册环境传感器", emptyList(), emptyList())

        val notes = ArrayList<String>()
        val discovered = runCatching { EnvironmentChannels.discover(appContext) }.getOrElse { t ->
            Logx.e(TAG, "environment channel discovery failed", t)
            return SourceStartResult(
                started = false,
                message = "环境传感器枚举失败：${t.javaClass.simpleName}: ${t.message}",
                activeChannels = emptyList(),
                notes = emptyList(),
            )
        }
        val available = discovered.filter { it.available && it.sensor != null }
        if (available.isEmpty()) {
            return SourceStartResult(
                started = false,
                message = "本机未枚举到任何环境传感器（光照/接近/气压/温度/湿度均不可用）",
                activeChannels = emptyList(),
                notes = emptyList(),
            )
        }
        val configured = channelSelection
        val fallbackAll = configured.isEmpty()
        val requestedKeys = if (fallbackAll) available.map { it.spec.channelKey } else configured
        if (fallbackAll) {
            notes.add("未显式配置通道：采集全部 ${available.size} 个可用环境通道。")
        }
        val rate = rateHz

        val resolved = ArrayList<ResolvedChannel>()
        for (key in requestedKeys.distinct()) {
            val channel = discovered.firstOrNull { it.spec.channelKey == key }
            if (channel == null) {
                notes.add("通道 $key 不在本 App 支持的环境通道列表中，已跳过。")
                eventSink("WARN", EventCode.SENSOR_REGISTER_FAILED, "环境通道 $key 不支持")
                continue
            }
            val sensor = channel.sensor
            if (!channel.available || sensor == null) {
                val reason = channel.unavailableReason ?: "未枚举到"
                notes.add("通道 ${channel.spec.labelZh}($key) 不可用：$reason")
                eventSink("WARN", EventCode.SENSOR_REGISTER_FAILED, "环境通道 $key 不可用：$reason")
                continue
            }
            if (channel.isOnChange) {
                notes.add(
                    "${channel.spec.channelKey}: on-change 传感器（${channel.reportingMode}），"
                        + "注册周期参数不构成采样率，事件仅在数值变化时上报。",
                )
            } else {
                val minDelay = sensor.minDelay
                val rawUs = if (rate <= RATE_FASTEST) 0 else (1_000_000.0 / rate.toDouble()).roundToInt().coerceAtLeast(1)
                if (rate > RATE_FASTEST && minDelay > 0 && rawUs < minDelay) {
                    val note = "${channel.spec.channelKey}: 请求 $rate Hz（$rawUs us）快于 minDelay=$minDelay us，已按 minDelay 限幅"
                    notes.add(note)
                    eventSink("WARN", CODE_RATE_CLAMPED, note)
                }
            }
            val periodUs = when {
                channel.isOnChange -> 0
                rate <= RATE_FASTEST -> 0
                else -> {
                    val raw = (1_000_000.0 / rate.toDouble()).roundToInt().coerceAtLeast(1)
                    if (sensor.minDelay > 0 && raw < sensor.minDelay) sensor.minDelay else raw
                }
            }
            resolved.add(ResolvedChannel(channel, periodUs))
        }
        if (resolved.isEmpty()) {
            return SourceStartResult(
                started = false,
                message = "没有可注册的环境通道（请求：${requestedKeys.joinToString()}）",
                activeChannels = emptyList(),
                notes = notes,
            )
        }

        // Publish the session state before registering: callbacks may start immediately.
        sessionContext = context
        sinkRef = sink

        val newRegistrations = ArrayList<Registration>()
        for (item in resolved) {
            val channel = item.channel
            val sensor = channel.sensor ?: continue
            val emitted = AtomicLong(0)
            val channelKey = SensorCatalog.channelKeyFor(sensor)
            val listener = ChannelListener(channelKey, emitted)
            val latencyUs = if (channel.isOnChange) 0 else maxLatencyUs
            var failureDetail: String? = null
            val ok = try {
                manager.registerListener(listener, sensor, item.periodUs, latencyUs)
            } catch (t: Throwable) {
                Logx.e(TAG, "registerListener failed for ${channel.spec.channelKey}", t)
                failureDetail = "注册异常：${t.javaClass.simpleName}: ${t.message}"
                false
            }
            if (ok) {
                newRegistrations.add(Registration(channelKey, sensor, listener, emitted, channel.isOnChange))
            } else {
                val detail = failureDetail ?: "registerListener 返回 false"
                notes.add("${channel.spec.channelKey} 注册失败（$detail）")
                eventSink("ERROR", EventCode.SENSOR_REGISTER_FAILED, "${channel.spec.channelKey}: $detail")
            }
        }

        synchronized(lock) {
            registrations.clear()
            registrations.addAll(newRegistrations)
            running = newRegistrations.isNotEmpty()
        }
        if (newRegistrations.isEmpty()) {
            sessionContext = null
            sinkRef = null
            return SourceStartResult(
                started = false,
                message = "所有环境通道注册失败，未产生任何采样",
                activeChannels = emptyList(),
                notes = notes,
            )
        }
        notes.add("已注册 ${newRegistrations.size} 个通道：${newRegistrations.joinToString("、") { it.channelKey }}。")
        val active = newRegistrations.map { it.channelKey }
        Logx.i(TAG, "started channels=$active rate=$rate")
        return SourceStartResult(started = true, message = null, activeChannels = active, notes = notes)
    }

    override fun stop(): SourceStopResult {
        val toUnregister: List<Registration>
        synchronized(lock) {
            toUnregister = ArrayList(registrations)
            registrations.clear()
            running = false
        }
        sessionContext = null
        sinkRef = null
        val manager = SensorCatalog.sensorManager(appContext)
        val notes = ArrayList<String>()
        for (reg in toUnregister) {
            try {
                manager?.unregisterListener(reg.listener)
            } catch (t: Throwable) {
                notes.add("注销 ${reg.channelKey} 失败：${t.javaClass.simpleName}: ${t.message}")
                Logx.w(TAG, "unregisterListener failed for ${reg.channelKey}", t)
            }
            val mode = if (reg.isOnChange) "事件" else "样本"
            notes.add("${reg.channelKey} 共写入 ${reg.emitted.get()} 条$mode")
        }
        if (toUnregister.isEmpty()) {
            notes.add("环境采样源未处于运行状态，无需注销。")
        }
        return SourceStopResult(stopped = true, message = null, notes = notes)
    }
}
