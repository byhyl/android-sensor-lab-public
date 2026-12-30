package com.sensorlab.android.ui.imu

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorlab.android.sensor.imu.AttitudeIntegrator
import com.sensorlab.android.sensor.imu.AttitudeProjection
import com.sensorlab.android.sensor.imu.Quaternion
import com.sensorlab.android.sensor.imu.ScreenPoint
import com.sensorlab.android.sensor.imu.Segment3
import com.sensorlab.android.sensor.imu.Vec3
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import kotlin.math.min

/**
 * 自研 Compose Canvas 3D 姿态动画（owner: IMU / 融合模块）。
 *
 * 纯自绘、无 3D 引擎/无第三方依赖：
 *  - 透视投影线框机体（设备系盒子按四元数旋转到 ENU 世界系后投影）；
 *  - X / Y / Z 机体轴（颜色区分）与"重力向量"（世界系竖直向下，与机体倾角形成对照）；
 *  - 世界水平面网格 = 地平线参考（世界固定，机身随姿态转动）；
 *  - 同时绘制系统 rotation_vector **参考姿态**（虚线/幽灵）与陀螺**积分姿态**（实线/亮色），
 *    两者不一致即"积分漂移"，数值由调用方通过 [driftText] 显示在本视图左下角。
 *
 * 数据与渲染解耦：
 *  - 入参四元数只被记录为"目标姿态"，不直接参与绘制；
 *  - [LaunchedEffect] 中的帧循环（withFrameNanos，约 60 fps）用四元数 slerp 以固定半衰期
 *    平滑追踪目标，绘制只读取"显示姿态"。因此数据 10–100 Hz、渲染 60 Hz 互不干扰，
 *    UI 轮询抖动不会让画面跳动，也不会因为数据率高而提高重绘频率。
 *  - 显示姿态是 Compose snapshot state，且只在 draw lambda 内读取，状态更新只触发重绘、
 *    不触发重组。
 *
 * 无姿态数据时不会伪造三维姿态：只画世界网格并给出中文提示。
 */
@Composable
fun Attitude3DView(
    integral: Quaternion?,
    reference: Quaternion?,
    modifier: Modifier = Modifier,
    height: Dp = 300.dp,
    /** 左下角叠加文本，例如"积分漂移 3.2° · 12.4°/min"。 */
    driftText: String? = null,
    /** 右下角叠加文本，例如积分/参考来源说明。 */
    sourceText: String? = null,
    /** 平滑半衰期（秒）；越大画面越"稳"但也越滞后。 */
    smoothingHalfLifeSec: Double = 0.06,
) {
    val lab = LocalLabColors.current
    val gridColor = lab.grid.copy(alpha = 0.55f)
    val axisColor = lab.axis.copy(alpha = 0.7f)
    val bodyColor = lab.ok
    val referenceColor = lab.violet
    val xColor = lab.bad
    val yColor = lab.ok
    val zColor = lab.info
    val textColor = lab.monoText
    val hintColor = lab.axis
    val measurer = rememberTextMeasurer()

    // 目标姿态：只记录最新入参，供帧循环读取（避免帧循环因入参变化被重启）。
    val targetIntegral = rememberUpdatedState(integral)
    val targetReference = rememberUpdatedState(reference)

    // 显示姿态：仅被帧循环写入；绘制在 draw 阶段读取。
    var displayIntegral by remember { mutableStateOf<Quaternion?>(integral) }
    var displayReference by remember { mutableStateOf<Quaternion?>(reference) }

    LaunchedEffect(Unit) {
        var lastFrameNanos = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (lastFrameNanos == 0L) {
                    1.0 / 60.0
                } else {
                    ((now - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.0, 0.1)
                }
                lastFrameNanos = now
                val alpha = AttitudeIntegrator.smoothingAlpha(dt, smoothingHalfLifeSec)
                val targetInt = targetIntegral.value
                val targetRef = targetReference.value
                displayIntegral = if (targetInt == null) {
                    null
                } else {
                    val current = displayIntegral
                    if (current == null) targetInt else AttitudeIntegrator.slerp(current, targetInt, alpha)
                }
                displayReference = if (targetRef == null) {
                    null
                } else {
                    val current = displayReference
                    if (current == null) targetRef else AttitudeIntegrator.slerp(current, targetRef, alpha)
                }
            }
        }
    }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(Radius.m))
            .background(lab.surfaceAlt.copy(alpha = 0.6f))
            .padding(2.dp),
    ) {
        val w = size.width
        val h = size.height
        if (w <= 48f || h <= 48f) return@Canvas

        val integralQ = displayIntegral
        val referenceQ = displayReference
        val camera = AttitudeProjection.defaultCamera()
        val cx = w * 0.5f
        val cy = h * 0.53f
        val pixelScale = min(w, h) * 0.92f

        fun screen(point: ScreenPoint): Offset = Offset(
            x = cx + (point.x * pixelScale).toFloat(),
            y = cy - (point.y * pixelScale).toFloat(),
        )

        fun projectSegment(segment: Segment3): Pair<Offset, Offset>? {
            val projected = camera.projectSegment(segment) ?: return null
            return screen(projected.first) to screen(projected.second)
        }

        fun drawTextLabel(text: String, x: Float, y: Float, color: Color, sizeSp: Float = 9.5f) {
            drawCanvasLabel(measurer, text, x, y, color, sizeSp, w, h)
        }

        // ---- 1. 世界水平面网格（地平线参考）----
        for (line in AttitudeProjection.horizonGrid()) {
            val segment = projectSegment(line) ?: continue
            val depth = 0.5 * (camera.project(line.a)?.depth ?: 10.0)
            val fade = (0.55 - depth * 0.05).coerceIn(0.10, 0.55).toFloat()
            drawLine(
                color = gridColor.copy(alpha = fade),
                start = segment.first,
                end = segment.second,
                strokeWidth = 1f,
            )
        }

        // ---- 2. 重力向量（世界系竖直向下）----
        val gravity = AttitudeProjection.gravityVector()
        projectSegment(gravity)?.let { drawArrowSegment(it, hintColor, strokeWidth = 1.6f, headLength = 10f) }
        camera.project(Vec3(0.0, 0.0, -1.25))?.let {
            val at = screen(it)
            drawTextLabel("g", at.x + 4f, at.y + 2f, hintColor, 10f)
        }

        // ---- 3. 参考姿态线框（系统 rotation_vector，虚线幽灵）----
        if (referenceQ != null) {
            val corners = AttitudeProjection.bodyCorners().map { AttitudeProjection.rotate(referenceQ, it) }
            for ((ia, ib) in AttitudeProjection.BODY_EDGES) {
                val segment = Segment3(corners[ia], corners[ib])
                projectSegment(segment)?.let {
                    drawLine(
                        color = referenceColor.copy(alpha = 0.6f),
                        start = it.first,
                        end = it.second,
                        strokeWidth = 1.4f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 7f), 0f),
                    )
                }
            }
        }

        // ---- 4. 积分姿态线框（实线亮色）----
        val active = integralQ ?: referenceQ
        if (active != null) {
            val corners = AttitudeProjection.bodyCorners().map { AttitudeProjection.rotate(active, it) }
            // 半透明正面，让"屏幕朝向"可辨。
            val front = AttitudeProjection.BODY_FRONT_FACE.mapNotNull { index ->
                camera.project(corners[index])?.let { screen(it) }
            }
            if (front.size == 4) {
                val path = Path().apply {
                    moveTo(front[0].x, front[0].y)
                    for (i in 1 until front.size) lineTo(front[i].x, front[i].y)
                    close()
                }
                drawPath(path, bodyColor.copy(alpha = 0.10f))
            }
            for ((ia, ib) in AttitudeProjection.BODY_EDGES) {
                projectSegment(Segment3(corners[ia], corners[ib]))?.let {
                    drawLine(
                        color = bodyColor,
                        start = it.first,
                        end = it.second,
                        strokeWidth = 1.8f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            AttitudeProjection.screenBar()?.let { bar ->
                val world = Segment3(
                    AttitudeProjection.rotate(active, bar.a),
                    AttitudeProjection.rotate(active, bar.b),
                )
                projectSegment(world)?.let {
                    drawLine(bodyColor.copy(alpha = 0.7f), it.first, it.second, strokeWidth = 1.2f)
                }
            }

            // ---- 5. XYZ 机体轴 ----
            for (axis in AttitudeProjection.bodyAxes()) {
                val tip = AttitudeProjection.rotate(active, axis.vector)
                val projected = projectSegment(Segment3(Vec3.ZERO, tip)) ?: continue
                val color = when (axis.id) {
                    "X" -> xColor
                    "Y" -> yColor
                    else -> zColor
                }
                drawLine(color, projected.first, projected.second, strokeWidth = 2.2f, cap = StrokeCap.Round)
                drawCircle(color, radius = 3.2f, center = projected.second, style = Stroke(width = 1.4f))
                drawTextLabel(axis.id, projected.second.x + 5f, projected.second.y - 6f, color, 10f)
            }
        }

        // ---- 6. 图例 / 漂移数值叠加（按实际文字高度排布，避免 3x 密度下重叠）----
        val legendLines = ArrayList<Pair<String, Color>>()
        if (referenceQ != null) legendLines += "参考姿态（rotation_vector）" to referenceColor
        if (integralQ != null) legendLines += "积分姿态（陀螺积分）" to bodyColor
        val legendSample = measurer.measure(
            AnnotatedString("参考姿态（rotation_vector）"),
            TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9f.sp, color = referenceColor),
        )
        val legendLineHeight = legendSample.size.height.toFloat() + 6f
        legendLines.forEachIndexed { index, (text, color) ->
            val y = 8f + index * legendLineHeight
            drawCircle(color, radius = 3f, center = Offset(12f, y + legendLineHeight * 0.42f))
            drawTextLabel(text, 20f, y, color, 9f)
        }
        if (integralQ == null && referenceQ == null) {
            drawTextLabel("无姿态数据：开始采集并确认旋转矢量传感器可用", 14f, h * 0.5f - 8f, hintColor, 10f)
        }
        val sourceLayout = sourceText?.let { text ->
            measurer.measure(
                AnnotatedString(text),
                TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9f.sp, color = hintColor),
            )
        }
        val sourceHeight = sourceLayout?.size?.height?.toFloat() ?: 0f
        val driftSample = measurer.measure(
            AnnotatedString(driftText ?: "积分漂移 0.00° · 0.00°/min"),
            TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9.5f.sp, color = textColor),
        )
        val driftHeight = driftSample.size.height.toFloat()
        if (driftText != null) {
            drawTextLabel(driftText, 12f, (h - 8f - sourceHeight - driftHeight - 4f).coerceAtLeast(4f), textColor, 9.5f)
        }
        if (sourceLayout != null) {
            drawText(
                textLayoutResult = sourceLayout,
                topLeft = Offset(
                    x = (w - sourceLayout.size.width - 10f).coerceAtLeast(4f),
                    y = (h - sourceLayout.size.height - 8f).coerceAtLeast(4f),
                ),
            )
        }
        // 世界系方向提示（左上角不影响图例时放右上）。
        drawTextLabel("世界系 X东 Y北 Z天顶", w - 128f, 8f, axisColor, 8.5f)
    }
}

// ---------------------------------------------------------------------------------------------
// 绘制辅助（file 级扩展：不依赖组合上下文，便于复用与审阅）
// ---------------------------------------------------------------------------------------------

private fun DrawScope.drawCanvasLabel(
    measurer: TextMeasurer,
    text: String,
    x: Float,
    y: Float,
    color: Color,
    sizeSp: Float,
    canvasWidth: Float,
    canvasHeight: Float,
) {
    val layout = measurer.measure(
        AnnotatedString(text),
        TextStyle(fontFamily = FontFamily.Monospace, fontSize = sizeSp.sp, color = color),
    )
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(
            x = x.coerceIn(4f, (canvasWidth - layout.size.width - 4f).coerceAtLeast(4f)),
            y = y.coerceIn(4f, (canvasHeight - layout.size.height - 4f).coerceAtLeast(4f)),
        ),
    )
}

/** 线段 + 屏幕空间二维箭头（小三角），透视投影下依然可读。 */
private fun DrawScope.drawArrowSegment(
    projected: Pair<Offset, Offset>,
    color: Color,
    strokeWidth: Float,
    headLength: Float = 12f,
) {
    val (start, end) = projected
    drawLine(color, start, end, strokeWidth = strokeWidth, cap = StrokeCap.Round)
    val dx = end.x - start.x
    val dy = end.y - start.y
    val len = kotlin.math.sqrt(dx * dx + dy * dy)
    if (len < 1e-3f) return
    val ux = dx / len
    val uy = dy / len
    val head = headLength.coerceAtMost(len * 0.45f)
    val baseX = end.x - ux * head
    val baseY = end.y - uy * head
    val perpX = -uy * head * 0.42f
    val perpY = ux * head * 0.42f
    val path = Path().apply {
        moveTo(end.x, end.y)
        lineTo(baseX + perpX, baseY + perpY)
        lineTo(baseX - perpX, baseY - perpY)
        close()
    }
    drawPath(path, color)
}
