package com.sensorlab.android.ui.icons

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Hand drawn line icon set (no icon dependency, consistent with the instrument look).
 * All glyphs are drawn inside a 1x1 normalised box so they scale to any size.
 */
enum class LabIcon {
    Overview, Waveform, Satellite, Camera, Record, Database, Gauge, Chip, Sun,
    More, Play, Stop, Refresh, Settings, ChevronRight, ChevronDown, ArrowLeft,
    Check, Close, Warning, Info, Export, Trash, Search, Sliders, TrendUp,
    Clock, Storage, Shield, Spark, Layers, Bluetooth, Usb, Memory, Eye, Target,
}

@Composable
fun LabIcon(
    icon: LabIcon,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    size: Dp = 20.dp,
    strokeWidth: Dp = 1.7.dp,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = strokeWidth.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun p(x: Float, y: Float) = Offset(x * w, y * h)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(tint, p(x1, y1), p(x2, y2), sw, StrokeCap.Round)
        fun poly(vararg pts: Float, close: Boolean = false, fill: Boolean = false) {
            val path = Path()
            path.moveTo(pts[0] * w, pts[1] * h)
            var i = 2
            while (i + 1 < pts.size) { path.lineTo(pts[i] * w, pts[i + 1] * h); i += 2 }
            if (close) path.close()
            drawPath(path, tint, style = if (fill) Fill else stroke)
        }
        fun circle(cx: Float, cy: Float, r: Float, fill: Boolean = false) {
            drawCircle(tint, radius = r * w, center = p(cx, cy), style = if (fill) Fill else stroke)
        }
        fun roundRect(x0: Float, y0: Float, x1: Float, y1: Float, r: Float = 0.14f) {
            drawRoundRect(
                color = tint,
                topLeft = p(x0, y0),
                size = Size((x1 - x0) * w, (y1 - y0) * h),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r * w, r * w),
                style = stroke,
            )
        }
        fun arc(cx: Float, cy: Float, r: Float, start: Float, sweep: Float) {
            drawArc(
                color = tint,
                startAngle = start,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = p(cx - r, cy - r),
                size = Size(2 * r * w, 2 * r * h),
                style = stroke,
            )
        }
        fun dot(cx: Float, cy: Float, r: Float) = drawCircle(tint, radius = r * w, center = p(cx, cy), style = Fill)

        when (icon) {
            LabIcon.Overview -> {
                roundRect(0.14f, 0.14f, 0.44f, 0.44f, 0.10f)
                roundRect(0.56f, 0.14f, 0.86f, 0.44f, 0.10f)
                roundRect(0.14f, 0.56f, 0.44f, 0.86f, 0.10f)
                roundRect(0.56f, 0.56f, 0.86f, 0.86f, 0.10f)
            }
            LabIcon.Waveform -> poly(
                0.08f, 0.52f, 0.26f, 0.52f, 0.34f, 0.24f, 0.46f, 0.78f,
                0.56f, 0.38f, 0.64f, 0.62f, 0.76f, 0.52f, 0.92f, 0.52f,
            )
            LabIcon.Satellite -> {
                dot(0.5f, 0.72f, 0.075f)
                arc(0.5f, 0.72f, 0.18f, 200f, 140f)
                arc(0.5f, 0.72f, 0.30f, 205f, 130f)
                arc(0.5f, 0.72f, 0.42f, 210f, 120f)
            }
            LabIcon.Camera -> {
                drawRoundRect(
                    color = tint,
                    topLeft = p(0.10f, 0.30f),
                    size = Size(0.80f * w, 0.52f * h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(0.12f * w, 0.12f * w),
                    style = stroke,
                )
                circle(0.5f, 0.56f, 0.15f)
                line(0.36f, 0.30f, 0.42f, 0.20f)
                line(0.42f, 0.20f, 0.58f, 0.20f)
                line(0.58f, 0.20f, 0.64f, 0.30f)
                dot(0.74f, 0.40f, 0.035f)
            }
            LabIcon.Record -> {
                circle(0.5f, 0.5f, 0.36f)
                dot(0.5f, 0.5f, 0.16f)
            }
            LabIcon.Database -> {
                drawArc(
                    color = tint, startAngle = 0f, sweepAngle = 180f, useCenter = false,
                    topLeft = p(0.20f, 0.14f), size = Size(0.60f * w, 0.22f * h), style = stroke,
                )
                drawArc(
                    color = tint, startAngle = 180f, sweepAngle = 180f, useCenter = false,
                    topLeft = p(0.20f, 0.14f), size = Size(0.60f * w, 0.22f * h), style = stroke,
                )
                line(0.20f, 0.25f, 0.20f, 0.75f)
                line(0.80f, 0.25f, 0.80f, 0.75f)
                drawArc(
                    color = tint, startAngle = 0f, sweepAngle = 180f, useCenter = false,
                    topLeft = p(0.20f, 0.64f), size = Size(0.60f * w, 0.22f * h), style = stroke,
                )
            }
            LabIcon.Gauge -> {
                arc(0.5f, 0.62f, 0.38f, 180f, 180f)
                line(0.5f, 0.62f, 0.66f, 0.36f)
                dot(0.5f, 0.62f, 0.05f)
                line(0.22f, 0.80f, 0.78f, 0.80f)
            }
            LabIcon.Chip -> {
                roundRect(0.28f, 0.28f, 0.72f, 0.72f, 0.07f)
                roundRect(0.40f, 0.40f, 0.60f, 0.60f, 0.04f)
                for (i in 0..2) {
                    val o = 0.36f + i * 0.14f
                    line(0.14f, o, 0.28f, o)
                    line(0.72f, o, 0.86f, o)
                    line(o, 0.14f, o, 0.28f)
                    line(o, 0.72f, o, 0.86f)
                }
            }
            LabIcon.Sun -> {
                circle(0.5f, 0.5f, 0.17f)
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    val c = kotlin.math.cos(a).toFloat()
                    val s = kotlin.math.sin(a).toFloat()
                    line(0.5f + c * 0.27f, 0.5f + s * 0.27f, 0.5f + c * 0.40f, 0.5f + s * 0.40f)
                }
            }
            LabIcon.More -> {
                dot(0.26f, 0.5f, 0.065f); dot(0.5f, 0.5f, 0.065f); dot(0.74f, 0.5f, 0.065f)
            }
            LabIcon.Play -> poly(0.32f, 0.20f, 0.80f, 0.5f, 0.32f, 0.80f, close = true, fill = true)
            LabIcon.Stop -> drawRoundRect(
                color = tint,
                topLeft = p(0.26f, 0.26f),
                size = Size(0.48f * w, 0.48f * h),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(0.06f * w, 0.06f * w),
                style = Fill,
            )
            LabIcon.Refresh -> {
                arc(0.5f, 0.5f, 0.34f, 40f, 280f)
                poly(0.66f, 0.12f, 0.86f, 0.24f, 0.70f, 0.38f)
                line(0.34f, 0.34f, 0.48f, 0.48f)
            }
            LabIcon.Settings -> {
                circle(0.5f, 0.5f, 0.16f)
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    val c = kotlin.math.cos(a).toFloat()
                    val s = kotlin.math.sin(a).toFloat()
                    line(0.5f + c * 0.28f, 0.5f + s * 0.28f, 0.5f + c * 0.38f, 0.5f + s * 0.38f)
                }
                arc(0.5f, 0.5f, 0.30f, 0f, 360f)
            }
            LabIcon.ChevronRight -> poly(0.38f, 0.22f, 0.64f, 0.5f, 0.38f, 0.78f)
            LabIcon.ChevronDown -> poly(0.22f, 0.38f, 0.5f, 0.64f, 0.78f, 0.38f)
            LabIcon.ArrowLeft -> {
                line(0.72f, 0.5f, 0.28f, 0.5f)
                line(0.28f, 0.5f, 0.46f, 0.32f)
                line(0.28f, 0.5f, 0.46f, 0.68f)
            }
            LabIcon.Check -> poly(0.20f, 0.52f, 0.42f, 0.72f, 0.80f, 0.28f)
            LabIcon.Close -> { line(0.26f, 0.26f, 0.74f, 0.74f); line(0.74f, 0.26f, 0.26f, 0.74f) }
            LabIcon.Warning -> {
                poly(0.5f, 0.14f, 0.90f, 0.84f, 0.10f, 0.84f, close = true)
                line(0.5f, 0.40f, 0.5f, 0.62f)
                dot(0.5f, 0.72f, 0.035f)
            }
            LabIcon.Info -> {
                circle(0.5f, 0.5f, 0.37f)
                line(0.5f, 0.46f, 0.5f, 0.68f)
                dot(0.5f, 0.34f, 0.045f)
            }
            LabIcon.Export -> {
                line(0.20f, 0.56f, 0.20f, 0.82f)
                line(0.20f, 0.82f, 0.80f, 0.82f)
                line(0.80f, 0.82f, 0.80f, 0.56f)
                line(0.5f, 0.72f, 0.5f, 0.18f)
                line(0.34f, 0.34f, 0.5f, 0.18f)
                line(0.66f, 0.34f, 0.5f, 0.18f)
            }
            LabIcon.Trash -> {
                line(0.18f, 0.28f, 0.82f, 0.28f)
                line(0.40f, 0.28f, 0.42f, 0.16f); line(0.42f, 0.16f, 0.58f, 0.16f); line(0.58f, 0.16f, 0.60f, 0.28f)
                poly(0.26f, 0.28f, 0.30f, 0.84f, 0.70f, 0.84f, 0.74f, 0.28f)
                line(0.42f, 0.42f, 0.44f, 0.72f); line(0.58f, 0.42f, 0.56f, 0.72f)
            }
            LabIcon.Search -> {
                circle(0.44f, 0.44f, 0.26f)
                line(0.64f, 0.64f, 0.84f, 0.84f)
            }
            LabIcon.Sliders -> {
                line(0.14f, 0.28f, 0.86f, 0.28f); dot(0.38f, 0.28f, 0.07f)
                line(0.14f, 0.5f, 0.86f, 0.5f); dot(0.64f, 0.5f, 0.07f)
                line(0.14f, 0.72f, 0.86f, 0.72f); dot(0.46f, 0.72f, 0.07f)
            }
            LabIcon.TrendUp -> {
                poly(0.12f, 0.72f, 0.38f, 0.44f, 0.56f, 0.58f, 0.86f, 0.26f)
                poly(0.72f, 0.26f, 0.86f, 0.26f, 0.86f, 0.40f)
            }
            LabIcon.Clock -> {
                circle(0.5f, 0.5f, 0.37f)
                line(0.5f, 0.28f, 0.5f, 0.5f)
                line(0.5f, 0.5f, 0.66f, 0.60f)
            }
            LabIcon.Storage -> {
                roundRect(0.14f, 0.24f, 0.86f, 0.76f, 0.10f)
                line(0.24f, 0.40f, 0.76f, 0.40f)
                line(0.24f, 0.56f, 0.76f, 0.56f)
                dot(0.76f, 0.66f, 0.035f)
            }
            LabIcon.Shield -> {
                poly(0.5f, 0.12f, 0.84f, 0.26f, 0.80f, 0.60f, 0.5f, 0.88f, 0.20f, 0.60f, 0.16f, 0.26f, close = true)
                poly(0.34f, 0.50f, 0.46f, 0.62f, 0.68f, 0.36f)
            }
            LabIcon.Spark -> {
                poly(0.56f, 0.10f, 0.26f, 0.56f, 0.46f, 0.56f, 0.40f, 0.90f, 0.72f, 0.42f, 0.52f, 0.42f, close = true, fill = true)
            }
            LabIcon.Layers -> {
                poly(0.5f, 0.14f, 0.86f, 0.34f, 0.5f, 0.54f, 0.14f, 0.34f, close = true)
                poly(0.14f, 0.52f, 0.5f, 0.72f, 0.86f, 0.52f)
                poly(0.14f, 0.70f, 0.5f, 0.90f, 0.86f, 0.70f)
            }
            LabIcon.Bluetooth -> {
                line(0.5f, 0.14f, 0.5f, 0.86f)
                poly(0.5f, 0.14f, 0.74f, 0.34f, 0.26f, 0.66f)
                poly(0.5f, 0.86f, 0.74f, 0.66f, 0.26f, 0.34f)
            }
            LabIcon.Usb -> {
                line(0.5f, 0.16f, 0.5f, 0.82f)
                poly(0.5f, 0.16f, 0.42f, 0.28f, 0.58f, 0.28f, close = true)
                line(0.5f, 0.44f, 0.30f, 0.60f); dot(0.30f, 0.62f, 0.055f)
                line(0.5f, 0.56f, 0.70f, 0.66f); poly(0.70f, 0.60f, 0.78f, 0.70f, 0.70f, 0.78f, close = true, fill = true)
                line(0.24f, 0.82f, 0.76f, 0.82f)
            }
            LabIcon.Memory -> {
                roundRect(0.18f, 0.30f, 0.82f, 0.70f, 0.08f)
                line(0.32f, 0.42f, 0.68f, 0.42f)
                line(0.32f, 0.58f, 0.56f, 0.58f)
                line(0.34f, 0.30f, 0.34f, 0.18f); line(0.50f, 0.30f, 0.50f, 0.18f); line(0.66f, 0.30f, 0.66f, 0.18f)
            }
            LabIcon.Eye -> {
                poly(0.10f, 0.50f, 0.30f, 0.26f, 0.70f, 0.26f, 0.90f, 0.50f, 0.70f, 0.74f, 0.30f, 0.74f, close = true)
                circle(0.5f, 0.5f, 0.11f)
            }
            LabIcon.Target -> {
                circle(0.5f, 0.5f, 0.36f)
                circle(0.5f, 0.5f, 0.20f)
                dot(0.5f, 0.5f, 0.05f)
                line(0.5f, 0.08f, 0.5f, 0.22f)
                line(0.5f, 0.78f, 0.5f, 0.92f)
                line(0.08f, 0.5f, 0.22f, 0.5f)
                line(0.78f, 0.5f, 0.92f, 0.5f)
            }
        }
    }
}
