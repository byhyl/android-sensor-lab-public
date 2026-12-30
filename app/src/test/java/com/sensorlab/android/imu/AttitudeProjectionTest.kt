package com.sensorlab.android.imu

import com.sensorlab.android.sensor.imu.AttitudeIntegrator
import com.sensorlab.android.sensor.imu.AttitudeMath
import com.sensorlab.android.sensor.imu.AttitudeProjection
import com.sensorlab.android.sensor.imu.Segment3
import com.sensorlab.android.sensor.imu.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

/**
 * JVM 单测：3D 姿态动画使用的纯投影数学（AttitudeProjection）。
 *
 * 覆盖任务书 C 的"透视投影线框机体 + XYZ 轴 + 地平线 + 重力向量"几何基础：
 * 相机投影方向、近裁剪面剔除/裁剪、四元数旋转、机体线框/水平面网格/重力向量的构造，
 * 以及俯仰方向校验。不涉及任何 android.* / Compose，可直接 JVM 运行。
 */
class AttitudeProjectionTest {

    @Test
    fun worldOriginProjectsNearScreenCenter() {
        val camera = AttitudeProjection.defaultCamera()
        val p = camera.project(Vec3.ZERO)
        assertNotNull(p)
        assertEquals(0.0, p!!.x, 1e-9)
        assertEquals(0.0, p.y, 1e-9)
        assertEquals(2.9, p.depth, 1e-6)
    }

    @Test
    fun eastAndUpMapToScreenRightAndUp() {
        val camera = AttitudeProjection.defaultCamera()
        val east = camera.project(Vec3(1.0, 0.0, 0.0))
        assertNotNull(east)
        assertTrue("东侧点应投影在画面右侧", east!!.x > 0.0)
        val higher = camera.project(Vec3(0.0, 0.0, 1.0))
        assertNotNull(higher)
        assertTrue("更高的点应投影在画面上方", higher!!.y > 0.0)
    }

    @Test
    fun pointsBehindOrTooCloseToCameraAreCulled() {
        val camera = AttitudeProjection.defaultCamera()
        assertNull(camera.project(camera.eye + camera.forward * -1.0))
        assertNull(camera.project(camera.eye + camera.forward * (AttitudeProjection.NEAR_PLANE * 0.5)))
        assertNull(camera.project(Vec3(Double.NaN, 0.0, 0.0)))
    }

    @Test
    fun segmentCrossingNearPlaneIsClippedInsteadOfFlipping() {
        val camera = AttitudeProjection.defaultCamera()
        // 从原点延伸向相机后方的线段：必须被裁到近裁剪面，而不是把背后端点翻折到屏幕上。
        val crossing = camera.projectSegment(Segment3(Vec3.ZERO, Vec3(0.0, -10.0, 0.0)))
        assertNotNull(crossing)
        assertEquals(AttitudeProjection.NEAR_PLANE, crossing!!.second.depth, 1e-6)
        // 完全在相机后方：不绘制。
        assertNull(camera.projectSegment(Segment3(Vec3(0.0, -10.0, 0.0), Vec3(0.0, -12.0, 0.0))))
        // 完全在相机前方：正常绘制。
        assertNotNull(camera.projectSegment(Segment3(Vec3(-1.0, 0.0, 0.0), Vec3(1.0, 0.0, 0.0))))
    }

    @Test
    fun rotateFollowsDeviceToWorldConvention() {
        val identity = AttitudeIntegrator.identityQuaternion()
        val v = Vec3(1.0, 2.0, 3.0)
        val same = AttitudeProjection.rotate(identity, v)
        assertEquals(v.x, same.x, 1e-12)
        assertEquals(v.y, same.y, 1e-12)
        assertEquals(v.z, same.z, 1e-12)
        // 方位 90°：设备 X（东）应转到世界北。
        val yaw90 = AttitudeMath.fromEulerZyx(PI / 2.0, 0.0, 0.0)
        val rotated = AttitudeProjection.rotate(yaw90, Vec3(1.0, 0.0, 0.0))
        assertEquals(0.0, rotated.x, 1e-9)
        assertEquals(1.0, rotated.y, 1e-9)
        assertEquals(0.0, rotated.z, 1e-9)
    }

    @Test
    fun bodyWireframeGeometryIsConsistent() {
        val corners = AttitudeProjection.bodyCorners()
        assertEquals(8, corners.size)
        assertEquals(12, AttitudeProjection.BODY_EDGES.size)
        assertEquals(4, AttitudeProjection.BODY_FRONT_FACE.size)
        assertEquals(8 * (0.36 + 0.62 + 0.04), bodyBounds(corners), 1e-12)
        // 每个边索引都必须在角点范围内，避免渲染时越界。
        for ((a, b) in AttitudeProjection.BODY_EDGES) {
            assertTrue(a in corners.indices && b in corners.indices)
        }
        val bar = AttitudeProjection.screenBar(corners)
        assertNotNull(bar)
        assertEquals(corners[7].z, bar!!.a.z, 1e-12)
    }

    /** 角点 x/y/z 的绝对值之和（用于确认尺寸参数被应用）。 */
    private fun bodyBounds(corners: List<Vec3>): Double =
        corners.sumOf { abs(it.x) + abs(it.y) + abs(it.z) }

    @Test
    fun axesAndGravityHaveExpectedDirection() {
        val axes = AttitudeProjection.bodyAxes(1.0)
        assertEquals(3, axes.size)
        assertEquals(listOf("X", "Y", "Z"), axes.map { it.id })
        assertEquals(Vec3(0.0, -1.0, 0.0), axes[0].vector)
        assertEquals(Vec3(1.0, 0.0, 0.0), axes[1].vector)
        assertEquals(Vec3(0.0, 0.0, 1.0), axes[2].vector)
        val gravity = AttitudeProjection.gravityVector(1.15)
        assertEquals(0.0, gravity.a.x, 1e-12)
        assertEquals(0.0, gravity.a.z, 1e-12)
        assertEquals(-1.15, gravity.b.z, 1e-12)
    }

    @Test
    fun horizonGridLiesInWorldHorizontalPlane() {
        val lines = AttitudeProjection.horizonGrid(halfExtent = 4.0, spacing = 1.0)
        assertTrue(lines.isNotEmpty())
        for (line in lines) {
            assertEquals(0.0, line.a.z, 1e-12)
            assertEquals(0.0, line.b.z, 1e-12)
        }
        // -4..4 每 1 m 一条：9 条南北线 + 9 条东西线。
        assertEquals(18, lines.size)
    }

    @Test
    fun pitchDetectionMatchesKnownPose() {
        val identity = AttitudeIntegrator.identityQuaternion()
        assertEquals(0.0, AttitudeProjection.pitchDegFromTopDirection(identity), 1e-9)
        // 绕世界 X（东）轴 +90°：设备顶部指向天顶。
        val pitchedUp = AttitudeMath.fromEulerZyx(0.0, 0.0, PI / 2.0)
        assertEquals(90.0, AttitudeProjection.pitchDegFromTopDirection(pitchedUp), 1e-6)
        val pitchedDown = AttitudeMath.fromEulerZyx(0.0, 0.0, -PI / 2.0)
        assertEquals(-90.0, AttitudeProjection.pitchDegFromTopDirection(pitchedDown), 1e-6)
    }

    @Test
    fun allBodyCornersAreVisibleFromDefaultCamera() {
        val camera = AttitudeProjection.defaultCamera()
        for (corner in AttitudeProjection.bodyCorners()) {
            assertNotNull("机体角点应在相机前方：" + corner, camera.project(corner))
        }
    }

    @Test
    fun degenerateCameraParametersAreSanitised() {
        val camera = AttitudeProjection.defaultCamera(distance = Double.NaN, elevationRad = Double.NaN)
        assertTrue(camera.eye.isFinite())
        assertNotNull(camera.project(Vec3.ZERO))
        assertEquals(1.0, camera.forward.norm(), 1e-9)
        assertEquals(1.0, camera.right.norm(), 1e-9)
        assertEquals(1.0, camera.up.norm(), 1e-9)
        // right / up / forward 两两正交。
        assertEquals(0.0, camera.right.dot(camera.up), 1e-9)
        assertEquals(0.0, camera.right.dot(camera.forward), 1e-9)
        assertEquals(0.0, camera.up.dot(camera.forward), 1e-9)
    }
}
