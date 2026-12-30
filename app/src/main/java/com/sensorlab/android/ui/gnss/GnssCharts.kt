package com.sensorlab.android.ui.gnss

import android.graphics.Paint
import android.location.GnssStatus
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorlab.android.core.model.GnssSatelliteRecord
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Space
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * GNSS 可视化辅助（owner: GNSS 模块）。
 *
 * 星座只按运行时 [GnssStatus] 枚举值映射，不硬编码任何设备/卫星信息；
 * 颜色统一取自 [com.sensorlab.android.ui.theme.LabColors.chart]，深色/浅色主题自动一致。
 */
object GnssVisuals {

    /** 星座短名（RINEX 风格单字母），未知星座返回 "?"。 */
    fun shortName(constellationType: Int): String = when (constellationType) {
        GnssStatus.CONSTELLATION_GPS -> "G"
        GnssStatus.CONSTELLATION_GLONASS -> "R"
        GnssStatus.CONSTELLATION_GALILEO -> "E"
        GnssStatus.CONSTELLATION_BEIDOU -> "C"
        GnssStatus.CONSTELLATION_QZSS -> "J"
        GnssStatus.CONSTELLATION_IRNSS -> "I"
        GnssStatus.CONSTELLATION_SBAS -> "S"
        else -> "?"
    }

    /**
     * 星座 → 主题图表色板下标。色板只有 5 个颜色，IRNSS/SBAS 会回绕；
     * 图例与柱状图使用同一映射，保证同一星座在同屏颜色一致。
     */
    fun paletteIndex(constellationType: Int): Int = when (constellationType) {
        GnssStatus.CONSTELLATION_GPS -> 0
        GnssStatus.CONSTELLATION_GLONASS -> 1
        GnssStatus.CONSTELLATION_GALILEO -> 2
        GnssStatus.CONSTELLATION_BEIDOU -> 3
        GnssStatus.CONSTELLATION_QZSS -> 4
        GnssStatus.CONSTELLATION_IRNSS -> 5
        GnssStatus.CONSTELLATION_SBAS -> 6
        else -> 0
    }

    /** 星座颜色；色板为空时回退到中性灰（正常主题下不会发生）。 */
    fun colorFor(constellationType: Int, palette: List<Color>): Color =
        if (palette.isEmpty()) Color.Gray else palette[paletteIndex(constellationType) % palette.size]

    /** C/N0 质量分级（仅用于展示 tag，不参与任何解算）。 */
    fun cn0Tone(cn0DbHz: Float): LabTone = when {
        !cn0DbHz.isFinite() -> LabTone.Neutral
        cn0DbHz >= 35f -> LabTone.Ok
        cn0DbHz >= 25f -> LabTone.Warn
        else -> LabTone.Bad
    }
}

/**
 * 卫星天空图：极坐标，方位角 0–360°（0=北、90=东），仰角 90°=天顶在圆心、0°=地平线在外圈。
 * 只绘制 elevation/azimuth 均标记为可用的卫星；不可用的卫星在表格中如实标注 N/A，不在图上编造位置。
 * 配色使用 LocalLabColors 的 chart / grid / axis，因此深色与浅色主题都可读。
 */
@Composable
fun GnssSkyPlot(
    satellites: List<GnssSatelliteRecord>,
    modifier: Modifier = Modifier,
    height: Dp = 280.dp,
) {
    val lab = LocalLabColors.current
    val palette = lab.chart
    val satellitePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.LEFT
            isSubpixelText = true
        }
    }
    val directionPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isSubpixelText = true
        }
    }
    Column(modifier.fillMaxWidth()) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .clip(RoundedCornerShape(Radius.s))
                .background(lab.surfaceAlt.copy(alpha = 0.45f))
                .padding(Space.m),
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas
            val cx = w / 2f
            val cy = h / 2f
            val radius = min(w, h) / 2f - 18.dp.toPx()
            if (radius <= 4f) return@Canvas

            // 仰角圈：0°(地平线) / 30° / 60°，90° 为圆心
            for (elevation in intArrayOf(0, 30, 60)) {
                val r = radius * (1f - elevation / 90f)
                drawCircle(
                    color = lab.grid.copy(alpha = 0.85f),
                    radius = r,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1f),
                )
            }
            // 地平线外圈
            drawCircle(
                color = lab.axis.copy(alpha = 0.65f),
                radius = radius,
                center = Offset(cx, cy),
                style = Stroke(width = 1.2f),
            )
            // 仰角圈读数（沿正北方向标注，避免和卫星标签抢位置）
            directionPaint.color = lab.axis.copy(alpha = 0.75f).toArgb()
            directionPaint.textSize = 8.sp.toPx()
            for (elevation in intArrayOf(30, 60)) {
                val ringRadius = radius * (1f - elevation / 90f)
                drawContext.canvas.nativeCanvas.drawText(
                    elevation.toString() + "°",
                    cx,
                    cy - ringRadius + 8.sp.toPx(),
                    directionPaint,
                )
            }
            // 方位辐条，每 45°
            for (azimuth in 0 until 360 step 45) {
                val rad = Math.toRadians(azimuth.toDouble())
                val x = cx + radius * sin(rad).toFloat()
                val y = cy - radius * cos(rad).toFloat()
                drawLine(lab.grid, Offset(cx, cy), Offset(x, y), strokeWidth = 1f)
            }
            // 天顶标记
            drawCircle(lab.axis.copy(alpha = 0.5f), radius = 1.5.dp.toPx(), center = Offset(cx, cy))

            // N / E / S / W 方向标注
            directionPaint.color = lab.axis.toArgb()
            directionPaint.textSize = 10.sp.toPx()
            val directions = listOf(0f to "N", 90f to "E", 180f to "S", 270f to "W")
            for ((azimuth, label) in directions) {
                val rad = Math.toRadians(azimuth.toDouble())
                val labelRadius = radius + 9.dp.toPx()
                val x = cx + labelRadius * sin(rad).toFloat()
                val y = cy - labelRadius * cos(rad).toFloat() + 3.5.dp.toPx()
                drawContext.canvas.nativeCanvas.drawText(label, x, y, directionPaint)
            }

            // 卫星点：实心=参与解算，空心=仅可见；半径随 C/N0 增大
            satellitePaint.textSize = 8.sp.toPx()
            for (satellite in satellites) {
                if (!satellite.elevationAvailable || !satellite.azimuthAvailable) continue
                val elevation = satellite.elevationDeg.coerceIn(0f, 90f)
                val azimuth = ((satellite.azimuthDeg % 360f) + 360f) % 360f
                val pointRadius = radius * (1f - elevation / 90f)
                val rad = Math.toRadians(azimuth.toDouble())
                val x = cx + pointRadius * sin(rad).toFloat()
                val y = cy - pointRadius * cos(rad).toFloat()
                val strength = if (satellite.cn0DbHz.isFinite()) (satellite.cn0DbHz / 50f).coerceIn(0f, 1f) else 0f
                val dotRadius = 2.2.dp.toPx() + strength * 3.2.dp.toPx()
                val color = GnssVisuals.colorFor(satellite.constellationType, palette)
                if (satellite.usedInFix) {
                    drawCircle(color, radius = dotRadius, center = Offset(x, y))
                } else {
                    drawCircle(color.copy(alpha = 0.25f), radius = dotRadius, center = Offset(x, y))
                    drawCircle(color, radius = dotRadius, center = Offset(x, y), style = Stroke(width = 1f))
                }
                satellitePaint.color = color.toArgb()
                drawContext.canvas.nativeCanvas.drawText(
                    GnssVisuals.shortName(satellite.constellationType) + satellite.svid,
                    x + dotRadius + 1.5.dp.toPx(),
                    y + 2.5.dp.toPx(),
                    satellitePaint,
                )
            }
        }
    }
}
