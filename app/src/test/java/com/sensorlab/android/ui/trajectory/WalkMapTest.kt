package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.Vec3
import org.junit.Assert.*
import org.junit.Test

class WalkMapTest {
    private val lens = Optics(162, 288, 180.0, Vec3.EAST, Vec3.UP)
    private val pixels = kotlin.random.Random(12).let { r -> IntArray(162 * 288) { r.nextInt(256) } }
    private val corners = (20..140 step 20).flatMap { x ->
        (224..264 step 20).map { y -> Corner(x, y) }
    }

    @Test fun rightIsRightAndBehindIsHidden() {
        assertTrue(lens.project(Vec3.NORTH + Vec3.EAST)!!.x > 81)
        assertNull(lens.project(Vec3.NORTH * -1.0))
        assertEquals(228.0, lens.project(lens.ray(30, 228))!!.y, 1e-6)
    }

    @Test fun triangulationRequiresParallaxAndPositiveDepth() {
        val p = Vec3(.25, 3.0, -.2)
        val c = Vec3(.3, .0, .0)
        val a = p.normalized()
        val b = (p - c).normalized()
        assertTrue((triangulate(Vec3.ZERO, a, c, b)!! - p).norm() < 1e-6)
        assertNull(triangulate(Vec3.ZERO, a, c, a))
        assertNull(triangulate(Vec3.ZERO, b, c, a))
        assertNull(triangulate(Vec3.ZERO, a, c * .1, b))
    }

    @Test fun lowSupportAndSplitVoteDoNotMovePose() {
        assertNull(consensus(List(4) { Vec3.ZERO }, 5))
        assertNull(consensus(List(5) { Vec3.ZERO } + List(5) { Vec3.UP }, 5))
        assertEquals(Vec3.ZERO, consensus(List(6) { Vec3.ZERO } + Vec3.UP, 5))
    }

    @Test fun lostPoseHidesGuidanceUntilMatchingKeyframe() {
        val map = WalkMap()
        map.frame(1, lens, corners, pixels, false)
        val lost = map.frame(100000001, lens, emptyList(), pixels, true)
        assertTrue(lost.label.contains("丢失"))
        assertTrue(lost.route.isEmpty() && !lost.warning && lost.cloud.isEmpty())
        assertTrue(map.frame(200000001, lens, corners, IntArray(pixels.size), true).label.contains("丢失"))
        assertEquals("已重定位", map.frame(300000001, lens, corners, pixels, false).label)
    }

    @Test fun floorFlowBuildsCloudAndReturnPath() {
        val map = WalkMap()
        map.frame(1, lens, corners, pixels, false)
        val flow = corners.map { it.copy(fromX = it.x + 7, matched = true) }
        for (i in 1..18) map.frame(i * 100000000L, lens, flow, pixels, false)
        val result = map.frame(1900000000, lens, flow, pixels, true)
        assertTrue(result.canReturn)
        assertEquals("向左转", result.label)
        assertFalse(result.warning)
    }

    @Test fun outAndBackMatchesOriginalPlaceOnlyAfterTravel() {
        val map = WalkMap()
        map.frame(1, lens, corners, pixels, false)
        val blank = IntArray(pixels.size)
        for (i in 1..48) {
            val dx = if (i <= 24) 7 else -7
            val flow = corners.map { it.copy(fromX = it.x + dx, matched = true) }
            val state = map.frame(i * 100000000L, lens, flow, if (i == 48) pixels else blank, false)
            if (i == 48) assertEquals("回环 1", state.label)
            else assertTrue(state.label.endsWith("回环 0"))
        }
    }

    @Test fun realTrackChainsTriangulateFloorWithoutWarning() {
        val map = WalkMap()
        map.frame(1, lens, corners, pixels, false)
        for (i in 1..4) {
            val flow = corners.filter { it.x >= 60 }.map {
                val dx = (it.y - 144) / 20
                it.copy(x = it.x - dx * i, fromX = it.x - dx * (i - 1), matched = true)
            }
            val state = map.frame(i * 100000000L, lens, flow, pixels, false)
            if (i == 4) assertTrue(state.cloud.isNotEmpty())
            assertFalse(state.warning)
        }
    }
    @Test fun elevatedClusterExpiresWhenNoNewDepthIsAvailable() {
        val map = WalkMap()
        val objectPoints = (108..168 step 12).map { Corner(106, it) }
        map.frame(1, lens, corners + objectPoints, pixels, false)
        var state = Guidance()
        for (i in 1..10) {
            val floor = corners.filter { it.x >= 60 }.map {
                val dx = (it.y - 144) / 20
                it.copy(x = it.x - dx * minOf(i, 3), fromX = it.x - dx * minOf(i - 1, 3), matched = true)
            }
            val cluster = objectPoints.map {
                it.copy(x = 106 - 9 * minOf(i, 3), fromX = 106 - 9 * minOf(i - 1, 3), matched = true)
            }
            state = map.frame(i * 100000000L, lens, floor + cluster, pixels, false)
            if (i == 5) assertTrue(state.warning)
        }
        assertFalse(state.warning)
    }
}
