package com.sensorlab.android.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.viz.ChartSeries
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space

private fun formatAxisValue(v: Double): String {
    val a = kotlin.math.abs(v)
    return when {
        a >= 10_000 -> String.format(java.util.Locale.ROOT, "%.1e", v)
        a >= 100 -> String.format(java.util.Locale.ROOT, "%.0f", v)
        a >= 1 -> String.format(java.util.Locale.ROOT, "%.1f", v)
        a >= 0.01 -> String.format(java.util.Locale.ROOT, "%.3f", v)
        a == 0.0 -> "0"
        else -> String.format(java.util.Locale.ROOT, "%.1e", v)
    }
}

/**
 * Line chart with real axes, grid and labels.
 *
 * Rendering contract: the caller passes an already decimated snapshot; drawing happens only when the
 * snapshot changes. Min/max preserving decimation keeps spikes visible at any UI refresh rate.
 */
@Composable
fun LabLineChart(
    series: List<ChartSeries>,
    labels: List<String>,
    unit: String,
    modifier: Modifier = Modifier,
    colors: List<Color> = LocalLabColors.current.chart,
    height: Dp = Sizes.chartHeight,
    fixedRange: ClosedFloatingPointRange<Double>? = null,
    maxPoints: Int = 360,
    showZeroLine: Boolean = true,
    timeBaseNanos: Long? = null,
) {
    val lab = LocalLabColors.current
    val measurer = rememberTextMeasurer()
    val decimated = remember(series, maxPoints) { series.map { it.decimate(maxPoints) } }

    var minV = fixedRange?.start ?: Double.MAX_VALUE
    var maxV = fixedRange?.endInclusive ?: -Double.MAX_VALUE
    if (fixedRange == null) {
        for (s in decimated) for (v in s.values) if (v.isFinite()) {
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        if (minV > maxV) { minV = 0.0; maxV = 1.0 }
        if (maxV - minV < 1e-9) { minV -= 1.0; maxV += 1.0 }
        val pad = (maxV - minV) * 0.10
        minV -= pad; maxV += pad
    }
    val lo = minV
    val hi = maxV
    val yLabelStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 8.5.sp,
        color = lab.axis,
    )
    val xLabelStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 8.5.sp,
        color = lab.axis,
    )

    Column(modifier.fillMaxWidth()) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .clip(RoundedCornerShape(Radius.s))
                .background(lab.surfaceAlt.copy(alpha = 0.55f))
                .padding(start = 2.dp, top = 4.dp, end = 6.dp, bottom = 2.dp),
        ) {
            val w = size.width
            val h = size.height
            if (w <= 40f || h <= 40f) return@Canvas
            val leftMargin = 38.dp.toPx()
            val bottomMargin = 15.dp.toPx()
            val plotW = w - leftMargin - 4.dp.toPx()
            val plotH = h - bottomMargin - 4.dp.toPx()
            val originX = leftMargin
            val originY = 4.dp.toPx()

            fun yFor(v: Double): Float = (originY + plotH - ((v - lo) / (hi - lo) * plotH)).toFloat()

            // Grid + y labels.
            val divisions = 4
            for (i in 0..divisions) {
                val frac = i.toDouble() / divisions
                val y = originY + (plotH * (1.0 - frac)).toFloat()
                drawLine(
                    color = if (i == 0 || i == divisions) lab.grid.copy(alpha = 0.9f) else lab.grid.copy(alpha = 0.55f),
                    start = Offset(originX, y),
                    end = Offset(originX + plotW, y),
                    strokeWidth = 1f,
                )
                val value = lo + (hi - lo) * frac
                val layout = measurer.measure(AnnotatedString(formatAxisValue(value)), yLabelStyle)
                drawText(
                    textLayoutResult = layout,
                    topLeft = Offset(
                        x = (originX - 5.dp.toPx() - layout.size.width).coerceAtLeast(0f),
                        y = (y - layout.size.height / 2f).coerceIn(0f, h - layout.size.height),
                    ),
                )
            }

            // Zero line.
            if (showZeroLine && lo < 0.0 && hi > 0.0) {
                val y0 = yFor(0.0)
                drawLine(lab.axis.copy(alpha = 0.55f), Offset(originX, y0), Offset(originX + plotW, y0), strokeWidth = 1.2f)
            }

            // Time span across all series.
            var tMin = Long.MAX_VALUE
            var tMax = Long.MIN_VALUE
            for (s in decimated) {
                if (s.timestampsNanos.isNotEmpty()) {
                    tMin = minOf(tMin, s.timestampsNanos.first())
                    tMax = maxOf(tMax, s.timestampsNanos.last())
                }
            }
            val span = if (tMax > tMin) (tMax - tMin).toDouble() else 1.0
            val base = timeBaseNanos ?: tMin

            // Series.
            for (si in decimated.indices) {
                val s = decimated[si]
                if (s.values.isEmpty()) continue
                val color = colors[si % colors.size]
                val path = Path()
                val area = Path()
                var started = false
                var firstX = 0f
                var lastX = 0f
                for (i in s.values.indices) {
                    val v = s.values[i]
                    if (!v.isFinite()) { started = false; continue }
                    val x = if (s.timestampsNanos.size > i) {
                        originX + (((s.timestampsNanos[i] - tMin).toDouble() / span) * plotW).toFloat()
                    } else {
                        originX + (i.toFloat() / (s.values.size - 1).coerceAtLeast(1)) * plotW
                    }
                    val y = yFor(v)
                    if (!started) {
                        path.moveTo(x, y)
                        if (decimated.size == 1) area.moveTo(x, originY + plotH)
                        if (decimated.size == 1) area.lineTo(x, y)
                        firstX = x
                        started = true
                    } else {
                        path.lineTo(x, y)
                        if (decimated.size == 1) area.lineTo(x, y)
                    }
                    lastX = x
                }
                if (decimated.size == 1 && lastX > firstX) {
                    area.lineTo(lastX, originY + plotH)
                    area.close()
                    drawPath(
                        area,
                        Brush.verticalGradient(
                            listOf(color.copy(alpha = 0.22f), color.copy(alpha = 0.0f)),
                            startY = originY,
                            endY = originY + plotH,
                        ),
                        style = Fill,
                    )
                }
                drawPath(path, color, style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round))
            }

            // X labels (relative seconds from the first sample of this window).
            val ticks = 3
            for (i in 0..ticks) {
                val frac = i.toDouble() / ticks
                val x = originX + (plotW * frac).toFloat()
                val tNanos = tMin + (span * frac).toLong()
                val seconds = (tNanos - base) / 1_000_000_000.0
                val text = when {
                    span >= 3_600_000_000_000.0 -> String.format(java.util.Locale.ROOT, "%.1fh", seconds / 3600.0)
                    span >= 60_000_000_000.0 -> String.format(java.util.Locale.ROOT, "%.1fm", seconds / 60.0)
                    else -> String.format(java.util.Locale.ROOT, "%.2fs", seconds)
                }
                val layout = measurer.measure(AnnotatedString(text), xLabelStyle)
                drawText(
                    layout,
                    topLeft = Offset(
                        x = (x - layout.size.width / 2f).coerceIn(0f, w - layout.size.width),
                        y = originY + plotH + 3.dp.toPx(),
                    ),
                )
            }
        }

        if (labels.isNotEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                for (i in labels.indices) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(colors[i % colors.size]))
                        Spacer(Modifier.width(4.dp))
                        Text(labels[i], style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.width(Space.s))
                    Text("单位 $unit", style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** Line chart inside a titled card with a stats footer. */
@Composable
fun LabChartCard(
    title: String,
    series: List<ChartSeries>,
    labels: List<String>,
    unit: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    fixedRange: ClosedFloatingPointRange<Double>? = null,
    height: Dp = Sizes.chartHeight,
    trailing: (@Composable () -> Unit)? = null,
    showStats: Boolean = true,
) {
    LabCard(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            trailing?.invoke()
        }
        Spacer(Modifier.height(Space.m))
        LabLineChart(
            series = series,
            labels = labels,
            unit = unit,
            fixedRange = fixedRange,
            height = height,
        )
        if (showStats && series.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            ChartStats(series)
        }
    }
}

@Composable
private fun ChartStats(series: List<ChartSeries>) {
    val primary = series.firstOrNull() ?: return
    if (primary.values.isEmpty()) return
    val finite = primary.values.filter { it.isFinite() }
    if (finite.isEmpty()) return
    val min = finite.min()
    val max = finite.max()
    val mean = finite.average()
    Row(horizontalArrangement = Arrangement.spacedBy(Space.l)) {
        StatInline("MIN", formatAxisValue(min))
        StatInline("MEAN", formatAxisValue(mean))
        StatInline("MAX", formatAxisValue(max))
        StatInline("N", finite.size.toString())
    }
}

@Composable
private fun StatInline(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        Text(value, style = LabType.monoSmall, color = LocalLabColors.current.monoText)
    }
}

/**
 * Vertical bar chart with optional per-value labels and per-bar colours
 * (used for GNSS C/N0 by satellite, environment channels, storage usage).
 */
@Composable
fun LabBarChart(
    values: List<Double>,
    labels: List<String> = emptyList(),
    modifier: Modifier = Modifier,
    colors: List<Color>? = null,
    maxValue: Double? = null,
    unit: String = "",
    height: Dp = 130.dp,
    showValueLabels: Boolean = true,
    highlightIndex: Int = -1,
) {
    val lab = LocalLabColors.current
    val measurer = rememberTextMeasurer()
    val highlightColor = MaterialTheme.colorScheme.primary
    val top = maxValue ?: ((values.filter { it.isFinite() }.maxOrNull() ?: 1.0) * 1.15).coerceAtLeast(1e-9)
    val labelStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 8.sp, color = lab.axis)

    Column(modifier.fillMaxWidth()) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .clip(RoundedCornerShape(Radius.s))
                .background(lab.surfaceAlt.copy(alpha = 0.55f))
                .padding(horizontal = 4.dp, vertical = 6.dp),
        ) {
            val w = size.width
            val h = size.height
            if (values.isEmpty() || w <= 10f) return@Canvas
            val topPad = 10.dp.toPx()
            val bottomPad = 12.dp.toPx()
            val plotH = h - topPad - bottomPad
            for (g in 0..3) {
                val y = topPad + plotH * g / 3f
                drawLine(lab.grid.copy(alpha = 0.5f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            }
            val gap = if (values.size > 40) 1f else 2.5f
            val barWidth = ((w - gap * (values.size - 1)) / values.size).coerceAtLeast(1f)
            for (i in values.indices) {
                val v = values[i]
                if (!v.isFinite()) continue
                val frac = (v / top).coerceIn(0.0, 1.0).toFloat()
                val barH = (plotH * frac).coerceAtLeast(if (v > 0) 1.5f else 0f)
                val x = i * (barWidth + gap)
                val color = when {
                    i == highlightIndex -> highlightColor
                    colors != null -> colors[i % colors.size]
                    else -> lab.chart[i % lab.chart.size]
                }.copy(alpha = 0.9f)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, topPad + plotH - barH),
                    size = Size(barWidth, barH),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(barWidth * 0.3f, barWidth * 0.3f),
                )
                if (showValueLabels && values.size <= 16 && v > 0) {
                    val text = if (v >= 100) String.format(java.util.Locale.ROOT, "%.0f", v) else String.format(java.util.Locale.ROOT, "%.1f", v)
                    val layout = measurer.measure(AnnotatedString(text), labelStyle)
                    drawText(
                        layout,
                        topLeft = Offset(
                            (x + barWidth / 2f - layout.size.width / 2f).coerceIn(0f, w - layout.size.width),
                            (topPad + plotH - barH - layout.size.height - 1.dp.toPx()).coerceAtLeast(0f),
                        ),
                    )
                }
                if (labels.isNotEmpty() && i < labels.size && values.size <= 24) {
                    val layout = measurer.measure(AnnotatedString(labels[i]), labelStyle)
                    drawText(
                        layout,
                        topLeft = Offset(
                            (x + barWidth / 2f - layout.size.width / 2f).coerceIn(0f, w - layout.size.width),
                            topPad + plotH + 2.dp.toPx(),
                        ),
                    )
                }
            }
        }
        if (unit.isNotEmpty()) {
            Spacer(Modifier.height(3.dp))
            Text("上限 ${Fmt.number(top, 1)} $unit", style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Inline sparkline for metric tiles (no axes, tone coloured). */
@Composable
fun Sparkline(
    values: List<Double>,
    modifier: Modifier = Modifier,
    tone: LabTone = LabTone.Accent,
    height: Dp = 26.dp,
) {
    val color = toneColor(tone)
    Canvas(modifier.fillMaxWidth().height(height)) {
        val finite = values.filter { it.isFinite() }
        if (finite.size < 2) return@Canvas
        val min = finite.min()
        val max = finite.max()
        val range = (max - min).takeIf { it > 1e-9 } ?: 1.0
        val path = Path()
        for (i in finite.indices) {
            val x = size.width * i / (finite.size - 1).toFloat()
            val y = (size.height - ((finite[i] - min) / range) * size.height).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color, style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round))
    }
}

/** Semi circular gauge, used for storage headroom and signal quality. */
@Composable
fun RadialGauge(
    fraction: Float,
    valueText: String,
    label: String,
    modifier: Modifier = Modifier,
    tone: LabTone = LabTone.Accent,
    diameter: Dp = 86.dp,
) {
    val lab = LocalLabColors.current
    val color = toneColor(tone)
    Box(modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(diameter)) {
            val stroke = 7.dp.toPx()
            val inset = stroke / 2f
            drawArc(
                color = lab.grid,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            drawArc(
                color = color,
                startAngle = 135f,
                sweepAngle = 270f * fraction.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(valueText, style = LabType.monoBig, color = color)
            Text(label, style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
