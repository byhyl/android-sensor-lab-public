package com.sensorlab.android.sensor.gnss

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Phase 2 — 本地 ENU 米制地图的纯数学工具（无 android.* / 无 Compose 依赖，可 JVM 单测）。
 *
 * 负责三件与渲染无关、但对"米制地图"正确性最关键的事：
 *  1. 自适应网格步长 / 比例尺长度的"好看数"（1-2-5 序列）选择；
 *  2. 轨迹 + 当前点 + 精度圈 + 底图范围的包围盒计算，以及按画布尺寸拟合视口；
 *  3. 经纬度底图范围 → 本地 ENU 米制范围（供 Canvas 绘制瓦片）。
 *
 * 所有距离单位均为米。非有限输入一律降级为安全的默认值，绝不返回 NaN 让 UI 崩掉。
 */
object EnuMapMath {

    /** 视口拟合时四周默认留白（px）。 */
    const val DEFAULT_PADDING_PX: Float = 40f

    /** 单点/极小范围时强制的最小显示跨度（m），避免把 1 个点放大到无意义的尺度。 */
    const val MIN_SPAN_M: Double = 40.0

    /** 允许的最小缩放（px/m）。 */
    const val DEFAULT_MIN_PX_PER_M: Double = 0.005

    /** 允许的最大缩放（px/m）。 */
    const val DEFAULT_MAX_PX_PER_M: Double = 4000.0

    /** 网格线最小屏幕间距（px）——自适应步长由它推出来。 */
    const val GRID_MIN_SPACING_PX: Double = 64.0

    /** 比例尺目标屏幕长度（px）。 */
    const val SCALE_BAR_TARGET_PX: Double = 110.0

    /** 以米描述的 ENU 轴对齐矩形范围（E 向右、N 向上）。 */
    data class Bounds(
        val minEastM: Double,
        val minNorthM: Double,
        val maxEastM: Double,
        val maxNorthM: Double,
    ) {
        val widthM: Double get() = maxEastM - minEastM
        val heightM: Double get() = maxNorthM - minNorthM
        val centerEastM: Double get() = (minEastM + maxEastM) / 2.0
        val centerNorthM: Double get() = (minNorthM + maxNorthM) / 2.0

        val isValid: Boolean
            get() = minEastM.isFinite() && minNorthM.isFinite() &&
                maxEastM.isFinite() && maxNorthM.isFinite() &&
                minEastM <= maxEastM && minNorthM <= maxNorthM

        fun union(other: Bounds): Bounds {
            if (!isValid) return other
            if (!other.isValid) return this
            return Bounds(
                minEastM = min(minEastM, other.minEastM),
                minNorthM = min(minNorthM, other.minNorthM),
                maxEastM = max(maxEastM, other.maxEastM),
                maxNorthM = max(maxNorthM, other.maxNorthM),
            )
        }

        fun expandedBy(marginM: Double): Bounds {
            val margin = if (marginM.isFinite() && marginM > 0.0) marginM else 0.0
            return Bounds(minEastM - margin, minNorthM - margin, maxEastM + margin, maxNorthM + margin)
        }

        fun contains(eastM: Double, northM: Double, marginM: Double = 0.0): Boolean {
            if (!isValid || !eastM.isFinite() || !northM.isFinite()) return false
            val margin = if (marginM.isFinite() && marginM > 0.0) marginM else 0.0
            return eastM >= minEastM - margin && eastM <= maxEastM + margin &&
                northM >= minNorthM - margin && northM <= maxNorthM + margin
        }
    }

    /** 拟合得到的视口：ENU 中心 + 缩放（px/m）。屏幕中心对应该中心。 */
    data class Viewport(
        val centerEastM: Double,
        val centerNorthM: Double,
        val pxPerMeter: Double,
    )

    // -----------------------------------------------------------------------------------------
    // 好看的数（1-2-5 序列）
    // -----------------------------------------------------------------------------------------

    /** 向上取到 1/2/5×10^k 中最小的不小于 [value] 的数；非法输入返回 1.0。 */
    fun niceCeil(value: Double): Double {
        if (!value.isFinite() || value <= 0.0) return 1.0
        if (value < 1e-12) return 1e-12
        if (value > 1e12) return 1e12
        var power = 1.0
        while (power * 10.0 <= value) power *= 10.0
        while (power > value) power /= 10.0
        return when {
            value <= power * (1.0 + 1e-9) -> power
            value <= power * 2.0 -> 2.0 * power
            value <= power * 5.0 -> 5.0 * power
            else -> 10.0 * power
        }
    }

    /** 向下取到 1/2/5×10^k 中最大的不大于 [value] 的数；非法输入返回 1.0。 */
    fun niceFloor(value: Double): Double {
        if (!value.isFinite() || value <= 0.0) return 1.0
        if (value < 1e-12) return 1e-12
        if (value > 1e12) return 1e12
        var power = 1.0
        while (power * 10.0 <= value) power *= 10.0
        while (power > value) power /= 10.0
        return when {
            value >= power * (5.0 - 1e-9) -> 5.0 * power
            value >= power * (2.0 - 1e-9) -> 2.0 * power
            value >= power * (1.0 - 1e-9) -> power
            else -> 5.0 * power / 10.0
        }
    }

    // -----------------------------------------------------------------------------------------
    // 网格 / 比例尺
    // -----------------------------------------------------------------------------------------

    /**
     * 自适应网格步长（米）：保证主网格线屏幕间距 >= [minSpacingPx]，且步长取 1/2/5×10^k。
     * 缩放越小（px/m 越小）步长越大；缩放越大步长越小。
     */
    fun gridStepMeters(pxPerMeter: Double, minSpacingPx: Double = GRID_MIN_SPACING_PX): Double {
        if (!pxPerMeter.isFinite() || pxPerMeter <= 0.0) return 1_000_000.0
        val spacing = if (minSpacingPx.isFinite() && minSpacingPx > 0.0) minSpacingPx else GRID_MIN_SPACING_PX
        return niceCeil(spacing / pxPerMeter)
    }

    /**
     * 比例尺长度（米）：长度屏幕像素尽量接近 [targetPx]，并取 1/2/5×10^k（向下取，保证不超过目标）。
     */
    fun scaleBarMeters(pxPerMeter: Double, targetPx: Double = SCALE_BAR_TARGET_PX): Double {
        if (!pxPerMeter.isFinite() || pxPerMeter <= 0.0) return 1.0
        val target = if (targetPx.isFinite() && targetPx > 0.0) targetPx else SCALE_BAR_TARGET_PX
        return niceFloor(target / pxPerMeter)
    }

    /** 米制长度标签：50 m / 1 km / 50 cm / 5 mm；非法输入返回 "--"。 */
    fun formatMetersLabel(meters: Double): String {
        if (!meters.isFinite() || meters <= 0.0) return "--"
        val absMeters = abs(meters)
        return when {
            absMeters >= 1000.0 -> formatNumber(absMeters / 1000.0) + " km"
            absMeters >= 1.0 -> formatNumber(absMeters) + " m"
            absMeters >= 0.01 -> formatNumber(absMeters * 100.0) + " cm"
            else -> formatNumber(absMeters * 1000.0) + " mm"
        }
    }

    /** 带符号的米制偏移：+12.3 / -45.6 / 0；非法输入返回 "--"。 */
    fun formatSignedMeters(meters: Double, decimals: Int = 1): String {
        if (!meters.isFinite()) return "--"
        if (abs(meters) < 1e-9) return "0"
        val digits = decimals.coerceIn(0, 3)
        return String.format(Locale.ROOT, "%+." + digits + "f", meters)
    }

    private fun formatNumber(value: Double): String {
        val rounded = round(value)
        return if (abs(value - rounded) < 1e-6) {
            rounded.toLong().toString()
        } else {
            String.format(Locale.ROOT, "%.1f", value)
        }
    }

    // -----------------------------------------------------------------------------------------
    // 包围盒 / 视口拟合
    // -----------------------------------------------------------------------------------------

    /**
     * 计算轨迹 + 当前点 + 精度圈 + 额外范围（底图）的包围盒。
     * 无任何有效点时返回 null（UI 显示占位提示，不建假视口）。
     */
    fun boundsOf(
        points: List<EnuTrackPoint>,
        current: EnuTrackPoint? = null,
        accuracyRadiusM: Double? = null,
        extra: Bounds? = null,
    ): Bounds? {
        var minEast = Double.POSITIVE_INFINITY
        var minNorth = Double.POSITIVE_INFINITY
        var maxEast = Double.NEGATIVE_INFINITY
        var maxNorth = Double.NEGATIVE_INFINITY
        var hasAny = false

        fun include(eastM: Double, northM: Double) {
            if (!eastM.isFinite() || !northM.isFinite()) return
            minEast = min(minEast, eastM)
            minNorth = min(minNorth, northM)
            maxEast = max(maxEast, eastM)
            maxNorth = max(maxNorth, northM)
            hasAny = true
        }

        for (point in points) include(point.eastM, point.northM)
        if (current != null) {
            include(current.eastM, current.northM)
            val radius = accuracyRadiusM
            if (radius != null && radius.isFinite() && radius > 0.0 && radius < 1_000_000.0) {
                include(current.eastM - radius, current.northM - radius)
                include(current.eastM + radius, current.northM + radius)
            }
        }
        if (extra != null && extra.isValid) {
            include(extra.minEastM, extra.minNorthM)
            include(extra.maxEastM, extra.maxNorthM)
        }
        if (!hasAny) return null
        if (maxEast - minEast < 1e-6) {
            minEast -= 0.5
            maxEast += 0.5
        }
        if (maxNorth - minNorth < 1e-6) {
            minNorth -= 0.5
            maxNorth += 0.5
        }
        return Bounds(minEast, minNorth, maxEast, maxNorth)
    }

    /**
     * 把 ENU 包围盒拟合进画布：短边至少 [minSpanM]，四周留白 [paddingPx]，缩放钳位到
     * [minPxPerMeter]..[maxPxPerMeter]。画布尺寸非法时按 1px 处理，保证不除零。
     */
    fun fitViewport(
        bounds: Bounds,
        widthPx: Float,
        heightPx: Float,
        paddingPx: Float = DEFAULT_PADDING_PX,
        minPxPerMeter: Double = DEFAULT_MIN_PX_PER_M,
        maxPxPerMeter: Double = DEFAULT_MAX_PX_PER_M,
        minSpanM: Double = MIN_SPAN_M,
    ): Viewport {
        val minScale = if (minPxPerMeter.isFinite() && minPxPerMeter > 0.0) minPxPerMeter else DEFAULT_MIN_PX_PER_M
        val maxScale = if (maxPxPerMeter.isFinite() && maxPxPerMeter > 0.0) maxPxPerMeter else DEFAULT_MAX_PX_PER_M
        if (!bounds.isValid) return Viewport(0.0, 0.0, minScale)

        val canvasWidth = if (widthPx.isFinite() && widthPx > 0f) widthPx.toDouble() else 1.0
        val canvasHeight = if (heightPx.isFinite() && heightPx > 0f) heightPx.toDouble() else 1.0
        val padding = if (paddingPx.isFinite() && paddingPx >= 0f) paddingPx.toDouble() else 0.0
        val usableWidth = max(canvasWidth - padding * 2.0, 1.0)
        val usableHeight = max(canvasHeight - padding * 2.0, 1.0)
        val spanFloor = if (minSpanM.isFinite() && minSpanM > 0.0) minSpanM else MIN_SPAN_M
        val spanWidth = max(bounds.widthM, spanFloor)
        val spanHeight = max(bounds.heightM, spanFloor)
        val rawScale = min(usableWidth / spanWidth, usableHeight / spanHeight)
        val scale = rawScale.coerceIn(minScale, maxScale)
        return Viewport(
            centerEastM = if (bounds.centerEastM.isFinite()) bounds.centerEastM else 0.0,
            centerNorthM = if (bounds.centerNorthM.isFinite()) bounds.centerNorthM else 0.0,
            pxPerMeter = scale,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 离线底图瓦片：经纬度范围 → ENU 米制范围
    // -----------------------------------------------------------------------------------------

    /**
     * 瓦片经纬度范围 → 本地 ENU 范围。
     *
     * 用西南角与东北角两个点做 ENU 换算再取轴对齐包围盒。校区/园区尺度（< 10 km）下
     * 切平面内经纬线近似正交，轴对齐误差小于 0.1 m，足够 PNG 瓦片贴图使用；不做重投影。
     */
    fun tileEnuBounds(origin: EnuOrigin?, tile: OfflineBasemapTile): Bounds? =
        tileEnuBounds(
            origin = origin,
            westLonDeg = tile.westLonDeg,
            southLatDeg = tile.southLatDeg,
            eastLonDeg = tile.eastLonDeg,
            northLatDeg = tile.northLatDeg,
        )

    /** 瓦片经纬度范围 → 本地 ENU 范围（null = 无原点或经纬度非法，UI 跳过该瓦片）。 */
    fun tileEnuBounds(
        origin: EnuOrigin?,
        westLonDeg: Double,
        southLatDeg: Double,
        eastLonDeg: Double,
        northLatDeg: Double,
    ): Bounds? {
        if (origin == null) return null
        if (!westLonDeg.isFinite() || !southLatDeg.isFinite() ||
            !eastLonDeg.isFinite() || !northLatDeg.isFinite()
        ) {
            return null
        }
        if (westLonDeg >= eastLonDeg || southLatDeg >= northLatDeg) return null
        if (southLatDeg < -90.0 || northLatDeg > 90.0) return null
        val southWest = EnuProjection.offsetM(origin, southLatDeg, westLonDeg)
        val northEast = EnuProjection.offsetM(origin, northLatDeg, eastLonDeg)
        if (!southWest.all { it.isFinite() } || !northEast.all { it.isFinite() }) return null
        return Bounds(
            minEastM = min(southWest[0], northEast[0]),
            minNorthM = min(southWest[1], northEast[1]),
            maxEastM = max(southWest[0], northEast[0]),
            maxNorthM = max(southWest[1], northEast[1]),
        )
    }
}
