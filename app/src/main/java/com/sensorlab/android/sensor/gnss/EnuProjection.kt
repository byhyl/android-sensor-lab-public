package com.sensorlab.android.sensor.gnss

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phase 2 — WGS84 大地坐标 ↔ 本地 ENU 切平面米制坐标的正反算（纯 Kotlin，可 JVM 单测）。
 *
 * 链路：大地坐标 (lat, lon, h) → ECEF (X, Y, Z) → 相对 [EnuOrigin] 的 ENU (East, North, Up)。
 * 原点通常取一次会话中的首个有效定位。ENU 是局部切平面近似：半径 10 km 内几何误差约厘米级，
 * 本模块不做投影带 / 地图投影 / 高程基准转换（不引入 geoid 模型，U 为相对原点的椭球高差）。
 *
 * 约束：不依赖 android.*，无状态 object，线程安全。输入非法（NaN/Infinity）时输出同样非有限，
 * 由调用方（UI/记录层）用 isFinite() 过滤，绝不伪造数值。
 */
object EnuProjection {

    /** WGS84 长半轴（m）。 */
    const val WGS84_A_M: Double = 6_378_137.0

    /** WGS84 扁率 f = 1 / 298.257223563。 */
    const val WGS84_F: Double = 1.0 / 298.257223563

    /** WGS84 第一偏心率平方 e² = f(2 − f)。 */
    const val WGS84_E2: Double = WGS84_F * (2.0 - WGS84_F)

    /** WGS84 短半轴（m）。 */
    const val WGS84_B_M: Double = WGS84_A_M * (1.0 - WGS84_F)

    /** 平均值半径（m），仅作为文档/量级参考，不参与换算。 */
    const val WGS84_MEAN_RADIUS_M: Double = 6_371_008.8

    private const val MAX_GEODETIC_ITERATIONS = 16
    private const val GEODETIC_TOLERANCE_RAD = 1e-12
    private const val RAD_TO_DEG = 180.0 / PI
    private const val DEG_TO_RAD = PI / 180.0

    /**
     * 构造 ENU 原点。通常取会话首个有效定位；[altM] 为椭球高（未知时传 0.0，此时 U 为相对
     * 该 0 高程平面的高差，不影响 E/N 水平坐标）。
     */
    fun originOf(latDeg: Double, lonDeg: Double, altM: Double = 0.0): EnuOrigin =
        EnuOrigin(latDeg = latDeg, lonDeg = lonDeg, altM = altM)

    /**
     * 大地坐标 → 相对 [origin] 的 ENU 轨迹点。
     *
     * @param latDeg 纬度（度，WGS84）
     * @param lonDeg 经度（度，WGS84）
     * @param altM 椭球高（m）；GNSS 无高程时传 0.0
     * @param accuracyM 水平精度半径（m）；未知传 null，不猜造
     * @param utcMillis 定位 UTC 时间戳（ms）
     */
    fun toEnu(
        origin: EnuOrigin,
        latDeg: Double,
        lonDeg: Double,
        altM: Double = 0.0,
        accuracyM: Double? = null,
        utcMillis: Long = 0L,
    ): EnuTrackPoint {
        val enu = offsetM(origin, latDeg, lonDeg, altM)
        return EnuTrackPoint(
            eastM = enu[0],
            northM = enu[1],
            upM = enu[2],
            accuracyM = accuracyM,
            utcMillis = utcMillis,
        )
    }

    /** ENU 米制坐标 → 大地坐标（[toEnu] 的逆运算）。 */
    fun toGeo(origin: EnuOrigin, eastM: Double, northM: Double, upM: Double = 0.0): GeoPoint {
        val originEcef = geodeticToEcef(origin.latDeg, origin.lonDeg, origin.altM)
        val phi = origin.latDeg * DEG_TO_RAD
        val lam = origin.lonDeg * DEG_TO_RAD
        val sinPhi = sin(phi)
        val cosPhi = cos(phi)
        val sinLam = sin(lam)
        val cosLam = cos(lam)
        // ENU → ECEF 增量：R^T · [east, north, up]
        val dx = -sinLam * eastM - sinPhi * cosLam * northM + cosPhi * cosLam * upM
        val dy = cosLam * eastM - sinPhi * sinLam * northM + cosPhi * sinLam * upM
        val dz = cosPhi * northM + sinPhi * upM
        return ecefToGeodetic(originEcef[0] + dx, originEcef[1] + dy, originEcef[2] + dz)
    }

    /**
     * 两点水平距离（m）：sqrt(ΔE² + ΔN²)。
     *
     * 只算水平分量（GNSS 轨迹的常用定义）；需要三维距离用 [distance3Dm]。
     */
    fun distanceM(a: EnuTrackPoint, b: EnuTrackPoint): Double {
        val dEast = a.eastM - b.eastM
        val dNorth = a.northM - b.northM
        return sqrt(dEast * dEast + dNorth * dNorth)
    }

    /** 两点三维距离（m）：sqrt(ΔE² + ΔN² + ΔU²)。 */
    fun distance3Dm(a: EnuTrackPoint, b: EnuTrackPoint): Double {
        val dEast = a.eastM - b.eastM
        val dNorth = a.northM - b.northM
        val dUp = a.upM - b.upM
        return sqrt(dEast * dEast + dNorth * dNorth + dUp * dUp)
    }

    /**
     * 相对原点的 ENU 偏移（米），返回 doubleArrayOf(east, north, up)。
     *
     * 公开给地图渲染复用（一次调用即可换算瓦片角点），避免为了取坐标先构造轨迹点。
     */
    fun offsetM(
        origin: EnuOrigin,
        latDeg: Double,
        lonDeg: Double,
        altM: Double = 0.0,
    ): DoubleArray {
        val originEcef = geodeticToEcef(origin.latDeg, origin.lonDeg, origin.altM)
        val pointEcef = geodeticToEcef(latDeg, lonDeg, altM)
        val dx = pointEcef[0] - originEcef[0]
        val dy = pointEcef[1] - originEcef[1]
        val dz = pointEcef[2] - originEcef[2]
        val phi = origin.latDeg * DEG_TO_RAD
        val lam = origin.lonDeg * DEG_TO_RAD
        val sinPhi = sin(phi)
        val cosPhi = cos(phi)
        val sinLam = sin(lam)
        val cosLam = cos(lam)
        val east = -sinLam * dx + cosLam * dy
        val north = -sinPhi * cosLam * dx - sinPhi * sinLam * dy + cosPhi * dz
        val up = cosPhi * cosLam * dx + cosPhi * sinLam * dy + sinPhi * dz
        return doubleArrayOf(east, north, up)
    }

    // -----------------------------------------------------------------------------------------
    // 内部：大地坐标 ↔ ECEF
    // -----------------------------------------------------------------------------------------

    /** 大地坐标 → ECEF（WGS84），返回 doubleArrayOf(x, y, z)。 */
    private fun geodeticToEcef(latDeg: Double, lonDeg: Double, altM: Double): DoubleArray {
        val phi = latDeg * DEG_TO_RAD
        val lam = lonDeg * DEG_TO_RAD
        val sinPhi = sin(phi)
        val cosPhi = cos(phi)
        val sinLam = sin(lam)
        val cosLam = cos(lam)
        val n = WGS84_A_M / sqrt(1.0 - WGS84_E2 * sinPhi * sinPhi)
        val x = (n + altM) * cosPhi * cosLam
        val y = (n + altM) * cosPhi * sinLam
        val z = (n * (1.0 - WGS84_E2) + altM) * sinPhi
        return doubleArrayOf(x, y, z)
    }

    /** ECEF → 大地坐标（迭代法，极点单独处理；收敛到 1e-12 rad）。 */
    private fun ecefToGeodetic(x: Double, y: Double, z: Double): GeoPoint {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) {
            return GeoPoint(Double.NaN, Double.NaN, Double.NaN)
        }
        val lonRad = atan2(y, x)
        val p = sqrt(x * x + y * y)
        if (p < 1e-9) {
            // 极点：经度退化，取 atan2 结果（通常 0），高程沿极轴回算。
            val latDeg = if (z >= 0.0) 90.0 else -90.0
            val altM = abs(z) - WGS84_B_M
            return GeoPoint(latDeg = latDeg, lonDeg = lonRad * RAD_TO_DEG, altM = altM)
        }
        var phi = atan2(z, p * (1.0 - WGS84_E2))
        var n = WGS84_A_M
        var altM = 0.0
        var converged = false
        for (iteration in 0 until MAX_GEODETIC_ITERATIONS) {
            val sinPhi = sin(phi)
            n = WGS84_A_M / sqrt(1.0 - WGS84_E2 * sinPhi * sinPhi)
            altM = p / cos(phi) - n
            val next = atan2(z, p * (1.0 - WGS84_E2 * n / (n + altM)))
            if (abs(next - phi) < GEODETIC_TOLERANCE_RAD) {
                phi = next
                converged = true
                break
            }
            phi = next
        }
        if (!converged) {
            // 迭代未收敛（罕见，通常只出现在极端非法输入）：用最后一轮结果，仍如实返回。
            val sinPhi = sin(phi)
            n = WGS84_A_M / sqrt(1.0 - WGS84_E2 * sinPhi * sinPhi)
            altM = p / cos(phi) - n
        }
        return GeoPoint(latDeg = phi * RAD_TO_DEG, lonDeg = lonRad * RAD_TO_DEG, altM = altM)
    }
}
