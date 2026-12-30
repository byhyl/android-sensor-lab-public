package com.sensorlab.android.sensor.gnss

/**
 * Phase 2 — 本地 ENU 米制地图数据模型。
 *
 * 纯 Kotlin、不依赖 android.*，可直接在 JVM 单测中使用。
 * 坐标约定：E/N/U 均为相对 [EnuOrigin] 的本地切平面米制坐标（East/North/Up）。
 */

/** WGS84 大地坐标（度 / 米）。 */
data class GeoPoint(
    val latDeg: Double,
    val lonDeg: Double,
    val altM: Double = 0.0,
)

/** 本地切平面原点（通常取第一条有效定位）。 */
data class EnuOrigin(
    val latDeg: Double,
    val lonDeg: Double,
    val altM: Double = 0.0,
)

/** 相对原点的 ENU 轨迹点（米）。 */
data class EnuTrackPoint(
    val eastM: Double,
    val northM: Double,
    val upM: Double = 0.0,
    /** GNSS 水平精度（米）；未知为 null，不猜造。 */
    val accuracyM: Double? = null,
    val utcMillis: Long = 0L,
    /** 数据来源，如 "gnss"。 */
    val source: String = "gnss",
)

/** 离线底图包中的单个瓦片/底图（PNG 文件 + 地理范围，由用户本地导入）。 */
data class OfflineBasemapTile(
    /** App 私有目录内的绝对路径（不联网、不来自网络）。 */
    val filePath: String,
    val westLonDeg: Double,
    val southLatDeg: Double,
    val eastLonDeg: Double,
    val northLatDeg: Double,
)

/** 用户导入的离线底图包（sensorlab.basemap/v1）。 */
data class OfflineBasemap(
    val id: String,
    val label: String,
    val importedAtUtcMillis: Long,
    val tiles: List<OfflineBasemapTile>,
)
