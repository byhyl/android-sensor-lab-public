package com.sensorlab.android.ui.gnss

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.gnss.EnuMapMath
import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import com.sensorlab.android.sensor.gnss.OfflineBasemapStore
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.MetricTile
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/** GNSS 本地轨迹最多保留的定位点数（超出后丢弃最旧点）。 */
const val MAX_GNSS_TRACK_POINTS: Int = 500

/** SAF 文件选择器可接受的 zip MIME 类型（不同文件管理器的上报类型不一致）。 */
private val SUPPORTED_ZIP_MIME_TYPES: Array<String> = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
)

/**
 * GNSS Lab 的"本地地图"页签（Phase 2 任务书 E-4，UI V2 外壳重排）。
 *
 * 职责不变：
 *  - 把 [GnssScreen] 累积的 ENU 轨迹交给冻结接口 [EnuMapView] 渲染（网格 / 比例尺 / 北箭头 / 精度圈）；
 *  - 展示原点、当前精度、相对原点的 E/N/U 偏移（默认收进「原点与轨迹」详情）；
 *  - 离线底图包管理：SAF 选择 zip → [OfflineBasemapStore] 校验并复制 → 列表 / 选择 / 删除。
 *
 * 信息结构：地图卡片（地图 + 3 个读数 + 一行原点提示）→ 离线底图包卡片（导入 / 刷新 / 列表）。
 * 全部数据来自运行时真实定位与用户本地导入的文件；没有数据时显示等待提示，绝不生成模拟轨迹。
 */
@Composable
fun LocalMapTab(
    track: List<EnuTrackPoint>,
    current: EnuTrackPoint?,
    accuracyRadiusM: Double?,
    origin: EnuOrigin?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { OfflineBasemapStore(context) }

    var entries by remember { mutableStateOf<List<OfflineBasemapStore.BasemapEntry>>(emptyList()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageTone by remember { mutableStateOf(LabTone.Info) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reloadTick) {
        loading = true
        val loaded = withContext(Dispatchers.IO) { store.list() }
        entries = loaded
        val storedSelection = store.selectedId()
        selectedId = storedSelection?.takeIf { id -> loaded.any { it.basemap.id == id } }
        loading = false
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) {
            message = "已取消导入"
            messageTone = LabTone.Info
        } else {
            scope.launch {
                busy = true
                message = "正在校验并导入底图包…"
                messageTone = LabTone.Info
                val result = withContext(Dispatchers.IO) { store.importFromUri(uri) }
                busy = false
                when (result) {
                    is OfflineBasemapStore.ImportResult.Success -> {
                        store.select(result.basemap.id)
                        message = "导入成功：" + result.basemap.label +
                            " · " + result.tileCount + " 个瓦片 · " + Fmt.bytes(result.totalBytes)
                        messageTone = LabTone.Ok
                        reloadTick++
                    }

                    is OfflineBasemapStore.ImportResult.Failure -> {
                        message = "导入失败：" + result.messageZh
                        messageTone = LabTone.Bad
                    }
                }
            }
        }
    }

    val selectedBasemap = entries.firstOrNull { it.basemap.id == selectedId }?.basemap

    Column(modifier.fillMaxWidth()) {
        // ---------------------------------------------------------------- 地图
        SectionHeader(
            title = "本地 ENU 米制地图",
            subtitle = "原点取首个有效定位 · 双指缩放拖动",
            icon = LabIcon.Layers,
        )
        Spacer(Modifier.height(Space.s))
        GlassPanel(padding = Space.s) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(330.dp)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(LocalLabColors.current.surfaceAlt),
            ) {
                EnuMapView(
                    track = track,
                    current = current,
                    accuracyRadiusM = accuracyRadiusM,
                    origin = origin,
                    modifier = Modifier.fillMaxSize(),
                    basemap = selectedBasemap,
                    showGrid = true,
                    showScaleBar = true,
                )
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(Space.m),
                ) {
                    TagChip("轨迹 " + track.size + "/" + MAX_GNSS_TRACK_POINTS, LabTone.Info)
                }
            }
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "轨迹点",
                    value = track.size.toString(),
                    unit = "点",
                    hint = "上限 " + MAX_GNSS_TRACK_POINTS,
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "水平精度",
                    value = basemapAccuracyShort(accuracyRadiusM),
                    unit = "m",
                    tone = basemapAccuracyTone(accuracyRadiusM),
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "距原点",
                    value = originDistanceText(current),
                    unit = "m",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = if (origin == null) {
                    "尚无本地原点：收到首个有效定位后建立米制地图"
                } else {
                    "原点 " + Fmt.number(origin.latDeg, 6) + "°, " + Fmt.number(origin.lonDeg, 6) + "°"
                },
                detail = buildString {
                    if (origin == null) {
                        append("尚无本地原点：收到首个有效定位后，以该点为原点建立米制地图与轨迹。")
                    } else {
                        append("原点：").append(Fmt.number(origin.latDeg, 6)).append("°, ")
                        append(Fmt.number(origin.lonDeg, 6)).append("°")
                        append(" · 椭球高 ").append(Fmt.number(origin.altM, 1)).append(" m（相对该点绘制轨迹）")
                        if (current != null) {
                            append("\n当前偏移：E ").append(EnuMapMath.formatSignedMeters(current.eastM))
                            append(" m · N ").append(EnuMapMath.formatSignedMeters(current.northM))
                            append(" m · U ").append(EnuMapMath.formatSignedMeters(current.upM)).append(" m")
                        }
                    }
                    append("\n\n轨迹纯内存保存，最多 ").append(MAX_GNSS_TRACK_POINTS)
                    append(" 点，离开页面即释放；不会生成模拟轨迹。")
                },
                detailTitle = "ENU 原点与轨迹",
                tone = LabTone.Info,
                icon = LabIcon.Layers,
            )
        }

        // ---------------------------------------------------------------- 底图管理
        Spacer(Modifier.height(Space.section))
        SectionHeader(
            title = "离线底图包",
            subtitle = entries.size.toString() + " 个已导入 · 导入 App 私有目录",
            icon = LabIcon.Storage,
        )
        Spacer(Modifier.height(Space.s))
        GlassPanel {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                LabButton(
                    text = "导入底图包",
                    onClick = { importLauncher.launch(SUPPORTED_ZIP_MIME_TYPES) },
                    modifier = Modifier.weight(1f),
                    variant = LabButtonVariant.Primary,
                    icon = LabIcon.Export,
                    enabled = !busy,
                    fill = true,
                )
                LabButton(
                    text = "刷新",
                    onClick = {
                        message = null
                        reloadTick++
                    },
                    variant = LabButtonVariant.Secondary,
                    icon = LabIcon.Refresh,
                    enabled = !busy,
                )
            }

            message?.let { currentMessage ->
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = currentMessage,
                    tone = messageTone,
                    icon = when (messageTone) {
                        LabTone.Bad, LabTone.Warn -> LabIcon.Warning
                        LabTone.Ok -> LabIcon.Check
                        else -> LabIcon.Info
                    },
                )
            }

            if (busy) {
                Spacer(Modifier.height(Space.s))
                LoadingState("正在校验并复制底图包…")
            }

            if (loading) {
                Spacer(Modifier.height(Space.s))
                LoadingState("读取本地底图列表…")
            } else {
                Spacer(Modifier.height(Space.s))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PillChip(
                        text = "不显示底图（仅网格）",
                        selected = selectedId == null,
                        onClick = {
                            selectedId = null
                            store.select(null)
                        },
                    )
                }
                if (entries.isEmpty()) {
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        "尚未导入底图：无底图时网格地图照常工作。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    entries.forEach { entry ->
                        Spacer(Modifier.height(Space.s))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f)) {
                                PillChip(
                                    text = entry.basemap.label,
                                    selected = entry.basemap.id == selectedId,
                                    trailingText = entry.tileCount.toString() + " 瓦片",
                                    onClick = {
                                        selectedId = entry.basemap.id
                                        store.select(entry.basemap.id)
                                    },
                                )
                            }
                            Spacer(Modifier.width(Space.xs))
                            IconButtonLab(
                                icon = LabIcon.Trash,
                                contentDescription = "删除底图包 " + entry.basemap.label,
                                onClick = { pendingDeleteId = entry.basemap.id },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            "导入于 " + Fmt.localTime(entry.basemap.importedAtUtcMillis) +
                                " · 瓦片 " + entry.tileCount + " 个 · " + Fmt.bytes(entry.totalBytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val note = entry.noteZh
                        if (note != null) {
                            Spacer(Modifier.height(Space.xs))
                            Text(
                                note,
                                style = MaterialTheme.typography.labelSmall,
                                color = LocalLabColors.current.warn,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "zip + PNG 瓦片 · 仅复制到 App 私有目录 · 不联网",
                detail = "底图包要求：zip 根目录含 basemap.json（schema=sensorlab.basemap/v1）与 PNG 瓦片，" +
                    "每个瓦片给出 west / south / east / north 经纬度范围。PNG 仅复制到 App 私有目录，" +
                    "不联网、不申请额外权限；无底图时网格地图照常工作。",
                detailTitle = "离线底图包格式与权限",
                tone = LabTone.Info,
                icon = LabIcon.Storage,
            )
        }
    }

    // ---------------------------------------------------------------- 删除确认
    val deletingId = pendingDeleteId
    if (deletingId != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text("删除离线底图包") },
            text = {
                Text(
                    "将从 App 私有目录删除该底图包及其全部 PNG 瓦片与清单，操作不可恢复。" +
                        "原始 zip 文件与用户文件不受影响。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteId = null
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) { store.delete(deletingId) }
                            if (deleted) {
                                message = "已删除底图包"
                                messageTone = LabTone.Ok
                            } else {
                                message = "删除失败：目录不存在或不可写"
                                messageTone = LabTone.Bad
                            }
                            reloadTick++
                        }
                    },
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) { Text("取消") }
            },
        )
    }
}

/** 3 列指标格内的大精度读数：>=10 m 只保留整数，避免把单位挤掉。 */
private fun basemapAccuracyShort(accuracyM: Double?): String = when {
    accuracyM == null || !accuracyM.isFinite() -> "--"
    accuracyM >= 10.0 -> Fmt.number(accuracyM, 0)
    else -> Fmt.number(accuracyM, 1)
}

private fun basemapAccuracyTone(accuracyM: Double?): LabTone = when {
    accuracyM == null || !accuracyM.isFinite() -> LabTone.Neutral
    accuracyM <= 5.0 -> LabTone.Ok
    accuracyM <= 20.0 -> LabTone.Warn
    else -> LabTone.Bad
}

private fun originDistanceText(current: EnuTrackPoint?): String {
    if (current == null || !current.eastM.isFinite() || !current.northM.isFinite()) return "--"
    val distance = sqrt(current.eastM * current.eastM + current.northM * current.northM)
    return Fmt.number(distance, 1)
}
