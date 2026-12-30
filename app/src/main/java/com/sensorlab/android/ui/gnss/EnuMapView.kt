package com.sensorlab.android.ui.gnss

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.sensorlab.android.sensor.gnss.EnuMapMath
import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import com.sensorlab.android.sensor.gnss.OfflineBasemap
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Phase 2 — 本地 ENU 米制地图（Compose Canvas 自绘，无在线地图、无网络请求）。
 *
 * **契约签名已冻结**（见 PHASE2_CONTRACTS.md 第 3 节）：GNSS 模块维护本实现，融合视图按此签名调用；
 * 允许新增带默认值的可选参数，不得删除或改序。
 *
 * 绘制内容：自适应米制网格 + 米制刻度、比例尺、北向箭头、轨迹折线、起点/当前点、精度圈、
 * 原点十字标记；支持双指缩放与拖动平移（"回到轨迹"可恢复自动跟随）。
 * 若传入离线底图（[OfflineBasemap]）且存在本地原点，则先绘制按经纬度范围映射到 ENU 的 PNG 瓦片；
 * 没有底图时网格地图照常工作；完全没有轨迹时显示中文占位说明，不生成任何模拟数据。
 *
 * 坐标：轨迹点均为相对 [origin] 的 ENU 米制坐标（E 向右 = 东，N 向上 = 北）。
 *
 * @param track 轨迹点（米，相对 origin）
 * @param current 当前点（可为 null）
 * @param accuracyRadiusM 当前水平精度半径（米，未知为 null）
 * @param origin 本地原点（可为 null，此时仅按轨迹相对坐标绘制）
 * @param basemap 可选离线底图（用户本地导入，不联网）
 */
@Composable
fun EnuMapView(
    track: List<EnuTrackPoint>,
    current: EnuTrackPoint?,
    accuracyRadiusM: Double?,
    origin: EnuOrigin?,
    modifier: Modifier = Modifier,
    basemap: OfflineBasemap? = null,
    showGrid: Boolean = true,
    showScaleBar: Boolean = true,
    referenceTrack: List<EnuTrackPoint> = emptyList(),
    localHeadingAxes: Boolean = false,
) {
    val labColors = LocalLabColors.current
    val colorScheme = MaterialTheme.colorScheme
    val textMeasurer = rememberTextMeasurer()

    val surfaceColor = labColors.surfaceAlt
    val gridColor = labColors.grid
    val axisColor = labColors.axis
    val textColor = colorScheme.onSurfaceVariant
    val traceColor = colorScheme.primary
    val labelStyle: TextStyle = LabType.monoMicro.copy(color = textColor)
    val chipColor: Color = surfaceColor.copy(alpha = 0.78f)

    val basemapImages = rememberBasemapImages(basemap)

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var pxPerMeter by remember { mutableFloatStateOf(1f) }
    var panPx by remember { mutableStateOf(Offset.Zero) }
    var followTrack by remember { mutableStateOf(true) }

    // 底图 ENU 范围：仅在原点与底图都存在时才有意义（否则只画网格）。
    val basemapBounds = remember(basemap, origin) {
        if (basemap == null || origin == null) {
            null
        } else {
            var accumulated: EnuMapMath.Bounds? = null
            for (tile in basemap.tiles) {
                val tileBounds = EnuMapMath.tileEnuBounds(origin, tile) ?: continue
                accumulated = accumulated?.union(tileBounds) ?: tileBounds
            }
            accumulated
        }
    }

    val hasTrack = track.isNotEmpty() || current != null
    val hasMapContent = hasTrack || (origin != null && basemapBounds != null)

    // 自动跟随：数据变化时把轨迹（含精度圈/底图）拟合进画布；用户手势后暂停跟随。
    LaunchedEffect(
        followTrack,
        canvasSize,
        track.size,
        referenceTrack.lastOrNull(),
        current?.eastM,
        current?.northM,
        accuracyRadiusM,
        basemapBounds,
    ) {
        if (!followTrack) return@LaunchedEffect
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val bounds = EnuMapMath.boundsOf(
            points = if (referenceTrack.isEmpty()) track else track + referenceTrack,
            current = current,
            accuracyRadiusM = accuracyRadiusM,
            extra = basemapBounds,
        ) ?: return@LaunchedEffect
        val viewport = EnuMapMath.fitViewport(
            bounds = bounds,
            widthPx = canvasSize.width.toFloat(),
            heightPx = canvasSize.height.toFloat(),
            paddingPx = 42f,
            minPxPerMeter = MIN_PX_PER_METER.toDouble(),
            maxPxPerMeter = MAX_PX_PER_METER.toDouble(),
        )
        pxPerMeter = viewport.pxPerMeter.toFloat()
        panPx = Offset(
            x = (-viewport.centerEastM * viewport.pxPerMeter).toFloat(),
            y = (viewport.centerNorthM * viewport.pxPerMeter).toFloat(),
        )
    }

    Box(
        modifier
            .fillMaxSize()
            .clipToBounds()
            .background(surfaceColor),
    ) {
        Canvas(
            Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val safeZoom = if (zoom.isFinite() && zoom > 0f) zoom else 1f
                        val oldScale = pxPerMeter
                        val newScale = (oldScale * safeZoom).coerceIn(MIN_PX_PER_METER, MAX_PX_PER_METER)
                        val zoomFactor = if (oldScale > 1e-9f) newScale / oldScale else 1f
                        panPx = (centroid - center) * (1f - zoomFactor) + panPx * zoomFactor + pan
                        pxPerMeter = newScale
                        followTrack = false
                    }
                },
        ) {
            val canvasWidth = size.width
            val canvasHeight = size.height
            val centerX = canvasWidth / 2f
            val centerY = canvasHeight / 2f
            val scale = pxPerMeter.coerceAtLeast(MIN_PX_PER_METER)
            val pan = panPx

            fun screenX(eastM: Double): Float = centerX + pan.x + (eastM * scale).toFloat()
            fun screenY(northM: Double): Float = centerY + pan.y - (northM * scale).toFloat()
            fun enuEastAt(screenXValue: Float): Double =
                ((screenXValue - centerX - pan.x) / scale).toDouble()

            fun enuNorthAt(screenYValue: Float): Double =
                ((centerY + pan.y - screenYValue) / scale).toDouble()

            // ---------------------------------------------------------------- 1) 背景
            drawRect(surfaceColor, Offset.Zero, Size(canvasWidth, canvasHeight))

            // ---------------------------------------------------------------- 2) 离线底图瓦片
            if (origin != null && basemap != null && basemapImages.isNotEmpty()) {
                for (tile in basemap.tiles) {
                    val image = basemapImages[tile.filePath] ?: continue
                    val southWest = EnuProjection.offsetM(origin, tile.southLatDeg, tile.westLonDeg)
                    val northEast = EnuProjection.offsetM(origin, tile.northLatDeg, tile.eastLonDeg)
                    if (!southWest.all { it.isFinite() } || !northEast.all { it.isFinite() }) continue
                    val left = screenX(min(southWest[0], northEast[0]))
                    val right = screenX(max(southWest[0], northEast[0]))
                    val top = screenY(max(southWest[1], northEast[1]))
                    val bottom = screenY(min(southWest[1], northEast[1]))
                    if (right <= 0f || left >= canvasWidth || bottom <= 0f || top >= canvasHeight) continue
                    val destinationWidth = (right - left).roundToInt().coerceAtLeast(1)
                    val destinationHeight = (bottom - top).roundToInt().coerceAtLeast(1)
                    drawImage(
                        image = image,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(image.width, image.height),
                        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                        dstSize = IntSize(destinationWidth, destinationHeight),
                        filterQuality = FilterQuality.Medium,
                    )
                }
            }

            // ---------------------------------------------------------------- 3) 自适应米制网格
            val gridStepMeters = EnuMapMath.gridStepMeters(scale.toDouble())
            if (showGrid && gridStepMeters.isFinite() && gridStepMeters > 0.0) {
                val visibleLeft = enuEastAt(0f)
                val visibleRight = enuEastAt(canvasWidth)
                val visibleBottom = enuNorthAt(canvasHeight)
                val visibleTop = enuNorthAt(0f)
                val minorStep = gridStepMeters / 5.0
                val minorColor = gridColor.copy(alpha = 0.42f)

                if (minorStep.isFinite() && minorStep > 0.0) {
                    var east = floor(visibleLeft / minorStep) * minorStep
                    var guard = 0
                    while (east <= visibleRight && guard < MAX_GRID_LINES) {
                        val x = screenX(east)
                        drawLine(minorColor, Offset(x, 0f), Offset(x, canvasHeight), 1f)
                        east += minorStep
                        guard++
                    }
                    var north = floor(visibleBottom / minorStep) * minorStep
                    guard = 0
                    while (north <= visibleTop && guard < MAX_GRID_LINES) {
                        val y = screenY(north)
                        drawLine(minorColor, Offset(0f, y), Offset(canvasWidth, y), 1f)
                        north += minorStep
                        guard++
                    }
                }

                // 主网格线 + 米制刻度（顶部标 E 值，左侧标 N 值；0 值交给坐标轴）
                val axisStroke = 1.2.dp.toPx()
                var majorEast = floor(visibleLeft / gridStepMeters) * gridStepMeters
                var majorGuard = 0
                while (majorEast <= visibleRight && majorGuard < MAX_GRID_LINES) {
                    val x = screenX(majorEast)
                    drawLine(gridColor, Offset(x, 0f), Offset(x, canvasHeight), 1f)
                    if (abs(majorEast) > gridStepMeters * 1e-6 && x < canvasWidth - 56.dp.toPx()) {
                        drawMapLabel(
                            textMeasurer = textMeasurer,
                            text = axisLabel("E", majorEast, gridStepMeters),
                            x = x + 3.dp.toPx(),
                            y = 5.dp.toPx(),
                            style = labelStyle,
                            background = chipColor,
                        )
                    }
                    majorEast += gridStepMeters
                    majorGuard++
                }
                var majorNorth = floor(visibleBottom / gridStepMeters) * gridStepMeters
                majorGuard = 0
                while (majorNorth <= visibleTop && majorGuard < MAX_GRID_LINES) {
                    val y = screenY(majorNorth)
                    drawLine(gridColor, Offset(0f, y), Offset(canvasWidth, y), 1f)
                    if (abs(majorNorth) > gridStepMeters * 1e-6 && y > 16.dp.toPx() && y < canvasHeight - 30.dp.toPx()) {
                        drawMapLabel(
                            textMeasurer = textMeasurer,
                            text = axisLabel("N", majorNorth, gridStepMeters),
                            x = 4.dp.toPx(),
                            y = y - 11.dp.toPx(),
                            style = labelStyle,
                            background = chipColor,
                        )
                    }
                    majorNorth += gridStepMeters
                    majorGuard++
                }

                // 坐标轴：本地原点 E=0 / N=0
                if (origin != null) {
                    val axisX = screenX(0.0)
                    if (axisX >= 0f && axisX <= canvasWidth) {
                        drawLine(axisColor.copy(alpha = 0.9f), Offset(axisX, 0f), Offset(axisX, canvasHeight), axisStroke)
                    }
                    val axisY = screenY(0.0)
                    if (axisY >= 0f && axisY <= canvasHeight) {
                        drawLine(axisColor.copy(alpha = 0.9f), Offset(0f, axisY), Offset(canvasWidth, axisY), axisStroke)
                    }
                }
            }

            // ---------------------------------------------------------------- 4) 轨迹折线
            fun drawTrace(points: List<EnuTrackPoint>, color: Color, width: Float) {
                if (points.size < 2) return
                val path = Path()
                val bridge = Path()
                var previous: Offset? = null
                var wasBridge = false
                for (point in points) {
                    if (!point.eastM.isFinite() || !point.northM.isFinite()) continue
                    val position = Offset(screenX(point.eastM), screenY(point.northM))
                    val start = previous
                    val isBridge = point.source == "pdr_bridge" || point.source == "pdr_aligned"
                    if (start == null || point.source == "reanchor") {
                        path.moveTo(position.x, position.y)
                        bridge.moveTo(position.x, position.y)
                    } else if (isBridge) {
                        if (!wasBridge) bridge.moveTo(start.x, start.y)
                        bridge.lineTo(position.x, position.y)
                    } else {
                        if (wasBridge) path.moveTo(start.x, start.y)
                        path.lineTo(position.x, position.y)
                    }
                    previous = position
                    wasBridge = isBridge
                }
                drawPath(path, color, style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round))
                drawPath(
                    bridge, color,
                    style = Stroke(width = width, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(7.dp.toPx(), 5.dp.toPx()),
                    )),
                )
            }
            drawTrace(referenceTrack, colorScheme.tertiary.copy(alpha = 0.8f), 1.3.dp.toPx())
            drawTrace(track, traceColor, 2.dp.toPx())

            // ---------------------------------------------------------------- 5) 精度圈 + 当前点
            if (current != null && current.eastM.isFinite() && current.northM.isFinite()) {
                val currentX = screenX(current.eastM)
                val currentY = screenY(current.northM)
                val accuracy = accuracyRadiusM
                if (accuracy != null && accuracy.isFinite() && accuracy > 0.0 && accuracy < 1_000_000.0) {
                    val accuracyRadiusPx = (accuracy * scale).toFloat()
                    if (accuracyRadiusPx.isFinite() && accuracyRadiusPx < 100_000f) {
                        drawCircle(
                            color = traceColor.copy(alpha = 0.12f),
                            radius = accuracyRadiusPx,
                            center = Offset(currentX, currentY),
                        )
                        drawCircle(
                            color = traceColor.copy(alpha = 0.55f),
                            radius = accuracyRadiusPx,
                            center = Offset(currentX, currentY),
                            style = Stroke(width = 1.4.dp.toPx()),
                        )
                    }
                }
                drawCircle(surfaceColor, 6.5.dp.toPx(), Offset(currentX, currentY))
                drawCircle(traceColor, 4.5.dp.toPx(), Offset(currentX, currentY))
                drawCircle(
                    color = traceColor.copy(alpha = 0.9f),
                    radius = 9.dp.toPx(),
                    center = Offset(currentX, currentY),
                    style = Stroke(width = 1.dp.toPx()),
                )
            }

            // ---------------------------------------------------------------- 6) 起点 / 原点标记
            val firstPoint = track.firstOrNull()
            if (firstPoint != null && firstPoint.eastM.isFinite() && firstPoint.northM.isFinite()) {
                drawCircle(
                    color = axisColor,
                    radius = 3.5.dp.toPx(),
                    center = Offset(screenX(firstPoint.eastM), screenY(firstPoint.northM)),
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }
            if (origin != null) {
                val originX = screenX(0.0)
                val originY = screenY(0.0)
                val arm = 5.dp.toPx()
                if (originX > 0f && originX < canvasWidth && originY > 0f && originY < canvasHeight) {
                    drawLine(axisColor, Offset(originX - arm, originY), Offset(originX + arm, originY), 1.5.dp.toPx())
                    drawLine(axisColor, Offset(originX, originY - arm), Offset(originX, originY + arm), 1.5.dp.toPx())
                    drawMapLabel(
                        textMeasurer = textMeasurer,
                        text = "原点 E0 N0",
                        x = originX + arm + 3.dp.toPx(),
                        y = originY - arm - 8.dp.toPx(),
                        style = labelStyle,
                        background = chipColor.copy(alpha = 0.6f),
                    )
                }
            }

            // ---------------------------------------------------------------- 7) 北向箭头
            val arrowX = canvasWidth - 22.dp.toPx()
            val arrowTop = 14.dp.toPx()
            val arrowBase = arrowTop + 13.dp.toPx()
            drawLine(axisColor, Offset(arrowX, arrowBase + 9.dp.toPx()), Offset(arrowX, arrowBase), 1.6.dp.toPx(), StrokeCap.Round)
            val northArrow = Path()
            northArrow.moveTo(arrowX, arrowTop)
            northArrow.lineTo(arrowX - 5.dp.toPx(), arrowBase)
            northArrow.lineTo(arrowX + 5.dp.toPx(), arrowBase)
            northArrow.close()
            drawPath(northArrow, textColor.copy(alpha = 0.92f))
            drawMapLabel(
                textMeasurer = textMeasurer,
                text = if (localHeadingAxes) "起始方向" else "N",
                x = 0f,
                y = arrowBase + 11.dp.toPx(),
                style = labelStyle,
                background = chipColor.copy(alpha = 0.6f),
                rightEdgeX = arrowX + 4.dp.toPx(),
            )

            // ---------------------------------------------------------------- 8) 比例尺
            if (showScaleBar) {
                var barMeters = EnuMapMath.scaleBarMeters(scale.toDouble())
                var barPixels = (barMeters * scale).toFloat()
                val maxBarPixels = canvasWidth * 0.45f
                var shrinkGuard = 0
                while (barPixels > maxBarPixels && shrinkGuard < 16) {
                    barMeters = EnuMapMath.niceFloor(barMeters * 0.5)
                    barPixels = (barMeters * scale).toFloat()
                    shrinkGuard++
                }
                if (barPixels.isFinite() && barPixels > 1f) {
                    val startX = 14.dp.toPx()
                    val barY = canvasHeight - 16.dp.toPx()
                    val tickSize = 4.dp.toPx()
                    drawLine(textColor, Offset(startX, barY), Offset(startX + barPixels, barY), 2.dp.toPx(), StrokeCap.Round)
                    drawLine(textColor, Offset(startX, barY - tickSize), Offset(startX, barY + tickSize), 1.2.dp.toPx())
                    drawLine(
                        textColor,
                        Offset(startX + barPixels, barY - tickSize),
                        Offset(startX + barPixels, barY + tickSize),
                        1.2.dp.toPx(),
                    )
                    drawMapLabel(
                        textMeasurer = textMeasurer,
                        text = EnuMapMath.formatMetersLabel(barMeters),
                        x = startX,
                        y = barY - 17.dp.toPx(),
                        style = labelStyle,
                        background = chipColor,
                    )
                }
            }

            // ---------------------------------------------------------------- 9) 手势提示（右下角）
            drawMapLabel(
                textMeasurer = textMeasurer,
                text = "双指缩放 · 拖动平移",
                x = 0f,
                y = canvasHeight - 30.dp.toPx(),
                style = labelStyle,
                background = chipColor.copy(alpha = 0.6f),
                rightEdgeX = canvasWidth - 10.dp.toPx(),
            )
        }

        // 无数据占位（不绘制任何模拟轨迹）
        if (!hasMapContent) {
            Column(
                Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Space.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "暂无本地轨迹",
                    style = MaterialTheme.typography.titleSmall,
                    color = colorScheme.onSurface,
                )
                Spacer(Modifier.height(Space.xs))
                Text(
                    text = "开始监测并等待 GNSS 首次定位：地图会以首个定位点为本地原点，" +
                        "绘制米制网格、轨迹与精度圈；当前没有生成任何模拟数据。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // 用户平移/缩放后提供"回到轨迹"（恢复自动跟随）
        if (!followTrack && hasMapContent) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(Space.s)
                    .clip(RoundedCornerShape(Radius.pill))
                    .background(colorScheme.surface)
                    .clickable(role = Role.Button) { followTrack = true }
                    .padding(horizontal = Space.m, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "回到轨迹",
                    style = MaterialTheme.typography.labelSmall,
                    color = colorScheme.primary,
                )
            }
        }
    }
}

// =============================================================================================
// 底图 PNG 解码
// =============================================================================================

/**
 * 把离线底图瓦片解码为 [ImageBitmap]（后台线程，按底图 id 缓存）。
 *
 * 解码失败或文件缺失的瓦片直接跳过（地图上留空洞），不抛异常、不伪造图片。
 * 注意：完整解码后的位图常驻内存直到底图切换/页面销毁，超大底图包会占用较多内存。
 */
@Composable
private fun rememberBasemapImages(basemap: OfflineBasemap?): Map<String, ImageBitmap> {
    val images by produceState(initialValue = emptyMap<String, ImageBitmap>(), key1 = basemap?.id) {
        value = if (basemap == null) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                val decoded = LinkedHashMap<String, ImageBitmap>()
                for (tile in basemap.tiles) {
                    try {
                        val bitmap = BitmapFactory.decodeFile(tile.filePath)
                        if (bitmap != null) decoded[tile.filePath] = bitmap.asImageBitmap()
                    } catch (t: Throwable) {
                        // 单个瓦片解码失败不影响其余瓦片。
                    }
                }
                decoded
            }
        }
    }
    return images
}

// =============================================================================================
// 绘制辅助
// =============================================================================================

/** 地图最小缩放（px/m）。 */
private const val MIN_PX_PER_METER = 0.005f

/** 地图最大缩放（px/m）。 */
private const val MAX_PX_PER_METER = 4000f

/** 单帧网格线绘制上限，防御异常缩放下的死循环。 */
private const val MAX_GRID_LINES = 2000

/** 在画布上绘制带背景的小号文字标签（[rightEdgeX] 非空时右对齐）。 */
private fun DrawScope.drawMapLabel(
    textMeasurer: TextMeasurer,
    text: String,
    x: Float,
    y: Float,
    style: TextStyle,
    background: Color? = null,
    rightEdgeX: Float? = null,
) {
    val layout = textMeasurer.measure(AnnotatedString(text), style = style)
    val drawX = if (rightEdgeX != null) rightEdgeX - layout.size.width.toFloat() else x
    if (background != null) {
        drawRect(
            color = background,
            topLeft = Offset(drawX - 2f, y - 1f),
            size = Size(layout.size.width.toFloat() + 4f, layout.size.height.toFloat() + 2f),
        )
    }
    drawText(layout, topLeft = Offset(drawX, y))
}

/**
 * 网格刻度文本：E +50 / N -120；步长小于 1 m 时自动增加小数位，
 * 避免放大后所有刻度都显示成 0。
 */
private fun axisLabel(prefix: String, meters: Double, stepMeters: Double): String {
    val decimals = when {
        stepMeters >= 1.0 -> 0
        stepMeters >= 0.1 -> 1
        else -> 2
    }
    val valueText = if (abs(meters) < stepMeters * 1e-6) {
        "0"
    } else {
        EnuMapMath.formatSignedMeters(meters, decimals)
    }
    return prefix + " " + valueText
}
