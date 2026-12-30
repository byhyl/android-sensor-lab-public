package com.sensorlab.android.ui.trajectory

import android.content.Context
import android.hardware.*
import com.sensorlab.android.sensor.imu.*
import kotlin.math.abs

internal class MotionBuffer(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val samples = ArrayDeque<Pair<Long, Quaternion>>()
    private val inertial = Inertial()
    private var gyro: Pair<Long, Vec3>? = null
    private var available = false
    val status get() = when {
        !available -> "IMU 不可用"
        !inertial.ready -> "请静止约 1 秒"
        else -> "IMU 已初始化"
    }
    fun start() {
        val sensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        available = listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER).all {
            val s = manager.getDefaultSensor(it) ?: return@all false
            manager.registerListener(this, s, 10000)
        }
    }
    fun stop() = manager.unregisterListener(this)
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onSensorChanged(event: SensorEvent) {
        val t = event.timestamp
        val a = event.values
        fun vector() = Vec3(a[0].toDouble(),a[1].toDouble(),a[2].toDouble())
        when(event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> gyro = t to vector()
            Sensor.TYPE_ACCELEROMETER -> {
                val g = gyro ?: return
                if (abs(t-g.first) <= 20000000L)
                    inertial.add(Reading(t,vector(),g.second), attitude(t) ?: return)
            }
            else -> {
                val q = AttitudeMath.fromRotationVector(DoubleArray(a.size) { a[it].toDouble() }) ?: return
                samples.add(t to q)
                if (samples.size > 128) samples.removeFirst()
            }
        }
    }
    fun skew(ns: Long) = samples.minOfOrNull { abs(it.first-ns) } ?: Long.MAX_VALUE
    fun attitude(ns: Long): Quaternion? {
        val a = samples.lastOrNull { it.first <= ns }
        val b = samples.firstOrNull { it.first > ns }
        if (skew(ns) > 40000000L) return null
        if (a != null && b != null && b.first-a.first <= 60000000L)
            return interpolate(a.second,b.second,(ns-a.first).toDouble()/(b.first-a.first))
        return samples.minBy { abs(it.first-ns) }.second
    }
    fun step(from: Long, to: Long): ImuStep? =
        attitude(from)?.let { inertial.integrate(from,to,it) }
}
