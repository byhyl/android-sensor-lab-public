package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.Vec3

internal object NativePose {
    private val loaded = try { System.loadLibrary("walk"); true } catch (_: UnsatisfiedLinkError) { false }
    private external fun solve(data: DoubleArray, result: DoubleArray, focal: Double): Boolean
    data class Fit(val delta: Vec3, val count: Int, val error: Double)

    fun estimate(pairs: List<Pair<Vec3, Vec3>>, prediction: Vec3, focal: Double): Fit? {
        if (pairs.size < 8 || !loaded) return null
        val data = DoubleArray(6*pairs.size)
        pairs.forEachIndexed { i, (point, ray) ->
            val k = 6*i
            data[k] = point.x
            data[k+1] = point.y
            data[k+2] = point.z
            data[k+3] = ray.x
            data[k+4] = ray.y
            data[k+5] = ray.z
        }
        val x = doubleArrayOf(prediction.x,prediction.y,prediction.z,0.0,0.0)
        if (!solve(data,x,focal)) return null
        return Fit(Vec3(x[0],x[1],x[2]),x[3].toInt(),x[4])
    }
}
