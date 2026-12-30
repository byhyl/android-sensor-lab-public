package com.sensorlab.android.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * 标定数学纯逻辑单测：相机模型投影、Brown-Conrady 畸变、重投影 RMS、矩阵行主序换算
 * 以及 AR 叠加用的棋盘网格/坐标轴线段投影。
 */
class CalibMathTest {

    private val identity: List<Double> = listOf(
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    )

    private fun camera(fx: Double = 1000.0, fy: Double = 1000.0, cx: Double = 500.0, cy: Double = 400.0): PinholeCamera =
        PinholeCamera(fx, fy, cx, cy)

    // ---------------------------------------------------------------------------------------------
    // 棋盘点与行主序约定
    // ---------------------------------------------------------------------------------------------

    @Test
    fun boardGridIsRowMajorWithRowColFromZero() {
        val points = CalibMath.boardGridPointsMeters(cols = 3, rows = 2, squareMeters = 0.025)
        assertEquals(6, points.size)
        assertEquals(0.0, points[0].x, 1e-12)
        assertEquals(0.0, points[0].y, 1e-12)
        assertEquals(0.025, points[1].x, 1e-12)
        assertEquals(0.0, points[1].y, 1e-12)
        assertEquals(0.05, points[2].x, 1e-12)
        assertEquals(0.05, points[5].x, 1e-12)
        // 第 4 个点是第二行第一列：行优先
        assertEquals(0.0, points[3].x, 1e-12)
        assertEquals(0.025, points[3].y, 1e-12)
        assertTrue(points.all { it.z == 0.0 })
    }

    @Test
    fun rowMajorRotationAppliesCorrectly() {
        // 绕 z 轴 +90 度的行主序矩阵：第一行 [0,-1,0]、第二行 [1,0,0]
        val rotation = listOf(
            0.0, -1.0, 0.0,
            1.0, 0.0, 0.0,
            0.0, 0.0, 1.0,
        )
        val rotated = CalibMath.rotate(rotation, CalibPoint3(1.0, 0.0, 0.0))
        assertEquals(0.0, rotated.x, 1e-12)
        assertEquals(1.0, rotated.y, 1e-12)
        assertEquals(0.0, rotated.z, 1e-12)
    }

    @Test
    fun projectionUsesRowMajorRotationAndTranslation() {
        val rotation = listOf(
            0.0, -1.0, 0.0,
            1.0, 0.0, 0.0,
            0.0, 0.0, 1.0,
        )
        val projected = CalibMath.projectPoint(camera(), rotation, listOf(0.0, 0.0, 2.0), CalibPoint3(1.0, 0.0, 0.0))
        assertNotNull(projected)
        // 旋转后点 = (0,1,0)，加 t 后 (0,1,2) → x=0,y=0.5 → u=500, v=400+500=900
        assertEquals(500.0, projected!!.u, 1e-9)
        assertEquals(900.0, projected.v, 1e-9)
    }

    @Test
    fun projectionOfSimplePointInFrontOfCamera() {
        val projected = CalibMath.projectPoint(camera(), identity, listOf(0.0, 0.0, 2.0), CalibPoint3(0.1, 0.2, 0.0))
        assertNotNull(projected)
        assertEquals(550.0, projected!!.u, 1e-9)
        assertEquals(500.0, projected.v, 1e-9)
    }

    @Test
    fun pointBehindCameraIsRejected() {
        val projected = CalibMath.projectPoint(camera(), identity, listOf(0.0, 0.0, -1.0), CalibPoint3(0.0, 0.0, 0.0))
        assertNull(projected)
    }

    @Test
    fun pointOnCameraPlaneIsRejected() {
        val projected = CalibMath.projectPoint(camera(), identity, listOf(0.0, 0.0, 0.0), CalibPoint3(0.0, 0.0, 0.0))
        assertNull(projected)
    }

    @Test
    fun unusableCameraModelReturnsNull() {
        assertFalse(PinholeCamera(0.0, 1000.0, 500.0, 400.0).isUsable())
        assertFalse(PinholeCamera(Double.NaN, 1000.0, 500.0, 400.0).isUsable())
        assertNull(CalibMath.projectPoint(PinholeCamera(0.0, 1000.0, 500.0, 400.0), identity, listOf(0.0, 0.0, 1.0), CalibPoint3(0.0, 0.0, 0.0)))
    }

    // ---------------------------------------------------------------------------------------------
    // Brown-Conrady 畸变
    // ---------------------------------------------------------------------------------------------

    @Test
    fun zeroDistortionLeavesNormalizedCoordinatesUnchanged() {
        val out = CalibMath.distortNormalized(0.1234, -0.5678, BrownConrady())
        assertEquals(0.1234, out.u, 1e-15)
        assertEquals(-0.5678, out.v, 1e-15)
    }

    @Test
    fun radialDistortionMatchesClosedForm() {
        val distortion = BrownConrady(k1 = -0.1, k2 = 0.01, k3 = 0.001)
        val x = 0.5
        val y = 0.0
        val r2 = x * x + y * y
        val radial = 1.0 + distortion.k1 * r2 + distortion.k2 * r2 * r2 + distortion.k3 * r2 * r2 * r2
        val out = CalibMath.distortNormalized(x, y, distortion)
        assertEquals(x * radial, out.u, 1e-12)
        assertEquals(0.0, out.v, 1e-12)
    }

    @Test
    fun tangentialDistortionMatchesClosedForm() {
        val distortion = BrownConrady(p1 = 0.01)
        val x = 0.3
        val y = 0.4
        val r2 = x * x + y * y
        val out = CalibMath.distortNormalized(x, y, distortion)
        assertEquals(x + 2.0 * distortion.p1 * x * y, out.u, 1e-12)
        assertEquals(y + distortion.p1 * (r2 + 2.0 * y * y), out.v, 1e-12)
    }

    @Test
    fun tangentialP2MatchesClosedForm() {
        val distortion = BrownConrady(p2 = -0.002)
        val x = 0.3
        val y = 0.4
        val r2 = x * x + y * y
        val out = CalibMath.distortNormalized(x, y, distortion)
        assertEquals(x + distortion.p2 * (r2 + 2.0 * x * x), out.u, 1e-12)
        assertEquals(y + 2.0 * distortion.p2 * x * y, out.v, 1e-12)
    }

    @Test
    fun projectionAppliesDistortionBeforeFocalLength() {
        val distortion = BrownConrady(k1 = -0.1)
        val model = PinholeCamera(1000.0, 1000.0, 500.0, 400.0, distortion = distortion)
        val projected = CalibMath.projectPoint(model, identity, listOf(0.0, 0.0, 1.0), CalibPoint3(0.1, 0.2, 0.0))
        assertNotNull(projected)
        // x=0.1,y=0.2,r2=0.05,radial=1-0.005=0.995 → u=500+99.5, v=400+199.0
        assertEquals(599.5, projected!!.u, 1e-9)
        assertEquals(599.0, projected.v, 1e-9)
    }

    @Test
    fun skewAffectsUOnly() {
        val model = PinholeCamera(1000.0, 1000.0, 500.0, 400.0, skew = 2.0)
        val projected = CalibMath.projectPoint(model, identity, listOf(0.0, 0.0, 1.0), CalibPoint3(0.1, 0.2, 0.0))
        assertNotNull(projected)
        // x=0.1, y=0.2 → u = 500 + 1000*0.1 + 2.0*0.2 = 600.4；v = 400 + 1000*0.2 = 600.0
        assertEquals(600.4, projected!!.u, 1e-9)
        assertEquals(600.0, projected.v, 1e-9)
    }

    // ---------------------------------------------------------------------------------------------
    // RMS / 重投影
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rmsIsRootMeanSquare() {
        val expected = sqrt((1.0 + 4.0 + 9.0) / 3.0)
        assertEquals(expected, CalibMath.rms(listOf(1.0, 2.0, 3.0))!!, 1e-12)
        assertNull(CalibMath.rms(emptyList()))
        assertNull(CalibMath.rms(listOf(1.0, Double.NaN)))
    }

    @Test
    fun reprojectionOfSyntheticProjectionHasZeroError() {
        val model = camera()
        val rotation = identity
        val translation = listOf(0.0, 0.0, 2.0)
        val observed = CalibMath.projectBoardGrid(model, rotation, translation, 3, 2, 0.025).map { it!! }
        val result = CalibMath.reprojectFrame(model, rotation, translation, 3, 2, 0.025, observed)
        assertEquals(6, result.usedCount)
        assertTrue(result.rejectedIndices.isEmpty())
        assertEquals(0.0, result.rmsPx!!, 1e-9)
        assertEquals(0.0, result.maxErrorPx!!, 1e-9)
    }

    @Test
    fun reprojectionErrorIsMeasuredInPixels() {
        val model = camera()
        val rotation = identity
        val translation = listOf(0.0, 0.0, 2.0)
        val observed = CalibMath.projectBoardGrid(model, rotation, translation, 2, 2, 0.05).map { it!! }.toMutableList()
        // 把一个角点在 u 方向移动 3 px：2x2 棋盘 4 点，RMS = sqrt(9/4) = 1.5
        observed[0] = CalibPoint2(observed[0].u + 3.0, observed[0].v)
        val result = CalibMath.reprojectFrame(model, rotation, translation, 2, 2, 0.05, observed)
        assertEquals(1.5, result.rmsPx!!, 1e-9)
        assertEquals(3.0, result.maxErrorPx!!, 1e-9)
    }

    @Test
    fun reprojectionRejectsCornerCountMismatch() {
        val observed = listOf(CalibPoint2(1.0, 2.0), CalibPoint2(3.0, 4.0))
        val result = CalibMath.reprojectFrame(camera(), identity, listOf(0.0, 0.0, 2.0), 3, 2, 0.025, observed)
        assertNull(result.rmsPx)
        assertNotNull(result.note)
        assertTrue(result.note!!.contains("角点数量不一致"))
    }

    @Test
    fun reprojectionSkipsPointsBehindCamera() {
        val model = camera()
        val observed = List(4) { CalibPoint2(1.0, 1.0) }
        val result = CalibMath.reprojectFrame(model, identity, listOf(0.0, 0.0, -1.0), 2, 2, 0.05, observed)
        assertEquals(4, result.rejectedIndices.size)
        assertEquals(0, result.usedCount)
        assertNull(result.rmsPx)
    }

    @Test
    fun aggregateRmsUsesAllSquaredErrors() {
        val frameA = FrameReprojection(listOf(), listOf(3.0, 3.0), listOf(), 3.0, 3.0)
        val frameB = FrameReprojection(listOf(), listOf(4.0, 4.0), listOf(), 4.0, 4.0)
        assertEquals(sqrt((9.0 + 9.0 + 16.0 + 16.0) / 4.0), CalibMath.aggregateRms(listOf(frameA, frameB))!!, 1e-12)
        assertNull(CalibMath.aggregateRms(emptyList()))
    }

    // ---------------------------------------------------------------------------------------------
    // 矩阵工具
    // ---------------------------------------------------------------------------------------------

    @Test
    fun matrixHelpersKnowRowMajorLayout() {
        val rotation = listOf(
            0.0, -1.0, 0.0,
            1.0, 0.0, 0.0,
            0.0, 0.0, 1.0,
        )
        assertTrue(CalibMath.isRotationRowMajor(rotation, tolerance = 1e-9))
        assertEquals(1.0, CalibMath.determinant3(rotation), 1e-12)
        val transposed = CalibMath.transpose3(rotation)
        assertEquals(listOf(0.0, 1.0, 0.0, -1.0, 0.0, 0.0, 0.0, 0.0, 1.0), transposed)
        val product = CalibMath.multiply3x3(rotation, transposed)
        for (i in 0 until 9) {
            assertEquals(identity[i], product[i], 1e-12)
        }
        val scaled = rotation.map { it * 2.0 }
        assertFalse(CalibMath.isRotationRowMajor(scaled, tolerance = 1e-3))
        assertFalse(CalibMath.isRotationRowMajor(rotation.dropLast(1)))
        assertFalse(CalibMath.isRotationRowMajor(rotation.mapIndexed { index, v -> if (index == 0) Double.NaN else v }))
        val rows = CalibMath.rowMajorRows3(rotation)
        assertNotNull(rows)
        assertEquals(3, rows!!.size)
        assertEquals(listOf(0.0, -1.0, 0.0), rows[0])
    }

    @Test
    fun formatMatrixRowsProducesThreeLines() {
        val rows = CalibMath.formatMatrixRows3(identity, decimals = 3)
        assertNotNull(rows)
        assertEquals(3, rows!!.size)
        assertEquals("1.000  0.000  0.000", rows[0])
        assertNull(CalibMath.formatMatrixRows3(listOf(1.0, 2.0)))
    }

    // ---------------------------------------------------------------------------------------------
    // AR 叠加线段
    // ---------------------------------------------------------------------------------------------

    @Test
    fun boardGridSegmentsSpanOneSquareOutsideCorners() {
        val segments = CalibMath.boardGridSegmentsMeters(cols = 3, rows = 2, squareMeters = 0.05)
        assertEquals(5, segments.size) // 3 条竖线 + 2 条横线
        val firstVertical = segments[0]
        assertEquals(0.0, firstVertical.from.x, 1e-12)
        assertEquals(-0.05, firstVertical.from.y, 1e-12)
        assertEquals(0.0, firstVertical.to.x, 1e-12)
        assertEquals(0.10, firstVertical.to.y, 1e-12) // rows * s = 2 * 0.05
        val firstHorizontal = segments[3]
        assertEquals(-0.05, firstHorizontal.from.x, 1e-12)
        assertEquals(0.0, firstHorizontal.from.y, 1e-12)
        assertEquals(0.15, firstHorizontal.to.x, 1e-12) // cols * s = 3 * 0.05
    }

    @Test
    fun axisSegmentsStartAtBoardOrigin() {
        val axes = CalibMath.boardAxisSegmentsMeters(0.1)
        assertEquals(3, axes.size)
        assertTrue(axes.all { it.from.x == 0.0 && it.from.y == 0.0 && it.from.z == 0.0 })
        assertEquals(CalibPoint3(0.1, 0.0, 0.0), axes[0].to)
        assertEquals(CalibPoint3(0.0, 0.1, 0.0), axes[1].to)
        assertEquals(CalibPoint3(0.0, 0.0, 0.1), axes[2].to)
    }

    @Test
    fun projectSegmentsSkipsSegmentsBehindCamera() {
        val segments = CalibMath.boardGridSegmentsMeters(2, 2, 0.05)
        val visible = CalibMath.projectSegments(camera(), identity, listOf(0.0, 0.0, 2.0), segments)
        assertEquals(segments.size, visible.size)
        val behind = CalibMath.projectSegments(camera(), identity, listOf(0.0, 0.0, -1.0), segments)
        assertTrue(behind.isEmpty())
    }

    @Test
    fun invalidBoardSpecificationThrows() {
        try {
            CalibMath.boardGridPointsMeters(0, 2, 0.05)
            throw AssertionError("应为非法棋盘规格抛异常")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("行列数"))
        }
    }

    @Test
    fun pointDistanceIsEuclidean() {
        val distance = CalibPoint2(3.0, 4.0).distanceTo(CalibPoint2(0.0, 0.0))
        assertEquals(5.0, distance, 1e-12)
    }
}
