package com.sensorlab.android.sensor.imu

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.SystemClock
import com.sensorlab.android.core.capability.Permissions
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
 * Feeds the selected IMU channels into the session writer (owner: IMU module).
 *
 * Contract:
 *  - Each selected channel is registered with SensorManager using the requested rate converted to
 *    microseconds of sampling period; HIGH_SAMPLING_RATE_SENSORS is checked on API 31+ and a WARN
 *    event explains any silent platform capping.
 *  - Every callback copies the framework buffer into an immutable [SensorSample] before handing it to
 *    the sink. Uncalibrated sensors are split into values[0..2] and biasEstimate[0..2] (the framework
 *    delivers raw values then bias in the same float[]); rotation vectors keep all 4 (or 5 with the
 *    heading accuracy in radians) delivered values so nothing is dropped.
 *  - Registering a sensor is not the same as receiving data: registration failures are reported per
 *    channel through eventSink, started=false is returned only when no channel could be registered,
 *    and the actual sample counts stay visible in the session counters / manifest.
 *  - Framework sensor objects and channel keys are enumerated at runtime through [SensorCatalog] and
 *    [ImuChannels]; no vendor name, device model or sensor name is hard coded.
 *
 * Integration note: the optional constructor parameters mirror RecordingConfig.imuChannels /
 * imuRequestedRateHz / imuMaxReportLatencyUs. When they are not passed (empty channel list) the
 * source degrades to "all standard IMU channels available on this device" and states that in the
 * returned notes; [configure] exists for callers that build the source before the config is final.
 */
class ImuRecordingSource(
    private val context: Context,
    channels: List<String> = emptyList(),
    requestedRateHz: Int = DEFAULT_RATE_HZ,
    maxReportLatencyUs: Int = 0,
) : RecordingSource {

    companion object {
        private const val TAG = "ImuRecordingSource"
        const val DEFAULT_RATE_HZ = 100

        /** Rate sentinel meaning "register with samplingPeriodUs = 0 (SENSOR_DELAY_FASTEST)". */
        const val RATE_FASTEST = 0
        private const val CODE_RATE_CLAMPED = "SENSOR_RATE_CLAMPED"
        private const val CODE_HIGH_RATE = "HIGH_SAMPLING_RATE_SENSORS"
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

    override val modality: Modality get() = Modality.IMU
    override val displayName: String get() = "IMU 惯性传感器"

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
    )

    private class ResolvedChannel(
        val channel: DiscoveredImuChannel,
        val periodUs: Int,
    )

    private inner class ChannelListener(
        private val channelKey: String,
        private val spec: ImuChannelSpec,
        private val emitted: AtomicLong,
    ) : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val ctx = sessionContext ?: return
            val sink = sinkRef ?: return
            val receiveNanos = SystemClock.elapsedRealtimeNanos()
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
            val sensor = event.sensor
            val sample = SensorSample(
                seq = ctx.sequencer.next(),
                channelKey = channelKey,
                modality = Modality.IMU,
                sensorType = sensor.type,
                typeName = SensorCatalog.typeName(sensor.type),
                sensorName = sensor.name ?: "unknown",
                timestampNanos = event.timestamp,
                clockDomain = ClockDomain.BOOTTIME,
                receiveNanos = receiveNanos,
                sessionElapsedNanos = ctx.elapsedNanos(receiveNanos),
                values = values,
                biasEstimate = bias,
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
            // Accuracy travels on every SensorSample; no separate record is emitted.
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
                    message = "IMU 采样源已在运行，拒绝重复启动",
                    activeChannels = registrations.map { it.channelKey },
                    notes = emptyList(),
                )
            }
        }
        val manager = SensorCatalog.sensorManager(appContext)
            ?: return SourceStartResult(false, "SensorManager 不可用，无法注册 IMU 传感器", emptyList(), emptyList())

        val notes = ArrayList<String>()
        val discovered = runCatching { ImuChannels.discover(appContext) }.getOrElse { t ->
            Logx.e(TAG, "channel discovery failed", t)
            return SourceStartResult(
                started = false,
                message = "IMU 传感器枚举失败：${t.javaClass.simpleName}: ${t.message}",
                activeChannels = emptyList(),
                notes = emptyList(),
            )
        }
        if (discovered.isEmpty()) {
            return SourceStartResult(false, "本机未枚举到任何支持的 IMU 通道", emptyList(), emptyList())
        }
        val available = discovered.filter { it.available && it.sensor != null }
        if (available.isEmpty()) {
            return SourceStartResult(
                started = false,
                message = "本机没有可用的标准 IMU 传感器（加速度计/陀螺仪/磁力计/旋转矢量均未枚举到）",
                activeChannels = emptyList(),
                notes = emptyList(),
            )
        }

        val configured = channelSelection
        val fallbackAll = configured.isEmpty()
        val requestedKeys = if (fallbackAll) available.map { it.spec.channelKey } else configured
        if (fallbackAll) {
            notes.add("未显式配置通道：采集全部 ${available.size} 个可用标准 IMU 通道。")
        }
        val rate = rateHz
        val rateLabel = if (rate <= RATE_FASTEST) {
            "最快（samplingPeriodUs=0，SENSOR_DELAY_FASTEST）"
        } else {
            "$rate Hz"
        }
        notes.add("请求采样：$rateLabel。")

        // Android 12+ silently caps above 200 Hz without the normal permission; never pretend otherwise.
        if (rate > Permissions.HIGH_RATE_THRESHOLD_HZ) {
            val highRateNote = Permissions.highRateNote(appContext, rate)
            if (!Permissions.hasHighSamplingRate(appContext)) {
                val detail = highRateNote
                    ?: "缺少 HIGH_SAMPLING_RATE_SENSORS，Android 12+ 会把采样率限制在约 200 Hz。"
                notes.add(detail)
                eventSink("WARN", CODE_HIGH_RATE, "IMU 请求 ${rate} Hz 但高频采样权限未授予：$detail")
            } else if (highRateNote != null) {
                notes.add(highRateNote)
            }
        }

        val resolved = ArrayList<ResolvedChannel>()
        for (key in requestedKeys.distinct()) {
            val channel = discovered.firstOrNull { it.spec.channelKey == key }
            if (channel == null) {
                notes.add("通道 $key 不在本 App 支持的 IMU 通道列表中，已跳过。")
                eventSink("WARN", EventCode.SENSOR_REGISTER_FAILED, "IMU 通道 $key 不支持")
                continue
            }
            val sensor = channel.sensor
            if (!channel.available || sensor == null) {
                val reason = channel.unavailableReason ?: "未枚举到"
                notes.add("通道 ${channel.spec.labelZh}($key) 不可用：$reason")
                eventSink("WARN", EventCode.SENSOR_REGISTER_FAILED, "IMU 通道 $key 不可用：$reason")
                continue
            }
            val (periodUs, clampNote) = computeSamplingPeriodUs(rate, sensor.minDelay, channel.isOnChange)
            if (clampNote != null) {
                notes.add("${channel.spec.channelKey}: $clampNote")
                eventSink("WARN", CODE_RATE_CLAMPED, "${channel.spec.channelKey}: $clampNote")
            }
            resolved.add(ResolvedChannel(channel, periodUs))
        }
        if (resolved.isEmpty()) {
            return SourceStartResult(
                started = false,
                message = "没有可注册的 IMU 通道（请求：${requestedKeys.joinToString()}）",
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
            val listener = ChannelListener(channelKey, channel.spec, emitted)
            val latencyUs = if (channel.isOnChange) 0 else maxLatencyUs
            val ok = try {
                manager.registerListener(listener, sensor, item.periodUs, latencyUs)
            } catch (t: Throwable) {
                Logx.e(TAG, "registerListener failed for ${channel.spec.channelKey}", t)
                notes.add("${channel.spec.channelKey} 注册异常：${t.javaClass.simpleName}: ${t.message}")
                eventSink("ERROR", EventCode.SENSOR_REGISTER_FAILED, "${channel.spec.channelKey}: ${t.message}")
                false
            }
            if (ok) {
                newRegistrations.add(Registration(channelKey, sensor, listener, emitted))
            } else if (notes.none { it.startsWith("${channel.spec.channelKey} 注册") }) {
                notes.add("${channel.spec.channelKey} 注册失败（registerListener 返回 false）")
                eventSink("ERROR", EventCode.SENSOR_REGISTER_FAILED, "${channel.spec.channelKey}: registerListener 返回 false")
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
                message = "所有 IMU 通道注册失败，未产生任何采样",
                activeChannels = emptyList(),
                notes = notes,
            )
        }
        notes.add("已注册 ${newRegistrations.size} 个通道：${newRegistrations.joinToString("、") { it.channelKey }}。")
        val active = newRegistrations.map { it.channelKey }
        Logx.i(TAG, "started channels=$active rate=$rateLabel")
        return SourceStartResult(started = true, message = null, activeChannels = active, notes = notes)
    }

    override fun stop(): SourceStopResult {
        val toUnregister: List<Registration>
        synchronized(lock) {
            toUnregister = ArrayList(registrations)
            registrations.clear()
            running = false
        }
        // Stop accepting samples before unregistering so late callbacks are dropped, not written late.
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
            notes.add("${reg.channelKey} 共写入 ${reg.emitted.get()} 条样本")
        }
        if (toUnregister.isEmpty()) {
            notes.add("IMU 采样源未处于运行状态，无需注销。")
        }
        return SourceStopResult(stopped = true, message = null, notes = notes)
    }

    /**
     * Converts a requested Hz to SensorManager's samplingPeriodUs.
     *  - rate <= 0 : 0 => SENSOR_DELAY_FASTEST (the framework then uses the sensor minDelay).
     *  - otherwise : round(1e6 / rate), explicitly clamped to sensor.minDelay when the request is
     *    faster than the hardware allows, so the report states the real bound instead of implying it.
     *  - on-change sensors: the period parameter does not define a sampling rate, use 0.
     * Returns (periodUs, clampNote).
     */
    private fun computeSamplingPeriodUs(rateHz: Int, minDelayUs: Int, isOnChange: Boolean): Pair<Int, String?> {
        if (isOnChange) {
            return 0 to "on-change 传感器：注册周期参数不构成采样率，事件按平台上报触发"
        }
        if (rateHz <= RATE_FASTEST) {
            return 0 to null
        }
        val raw = (1_000_000.0 / rateHz.toDouble()).roundToInt().coerceAtLeast(1)
        return if (minDelayUs > 0 && raw < minDelayUs) {
            minDelayUs to "请求 ${rateHz} Hz（${raw} us）快于传感器 minDelay=${minDelayUs} us，已按 minDelay 限幅"
        } else {
            raw to null
        }
    }
}
