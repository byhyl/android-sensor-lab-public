package com.sensorlab.android.sensor.gnss

import android.content.Context
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.model.EventCode
import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.model.GnssNmeaRecord
import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.RecordingContext
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.recorder.RecordingSource
import com.sensorlab.android.recorder.SourceStartResult
import com.sensorlab.android.recorder.SourceStopResult
import java.util.concurrent.atomic.AtomicLong

/**
 * 把 GNSS 定位 / 卫星状态 / 原始观测 / 时钟 / NMEA 写入会话（owner: GNSS 模块）。
 *
 * 契约：
 *  - 需要 ACCESS_FINE_LOCATION；没有权限返回 started=false 并给出明确中文原因（同时写 PERMISSION_DENIED 事件）。
 *  - 没有 GPS Provider 返回 started=false；Provider 存在但开关关闭仍 started=true（等用户开启，不伪造数据）。
 *  - 室内无星只是"没有观测"：started 仍为 true，状态文本与事件都如实说明"等待室外天空视野"。
 *  - 原始观测按设备能力可选：不支持时只记录定位结果与卫星状态，并写 GNSS_UNAVAILABLE 事件说明。
 *
 * config 允许调用方（将来的 RecordingEngine 集成）传入本次会话参数；当前 RecordingEngine 仍以
 * GnssRecordingSource(appContext) 构造，因此使用与 RecordingConfig 默认值一致的默认参数
 * （1 Hz / 0 m / 开启原始观测 / 关闭 NMEA）。
 */
class GnssRecordingSource(
    private val context: Context,
    private val config: RecordingConfig = RecordingConfig(),
) : RecordingSource {

    companion object {
        private const val TAG = "GnssRecordingSource"
    }

    override val modality: Modality get() = Modality.GNSS
    override val displayName: String get() = "GNSS 卫星导航"

    private val lock = Any()
    private val repository = GnssRepository(context)

    @Volatile private var started = false
    @Volatile private var sinkRef: ((LabRecord) -> Unit)? = null
    @Volatile private var eventSinkRef: ((severity: String, code: String, detail: String) -> Unit)? = null
    @Volatile private var zeroSatelliteWarningEmitted = false

    private val locationCounter = AtomicLong(0L)
    private val satelliteSnapshotCounter = AtomicLong(0L)
    private val satelliteRowCounter = AtomicLong(0L)
    private val measurementCounter = AtomicLong(0L)
    private val clockCounter = AtomicLong(0L)
    private val nmeaCounter = AtomicLong(0L)

    override fun start(
        context: RecordingContext,
        sink: (LabRecord) -> Unit,
        eventSink: (severity: String, code: String, detail: String) -> Unit,
    ): SourceStartResult = synchronized(lock) {
        startLocked(context, sink, eventSink)
    }

    private fun startLocked(
        context: RecordingContext,
        sink: (LabRecord) -> Unit,
        eventSink: (severity: String, code: String, detail: String) -> Unit,
    ): SourceStartResult {
        if (started) return SourceStartResult(started = false, message = "GNSS 采集已在运行中。")
        if (!Permissions.hasFineLocation(this.context)) {
            eventSink("WARN", EventCode.PERMISSION_DENIED, "GNSS 采集需要 ACCESS_FINE_LOCATION 精确定位权限，当前未授予。")
            return SourceStartResult(
                started = false,
                message = "缺少 ACCESS_FINE_LOCATION（精确定位）权限：GNSS 采集未启动。",
            )
        }
        if (!repository.isGpsProviderPresent()) {
            eventSink("WARN", EventCode.GNSS_UNAVAILABLE, "本机没有 GPS Provider：GNSS 采集未启动。")
            return SourceStartResult(
                started = false,
                message = "本机没有 GPS Provider：不支持卫星定位，GNSS 采集未启动。",
            )
        }

        resetCounters()
        sinkRef = sink
        eventSinkRef = eventSink
        repository.invalidateCapabilityCache()
        repository.bindSession(
            sequencer = { context.sequencer.next() },
            sessionStartElapsedRealtimeNanos = context.sessionStartElapsedRealtimeNanos,
        )
        repository.setMeasurementListener { record ->
            measurementCounter.incrementAndGet()
            invokeSink(record)
        }

        val includeMeasurements = config.enableGnssMeasurements
        val measurementsSupported = includeMeasurements && repository.supportsMeasurements()
        val notes = ArrayList<String>()
        if (includeMeasurements && !measurementsSupported) {
            eventSink(
                "WARN",
                EventCode.GNSS_UNAVAILABLE,
                "设备未开放 GnssMeasurement 原始观测：本次会话只记录定位结果与卫星状态，不写测量/时钟行。",
            )
            notes += "本机不支持 GnssMeasurement 原始观测：gnss/measurements.csv 与 gnss/clock.csv 不会出现观测行。"
        }
        if (!includeMeasurements) {
            notes += "配置关闭了 GNSS 原始观测（enable_gnss_measurements=false）：只记录定位结果与卫星状态。"
        }

        val error = repository.start(
            includeMeasurements = includeMeasurements,
            includeNmea = config.enableNmea,
            minIntervalMs = config.gnssMinIntervalMs.coerceAtLeast(0L),
            minDistanceMeters = config.gnssMinDistanceMeters.coerceAtLeast(0f),
            onLocation = { record: GnssLocationRecord ->
                locationCounter.incrementAndGet()
                invokeSink(record)
            },
            onClock = { record ->
                clockCounter.incrementAndGet()
                invokeSink(record)
            },
            onSky = { snapshot ->
                satelliteSnapshotCounter.incrementAndGet()
                for (satellite in snapshot.satellites) {
                    satelliteRowCounter.incrementAndGet()
                    invokeSink(satellite)
                }
                if (snapshot.satelliteCount == 0 && !zeroSatelliteWarningEmitted) {
                    zeroSatelliteWarningEmitted = true
                    emitEvent(
                        "INFO",
                        EventCode.GNSS_UNAVAILABLE,
                        "当前 0 颗可见卫星（室内/遮挡属正常）：等待室外天空视野，不产生任何伪造观测。",
                    )
                }
            },
            onNmea = { utcMillis, sentence, receiveNanos ->
                nmeaCounter.incrementAndGet()
                invokeSink(
                    GnssNmeaRecord(
                        seq = context.sequencer.next(),
                        receiveNanos = receiveNanos,
                        sessionElapsedNanos = context.elapsedNanos(receiveNanos),
                        utcTimeMillis = utcMillis,
                        sentence = sentence,
                    )
                )
            },
            onError = { message ->
                emitEvent("WARN", EventCode.GNSS_UNAVAILABLE, message)
            },
        )
        if (error != null) {
            repository.setMeasurementListener(null)
            repository.clearSessionBinding()
            sinkRef = null
            eventSinkRef = null
            eventSink("WARN", EventCode.GNSS_UNAVAILABLE, error)
            return SourceStartResult(started = false, message = error)
        }

        started = true
        zeroSatelliteWarningEmitted = false
        val warnings = repository.startWarnings()
        for (warning in warnings) {
            emitEvent("WARN", EventCode.GNSS_UNAVAILABLE, warning)
            notes += warning
        }
        notes += "GNSS 订阅参数：定位间隔 ${config.gnssMinIntervalMs} ms，最小距离 ${config.gnssMinDistanceMeters} m，" +
            "原始观测=" + (if (measurementsSupported) "开" else "关") +
            "，NMEA=" + (if (config.enableNmea) "开" else "关") + "。"
        if (!repository.isGpsProviderEnabled()) {
            notes += "GPS 开关当前关闭：会话将等待用户在系统设置中开启定位；期间不产生定位行。"
        }
        if (measurementsSupported) {
            notes += "原始观测时间戳为 GNSS 时钟域（CLOCK_BOOTTIME 由 receive_nanos 给出），伪距/ADR 有效性逐行标注。"
        }

        val channels = ArrayList<String>(5)
        channels += "location"
        channels += "satellite"
        if (measurementsSupported) {
            channels += "measurement"
            channels += "clock"
        }
        if (config.enableNmea) channels += "nmea"
        Logx.i(TAG, "GNSS source started, channels=" + channels + ", warnings=" + warnings.size)
        return SourceStartResult(
            started = true,
            message = null,
            activeChannels = channels,
            notes = notes,
        )
    }

    override fun stop(): SourceStopResult = synchronized(lock) { stopLocked() }

    private fun stopLocked(): SourceStopResult {
        if (!started) return SourceStopResult(stopped = false, message = "GNSS 采集未在运行。")
        repository.stop()
        repository.setMeasurementListener(null)
        repository.clearSessionBinding()
        started = false
        sinkRef = null
        eventSinkRef = null
        val notes = ArrayList<String>(3)
        notes += "GNSS 统计：定位 " + locationCounter.get() + " 条，卫星状态快照 " + satelliteSnapshotCounter.get() +
            " 次（卫星行 " + satelliteRowCounter.get() + " 条），原始观测 " + measurementCounter.get() +
            " 条，时钟 " + clockCounter.get() + " 条，NMEA " + nmeaCounter.get() + " 条。"
        if (locationCounter.get() == 0L) {
            notes += "本次会话没有收到任何系统定位结果（可能全程室内/无星）：gnss/locations.csv 可能不存在，属正常现象。"
        }
        if (measurementCounter.get() == 0L) {
            notes += "本次会话没有收到原始观测（设备不支持或全程无星）：gnss/measurements.csv 可能不存在，未伪造任何观测。"
        }
        notes += "系统定位结果不是高精度真值；原始观测未经钟差/电离层改正，仅供科研分析。"
        Logx.i(TAG, "GNSS source stopped")
        return SourceStopResult(stopped = true, message = null, notes = notes)
    }

    private fun resetCounters() {
        locationCounter.set(0L)
        satelliteSnapshotCounter.set(0L)
        satelliteRowCounter.set(0L)
        measurementCounter.set(0L)
        clockCounter.set(0L)
        nmeaCounter.set(0L)
    }

    private fun invokeSink(record: LabRecord) {
        try {
            sinkRef?.invoke(record)
        } catch (t: Throwable) {
            Logx.w(TAG, "sink failed for " + record.relPath, t)
        }
    }

    private fun emitEvent(severity: String, code: String, detail: String) {
        try {
            eventSinkRef?.invoke(severity, code, detail)
        } catch (t: Throwable) {
            Logx.w(TAG, "eventSink failed", t)
        }
    }
}
