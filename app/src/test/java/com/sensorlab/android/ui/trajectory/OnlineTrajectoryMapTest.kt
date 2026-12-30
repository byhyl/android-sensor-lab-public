package com.sensorlab.android.ui.trajectory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import com.sensorlab.android.sensor.imu.AttitudeProjection
import com.sensorlab.android.sensor.trajectory.PedestrianTrack
import org.junit.Test

class OnlineTrajectoryMapTest {
    @Test
    fun mercatorUsesNorthUpAndWrapsAtTheAntimeridian() {
        assertEquals(MapPoint(0.5, 0.5), mercator(0.0, 0.0))
        assertTrue(mercator(39.9, 116.4).y < 0.5)
        assertEquals(mercator(90.0, 180.0), mercator(85.05112878, -180.0))
        assertEquals(0.02, wrappedDifference(0.01, 0.99), 1e-9)
        assertEquals(-0.02, wrappedDifference(0.99, 0.01), 1e-9)
    }

    @Test
    fun uprightCameraUsesNegativeZAndRejectsFlatView() {
        val north = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        val east = floatArrayOf(0f, 0f, -1f, -1f, 0f, 0f, 0f, 1f, 0f)
        val flat = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        assertEquals(0.0, AttitudeProjection.cameraHeading(north)!!, 1e-9)
        assertEquals(Math.PI / 2, AttitudeProjection.cameraHeading(east)!!, 1e-9)
        assertNull(AttitudeProjection.cameraHeading(flat))
    }

    @Test
    fun headingUsesPhysicalBottomEdgeAndKeepsRightTurnPositive() {
        val northFacing = floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 1f)
        val eastFacing = floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        val vertical = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        assertEquals(0.0, AttitudeProjection.bodyForwardHeading(northFacing)!!, 1e-9)
        assertEquals(Math.PI / 2, AttitudeProjection.bodyForwardHeading(eastFacing)!!, 1e-9)
        assertNull(AttitudeProjection.bodyForwardHeading(vertical))

        val track = PedestrianTrack(PedestrianTrack.Mode.INDOOR, 0.7)
        track.heading(1_000_000_000L, AttitudeProjection.bodyForwardHeading(northFacing)!!)
        track.step(1_100_000_000L, 1L)
        track.heading(2_000_000_000L, AttitudeProjection.bodyForwardHeading(eastFacing)!!)
        track.step(2_100_000_000L, 2L)
        assertEquals(0.7, track.snapshot(2_200_000_000L).track.last().eastM, 1e-9)
    }
}
