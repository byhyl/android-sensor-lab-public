package com.sensorlab.android.inspector

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.CapabilityEvidence
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.model.SensorProbeReport
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.Logx
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sensor registration probe used by the Hardware Inspector.
 *
 * The probe answers exactly one question: **can this app actually obtain callbacks from this
 * sensor?** The delivered values are deliberately ignored — no physical interpretation, no unit
 * conversion, no range check — so the probe can never fabricate a semantic result.
 *
 * Evidence produced:
 *  - registerListener returns false / throws        -> UNAVAILABLE
 *  - registration succeeded, zero callbacks         -> REGISTERED
 *  - at least one callback                          -> DATA_RECEIVED
 *
 * Callbacks are delivered on a dedicated [HandlerThread] so the probe works no matter which thread
 * called in, and so the UI thread is never blocked by event delivery.
 */
internal object SensorProber {

    private const val TAG = "SensorProber"

    /** A frequency estimate is only published after this many callbacks. */
    private const val MIN_RATE_SAMPLES = 3

    /** Stop collecting once this many callbacks have arrived (enough for a rate estimate). */
    private const val MAX_RATE_SAMPLES = 400

    /** Continuous sensors keep collecting for this long after the first callback. */
    private const val CONTINUOUS_COLLECT_MS = 420L

    /** Event driven sensors only get a short grace window after the first callback. */
    private const val EVENT_COLLECT_MS = 120L

    /** Requested period when the sensor does not declare minDelay. */
    private const val FALLBACK_SAMPLING_PERIOD_US = 10_000

    // ------------------------------------------------------------------ public entry points

    /** Probes a single descriptor on a freshly created callback thread. Never throws. */
    fun probe(context: Context, descriptor: SensorDescriptor, timeoutMs: Long): SensorProbeReport {
        val manager = SensorCatalog.sensorManager(context)
            ?: return unavailableReport(
                descriptor,
                error = "SensorManager 服务不可用",
                note = "本机没有传感器服务，无法执行注册探针。",
            )
        val thread = HandlerThread("hardware-sensor-probe")
        thread.start()
        return try {
            probeOnHandler(context, manager, descriptor, Handler(thread.looper), timeoutMs)
        } catch (t: Throwable) {
            Logx.e(TAG, "probe crashed for ${descriptor.channelKey}", t)
            unavailableReport(
                descriptor,
                error = "探针异常：${describeError(t)}",
                note = "传感器探针在内部异常后安全终止，未取得任何数据。",
            )
        } finally {
            thread.quitSafely()
        }
    }

    /**
     * Probes every descriptor sequentially, reusing one callback thread for the whole run.
     * Individual failures are isolated: one sensor can never abort the audit.
     */
    fun probeAll(
        context: Context,
        descriptors: List<SensorDescriptor>,
        timeoutMs: Long,
        onProgress: ((completed: Int, total: Int, current: SensorDescriptor) -> Unit)?,
    ): List<SensorProbeReport> {
        if (descriptors.isEmpty()) return emptyList()
        val manager = SensorCatalog.sensorManager(context)
        if (manager == null) {
            return descriptors.map {
                unavailableReport(
                    it,
                    error = "SensorManager 服务不可用",
                    note = "本机没有传感器服务，无法执行注册探针。",
                )
            }
        }
        val thread = HandlerThread("hardware-sensor-probe")
        thread.start()
        val handler = Handler(thread.looper)
        val reports = ArrayList<SensorProbeReport>(descriptors.size)
        try {
            descriptors.forEachIndexed { index, descriptor ->
                val report = try {
                    probeOnHandler(context, manager, descriptor, handler, timeoutMs)
                } catch (t: Throwable) {
                    Logx.w(TAG, "probe failed for ${descriptor.channelKey}", t)
                    unavailableReport(
                        descriptor,
                        error = "探针异常：${describeError(t)}",
                        note = "该传感器的探针异常已被隔离，其余传感器继续探测。",
                    )
                }
                reports.add(report)
                if (onProgress != null) {
                    runCatching { onProgress(index + 1, descriptors.size, descriptor) }
                        .onFailure { Logx.w(TAG, "progress callback failed", it) }
                }
            }
        } finally {
            thread.quitSafely()
        }
        return reports
    }

    /** Report used when the audit only enumerated sensors (probeSensors = false). */
    fun enumeratedReport(descriptor: SensorDescriptor): SensorProbeReport {
        val note = if (descriptor.isVendorCustomType) {
            "仅枚举（未注册监听）：厂商自定义类型（type=${descriptor.type}），不解释数值语义。"
        } else {
            "仅枚举（未注册监听）：App 能看到该传感器，但未证明可以取得数据，因此最高只到“App 可枚举”等级。"
        }
        return SensorProbeReport(
            descriptor = descriptor,
            evidence = CapabilityEvidence.ENUMERATED,
            registered = false,
            samplesReceived = 0,
            observedRateHz = null,
            firstSampleTimestampNanos = null,
            lastSampleTimestampNanos = null,
            errorMessage = null,
            note = note,
        )
    }

    // ------------------------------------------------------------------ probe core

    private fun probeOnHandler(
        context: Context,
        manager: SensorManager,
        descriptor: SensorDescriptor,
        handler: Handler,
        timeoutMs: Long,
    ): SensorProbeReport {
        val sensor = findFrameworkSensor(manager, descriptor)
            ?: return unavailableReport(
                descriptor,
                error = "运行时无法枚举到该传感器（动态传感器可能已被移除）",
                note = "仅保留枚举信息，未能执行注册探针。",
            )

        // A few sensor types are protected by runtime permissions; never claim them without it.
        val requiredPermission = requiredRuntimePermission(sensor.type)
        if (requiredPermission != null && !isPermissionGranted(context, requiredPermission)) {
            return unavailableReport(
                descriptor,
                error = "缺少运行时权限 $requiredPermission，系统拒绝注册",
                note = "该传感器类型受运行时权限保护：$requiredPermission 未声明或未授予，因此“不可用”指本 App 无法访问，不代表硬件不存在。",
            )
        }

        val requestedPeriodUs = requestedSamplingPeriodUs(sensor)
        val state = ProbeState()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                // Intentionally no value inspection: only arrival and timestamp are used.
                if (event != null) state.accept(event.timestamp)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // Accuracy does not change the evidence level; nothing to record.
            }
        }

        var registered = false
        var registerError: String? = null
        try {
            registered = manager.registerListener(listener, sensor, requestedPeriodUs, handler)
        } catch (t: Throwable) {
            registerError = describeError(t)
        }
        if (!registered) {
            return unavailableReport(
                descriptor,
                error = "registerListener 失败：${registerError ?: "系统拒绝注册（可能受厂商/系统策略限制）"}",
                note = "注册监听未成功，因此不能声称该传感器可读。",
            )
        }

        var interrupted = false
        var unregisterFailed: String? = null
        try {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
            val firstArrived = state.latch.await(
                (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L),
                TimeUnit.MILLISECONDS,
            )
            if (firstArrived) {
                val continuous = descriptor.reportingModeCode == Sensor.REPORTING_MODE_CONTINUOUS
                val window = if (continuous) CONTINUOUS_COLLECT_MS else EVENT_COLLECT_MS
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                collectFor(minOf(window, remaining), state)
            }
        } catch (ie: InterruptedException) {
            interrupted = true
            Thread.currentThread().interrupt()
        } finally {
            // Stop counting first so late callbacks cannot inflate the sample count.
            state.accepting = false
            try {
                manager.unregisterListener(listener)
            } catch (t: Throwable) {
                unregisterFailed = describeError(t)
                Logx.w(TAG, "unregisterListener failed for ${descriptor.channelKey}", t)
            }
        }

        val snapshot = state.snapshot()
        val continuous = descriptor.reportingModeCode == Sensor.REPORTING_MODE_CONTINUOUS
        val firstTs = snapshot.firstTs
        val lastTs = snapshot.lastTs
        val observedRateHz: Double? =
            if (continuous && snapshot.count >= MIN_RATE_SAMPLES && firstTs != null && lastTs != null && lastTs > firstTs) {
                (snapshot.count - 1).toDouble() * 1_000_000_000.0 / (lastTs - firstTs).toDouble()
            } else {
                null
            }
        val evidence = if (snapshot.count > 0) CapabilityEvidence.DATA_RECEIVED else CapabilityEvidence.REGISTERED
        val note = buildProbeNote(
            context = context,
            descriptor = descriptor,
            samples = snapshot.count,
            observedRateHz = observedRateHz,
            requestedPeriodUs = requestedPeriodUs,
            timeoutMs = timeoutMs,
            interrupted = interrupted,
            unregisterFailed = unregisterFailed,
        )
        return SensorProbeReport(
            descriptor = descriptor,
            evidence = evidence,
            registered = true,
            samplesReceived = snapshot.count,
            observedRateHz = observedRateHz,
            firstSampleTimestampNanos = snapshot.firstTs,
            lastSampleTimestampNanos = snapshot.lastTs,
            errorMessage = null,
            note = note,
        )
    }

    private fun collectFor(durationMs: Long, state: ProbeState) {
        if (durationMs <= 0L) return
        val end = SystemClock.elapsedRealtime() + durationMs
        while (SystemClock.elapsedRealtime() < end && state.currentCount() < MAX_RATE_SAMPLES) {
            try {
                Thread.sleep(10L)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun findFrameworkSensor(manager: SensorManager, descriptor: SensorDescriptor): Sensor? = try {
        manager.getSensorList(Sensor.TYPE_ALL).firstOrNull { it.id == descriptor.sensorId && it.type == descriptor.type }
    } catch (t: Throwable) {
        Logx.w(TAG, "getSensorList failed", t)
        null
    }

    private fun requestedSamplingPeriodUs(sensor: Sensor): Int {
        val minDelay = try {
            sensor.minDelay
        } catch (t: Throwable) {
            0
        }
        return if (minDelay > 0) minDelay else FALLBACK_SAMPLING_PERIOD_US
    }

    /** Runtime permission required by a well known sensor type, if any. */
    private fun requiredRuntimePermission(sensorType: Int): String? = when (sensorType) {
        Sensor.TYPE_HEART_RATE -> "android.permission.BODY_SENSORS"
        else -> null
    }

    private fun isPermissionGranted(context: Context, permission: String): Boolean = try {
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    private fun buildProbeNote(
        context: Context,
        descriptor: SensorDescriptor,
        samples: Int,
        observedRateHz: Double?,
        requestedPeriodUs: Int,
        timeoutMs: Long,
        interrupted: Boolean,
        unregisterFailed: String?,
    ): String {
        val parts = ArrayList<String>()
        val requestedHz = if (requestedPeriodUs > 0) 1_000_000.0 / requestedPeriodUs else null
        if (requestedHz != null) {
            parts.add("注册周期 $requestedPeriodUs µs（≈${Fmt.number(requestedHz, 1)} Hz 请求上限）")
        }
        when (descriptor.reportingModeCode) {
            Sensor.REPORTING_MODE_ON_CHANGE ->
                parts.add("事件型(on-change)：频率无物理意义，不计算观测频率")
            Sensor.REPORTING_MODE_ONE_SHOT ->
                parts.add("单次触发(one-shot)：注册后最多触发一次，未触发不代表传感器故障")
            Sensor.REPORTING_MODE_SPECIAL_TRIGGER ->
                parts.add("特殊触发(special-trigger)：仅在特定条件触发，静置时无回调属正常")
            else ->
                if (observedRateHz != null) parts.add("连续型(continuous)：按首末时间戳估算观测频率")
        }
        if (samples == 0) {
            parts.add("$timeoutMs ms 窗口内未收到任何回调")
        } else if (observedRateHz == null && descriptor.reportingModeCode == Sensor.REPORTING_MODE_CONTINUOUS) {
            parts.add("仅收到 $samples 个样本，样本不足，未给出频率估计")
        }
        val declaredMax = descriptor.declaredMaxRateHz
        if (declaredMax != null && declaredMax > Permissions.HIGH_RATE_THRESHOLD_HZ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !Permissions.hasHighSamplingRate(context)) {
                parts.add(
                    "声明最高 ${Fmt.number(declaredMax, 0)} Hz 超过 200 Hz，但缺少 HIGH_SAMPLING_RATE_SENSORS，" +
                        "Android 12+ 会限幅到约 200 Hz；观测频率反映限幅后的真实结果"
                )
            } else {
                parts.add("声明最高 ${Fmt.number(declaredMax, 0)} Hz；观测频率仍受系统调度与队列深度影响")
            }
        }
        if (descriptor.minDelayUs <= 0) parts.add("系统未声明 minDelay，按 10 ms 周期注册")
        if (descriptor.isVendorCustomType) {
            parts.add("厂商自定义类型（type=${descriptor.type}）：仅确认是否收到数据，不解释数值语义")
        }
        if (descriptor.isWakeUpSensor) parts.add("wake-up 传感器：探针期间会唤醒应用处理器，存在额外功耗")
        if (interrupted) parts.add("探针线程被中断，样本可能不完整")
        if (unregisterFailed != null) parts.add("注销监听异常：$unregisterFailed（已尽力释放）")
        return parts.joinToString("；")
    }

    private fun unavailableReport(
        descriptor: SensorDescriptor,
        error: String,
        note: String?,
    ): SensorProbeReport = SensorProbeReport(
        descriptor = descriptor,
        evidence = CapabilityEvidence.UNAVAILABLE,
        registered = false,
        samplesReceived = 0,
        observedRateHz = null,
        firstSampleTimestampNanos = null,
        lastSampleTimestampNanos = null,
        errorMessage = error.takeIf { it.isNotBlank() },
        note = note?.takeIf { it.isNotBlank() },
    )

    private fun describeError(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}"

    /** Thread safe callback counter; callbacks arrive on the probe handler thread. */
    private class ProbeState {
        private val lock = Any()
        private var count = 0
        private var first = 0L
        private var last = 0L

        val latch = CountDownLatch(1)

        @Volatile
        var accepting: Boolean = true

        fun accept(timestampNanos: Long) {
            if (!accepting) return
            synchronized(lock) {
                if (!accepting) return
                count += 1
                if (count == 1) {
                    first = timestampNanos
                    latch.countDown()
                }
                last = timestampNanos
            }
        }

        fun currentCount(): Int = synchronized(lock) { count }

        fun snapshot(): Snapshot = synchronized(lock) {
            if (count <= 0) Snapshot(0, null, null) else Snapshot(count, first, last)
        }
    }

    private data class Snapshot(val count: Int, val firstTs: Long?, val lastTs: Long?)
}
