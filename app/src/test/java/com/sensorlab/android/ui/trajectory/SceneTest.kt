package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.Vec3
import org.junit.Assert.*
import org.junit.Test
import java.io.StringWriter

class SceneTest {
    private val lens = Optics(162,288,180.0,Vec3.EAST,Vec3.UP)
    private val pixels = kotlin.random.Random(42).let { r -> IntArray(162*288) { r.nextInt(256) } }
    private val corners = (20..140 step 20).flatMap { x -> (224..264 step 20).map { Corner(x,it) } }
    private fun scene(): Scene {
        val map = WalkMap()
        map.frame(1,lens,corners,pixels,false)
        return map.snapshot().copy(path=List(6) { Vec3.NORTH*it.toDouble() },
            points=listOf(Sample(0,Vec3.NORTH)),loops=listOf(Edge(0,4,Vec3.NORTH*4.0)))
    }
    @Test fun fileIntegrityAndPly() {
        val s=scene()
        val bytes=s.encode()
        assertEquals(s,Scene.decode(bytes))
        bytes[50]=(bytes[50].toInt() xor 1).toByte()
        assertTrue(runCatching { Scene.decode(bytes) }.isFailure)
        assertTrue(runCatching { Scene.decode(bytes.copyOf(32)) }.isFailure)
        val writer=StringWriter()
        s.ply(writer)
        assertTrue(writer.toString().endsWith("end_header\n0.0 1.0 0.0\n"))
    }
    @Test fun routeAndGraph() {
        val path=listOf(Vec3.ZERO,Vec3.EAST,Vec3.NORTH+Vec3.EAST,Vec3.NORTH,Vec3.NORTH*.1)
        val edges=listOf(Edge(0,4,Vec3.ZERO))
        assertEquals(listOf(4,0,1),route(path,edges,4,1))
        assertEquals(listOf(1,2,3),route(path,emptyList(),1,3))
        val result=optimize(path,edges)
        assertEquals(Vec3.ZERO,result.first())
        assertTrue(result.last().norm()<.05)
    }
    @Test fun restoredMapNeedsMatchAndHandlesNewYaw() {
        val s=scene().copy(loops=emptyList())
        val map=WalkMap(Scene.decode(s.encode()))
        val rotated=Optics(162,288,180.0,Vec3.NORTH,Vec3.UP)
        val pending=map.frame(1,rotated,corners,IntArray(pixels.size),true,destination=5)
        assertTrue(pending.route.isEmpty() && !pending.warning)
        assertTrue(pending.label.contains("等待重定位"))
        val fix=map.frame(100000001,rotated,corners,pixels,true,destination=5)
        assertTrue(fix.route.isNotEmpty())
        assertEquals("沿路线前进",fix.label)
        assertEquals(s,map.snapshot())
        val lost=map.frame(200000001,null,emptyList(),pixels,true,destination=5)
        assertTrue(lost.route.isEmpty() && lost.depth==null)
    }
    @Test fun scatteredDepthsCannotTriggerTogether() {
        val uv=Pixel(0.0,0.0)
        assertTrue(obstacleBand((0..5).map { uv to (.4+it*.3) }).size<5)
        val band=obstacleBand(listOf(.41,1.0,1.02,1.1,1.15,1.25,1.9).map { uv to it })
        assertEquals(5,band.size)
        assertEquals(1.1,band[2].second,1e-6)
    }
    @Test fun ambiguousSavedSceneSuppressesRoute() {
        val base = scene()
        val copy = base.keys.first().copy(location=Vec3.NORTH*4.0,index=4)
        val map = WalkMap(base.copy(keys=base.keys+copy))
        val status=map.frame(1,lens,corners,pixels,true,destination=5)
        assertTrue(status.label.contains("重复"))
        assertTrue(status.route.isEmpty())
    }
}
