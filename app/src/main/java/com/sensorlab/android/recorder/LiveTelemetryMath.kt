package com.sensorlab.android.recorder

import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.model.SensorSample
import com.sensorlab.android.sensor.imu.AttitudeMath
import com.sensorlab.android.sensor.imu.EulerAngles
import com.sensorlab.android.sensor.imu.Quaternion
import kotlin.math.sqrt

/** 最新三轴测量值（加速度 m/s^2 / 角速度 rad/s，单位沿用原始传感器值）。 */
data class LiveVector3(val x: Double, val y: Double, val z: Double) {
    fun magnitude(): Double = sqrt(x * x + y * y + z * z)
    fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()
}

/** 最新定位快照（全部来自 [GnssLocationRecord] 真实字段，未提供的数据不伪造）。 */
data class LiveGnssFix(
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val altitudeM: Double,
    val hasAltitude: Boolean,
    val speedMps: Double,
    val hasSpeed: Boolean,
    val satellites: Int,
    val satellitesUsedInFix: Int,
    val horizontalAccuracyM: Double,
    val hasAccuracy: Boolean,
    val utcTimeMillis: Long,
)

/** 实时遥测的纯数据快照（不含 Bitmap，可在 JVM 单测中完整覆盖更新逻辑）。 */
data class LiveTelemetrySnapshot(
    val quaternion: Quaternion? = null,
    val euler: EulerAngles? = null,
    val accel: LiveVector3? = null,
    val gyro: LiveVector3? = null,
    val gnss: LiveGnssFix? = null,
    val imuSampleCount: Long = 0L,
    val gnssSampleCount: Long = 0L,
) {
    val hasAttitude: Boolean get() = quaternion != null
    val hasGnss: Boolean get() = gnss != null
}

/** 实时遥测的纯解析/更新逻辑（不 import android.*，可 JVM 单测）。 */
object LiveTelemetryMath {

    /** rotation_vector → 四元数；数组非法/非有限/非单位长度时返回 null（不显示坏姿态）。 */
    fun rotationVectorQuaternion(values: DoubleArray): Quaternion? = AttitudeMath.fromRotationVector(values)

    /** 四元数 → Z-Y-X 欧拉角（度），复用 IMU 模块的同一套约定。 */
    fun eulerOf(quaternion: Quaternion): EulerAngles = AttitudeMath.toEuler(quaternion)

    /** 加速度样本 → 最新三轴；样本不足 3 个或含非有限值时返回 null。 */
    fun accelOf(sample: SensorSample): LiveVector3? = vectorOf(sample)

    /** 陀螺仪样本 → 最新三轴。 */
    fun gyroOf(sample: SensorSample): LiveVector3? = vectorOf(sample)

    private fun vectorOf(sample: SensorSample): LiveVector3? {
        val v = sample.values
        if (v.size < 3) return null
        val vector = LiveVector3(v[0], v[1], v[2])
        return if (vector.isFinite()) vector else null
    }

    /** 定位记录 → 最新定位快照；经纬度非法时返回 null（例如损坏记录）。 */
    fun gnssFixOf(record: GnssLocationRecord): LiveGnssFix? {
        val lat = record.latitudeDeg
        val lon = record.longitudeDeg
        if (!lat.isFinite() || !lon.isFinite()) return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return LiveGnssFix(
            latitudeDeg = lat,
            longitudeDeg = lon,
            altitudeM = record.altitudeEllipsoidM,
            hasAltitude = record.hasAltitude,
            speedMps = record.speedMps,
            hasSpeed = record.hasSpeed,
            satellites = record.satelliteCount,
            satellitesUsedInFix = record.satellitesUsedInFix,
            horizontalAccuracyM = record.horizontalAccuracyM,
            hasAccuracy = record.hasHorizontalAccuracy,
            utcTimeMillis = record.utcTimeMillis,
        )
    }
}

/**
 * 相机预览解码节流（纯 JVM）：限制解码频率（录制时 1–2 fps），并保证首次帧立即解码。
 * 线程安全由调用方保证（Android 实现里由 LiveTelemetry 的单一解码线程 + CAS 保证）。
 */
class PreviewThrottle(private val minIntervalMs: Long) {

    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be >= 0" }
    }

    private var hasAccepted = false
    private var lastAcceptedAtMs = 0L

    fun shouldAccept(nowMs: Long): Boolean {
        if (!hasAccepted || nowMs - lastAcceptedAtMs >= minIntervalMs) {
            hasAccepted = true
            lastAcceptedAtMs = nowMs
            return true
        }
        return false
    }

    fun reset() {
        hasAccepted = false
        lastAcceptedAtMs = 0L
    }
}

/**
 * 遥测聚合器（纯 JVM）：把 sensor/GNSS 记录合并为最新快照。
 * 调用方负责线程安全（[LiveTelemetry] 用 lock 串行化 onRecord 与 snapshot）。
 */
class LiveTelemetryAggregator {

    private var current = LiveTelemetrySnapshot()

    fun resetSession() {
        current = LiveTelemetrySnapshot()
    }

    /** @return true 当快照发生变化。 */
    fun onSensorSample(sample: SensorSample): Boolean {
        if (sample.modality != com.sensorlab.android.core.model.Modality.IMU) return false
        return when (sample.channelKey) {
            "rotation_vector" -> {
                val q = LiveTelemetryMath.rotationVectorQuaternion(sample.values) ?: return false
                current = current.copy(
                    quaternion = q,
                    euler = LiveTelemetryMath.eulerOf(q),
                    imuSampleCount = current.imuSampleCount + 1,
                )
                true
            }
            "accel", "accel_uncal" -> {
                val v = LiveTelemetryMath.accelOf(sample) ?: return false
                current = current.copy(accel = v, imuSampleCount = current.imuSampleCount + 1)
                true
            }
            "gyro", "gyro_uncal" -> {
                val v = LiveTelemetryMath.gyroOf(sample) ?: return false
                current = current.copy(gyro = v, imuSampleCount = current.imuSampleCount + 1)
                true
            }
            else -> false
        }
    }

    /** @return true 当快照发生变化。 */
    fun onGnssRecord(record: GnssLocationRecord): Boolean {
        val fix = LiveTelemetryMath.gnssFixOf(record) ?: return false
        current = current.copy(gnss = fix, gnssSampleCount = current.gnssSampleCount + 1)
        return true
    }

    fun snapshot(): LiveTelemetrySnapshot = current
}
