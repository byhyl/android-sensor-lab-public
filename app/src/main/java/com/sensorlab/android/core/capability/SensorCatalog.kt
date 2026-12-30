package com.sensorlab.android.core.capability

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.util.Logx

/**
 * Enumerates every sensor the app can see and turns framework [Sensor] objects into
 * vendor independent [SensorDescriptor] records.
 *
 * Channel keys are derived from the *Android standard type*, never from the vendor sensor name,
 * so that data from different phone models stays comparable. Unknown/vendor private types keep a
 * `type_<n>` key and are never interpreted numerically.
 */
object SensorCatalog {

    private const val TAG = "SensorCatalog"

    /** Stable app channel keys for the standard types used by the labs. */
    private val channelKeys: Map<Int, String> = buildMap {
        put(Sensor.TYPE_ACCELEROMETER, "accel")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) put(Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, "accel_uncal")
        put(Sensor.TYPE_LINEAR_ACCELERATION, "linear_accel")
        put(Sensor.TYPE_GRAVITY, "gravity")
        put(Sensor.TYPE_GYROSCOPE, "gyro")
        put(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, "gyro_uncal")
        put(Sensor.TYPE_MAGNETIC_FIELD, "mag")
        put(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, "mag_uncal")
        put(Sensor.TYPE_ROTATION_VECTOR, "rotation_vector")
        put(Sensor.TYPE_GAME_ROTATION_VECTOR, "game_rotation_vector")
        put(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, "geomagnetic_rotation_vector")
        put(Sensor.TYPE_LIGHT, "light")
        put(Sensor.TYPE_PROXIMITY, "proximity")
        put(Sensor.TYPE_PRESSURE, "pressure")
        put(Sensor.TYPE_AMBIENT_TEMPERATURE, "ambient_temperature")
        put(Sensor.TYPE_RELATIVE_HUMIDITY, "relative_humidity")
        put(Sensor.TYPE_STEP_COUNTER, "step_counter")
        put(Sensor.TYPE_STEP_DETECTOR, "step_detector")
        put(Sensor.TYPE_SIGNIFICANT_MOTION, "significant_motion")
        put(Sensor.TYPE_HEART_RATE, "heart_rate")
        put(Sensor.TYPE_POSE_6DOF, "pose_6dof")
        put(Sensor.TYPE_STATIONARY_DETECT, "stationary_detect")
        put(Sensor.TYPE_MOTION_DETECT, "motion_detect")
        put(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, "low_latency_offbody_detect")
        put(Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, "accel_uncal")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) put(Sensor.TYPE_HINGE_ANGLE, "hinge_angle")
    }

    /** Units per standard type as documented by the Android sensor API. */
    private val units: Map<Int, String> = buildMap {
        put(Sensor.TYPE_ACCELEROMETER, "m/s^2")
        put(Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, "m/s^2")
        put(Sensor.TYPE_LINEAR_ACCELERATION, "m/s^2")
        put(Sensor.TYPE_GRAVITY, "m/s^2")
        put(Sensor.TYPE_GYROSCOPE, "rad/s")
        put(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, "rad/s")
        put(Sensor.TYPE_MAGNETIC_FIELD, "uT")
        put(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, "uT")
        put(Sensor.TYPE_ROTATION_VECTOR, "unit_quaternion")
        put(Sensor.TYPE_GAME_ROTATION_VECTOR, "unit_quaternion")
        put(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, "unit_quaternion")
        put(Sensor.TYPE_LIGHT, "lux")
        put(Sensor.TYPE_PROXIMITY, "cm")
        put(Sensor.TYPE_PRESSURE, "hPa")
        put(Sensor.TYPE_AMBIENT_TEMPERATURE, "degC")
        put(Sensor.TYPE_RELATIVE_HUMIDITY, "%")
        put(Sensor.TYPE_STEP_COUNTER, "steps")
        put(Sensor.TYPE_STEP_DETECTOR, "event")
        put(Sensor.TYPE_HEART_RATE, "bpm")
        put(Sensor.TYPE_POSE_6DOF, "mixed")
        put(Sensor.TYPE_HINGE_ANGLE, "deg")
    }

    /** Number of float values delivered for a standard type (values array length, excluding accuracy). */
    fun valueCountForType(type: Int): Int = when (type) {
        Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR,
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> 4
        Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
        Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_GRAVITY,
        Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
        Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> 3
        else -> 1
    }

    fun unitForType(type: Int): String = units[type] ?: "unknown"

    /** Android's own human readable type name; never a vendor string. */
    fun typeName(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "accelerometer"
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> "accelerometer_uncalibrated"
        Sensor.TYPE_LINEAR_ACCELERATION -> "linear_acceleration"
        Sensor.TYPE_GRAVITY -> "gravity"
        Sensor.TYPE_GYROSCOPE -> "gyroscope"
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "gyroscope_uncalibrated"
        Sensor.TYPE_MAGNETIC_FIELD -> "magnetic_field"
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "magnetic_field_uncalibrated"
        Sensor.TYPE_ROTATION_VECTOR -> "rotation_vector"
        Sensor.TYPE_GAME_ROTATION_VECTOR -> "game_rotation_vector"
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "geomagnetic_rotation_vector"
        Sensor.TYPE_LIGHT -> "light"
        Sensor.TYPE_PROXIMITY -> "proximity"
        Sensor.TYPE_PRESSURE -> "pressure"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "ambient_temperature"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "relative_humidity"
        Sensor.TYPE_STEP_COUNTER -> "step_counter"
        Sensor.TYPE_STEP_DETECTOR -> "step_detector"
        Sensor.TYPE_SIGNIFICANT_MOTION -> "significant_motion"
        Sensor.TYPE_HEART_RATE -> "heart_rate"
        Sensor.TYPE_POSE_6DOF -> "pose_6dof"
        Sensor.TYPE_STATIONARY_DETECT -> "stationary_detect"
        Sensor.TYPE_MOTION_DETECT -> "motion_detect"
        Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> "low_latency_offbody_detect"
        Sensor.TYPE_HINGE_ANGLE -> "hinge_angle"
        else -> if (type >= Sensor.TYPE_DEVICE_PRIVATE_BASE) "vendor_private_$type" else "android_type_$type"
    }

    fun channelKeyFor(sensor: Sensor): String = channelKeys[sensor.type] ?: "type_${sensor.type}"

    fun isImuType(type: Int): Boolean = type in setOf(
        Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_GRAVITY,
        Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
        Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
        Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR,
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
    )

    fun isEnvironmentType(type: Int): Boolean = type in setOf(
        Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY, Sensor.TYPE_PRESSURE,
        Sensor.TYPE_AMBIENT_TEMPERATURE, Sensor.TYPE_RELATIVE_HUMIDITY,
    )

    fun reportingModeName(mode: Int): String = when (mode) {
        Sensor.REPORTING_MODE_CONTINUOUS -> "continuous"
        Sensor.REPORTING_MODE_ON_CHANGE -> "on_change"
        Sensor.REPORTING_MODE_ONE_SHOT -> "one_shot"
        Sensor.REPORTING_MODE_SPECIAL_TRIGGER -> "special_trigger"
        else -> "unknown($mode)"
    }

    fun describe(sensor: Sensor): SensorDescriptor {
        val minDelayUs = sensor.minDelay
        val maxRate = if (minDelayUs > 0) 1_000_000.0 / minDelayUs.toDouble() else null
        val onTheFlyCustomType = sensor.type >= Sensor.TYPE_DEVICE_PRIVATE_BASE
        val maxRange = try { sensor.maximumRange } catch (t: Throwable) { Float.NaN }
        return SensorDescriptor(
            channelKey = channelKeyFor(sensor),
            sensorId = sensor.id,
            name = sensor.name ?: "unknown",
            vendor = sensor.vendor ?: "unknown",
            version = sensor.version,
            type = sensor.type,
            typeName = typeName(sensor.type),
            isVendorCustomType = onTheFlyCustomType,
            maxRange = maxRange,
            resolution = sensor.resolution,
            powerMilliAmp = sensor.power,
            minDelayUs = minDelayUs,
            maxDelayUs = sensor.maxDelay,
            reportingMode = reportingModeName(sensor.reportingMode),
            reportingModeCode = sensor.reportingMode,
            isOnChange = sensor.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE,
            fifoMaxEventCount = sensor.fifoMaxEventCount,
            fifoReservedEventCount = sensor.fifoReservedEventCount,
            isWakeUpSensor = sensor.isWakeUpSensor,
            isDynamicSensor = sensor.isDynamicSensor,
            highestDirectReportRateLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { sensor.highestDirectReportRateLevel } catch (t: Throwable) { 0 }
            } else 0,
            maxDelaySupported = sensor.maxDelay > 0,
            isAdditionalInfoSupported = sensor.isAdditionalInfoSupported,
            stringType = try { sensor.stringType ?: "" } catch (t: Throwable) { "" },
            declaredMaxRateHz = maxRate,
            unit = unitForType(sensor.type),
            valueCount = valueCountForType(sensor.type),
        )
    }

    /** Every sensor visible to the app, ordered by Android type then by name. */
    fun enumerate(context: Context): List<SensorDescriptor> {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return emptyList()
        val sensors = try { manager.getSensorList(Sensor.TYPE_ALL) } catch (t: Throwable) {
            Logx.e(TAG, "getSensorList failed", t)
            return emptyList()
        }
        return sensors.map { describe(it) }.sortedWith(compareBy({ it.type }, { it.name }))
    }

    fun sensorManager(context: Context): SensorManager? =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    /** Finds the framework sensor object for a channel key (first match wins). */
    fun findSensor(context: Context, channelKey: String): Sensor? {
        val manager = sensorManager(context) ?: return null
        return manager.getSensorList(Sensor.TYPE_ALL).firstOrNull { channelKeyFor(it) == channelKey }
    }

    fun maxDeclaredRateHz(descriptors: List<SensorDescriptor>): Double? =
        descriptors.mapNotNull { it.declaredMaxRateHz }.maxOrNull()
}
