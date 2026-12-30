package com.sensorlab.android.calibration

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 标定数学纯逻辑（无 android.* 依赖，可 JVM 单测）。
 *
 * 约定（与 CALIBRATION_FORMAT.md 一致）：
 *  - 旋转矩阵 R 一律 **行主序 9 元素**：R[0..2] 为第一行；
 *  - 棋盘坐标系：棋盘平面 z=0，内角点坐标为 (col*square, row*square)（米，row/col 从 0 开始，
 *    行优先顺序与 calibration.json 的 corners_2d 完全一致）；
 *  - 相机坐标系：x 向右、y 向下、z 向前（沿光轴），点必须满足 z > 0 才可投影；
 *  - 畸变模型 Brown-Conrady：k1,k2,p1,p2,k3；
 *  - 像素坐标 (u,v) 单位 px，u 向右、v 向下。
 *
 * 本文件只做数学推导，不读取任何文件、不接触 Android API，也不修改任何输入。
 */
data class CalibPoint2(val u: Double, val v: Double) {
    fun isFinite(): Boolean = u.isFinite() && v.isFinite()

    fun distanceTo(other: CalibPoint2): Double {
        val du = u - other.u
        val dv = v - other.v
        return sqrt(du * du + dv * dv)
    }
}

/** 三维点，单位由调用方约定（本包中统一为米）。 */
data class CalibPoint3(val x: Double, val y: Double, val z: Double) {
    fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

    operator fun plus(other: CalibPoint3): CalibPoint3 = CalibPoint3(x + other.x, y + other.y, z + other.z)

    operator fun minus(other: CalibPoint3): CalibPoint3 = CalibPoint3(x - other.x, y - other.y, z - other.z)

    operator fun times(factor: Double): CalibPoint3 = CalibPoint3(x * factor, y * factor, z * factor)

    fun dot(other: CalibPoint3): Double = x * other.x + y * other.y + z * other.z

    fun cross(other: CalibPoint3): CalibPoint3 = CalibPoint3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x,
    )

    fun norm(): Double = sqrt(dot(this))
}

/**
 * Brown-Conrady 畸变系数。缺省全 0 表示无畸变。
 * 所有系数均为外部标定结果，本文件不推断、不填充任何值。
 */
data class BrownConrady(
    val k1: Double = 0.0,
    val k2: Double = 0.0,
    val p1: Double = 0.0,
    val p2: Double = 0.0,
    val k3: Double = 0.0,
) {
    fun isFinite(): Boolean = k1.isFinite() && k2.isFinite() && p1.isFinite() && p2.isFinite() && k3.isFinite()

    fun isZero(): Boolean = k1 == 0.0 && k2 == 0.0 && p1 == 0.0 && p2 == 0.0 && k3 == 0.0
}

/**
 * 针孔相机 + Brown-Conrady 畸变模型。
 *
 * skew 为像素轴非正交项（标定契约中固定输出 0；保留字段以支持非零标定结果）。
 * 本类不做数值合法性校验：调用方（导入校验或采集侧）必须先保证 fx/fy 为正且全部有限。
 */
data class PinholeCamera(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val skew: Double = 0.0,
    val distortion: BrownConrady = BrownConrady(),
) {
    fun isUsable(): Boolean = fx.isFinite() && fy.isFinite() && cx.isFinite() && cy.isFinite() &&
        skew.isFinite() && distortion.isFinite() && fx != 0.0 && fy != 0.0
}

/** 单帧重投影结果。predicted 与 observed 一一对应；无法投影的点为 null 并记录到 rejectedIndices。 */
data class FrameReprojection(
    val predicted: List<CalibPoint2?>,
    val errorsPx: List<Double>,
    val rejectedIndices: List<Int>,
    val rmsPx: Double?,
    val maxErrorPx: Double?,
    val note: String? = null,
) {
    val usedCount: Int get() = errorsPx.size
    val totalCount: Int get() = predicted.size
}

/** 棋盘网格/坐标轴线段（棋盘坐标系，米），用于 App 侧重投影叠加。 */
data class CalibSegment3(val from: CalibPoint3, val to: CalibPoint3)

/** 重投影后的像素线段。 */
data class CalibSegment2(val from: CalibPoint2, val to: CalibPoint2)

/**
 * 标定数学工具集。所有函数为纯函数：不修改输入数组，不缓存状态。
 */
object CalibMath {

    /** 投影点必须位于相机前方的最小深度，避免 z 接近 0 时数值爆炸。 */
    const val MIN_DEPTH_M: Double = 1e-6

    /** 判断 R 是否为有限、长度为 9 的行主序矩阵。 */
    fun isFiniteRowMajor(values: List<Double>, expectedSize: Int): Boolean {
        if (values.size != expectedSize) return false
        return values.all { it.isFinite() }
    }

    /** 行主序 3x3 矩阵按行返回；长度或数值非法时返回 null（UI 展示用，不做任何修补）。 */
    fun rowMajorRows3(values: List<Double>): List<List<Double>>? {
        if (!isFiniteRowMajor(values, 9)) return null
        return listOf(
            values.subList(0, 3).toList(),
            values.subList(3, 6).toList(),
            values.subList(6, 9).toList(),
        )
    }

    /** 行主序 3x3 矩阵乘向量：返回 R·v。 */
    fun rotate(rowMajorR: List<Double>, point: CalibPoint3): CalibPoint3 {
        require(rowMajorR.size == 9) { "旋转矩阵必须为行主序 9 元素" }
        val m = rowMajorR
        return CalibPoint3(
            m[0] * point.x + m[1] * point.y + m[2] * point.z,
            m[3] * point.x + m[4] * point.y + m[5] * point.z,
            m[6] * point.x + m[7] * point.y + m[8] * point.z,
        )
    }

    /** 行主序矩阵乘向量（DoubleArray 版本，供热路径与单测使用）。 */
    fun rotate(rowMajorR: DoubleArray, point: CalibPoint3): CalibPoint3 {
        require(rowMajorR.size == 9) { "旋转矩阵必须为行主序 9 元素" }
        return CalibPoint3(
            rowMajorR[0] * point.x + rowMajorR[1] * point.y + rowMajorR[2] * point.z,
            rowMajorR[3] * point.x + rowMajorR[4] * point.y + rowMajorR[5] * point.z,
            rowMajorR[6] * point.x + rowMajorR[7] * point.y + rowMajorR[8] * point.z,
        )
    }

    /** 棋盘点 → 相机坐标：p_cam = R · p_board + t。 */
    fun transformToCamera(rowMajorR: List<Double>, tMeters: List<Double>, point: CalibPoint3): CalibPoint3 {
        require(tMeters.size == 3) { "平移向量必须为 3 元素" }
        val rotated = rotate(rowMajorR, point)
        return CalibPoint3(rotated.x + tMeters[0], rotated.y + tMeters[1], rotated.z + tMeters[2])
    }

    fun transformToCamera(rowMajorR: DoubleArray, tMeters: DoubleArray, point: CalibPoint3): CalibPoint3 {
        require(tMeters.size == 3) { "平移向量必须为 3 元素" }
        val rotated = rotate(rowMajorR, point)
        return CalibPoint3(rotated.x + tMeters[0], rotated.y + tMeters[1], rotated.z + tMeters[2])
    }

    /**
     * Brown-Conrady 畸变：归一化坐标 (x,y) → 畸变后归一化坐标。
     *
     * r² = x² + y²
     * radial = 1 + k1·r² + k2·r⁴ + k3·r⁶
     * xd = x·radial + 2·p1·x·y + p2·(r² + 2x²)
     * yd = y·radial + p1·(r² + 2y²) + 2·p2·x·y
     */
    fun distortNormalized(x: Double, y: Double, distortion: BrownConrady): CalibPoint2 {
        val r2 = x * x + y * y
        val r4 = r2 * r2
        val r6 = r4 * r2
        val radial = 1.0 + distortion.k1 * r2 + distortion.k2 * r4 + distortion.k3 * r6
        val xd = x * radial + 2.0 * distortion.p1 * x * y + distortion.p2 * (r2 + 2.0 * x * x)
        val yd = y * radial + distortion.p1 * (r2 + 2.0 * y * y) + 2.0 * distortion.p2 * x * y
        return CalibPoint2(xd, yd)
    }

    /**
     * 单个棋盘点在相机中的像素投影。
     *
     * 返回 null 表示该点不可用：深度 z <= [MIN_DEPTH_M]（在相机背后或恰好落在光心平面），
     * 或任何中间结果为非有限值（NaN/Infinity）。绝不返回"猜测"坐标。
     */
    fun projectPoint(
        camera: PinholeCamera,
        rowMajorR: List<Double>,
        tMeters: List<Double>,
        boardPoint: CalibPoint3,
    ): CalibPoint2? {
        if (!camera.isUsable()) return null
        val cam = try {
            transformToCamera(rowMajorR, tMeters, boardPoint)
        } catch (t: Throwable) {
            return null
        }
        if (!cam.isFinite() || cam.z <= MIN_DEPTH_M) return null
        val x = cam.x / cam.z
        val y = cam.y / cam.z
        if (!x.isFinite() || !y.isFinite()) return null
        val distorted = distortNormalized(x, y, camera.distortion)
        if (!distorted.isFinite()) return null
        val u = camera.fx * distorted.u + camera.skew * distorted.v + camera.cx
        val v = camera.fy * distorted.v + camera.cy
        if (!u.isFinite() || !v.isFinite()) return null
        return CalibPoint2(u, v)
    }

    /** 棋盘内角点（行优先，行/列从 0 开始）：(col*s, row*s, 0)。 */
    fun boardGridPointsMeters(cols: Int, rows: Int, squareMeters: Double): List<CalibPoint3> {
        require(cols > 0 && rows > 0) { "棋盘内角点行列数必须为正" }
        require(squareMeters.isFinite() && squareMeters > 0.0) { "方格边长必须为正的有限值" }
        val points = ArrayList<CalibPoint3>(cols * rows)
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                points.add(CalibPoint3(col * squareMeters, row * squareMeters, 0.0))
            }
        }
        return points
    }

    /** 逐点投影；不可投影的点为 null（保持与 observed 下标一一对应）。 */
    fun projectBoardGrid(
        camera: PinholeCamera,
        rowMajorR: List<Double>,
        tMeters: List<Double>,
        cols: Int,
        rows: Int,
        squareMeters: Double,
    ): List<CalibPoint2?> = boardGridPointsMeters(cols, rows, squareMeters).map { projectPoint(camera, rowMajorR, tMeters, it) }

    /** 均方根：空列表返回 null，结果非有限时也返回 null（不伪造 0）。 */
    fun rms(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        var sum = 0.0
        for (v in values) {
            if (!v.isFinite()) return null
            sum += v * v
        }
        val result = sqrt(sum / values.size)
        return if (result.isFinite()) result else null
    }

    /**
     * 用导入的内参 + 每帧棋盘位姿独立复算 corners_2d 的投影，并与 PC 检测到的角点逐点比较。
     *
     * 该函数是 AR 投影验证页的核心：App 侧不信任 calibration.json 中的 rms_px，而是独立算出
     * 自己的 RMS。角点数量必须等于 cols*rows 才会计算；否则返回带 note 的空结果，由 UI 提示。
     */
    fun reprojectFrame(
        camera: PinholeCamera,
        rowMajorR: List<Double>,
        tMeters: List<Double>,
        cols: Int,
        rows: Int,
        squareMeters: Double,
        observed: List<CalibPoint2>,
    ): FrameReprojection {
        if (!camera.isUsable() || !isFiniteRowMajor(rowMajorR, 9) || !isFiniteRowMajor(tMeters, 3)) {
            return FrameReprojection(emptyList(), emptyList(), emptyList(), null, null, "相机内参或位姿矩阵非法，无法复算投影")
        }
        if (cols <= 0 || rows <= 0 || !squareMeters.isFinite() || squareMeters <= 0.0) {
            return FrameReprojection(emptyList(), emptyList(), emptyList(), null, null, "棋盘规格非法，无法复算投影")
        }
        val expected = cols * rows
        if (observed.size != expected) {
            return FrameReprojection(
                emptyList(), emptyList(), emptyList(), null, null,
                "角点数量不一致：corners_2d=${observed.size}，棋盘内角点应为 $expected（cols×rows）",
            )
        }
        if (observed.any { !it.isFinite() }) {
            return FrameReprojection(emptyList(), emptyList(), emptyList(), null, null, "corners_2d 含非有限值")
        }
        val predicted = projectBoardGrid(camera, rowMajorR, tMeters, cols, rows, squareMeters)
        val errors = ArrayList<Double>(expected)
        val rejected = ArrayList<Int>()
        for (i in 0 until expected) {
            val p = predicted[i]
            if (p == null) {
                rejected.add(i)
                continue
            }
            errors.add(p.distanceTo(observed[i]))
        }
        val rms = rms(errors)
        val maxError = if (errors.isEmpty()) null else errors.max()
        return FrameReprojection(
            predicted = predicted,
            errorsPx = errors,
            rejectedIndices = rejected,
            rmsPx = rms,
            maxErrorPx = maxError,
            note = if (rejected.isEmpty()) null else "有 ${rejected.size} 个棋盘点落在相机后方或数值非法，未参与 RMS",
        )
    }

    /**
     * 多帧聚合 RMS：对全部有效点的平方误差取均方根（不是各帧 RMS 的简单平均）。
     * 空输入返回 null。
     */
    fun aggregateRms(frames: List<FrameReprojection>): Double? {
        val all = ArrayList<Double>()
        for (frame in frames) {
            for (e in frame.errorsPx) {
                if (!e.isFinite()) return null
                all.add(e)
            }
        }
        return rms(all)
    }

    /**
     * 棋盘网格线（棋盘坐标系，米），用于把重投影网格叠加到数据集图像上。
     *
     * 内角点位于 (col*s, row*s)，棋盘外边界分别向外延伸一个方格：
     * x ∈ [-s, cols*s]，y ∈ [-s, rows*s]。返回竖线与横线。
     */
    fun boardGridSegmentsMeters(cols: Int, rows: Int, squareMeters: Double): List<CalibSegment3> {
        require(cols > 0 && rows > 0) { "棋盘内角点行列数必须为正" }
        require(squareMeters.isFinite() && squareMeters > 0.0) { "方格边长必须为正的有限值" }
        val segments = ArrayList<CalibSegment3>(cols + rows)
        val s = squareMeters
        for (col in 0 until cols) {
            val x = col * s
            segments.add(CalibSegment3(CalibPoint3(x, -s, 0.0), CalibPoint3(x, rows * s, 0.0)))
        }
        for (row in 0 until rows) {
            val y = row * s
            segments.add(CalibSegment3(CalibPoint3(-s, y, 0.0), CalibPoint3(cols * s, y, 0.0)))
        }
        return segments
    }

    /** 棋盘坐标系三轴（从原点出发，长度 lengthMeters）：X/Y 在棋盘平面内，Z 垂直棋盘向外。 */
    fun boardAxisSegmentsMeters(lengthMeters: Double): List<CalibSegment3> {
        require(lengthMeters.isFinite() && lengthMeters > 0.0) { "坐标轴长度必须为正的有限值" }
        val origin = CalibPoint3(0.0, 0.0, 0.0)
        return listOf(
            CalibSegment3(origin, CalibPoint3(lengthMeters, 0.0, 0.0)),
            CalibSegment3(origin, CalibPoint3(0.0, lengthMeters, 0.0)),
            CalibSegment3(origin, CalibPoint3(0.0, 0.0, lengthMeters)),
        )
    }

    /** 把棋盘坐标系线段逐点投影为像素线段；任一端不可投影时丢弃该线段。 */
    fun projectSegments(
        camera: PinholeCamera,
        rowMajorR: List<Double>,
        tMeters: List<Double>,
        segments: List<CalibSegment3>,
    ): List<CalibSegment2> {
        val out = ArrayList<CalibSegment2>(segments.size)
        for (segment in segments) {
            val from = projectPoint(camera, rowMajorR, tMeters, segment.from) ?: continue
            val to = projectPoint(camera, rowMajorR, tMeters, segment.to) ?: continue
            out.add(CalibSegment2(from, to))
        }
        return out
    }

    /** 3x3 行主序矩阵行列式（用于校验 R 是否为合法旋转：det≈+1）。 */
    fun determinant3(rowMajor: List<Double>): Double {
        require(rowMajor.size == 9) { "旋转矩阵必须为行主序 9 元素" }
        val m = rowMajor
        return m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])
    }

    fun transpose3(rowMajor: List<Double>): List<Double> {
        require(rowMajor.size == 9) { "矩阵必须为行主序 9 元素" }
        return listOf(
            rowMajor[0], rowMajor[3], rowMajor[6],
            rowMajor[1], rowMajor[4], rowMajor[7],
            rowMajor[2], rowMajor[5], rowMajor[8],
        )
    }

    fun multiply3x3(a: List<Double>, b: List<Double>): List<Double> {
        require(a.size == 9 && b.size == 9) { "矩阵必须为行主序 9 元素" }
        val out = DoubleArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                out[row * 3 + col] = a[row * 3] * b[col] + a[row * 3 + 1] * b[3 + col] + a[row * 3 + 2] * b[6 + col]
            }
        }
        return out.toList()
    }

    /**
     * 校验行主序 R 是否为正交旋转矩阵：RᵀR ≈ I 且 det ≈ +1。
     * tolerance 默认 1e-3，可容纳 PC 端浮点输出的舍入误差；不用于拒绝文件，只用于 UI 警告。
     */
    fun isRotationRowMajor(values: List<Double>, tolerance: Double = 1e-3): Boolean {
        if (!isFiniteRowMajor(values, 9)) return false
        val product = try {
            multiply3x3(transpose3(values), values)
        } catch (t: Throwable) {
            return false
        }
        val identity = listOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        for (i in 0 until 9) {
            if (abs(product[i] - identity[i]) > tolerance) return false
        }
        return abs(determinant3(values) - 1.0) <= tolerance
    }

    /** 格式化 3x3 行主序矩阵为 3 行文本（UI/报告展示用）。 */
    fun formatMatrixRows3(values: List<Double>, decimals: Int = 6): List<String>? {
        val rows = rowMajorRows3(values) ?: return null
        return rows.map { row -> row.joinToString("  ") { String.format(java.util.Locale.ROOT, "%.${decimals}f", it) } }
    }
}
