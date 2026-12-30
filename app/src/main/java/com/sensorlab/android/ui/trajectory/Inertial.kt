package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.*
import kotlin.math.*

internal data class ImuStep(val displacement: Vec3, val velocity: Vec3)
internal data class Reading(val time: Long, val accel: Vec3, val gyro: Vec3)

internal fun interpolate(a: Quaternion, b: Quaternion, t: Double): Quaternion {
    val sign = if (a.w*b.w + a.x*b.x + a.y*b.y + a.z*b.z < 0) -1 else 1
    fun mix(x: Double, y: Double) = x*(1-t) + y*t*sign
    return Quaternion(mix(a.w,b.w), mix(a.x,b.x), mix(a.y,b.y), mix(a.z,b.z)).normalized()
}

internal class Inertial {
    private val readings = ArrayDeque<Reading>()
    private var bias = Vec3.ZERO
    private var offset = Vec3.ZERO
    var ready = false
        private set

    fun add(r: Reading, q: Quaternion) {
        if (!r.accel.isFinite() || !r.gyro.isFinite()) return
        val gap = readings.lastOrNull()?.let { r.time - it.time }
        if (gap != null && gap !in 1..40_000_000L) readings.clear()
        if (!ready) {
            val residual = r.accel - AttitudeProjection.rotate(q.conjugate(), Vec3.UP * 9.80665)
            if (r.gyro.norm() > .06 || residual.norm() > .45) {
                readings.clear()
                return
            }
            if (readings.isEmpty()) { bias = Vec3.ZERO; offset = Vec3.ZERO }
            bias += r.gyro
            offset += residual
            if (readings.isNotEmpty() && r.time - readings.first().time >= 800_000_000L) {
                bias *= 1.0/(readings.size+1)
                offset *= 1.0/(readings.size+1)
                ready = true
            }
        }
        readings.add(r)
        while (readings.size > 256) readings.removeFirst()
    }

    fun integrate(start: Long, end: Long, attitude: Quaternion): ImuStep? {
        if (!ready || end-start !in 1..400_000_000L || readings.isEmpty() ||
            readings.first().time > start || readings.last().time < end-20_000_000L) return null
        var q = attitude
        var v = Vec3.ZERO
        var p = Vec3.ZERO
        for (i in readings.indices) {
            val r = readings[i]
            val dt = (minOf(end, readings.getOrNull(i+1)?.time ?: end) - maxOf(start,r.time))*1e-9
            if (dt <= 0) continue
            val omega = r.gyro - bias
            val half = omega.norm()*dt*.5
            val axis = omega.normalized()*sin(half)
            val next = q.times(Quaternion(cos(half),axis.x,axis.y,axis.z)).normalized()
            val a = AttitudeProjection.rotate(interpolate(q,next,.5),r.accel-offset) - Vec3.UP*9.80665
            p += v*dt + a*(.5*dt*dt)
            v += a*dt
            q = next
        }
        return ImuStep(p,v)
    }
}

// Camera2 pre-correction array -> centred preview crop -> device-natural orientation.
internal data class Intrinsics(val fx: Double,val fy: Double,val cx: Double,val cy: Double)
internal fun calibration(k: FloatArray?, width: Int, height: Int, rotation: Int, short: Int): Intrinsics? {
    if (k == null || k.size < 4 || k.any { !it.isFinite() } || k[0]<=0 || k[1]<=0 ||
        k[2] !in 1f..width.toFloat() || k[3] !in 1f..height.toFloat()) return null
    val scale = max(288.0/width,short.toDouble()/height)
    val x = (k[2]-width*.5)*scale
    val y = (k[3]-height*.5)*scale
    val a = k[0]*scale
    val b = k[1]*scale
    return when(rotation) {
        90 -> Intrinsics(b,a,short*.5-y,144+x)
        180 -> Intrinsics(a,b,144-x,short*.5-y)
        270 -> Intrinsics(b,a,short*.5+y,144-x)
        else -> Intrinsics(a,b,144+x,short*.5+y)
    }
}
