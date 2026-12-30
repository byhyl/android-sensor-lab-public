package com.sensorlab.android.sensor.imu

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 3D 姿态动画用的纯数学工具（owner: IMU / 融合模块）。
 *
 * 纯 Kotlin、无 android.* 依赖，可由 JVM 单测直接验证投影与几何；Compose Canvas 只做
 * "把归一化屏幕坐标缩放成像素并描边" 的渲染，不参与任何几何推导，做到数据与渲染解耦。
 *
 * ### 坐标系
 *  - 世界系 ENU：X 东、Y 北、Z 天顶（与 [AttitudeMath] 文档一致）。
 *  - 设备系：X 右、Y 上、Z 屏幕外。
 *  - 姿态四元数 q 把设备系向量旋转到世界系；线框机体即"设备系盒子按 q 旋转后"的世界坐标。
 *
 * ### 相机与透视投影
 * 相机是固定的外部观察者：位于原点正南上方（方位角固定），看向原点。投影使用标准小孔模型：
 * `x_ndc = focal * (v·right) / depth`，`y_ndc = focal * (v·up) / depth`，depth 为沿视线方向的
 * 距离；depth <= [NEAR_PLANE] 的点被裁掉（返回 null），跨越近裁剪面的线段做线性裁剪，
 * 因此相机后面的几何不会诡异地翻折到屏幕上。
 */
data class Vec3(val x: Double, val y: Double, val z: Double) {

    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)

    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)

    operator fun times(scale: Double): Vec3 = Vec3(x * scale, y * scale, z * scale)

    fun dot(other: Vec3): Double = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x,
    )

    fun norm(): Double = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 {
        val n = norm()
        return if (!n.isFinite() || n <= 1e-12) Vec3(0.0, 0.0, 0.0) else Vec3(x / n, y / n, z / n)
    }

    fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
        val UP = Vec3(0.0, 0.0, 1.0)
        val DOWN = Vec3(0.0, 0.0, -1.0)
        val EAST = Vec3(1.0, 0.0, 0.0)
        val NORTH = Vec3(0.0, 1.0, 0.0)
    }
}

/** 归一化屏幕坐标：x 向右、y 向上，原点为画面中心；depth 为相机前方距离（> 0）。 */
data class ScreenPoint(val x: Double, val y: Double, val depth: Double)

/** 世界系线段，用于线框 / 地平线网格 / 重力向量。 */
data class Segment3(val a: Vec3, val b: Vec3)

/** 一条机体轴：id 用于图例（"X"/"Y"/"Z"），vector 为设备系轴方向。 */
data class Axis3(val id: String, val vector: Vec3)

object AttitudeProjection {

    /** 近裁剪面深度；更近的点不绘制。 */
    const val NEAR_PLANE: Double = 0.08

    /** 默认透视焦距（NDC）：1.25 对应约 2*atan(1/1.25) ≈ 77° 垂直视场。 */
    const val DEFAULT_FOCAL: Double = 1.25

    /** 相机：位置 + 正交基（forward 指向目标，right/up 构成屏幕基）。 */
    data class Camera(
        val eye: Vec3,
        val forward: Vec3,
        val right: Vec3,
        val up: Vec3,
    ) {
        /**
         * 世界点 -> 归一化屏幕坐标；在近裁剪面之后返回 null。
         * 纯函数，方便单测（不依赖画布尺寸）。
         */
        fun project(point: Vec3, focal: Double = DEFAULT_FOCAL): ScreenPoint? {
            if (!point.isFinite() || !focal.isFinite() || focal <= 0.0) return null
            val rel = point - eye
            val depth = rel.dot(forward)
            if (!depth.isFinite() || depth <= NEAR_PLANE) return null
            val x = focal * rel.dot(right) / depth
            val y = focal * rel.dot(up) / depth
            if (!x.isFinite() || !y.isFinite()) return null
            return ScreenPoint(x, y, depth)
        }

        /**
         * 线段裁剪 + 投影：两端都在近裁剪面之后返回 null；一端在之后时沿线段裁剪到近裁剪面。
         * 这样地平线网格穿过相机时不会画出错误的翻折线。
         */
        fun projectSegment(segment: Segment3, focal: Double = DEFAULT_FOCAL): Pair<ScreenPoint, ScreenPoint>? {
            if (!segment.a.isFinite() || !segment.b.isFinite()) return null
            val da = (segment.a - eye).dot(forward)
            val db = (segment.b - eye).dot(forward)
            var a = segment.a
            var b = segment.b
            var depthA = da
            var depthB = db
            if (!depthA.isFinite() || !depthB.isFinite()) return null
            if (depthA <= NEAR_PLANE && depthB <= NEAR_PLANE) return null
            if (depthA <= NEAR_PLANE) {
                val t = (NEAR_PLANE - da) / (db - da)
                if (!t.isFinite() || t !in 0.0..1.0) return null
                a = segment.a + (segment.b - segment.a) * t
                depthA = NEAR_PLANE
            } else if (depthB <= NEAR_PLANE) {
                val t = (NEAR_PLANE - da) / (db - da)
                if (!t.isFinite() || t !in 0.0..1.0) return null
                b = segment.a + (segment.b - segment.a) * t
                depthB = NEAR_PLANE
            }
            val pa = projectRaw(a, focal)
            val pb = projectRaw(b, focal)
            return if (pa != null && pb != null) pa to pb else null
        }

        /** 已知 depth > 0 的点直接投影（裁剪后的点 depth 恰为 NEAR_PLANE，不能再被近裁剪拒绝）。 */
        private fun projectRaw(point: Vec3, focal: Double): ScreenPoint? {
            val rel = point - eye
            val depth = rel.dot(forward)
            if (!depth.isFinite() || depth <= 0.0) return null
            val x = focal * rel.dot(right) / depth
            val y = focal * rel.dot(up) / depth
            if (!x.isFinite() || !y.isFinite()) return null
            return ScreenPoint(x, y, depth)
        }
    }

    /**
     * 构造默认观察相机：位于原点正南上方 [elevationRad] 仰角、距离原点 [distance]，
     * 看向原点，屏幕上方为世界天顶方向投影。默认 26° 俯角能同时看到机体顶面与地平线。
     */
    fun defaultCamera(
        distance: Double = 2.9,
        elevationRad: Double = Math.toRadians(26.0),
    ): Camera {
        val d = if (distance.isFinite() && distance > 0.5) distance else 2.9
        val elev = if (elevationRad.isFinite()) elevationRad else Math.toRadians(26.0)
        val eye = Vec3(0.0, -d * cos(elev), d * sin(elev))
        val forward = (Vec3.ZERO - eye).normalized()
        val right = forward.cross(Vec3.UP).normalized()
        val up = right.cross(forward).normalized()
        return Camera(eye, forward, right, up)
    }

    /** 设备系向量按四元数旋转到世界系（与 AttitudeMath.toRotationMatrix 一致）。 */
    fun rotate(q: Quaternion, v: Vec3): Vec3 {
        val qn = q.normalized()
        val w = qn.w
        val x = qn.x
        val y = qn.y
        val z = qn.z
        // t = 2 * (qv × v)，v' = v + w*t + qv × t（等价于 R*v，计算量更小）。
        val tx = 2.0 * (y * v.z - z * v.y)
        val ty = 2.0 * (z * v.x - x * v.z)
        val tz = 2.0 * (x * v.y - y * v.x)
        return Vec3(
            v.x + w * tx + (y * tz - z * ty),
            v.y + w * ty + (z * tx - x * tz),
            v.z + w * tz + (x * ty - y * tx),
        )
    }

    /** 机体线框的 8 个角点（设备系，单位：米，按真实手机比例缩放）。 */
    fun bodyCorners(
        halfX: Double = 0.36,
        halfY: Double = 0.62,
        halfZ: Double = 0.04,
    ): List<Vec3> = listOf(
        Vec3(-halfX, -halfY, -halfZ),
        Vec3(halfX, -halfY, -halfZ),
        Vec3(halfX, halfY, -halfZ),
        Vec3(-halfX, halfY, -halfZ),
        Vec3(-halfX, -halfY, halfZ),
        Vec3(halfX, -halfY, halfZ),
        Vec3(halfX, halfY, halfZ),
        Vec3(-halfX, halfY, halfZ),
    )

    /** 机体线框 12 条棱（设备系）；索引对应 [bodyCorners]。 */
    val BODY_EDGES: List<Pair<Int, Int>> = listOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 0,
        4 to 5, 5 to 6, 6 to 7, 7 to 4,
        0 to 4, 1 to 5, 2 to 6, 3 to 7,
    )

    /** 屏幕正面（设备系 +Z 面）四个角，用于半透明面填充；索引对应 [bodyCorners]。 */
    val BODY_FRONT_FACE: List<Int> = listOf(4, 5, 6, 7)

    /** 屏幕正面顶部一条细线，让"正面朝哪"一眼可见（设备系）。 */
    fun screenBar(corners: List<Vec3> = bodyCorners()): Segment3? {
        if (corners.size < 8) return null
        val topLeft = corners[7]
        val topRight = corners[6]
        val inset = 0.72
        return Segment3(
            a = Vec3(topLeft.x * inset + topRight.x * (1 - inset), topLeft.y, topLeft.z),
            b = Vec3(topRight.x * inset + topLeft.x * (1 - inset), topRight.y, topRight.z),
        )
    }

    private val bodyForward = Vec3(0.0, -1.0, 0.0)

    private val rearCamera = Vec3(0.0, 0.0, -1.0)

    fun bodyForwardHeading(matrix: FloatArray) = horizontalHeading(matrix, bodyForward)

    /** Nominal rear optical axis, ignoring lens-specific mounting offsets. */
    fun cameraHeading(matrix: FloatArray) = horizontalHeading(matrix, rearCamera)

    private fun horizontalHeading(matrix: FloatArray, axis: Vec3): Double? {
        val east = matrix[0] * axis.x + matrix[1] * axis.y + matrix[2] * axis.z
        val north = matrix[3] * axis.x + matrix[4] * axis.y + matrix[5] * axis.z
        if (!east.isFinite() || !north.isFinite() || kotlin.math.hypot(east, north) < 0.5) return null
        return kotlin.math.atan2(east, north)
    }

    /** 3D 视图的机体三轴，用 Android 设备坐标表达。+X 朝底边，+Y 朝右边，+Z 朝屏幕外。 */
    fun bodyAxes(length: Double = 0.98): List<Axis3> {
        val l = if (length.isFinite() && length > 0.0) length else 0.98
        return listOf(
            Axis3("X", bodyForward * l),
            Axis3("Y", Vec3(l, 0.0, 0.0)),
            Axis3("Z", Vec3(0.0, 0.0, l)),
        )
    }

    /** 重力向量（世界系，指向地面），从原点向下；长度 [length]。 */
    fun gravityVector(length: Double = 1.15): Segment3 {
        val l = if (length.isFinite() && length > 0.0) length else 1.15
        return Segment3(Vec3.ZERO, Vec3(0.0, 0.0, -l))
    }

    /**
     * 世界水平面（Z = 0）网格线：沿东/北两个方向，半边长 [halfExtent]、间隔 [spacing]。
     * 网格本身是"世界水平面"的可视化，因此它随世界固定，而机体线框随姿态转动，
     * 两者的相对倾角就是姿态读数——绝不是画一个假地平线。
     */
    fun horizonGrid(
        halfExtent: Double = 8.0,
        spacing: Double = 1.0,
    ): List<Segment3> {
        val extent = if (halfExtent.isFinite() && halfExtent > 0.5) halfExtent else 8.0
        val step = if (spacing.isFinite() && spacing > 0.05) spacing else 1.0
        val lines = ArrayList<Segment3>()
        var offset = -extent
        while (offset <= extent + 1e-9) {
            lines += Segment3(Vec3(-extent, offset, 0.0), Vec3(extent, offset, 0.0))
            lines += Segment3(Vec3(offset, -extent, 0.0), Vec3(offset, extent, 0.0))
            offset += step
        }
        return lines
    }

    /**
     * 把四元数姿态转换成一个"朝向向量"，用于和重力夹角等文本诊断：
     * 返回设备系 +Y（手机顶部方向）在世界系中的单位向量。
     */
    fun deviceTopDirection(q: Quaternion): Vec3 = rotate(q, Vec3(0.0, 1.0, 0.0)).normalized()

    /** 俯仰角（度）：机体 +Y 与水平面的夹角，正值表示顶部抬起。单测用于校验旋转方向。 */
    fun pitchDegFromTopDirection(q: Quaternion): Double {
        val top = deviceTopDirection(q)
        val s = top.z.coerceIn(-1.0, 1.0)
        return Math.toDegrees(kotlin.math.asin(s))
    }
}
