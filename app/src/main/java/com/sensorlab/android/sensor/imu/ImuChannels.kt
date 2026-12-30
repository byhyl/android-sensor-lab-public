package com.sensorlab.android.sensor.imu

import android.content.Context
import android.hardware.Sensor
import android.os.Build
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.util.Logx

/**
 * Static description of one IMU channel the labs support.
 *
 * Channel keys are the app stable keys from [SensorCatalog] and are derived from the Android
 * standard sensor type, never from a vendor sensor name. [androidType] is only used to look the
 * sensor up with SensorManager.getDefaultSensor(); no device model or sensor name is hard coded.
 */
data class ImuChannelSpec(
    val channelKey: String,
    val labelZh: String,
    val unit: String,
    val androidType: Int,
    val minSdk: Int,
    val isUncalibrated: Boolean = false,
    val isRotationVector: Boolean = false,
) {
    /** Value slot names of SensorEvent.values (progressively longer arrays are handled by callers). */
    val valueLabels: List<String>
        get() = if (isRotationVector) {
            listOf("x", "y", "z", "w", "accuracy")
        } else {
            listOf("x", "y", "z")
        }

    /** Bias slots of *_UNCALIBRATED sensors; empty for calibrated ones. */
    val biasLabels: List<String>
        get() = if (isUncalibrated) listOf("bias_x", "bias_y", "bias_z") else emptyList()

    /** Number of raw values the framework delivers before the (optional) bias / accuracy slots. */
    val valueCount: Int get() = if (isRotationVector) 4 else 3
}

/** One channel resolved against the sensors that actually exist on this device. */
data class DiscoveredImuChannel(
    val spec: ImuChannelSpec,
    val sensor: Sensor?,
    val descriptor: SensorDescriptor?,
    val available: Boolean,
    val unavailableReason: String?,
) {
    val sensorName: String? get() = descriptor?.name ?: sensor?.name
    val vendor: String? get() = descriptor?.vendor ?: sensor?.vendor
    val unit: String get() = spec.unit
    val isOnChange: Boolean get() = descriptor?.isOnChange ?: false
    val minDelayUs: Int get() = descriptor?.minDelayUs ?: sensor?.minDelay ?: 0
    val declaredMaxRateHz: Double? get() = descriptor?.declaredMaxRateHz
}

/**
 * The 11 IMU channels of the V1.0 lab, in display order, resolved at runtime through
 * [SensorCatalog]. A channel that is not enumerated by the platform is reported as unavailable; it
 * is never re-opened through a vendor SDK and never faked.
 */
object ImuChannels {

    private const val TAG = "ImuChannels"

    val SPECS: List<ImuChannelSpec> = buildList {
        add(ImuChannelSpec("accel", "加速度计（含重力）", "m/s^2", Sensor.TYPE_ACCELEROMETER, minSdk = 1))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(
                ImuChannelSpec(
                    "accel_uncal", "加速度计（未校准）", "m/s^2",
                    Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, minSdk = 26, isUncalibrated = true,
                ),
            )
        }
        add(ImuChannelSpec("gyro", "陀螺仪", "rad/s", Sensor.TYPE_GYROSCOPE, minSdk = 1))
        add(
            ImuChannelSpec(
                "gyro_uncal", "陀螺仪（未校准）", "rad/s",
                Sensor.TYPE_GYROSCOPE_UNCALIBRATED, minSdk = 18, isUncalibrated = true,
            ),
        )
        add(ImuChannelSpec("mag", "磁力计", "uT", Sensor.TYPE_MAGNETIC_FIELD, minSdk = 1))
        add(
            ImuChannelSpec(
                "mag_uncal", "磁力计（未校准）", "uT",
                Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, minSdk = 18, isUncalibrated = true,
            ),
        )
        add(ImuChannelSpec("gravity", "重力", "m/s^2", Sensor.TYPE_GRAVITY, minSdk = 9))
        add(ImuChannelSpec("linear_accel", "线性加速度（去重力）", "m/s^2", Sensor.TYPE_LINEAR_ACCELERATION, minSdk = 9))
        add(
            ImuChannelSpec(
                "rotation_vector", "旋转矢量", "unit_quaternion",
                Sensor.TYPE_ROTATION_VECTOR, minSdk = 9, isRotationVector = true,
            ),
        )
        add(
            ImuChannelSpec(
                "game_rotation_vector", "游戏旋转矢量", "unit_quaternion",
                Sensor.TYPE_GAME_ROTATION_VECTOR, minSdk = 18, isRotationVector = true,
            ),
        )
        add(
            ImuChannelSpec(
                "geomagnetic_rotation_vector", "地磁旋转矢量", "unit_quaternion",
                Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, minSdk = 19, isRotationVector = true,
            ),
        )
    }

    /** Rotation vector family, best attitude source first. */
    val ATTITUDE_CANDIDATES: List<String> = listOf(
        "rotation_vector", "game_rotation_vector", "geomagnetic_rotation_vector",
    )

    /**
     * Gyroscope family used by the 3D attitude integrator, best source first.
     * The calibrated gyro is preferred because the framework already compensates the estimated
     * bias; TYPE_GYROSCOPE_UNCALIBRATED is used only as a fallback (its framework bias estimate is
     * subtracted by ImuLabController before the samples reach the pure integrator).
     */
    val INTEGRATION_CANDIDATES: List<String> = listOf("gyro", "gyro_uncal")

    fun specFor(channelKey: String): ImuChannelSpec? = SPECS.firstOrNull { it.channelKey == channelKey }

    /** Human readable unit for display; the rotation vector is unitless. */
    fun displayUnit(unit: String): String = if (unit == "unit_quaternion") "无量纲" else unit

    /**
     * Resolves every supported channel against this device. Uses SensorManager.getDefaultSensor()
     * so the framework default variant is chosen (a wake-up or secondary variant is never silently
     * substituted); falls back to SensorCatalog.findSensor() when the default lookup fails.
     */
    fun discover(context: Context): List<DiscoveredImuChannel> {
        val manager = SensorCatalog.sensorManager(context)
        val descriptors = runCatching { SensorCatalog.enumerate(context) }.getOrDefault(emptyList())
        return SPECS.filter { Build.VERSION.SDK_INT >= it.minSdk }.map { spec ->
            if (manager == null) {
                DiscoveredImuChannel(spec, null, null, false, "SensorManager 不可用")
            } else {
                val sensor = runCatching { manager.getDefaultSensor(spec.androidType) }.getOrNull()
                    ?: runCatching { SensorCatalog.findSensor(context, spec.channelKey) }.getOrNull()
                if (sensor == null) {
                    val desc = descriptors.firstOrNull { it.channelKey == spec.channelKey }
                    DiscoveredImuChannel(spec, null, desc, false, "本机未枚举到该传感器")
                } else {
                    val desc = runCatching { SensorCatalog.describe(sensor) }.getOrNull()
                    if (desc == null) {
                        Logx.w(TAG, "describe failed for ${spec.channelKey}")
                    }
                    DiscoveredImuChannel(spec, sensor, desc, true, null)
                }
            }
        }
    }

    /** Availability line for the UI ("缺少: xxx, yyy"). */
    fun missingSummary(channels: List<DiscoveredImuChannel>): String =
        channels.filterNot { it.available }.joinToString("、") { "${it.spec.labelZh}(${it.spec.channelKey})" }
}
