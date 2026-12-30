package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.*
import org.junit.Test
import org.junit.Assert.*

class InertialTest {
    val identity = Quaternion(1.0,0.0,0.0,0.0)
    @Test fun stationaryBiasAndMetricAcceleration() {
        val imu = Inertial()
        val a = Vec3(.1,0.0,9.80665)
        val g = Vec3(.01,0.0,0.0)
        for(i in 0..80) imu.add(Reading(i*10000000L,a,g),identity)
        assertTrue(imu.ready)
        val rest = imu.integrate(600000000,800000000,identity)!!
        assertTrue(rest.velocity.norm() < 1e-8)
        for(i in 81..101) imu.add(Reading(i*10000000L,a+Vec3.EAST,g),identity)
        val step = imu.integrate(810000000,1010000000,identity)!!
        assertEquals(.02,step.displacement.x,1e-7)
        assertEquals(.2,step.velocity.x,1e-7)
        assertNull(imu.integrate(810000000,1100000000,identity))
        imu.add(Reading(1300000000,a,g),identity)
        assertNull(imu.integrate(1000000000,1300000000,identity))
    }
    @Test fun motionCannotInitialize() {
        val imu = Inertial()
        for(i in 0..120) imu.add(Reading(i*10000000L,Vec3.UP*9.81,Vec3.EAST),identity)
        assertFalse(imu.ready)
    }
    @Test fun equivalentQuaternionSigns() {
        assertEquals(identity,interpolate(identity,Quaternion(-1.0,0.0,0.0,0.0),.5))
    }
    @Test fun croppedPortraitProjection() {
        val k = calibration(floatArrayOf(2000f,2100f,2100f,1500f),4000,3000,90,162)!!
        assertEquals(151.2,k.cy,1e-6)
        assertEquals(81.0,k.cx,1e-6)
        val lens = Optics(162,288,k.fx,Vec3.EAST,Vec3.UP,k.fy,k.cx,k.cy)
        val p = lens.project(lens.ray(60,80))!!
        assertEquals(60.0,p.x,1e-6)
        assertEquals(80.0,p.y,1e-6)
        assertNull(calibration(null,0,0,90,162))
    }
}
