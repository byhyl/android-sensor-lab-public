package com.sensorlab.android.ui.gnss

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.model.GnssAuditReport
import com.sensorlab.android.core.model.GnssLocationRecord
import com.sensorlab.android.core.model.GnssMeasurementRecord
import com.sensorlab.android.core.model.GnssSatelliteRecord
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.gnss.EnuTrackPoint
import com.sensorlab.android.sensor.gnss.GnssCapabilityAudit
import com.sensorlab.android.sensor.gnss.GnssRepository
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabBarChart
import com.sensorlab.android.ui.components.LabSwitchRow
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.MetricTile
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatRing
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * GNSS Lab —— 原生 LocationManager 的定位、卫星星座、原始观测与本地地图（owner: GNSS 模块，UI V2）。
 *
 * 信息结构：HeroPanel（定位结论 + 精度环 + 2×2 指标 + 开始/停止）→ 胶囊页签
 * （状态 / 星座 / 观测 / 地图 / 能力）。原始观测计数、时间基准、能力位图等长内容默认折叠；
 * 权限、Provider、空数据提示全部是一行 InfoLine，点开才是详细说明。
 *
 * 数据全部来自 GnssRepository 的运行时回调；没有数据时显示等待状态，绝不生成模拟值。
 */
@Composable
fun GnssScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val permission = rememberPermissionRequester(Manifest.permission.ACCESS_FINE_LOCATION)
    val repository = remember { GnssRepository(context) }
    val aggregation = remember { MeasurementWindowAggregator() }

    var live by remember { mutableStateOf<GnssRepository.LiveState?>(null) }
    var audit by remember { mutableStateOf<GnssAuditReport?>(null) }
    var includeMeasurements by remember { mutableStateOf(true) }
    var includeNmea by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageTone by remember { mutableStateOf(LabTone.Info) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableStateOf(0) }
    var recentFixes by remember { mutableStateOf<List<GnssLocationRecord>>(emptyList()) }
    var lastFixSeq by remember { mutableLongStateOf(-1L) }
    var window by remember { mutableStateOf(MeasurementWindow()) }
    // Phase 2 本地 ENU 地图：轨迹点、原点（取首个有效定位）、当前精度全部只存在于内存，离开页面即释放。
    var trackPoints by remember { mutableStateOf<List<EnuTrackPoint>>(emptyList()) }
    var trackOrigin by remember { mutableStateOf<EnuOrigin?>(null) }
    var trackAccuracyM by remember { mutableStateOf<Double?>(null) }

    // 能力审计：系统服务查询放 IO 线程，权限变化或手动刷新时重跑。
    LaunchedEffect(refreshTick, permission.granted) {
        repository.invalidateCapabilityCache()
        audit = withContext(Dispatchers.IO) {
            runCatching { GnssCapabilityAudit.audit(context) }.getOrNull()
        }
    }

    // 权限被收回时立即停止，避免界面显示运行中却没有数据。
    LaunchedEffect(permission.granted) {
        if (!permission.granted && running) {
            repository.stop()
            running = false
            message = "精确定位权限被收回，已停止 GNSS 监测。"
            messageTone = LabTone.Warn
        }
    }

    // 500 ms 轮询不可变快照（仓库调用与间隔保持原逻辑），额外维护最近 5 条定位与观测窗口统计。
    LaunchedEffect(Unit) {
        while (true) {
            val snapshot = withContext(Dispatchers.IO) { repository.snapshot() }
            live = snapshot
            snapshot.lastLocation?.let { location ->
                if (location.seq != lastFixSeq) {
                    lastFixSeq = location.seq
                    recentFixes = (listOf(location) + recentFixes).take(5)
                    // 本地 ENU 轨迹累积：原点取首个有效定位，最多保留最近 MAX_GNSS_TRACK_POINTS 点。
                    // 纯内存、不落盘；经纬度非法时跳过，不用模拟点填充。
                    val latitude = location.latitudeDeg
                    val longitude = location.longitudeDeg
                    if (latitude.isFinite() && longitude.isFinite() &&
                        abs(latitude) <= 90.0 && abs(longitude) <= 180.0
                    ) {
                        val altitude = if (location.hasAltitude && location.altitudeEllipsoidM.isFinite()) {
                            location.altitudeEllipsoidM
                        } else {
                            0.0
                        }
                        val fixOrigin = trackOrigin ?: EnuProjection
                            .originOf(latitude, longitude, altitude)
                            .also { trackOrigin = it }
                        val accuracy = if (location.hasHorizontalAccuracy &&
                            location.horizontalAccuracyM.isFinite() && location.horizontalAccuracyM >= 0.0
                        ) {
                            location.horizontalAccuracyM
                        } else {
                            null
                        }
                        val enuPoint = EnuProjection.toEnu(
                            origin = fixOrigin,
                            latDeg = latitude,
                            lonDeg = longitude,
                            altM = altitude,
                            accuracyM = accuracy,
                            utcMillis = location.utcTimeMillis,
                        )
                        if (enuPoint.eastM.isFinite() && enuPoint.northM.isFinite()) {
                            trackPoints = (trackPoints + enuPoint).takeLast(MAX_GNSS_TRACK_POINTS)
                            trackAccuracyM = accuracy
                        }
                    }
                }
            }
            window = aggregation.drain()
            delay(500L)
        }
    }

    // 离开页面即注销所有回调，避免后台持续定位。
    DisposableEffect(Unit) {
        onDispose { repository.stop() }
    }

    fun startMonitoring() {
        if (!permission.granted) {
            message = "请先授予 ACCESS_FINE_LOCATION 精确定位权限。"
            messageTone = LabTone.Warn
            return
        }
        repository.setMeasurementListener { record -> aggregation.add(record) }
        val error = repository.start(
            includeMeasurements = includeMeasurements,
            includeNmea = includeNmea,
            minIntervalMs = GnssRepository.DEFAULT_MIN_INTERVAL_MS,
            minDistanceMeters = 0f,
            onLocation = {},
        )
        if (error == null) {
            running = true
            recentFixes = emptyList()
            lastFixSeq = -1L
            trackPoints = emptyList()
            trackOrigin = null
            trackAccuracyM = null
            aggregation.drain()
            window = MeasurementWindow()
            message = "已开始监测：等待室外天空视野与首次定位。"
            messageTone = LabTone.Ok
        } else {
            running = false
            message = error
            messageTone = LabTone.Warn
        }
    }

    fun stopMonitoring() {
        repository.stop()
        running = false
        aggregation.drain()
        window = MeasurementWindow()
        message = "已停止 GNSS 监测。"
        messageTone = LabTone.Info
    }

    fun requestSingleFix() {
        if (!permission.granted) {
            message = "请先授予精确定位权限。"
            messageTone = LabTone.Warn
            return
        }
        val requested = repository.requestSingleUpdate()
        if (requested) {
            message = "已发出单次定位请求：结果到达后显示（室内可能无结果）。"
            messageTone = LabTone.Info
        } else {
            message = repository.snapshot().errorMessage ?: "单次定位请求失败。"
            messageTone = LabTone.Warn
        }
    }

    val state = live
    if (state == null) {
        Column(
            modifier
                .fillMaxSize()
                .padding(horizontal = Space.gutter, vertical = Space.m),
        ) {
            GlassPanel { LoadingState("正在读取 GNSS 状态…") }
        }
        return
    }

    val location = state.lastLocation
    val permissionDenied = !permission.granted
    val providerMissing = !state.providerPresent
    val providerOff = state.providerPresent && !state.providerEnabled
    val repositoryError = state.errorMessage

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.gutter, vertical = Space.m),
    ) {
        GnssHero(
            state = state,
            running = running,
            permissionGranted = permission.granted,
            onToggle = { if (running) stopMonitoring() else startMonitoring() },
            onSingleFix = { requestSingleFix() },
            onRefresh = { refreshTick++ },
        )

        message?.let { currentMessage ->
            Spacer(Modifier.height(Space.m))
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

        if (permissionDenied) {
            Spacer(Modifier.height(Space.m))
            GlassPanel(accent = LabTone.Warn) {
                Text(
                    "需要精确定位权限",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "未授予 ACCESS_FINE_LOCATION：GNSS 订阅不会启动，也不会用模拟数据代替。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.m))
                PillAction(
                    text = "授予精确定位权限",
                    onClick = { permission.request() },
                    icon = LabIcon.Shield,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (providerMissing) {
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = "本机没有 GPS Provider",
                detail = "本机没有 GPS Provider：不具备卫星定位能力，本 App 不会用模拟位置代替。",
                detailTitle = "定位硬件",
                tone = LabTone.Bad,
                icon = LabIcon.Warning,
            )
        }
        if (providerOff) {
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = "系统定位 / GPS 开关已关闭",
                detail = "请到系统设置 → 位置信息开启后返回本页；关闭期间不会产生任何定位回调。",
                detailTitle = "系统定位开关",
                tone = LabTone.Warn,
                icon = LabIcon.Warning,
            )
        }
        repositoryError?.let {
            Spacer(Modifier.height(Space.m))
            ErrorState(it, onRetry = { refreshTick++ })
        }

        Spacer(Modifier.height(Space.section))
        // 360dp 宽度下 5 个等宽胶囊：标签统一 2 字，完整页名由各页 SectionHeader 给出。
        SegmentedControl(
            options = listOf("状态", "星座", "观测", "地图", "能力"),
            selectedIndex = tab,
            onSelect = { tab = it },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Space.l))
        when (tab) {
            1 -> GnssConstellationTab(state, running)
            2 -> GnssObservationTab(
                state = state,
                window = window,
                includeMeasurements = includeMeasurements,
                includeNmea = includeNmea,
                running = running,
                onMeasurementsChange = {
                    includeMeasurements = it
                    message = "订阅参数已修改：停止后重新开始监测生效。"
                    messageTone = LabTone.Info
                },
                onNmeaChange = {
                    includeNmea = it
                    message = "订阅参数已修改：停止后重新开始监测生效。"
                    messageTone = LabTone.Info
                },
            )
            3 -> LocalMapTab(
                track = trackPoints,
                current = trackPoints.lastOrNull(),
                accuracyRadiusM = trackAccuracyM,
                origin = trackOrigin,
            )
            4 -> GnssCapabilityTab(state = state, audit = audit)
            else -> GnssStatusTab(state = state, recentFixes = recentFixes, running = running)
        }

        Spacer(Modifier.height(Space.section))
        InfoLine(
            text = "系统定位不是高精度真值 · 室内无星属正常",
            detail = "系统定位结果不是高精度真值；室内无星属正常，请到室外复测。" +
                "所有数值来自运行时真实回调，无数据时显示等待状态。" +
                "本 App 不会生成模拟位置、模拟卫星或模拟观测。",
            detailTitle = "数据诚实性说明",
            tone = LabTone.Info,
            icon = LabIcon.Info,
        )
        Spacer(Modifier.height(Space.xxl))
    }
}

// =================================================================================================
// Hero：定位结论 + 精度环 + 2×2 指标
// =================================================================================================

@Composable
private fun GnssHero(
    state: GnssRepository.LiveState,
    running: Boolean,
    permissionGranted: Boolean,
    onToggle: () -> Unit,
    onSingleFix: () -> Unit,
    onRefresh: () -> Unit,
) {
    val location = state.lastLocation
    val permissionDenied = !permissionGranted
    val providerMissing = !state.providerPresent
    val providerOff = state.providerPresent && !state.providerEnabled
    val hasFix = location != null
    val statusText = when {
        permissionDenied -> "无定位权限"
        providerMissing -> "无 GPS Provider"
        providerOff -> "Provider 关闭"
        !running -> "未启动"
        !hasFix -> "等待首次定位"
        else -> "已定位"
    }
    val statusTone = when {
        permissionDenied || providerMissing -> LabTone.Bad
        providerOff -> LabTone.Warn
        !running -> LabTone.Neutral
        !hasFix -> LabTone.Warn
        else -> LabTone.Ok
    }
    val providerFact = when {
        providerMissing -> "无 Provider"
        providerOff -> "Provider 关闭"
        else -> "Provider 就绪"
    }
    val visible = visibleSatelliteCount(state, location)
    val used = usedSatelliteCount(state, location)
    val accuracy = location?.takeIf { it.hasHorizontalAccuracy }?.horizontalAccuracyM
    val ringProgress = if (accuracy != null && accuracy.isFinite()) {
        ((50.0 - accuracy) / 50.0).coerceIn(0.0, 1.0).toFloat()
    } else {
        0f
    }
    HeroPanel(
        eyebrow = "GNSS LAB",
        title = statusText,
        subtitle = "$providerFact · " + (if (permissionGranted) "权限 OK" else "无精确定位权限"),
        status = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusPill(
                    text = if (running) "监测中" else "已停止",
                    tone = if (running) LabTone.Ok else LabTone.Neutral,
                    pulsing = running && hasFix,
                    compact = true,
                )
                Spacer(Modifier.width(Space.xs))
                IconButtonLab(
                    icon = LabIcon.Refresh,
                    contentDescription = "刷新 GNSS 状态",
                    onClick = onRefresh,
                    size = Sizes.touch,
                )
            }
        },
        actions = {
            PillAction(
                text = if (running) "停止监测" else "开始监测",
                onClick = onToggle,
                icon = if (running) LabIcon.Stop else LabIcon.Play,
                enabled = permissionGranted || running,
                modifier = Modifier.weight(1f),
            )
            PillAction(
                text = "单次定位",
                onClick = onSingleFix,
                icon = LabIcon.Satellite,
                primary = false,
                enabled = permissionGranted,
            )
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatRing(
                progress = ringProgress,
                centerValue = horizontalAccuracyShort(location),
                centerLabel = "hAcc · m",
                tone = accuracyTone(location?.hasHorizontalAccuracy == true, accuracy ?: Double.NaN),
                size = Sizes.ringMedium,
            )
            Spacer(Modifier.width(Space.xl))
            Column(Modifier.weight(1f)) {
                DisplayStat(
                    label = "可见卫星",
                    value = if (visible >= 0) visible.toString() else "--",
                    unit = "颗",
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Space.m))
                DisplayStat(
                    label = "参与解算",
                    value = if (used >= 0) used.toString() else "--",
                    unit = "颗",
                    tone = if (used >= 4) LabTone.Ok else LabTone.Warn,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// =================================================================================================
// Tab 1：状态（位置 / 最近定位 / 计数）
// =================================================================================================

@Composable
private fun GnssStatusTab(
    state: GnssRepository.LiveState,
    recentFixes: List<GnssLocationRecord>,
    running: Boolean,
) {
    val location = state.lastLocation
    SectionHeader(
        title = "位置",
        subtitle = "系统输出 · 非高精度真值",
        icon = LabIcon.Satellite,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        if (location == null) {
            EmptyState(
                title = "暂无定位",
                message = if (running) {
                    "室内无星属正常，请到室外复测；不会生成模拟位置。"
                } else {
                    "点击上方「开始监测」后接收 GNSS 数据；不会生成模拟位置。"
                },
                icon = LabIcon.Satellite,
            )
        } else {
            CoordinateRow("纬度 LAT", Fmt.number(location.latitudeDeg, 6) + "°")
            CoordinateRow("经度 LON", Fmt.number(location.longitudeDeg, 6) + "°")
            Spacer(Modifier.height(Space.s))
            GlassDivider()
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "水平精度",
                    value = horizontalAccuracyText(location),
                    unit = "m",
                    tone = accuracyTone(location.hasHorizontalAccuracy, location.horizontalAccuracyM),
                    modifier = Modifier.weight(1f),
                    emphasized = true,
                )
                MetricTile(
                    label = "垂直精度",
                    value = location.verticalAccuracyM?.let { Fmt.number(it, 2) } ?: "--",
                    unit = "m",
                    modifier = Modifier.weight(1f),
                    emphasized = true,
                )
            }
            Spacer(Modifier.height(Space.s))
            // 卫星颗数已在 Hero；这里 2×2 指标补速度 / TTFF，避免 Hero 继续堆小卡。
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "速度",
                    value = if (location.hasSpeed) Fmt.number(location.speedMps, 2) else "--",
                    unit = "m/s",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "TTFF",
                    value = ttffText(location, state),
                    unit = "s",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = "椭球高 " + (if (location.hasAltitude) Fmt.number(location.altitudeEllipsoidM, 2) + " m" else "--") +
                    " · 方向 " + (if (location.hasBearing) Fmt.number(location.bearingDeg, 0) + "°" else "--"),
                detail = statusDetailText(location, state),
                detailTitle = "定位字段明细",
                tone = LabTone.Info,
                icon = LabIcon.Info,
            )
        }
    }

    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "最近定位",
        subtitle = "最近 5 条系统回调 · UTC",
        icon = LabIcon.Database,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel(padding = Space.m) {
        if (recentFixes.isEmpty()) {
            Text(
                "暂无定位记录：收到系统定位回调后自动填充。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            DataTable(
                headers = listOf("时间", "纬度", "经度", "椭球高", "精度", "卫星"),
                rows = recentFixes.map { fix ->
                    listOf(
                        timeShort(fix.utcTimeMillis),
                        Fmt.number(fix.latitudeDeg, 5),
                        Fmt.number(fix.longitudeDeg, 5),
                        if (fix.hasAltitude) Fmt.number(fix.altitudeEllipsoidM, 1) else "--",
                        if (fix.hasHorizontalAccuracy) Fmt.number(fix.horizontalAccuracyM, 1) else "--",
                        if (fix.satellitesUsedInFix >= 0) fix.satellitesUsedInFix.toString() else "--",
                    )
                },
                weights = listOf(1.3f, 1.15f, 1.15f, 0.9f, 0.8f, 0.7f),
                maxRows = 5,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "时间 = UTC；高度 / 精度单位 m；卫星 = 参与解算颗数。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "观测与记录计数",
        subtitle = "累计自本次监测启动",
        icon = LabIcon.TrendUp,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("定位行", state.locationCount.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile("卫星快照", state.satelliteStatusUpdateCount.toString(), "次", modifier = Modifier.weight(1f))
            MetricTile("观测行", state.measurementCount.toString(), "条", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("NMEA", state.nmeaCount.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile("时钟行", state.clockCount.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile("观测卫星", state.lastMeasurementSatelliteCount.toString(), "颗", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "未订阅原始观测或 NMEA 时对应计数为 0，不代表设备能力缺失。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CoordinateRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = LabType.eyebrow,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Spacer(Modifier.weight(1f))
        Text(
            value,
            style = LabType.monoLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}

// =================================================================================================
// Tab 2：星座（天空图 / C/N0 / 卫星列表）
// =================================================================================================

@Composable
private fun GnssConstellationTab(state: GnssRepository.LiveState, running: Boolean) {
    val lab = LocalLabColors.current
    val sky = state.sky
    val satellites = sky?.satellites ?: emptyList()

    SectionHeader(
        title = "卫星天空图",
        subtitle = "方位 0–360° · 仰角 90° 天顶",
        icon = LabIcon.Satellite,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        if (satellites.isEmpty()) {
            EmptyState(
                title = "暂无卫星数据",
                message = if (running) {
                    "室内 / 遮挡属正常，请到室外复测；不会绘制或编造模拟卫星。"
                } else {
                    "点击上方「开始监测」后显示卫星天空图；不会绘制模拟卫星。"
                },
                icon = LabIcon.Satellite,
            )
        } else {
            GnssSkyPlot(satellites, height = 280.dp)
            Spacer(Modifier.height(Space.s))
            ConstellationLegend(satellites)
            Spacer(Modifier.height(Space.xs))
            InfoLine(
                text = "实心 = 参与解算 · 空心 = 仅可见",
                detail = "点大小随 C/N0 增大；仰角 / 方位不可用的卫星不在图上编造位置，在卫星列表中如实显示 N/A。",
                detailTitle = "天空图读法",
                tone = LabTone.Info,
                icon = LabIcon.Info,
            )
        }
    }

    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "C/N0 载噪比",
        subtitle = "每颗可见卫星 · dB-Hz",
        icon = LabIcon.TrendUp,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        if (satellites.isEmpty()) {
            Text(
                "暂无 C/N0 数据（等待卫星状态回调）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LabBarChart(
                values = satellites.map { it.cn0DbHz.toDouble() },
                labels = satellites.map { GnssVisuals.shortName(it.constellationType) + it.svid },
                colors = satellites.map { GnssVisuals.colorFor(it.constellationType, lab.chart) },
                maxValue = 55.0,
                unit = "dB-Hz",
                height = 150.dp,
                showValueLabels = satellites.size <= 16,
            )
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                val maxCn0 = sky?.maxCn0DbHz
                MetricTile(
                    label = "最高 C/N0",
                    value = maxCn0?.let { Fmt.number(it, 1) } ?: "--",
                    unit = "",
                    tone = if (maxCn0 != null) GnssVisuals.cn0Tone(maxCn0.toFloat()) else LabTone.Neutral,
                    modifier = Modifier.weight(1f),
                )
                MetricTile("可见", satellites.size.toString(), "颗", modifier = Modifier.weight(1f))
                MetricTile(
                    "参与解算",
                    satellites.count { it.usedInFix }.toString(),
                    "颗",
                    tone = LabTone.Ok,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "≥35 良好 · 25–35 一般 · <25 偏弱",
                detail = "C/N0 分级仅作展示参考，不参与解算；数值直接取自 GnssStatus 回调，缺失时不填充。",
                detailTitle = "C/N0 判读",
                tone = LabTone.Info,
                icon = LabIcon.Info,
            )
        }
    }

    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "卫星列表",
        subtitle = satellites.size.toString() + " 颗 · status_update_seq = " + state.satelliteStatusUpdateCount,
        icon = LabIcon.Layers,
    ) {
        if (satellites.isEmpty()) {
            Text(
                "暂无卫星列表。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            DataTable(
                headers = listOf("星座", "SVID", "仰角", "方位", "C/N0", "载波", "用", "星历"),
                rows = satellites.map { satellite ->
                    listOf(
                        satellite.constellationName,
                        satellite.svid.toString(),
                        if (satellite.elevationAvailable) Fmt.number(satellite.elevationDeg, 0) else "N/A",
                        if (satellite.azimuthAvailable) Fmt.number(satellite.azimuthDeg, 0) else "N/A",
                        if (satellite.cn0DbHz.isFinite()) Fmt.number(satellite.cn0DbHz, 1) else "N/A",
                        if (satellite.carrierFrequencyAvailable) {
                            Fmt.number(satellite.carrierFrequencyHz / 1_000_000f, 0)
                        } else {
                            "N/A"
                        },
                        if (satellite.usedInFix) "是" else "否",
                        if (satellite.hasEphemeris) "是" else "否",
                    )
                },
                weights = listOf(1.2f, 0.7f, 0.7f, 0.7f, 0.8f, 0.8f, 0.5f, 0.6f),
                maxRows = 40,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "仰角 / 方位不可用时显示 N/A，不填充 0；载波频率单位 MHz。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ConstellationLegend(satellites: List<GnssSatelliteRecord>) {
    val palette = LocalLabColors.current.chart
    val groups = satellites.groupBy { it.constellationType }.toList().sortedBy { it.first }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        groups.forEach { entry ->
            val type = entry.first
            val group = entry.second
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(GnssVisuals.colorFor(type, palette)),
                )
                Spacer(Modifier.width(Space.xs))
                Text(
                    text = GnssVisuals.shortName(type) +
                        " " + group.size + "·用" + group.count { it.usedInFix },
                    style = LabType.monoMicro,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

// =================================================================================================
// Tab 3：原始观测（计数 / 订阅选项 / 折叠明细）
// =================================================================================================

@Composable
private fun GnssObservationTab(
    state: GnssRepository.LiveState,
    window: MeasurementWindow,
    includeMeasurements: Boolean,
    includeNmea: Boolean,
    running: Boolean,
    onMeasurementsChange: (Boolean) -> Unit,
    onNmeaChange: (Boolean) -> Unit,
) {
    val clock = state.lastClock
    SectionHeader(
        title = "原始观测",
        subtitle = "原始观测计数 · 本次监测累计",
        icon = LabIcon.Waveform,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("观测行数", state.measurementCount.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile("伪距有效", state.measurementPseudorangeValidCount.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile("ADR 有效", state.measurementAdrValidCount.toString(), "条", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("时钟行数", state.clockCount.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile(
                label = "时钟不连续",
                value = state.clockDiscontinuityCount.toString(),
                unit = "次",
                tone = if (state.clockDiscontinuityCount > 0L) LabTone.Warn else LabTone.Ok,
                modifier = Modifier.weight(1f),
            )
            MetricTile("NMEA", state.nmeaCount.toString(), "条", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.m))
        InfoLine(
            text = "原始观测 " + (if (state.supportsMeasurements) "支持" else "不支持 / 未验证") +
                " · 最近 " + state.lastMeasurementSatelliteCount + " 颗",
            detail = buildString {
                append("最近一次观测卫星数：").append(state.lastMeasurementSatelliteCount).append(" 颗")
                append("\n观测回调状态：").append(state.measurementStatusNote ?: "尚未收到回调状态")
                if (state.measurementCount == 0L) {
                    append("\n尚未收到 GnssMeasurement：设备可能不支持原始观测，或仍在等待首次回调。")
                }
                append("\n\n原始观测能力由运行时探测得出；未收到回调时不会生成任何模拟观测。")
            },
            detailTitle = "原始观测状态",
            tone = if (state.supportsMeasurements) LabTone.Info else LabTone.Warn,
            icon = LabIcon.Info,
        )
    }

    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "订阅选项",
        subtitle = "停止后可修改 · 重新开始生效",
        icon = LabIcon.Sliders,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        LabSwitchRow(
            title = "原始观测 GnssMeasurement",
            checked = includeMeasurements,
            onCheckedChange = onMeasurementsChange,
            subtitle = if (state.supportsMeasurements) "GnssClock + GnssMeasurement 逐条记录" else "本机未探测到原始观测能力",
            enabled = !running,
            icon = LabIcon.Waveform,
        )
        LabSwitchRow(
            title = "NMEA 原始语句",
            checked = includeNmea,
            onCheckedChange = onNmeaChange,
            subtitle = "厂商开放 NMEA 时记录原始语句",
            enabled = !running,
            icon = LabIcon.Chip,
        )
    }

    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "最近更新观测摘要",
        subtitle = "窗口 = 上次界面刷新（约 0.5 s）",
        icon = LabIcon.Spark,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("窗口观测", window.records.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile("ADR 有效", window.adrValid.toString(), "条", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("伪距有效", window.pseudorangeValid.toString(), "条", modifier = Modifier.weight(1f))
            MetricTile(
                label = "最高 C/N0",
                value = if (window.maxCn0.isFinite()) Fmt.number(window.maxCn0, 1) else "--",
                unit = "dB-Hz",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.xs))
        val windowNote = if (window.records == 0) {
            "窗口内没有观测回调；持续无数据时请到室外确认天空视野。"
        } else {
            val lastLabel = (if (window.lastConstellation.isNotEmpty()) window.lastConstellation + " " else "") +
                window.lastSvid
            "最近记录：" + lastLabel + " · 仅统计真实回调"
        }
        Text(
            windowNote,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "最近 GnssClock",
        subtitle = "原始字段 · 未经换算",
        icon = LabIcon.Clock,
    ) {
        if (clock == null) {
            Text(
                "尚未收到 GnssClock：设备可能不支持原始观测，或仍在等待首次回调。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            KeyValueRow("time_nanos", clock.timeNanos.toString())
            KeyValueRow("full_bias_nanos", clock.fullBiasNanos.toString())
            KeyValueRow("bias_nanos", if (clock.hasBiasNanos) Fmt.number(clock.biasNanos, 3) else "--")
            KeyValueRow("leap_second", if (clock.hasLeapSecond) clock.leapSecond.toString() else "--")
            KeyValueRow(
                "time_uncertainty_nanos",
                if (clock.hasTimeUncertaintyNanos) Fmt.number(clock.timeUncertaintyNanos, 1) else "--",
            )
            KeyValueRow("硬件时钟不连续计数", clock.hardwareClockDiscontinuityCount.toString())
            KeyValueRow(
                "reference_carrier_frequency_hz",
                if (clock.hasReferenceCarrierFrequencyHz) Fmt.number(clock.referenceCarrierFrequencyHz, 1) else "--",
            )
        }
    }
    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "观测有效性判据",
        subtitle = "伪距 / ADR / 状态位",
        icon = LabIcon.Shield,
    ) {
        ObservationCriteriaContent()
    }
}

// =================================================================================================
// Tab 5：能力（能力审计 / 时间基准 / 判据）
// =================================================================================================

@Composable
private fun GnssCapabilityTab(state: GnssRepository.LiveState, audit: GnssAuditReport?) {
    SectionHeader(
        title = "GNSS 能力",
        subtitle = "运行时探测 · 只读",
        icon = LabIcon.Shield,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        if (audit == null) {
            LoadingState("读取 GNSS 能力…")
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "Provider",
                    value = when {
                        audit.gpsProviderPresent && audit.gpsProviderEnabled -> "就绪"
                        audit.gpsProviderPresent -> "关闭"
                        else -> "缺失"
                    },
                    tone = when {
                        audit.gpsProviderPresent && audit.gpsProviderEnabled -> LabTone.Ok
                        audit.gpsProviderPresent -> LabTone.Warn
                        else -> LabTone.Bad
                    },
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "原始观测",
                    value = if (audit.supportsMeasurements) "支持" else "未验证",
                    tone = if (audit.supportsMeasurements) LabTone.Ok else LabTone.Neutral,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "天线信息",
                    value = if (audit.supportsAntennaInfo) audit.antennaInfoCount.toString() + " 条" else "未提供",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "硬件年份",
                    value = audit.yearOfHardware ?: "未报告",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = "NMEA " + (if (audit.nmeaSupported) "可用" else "不可用") +
                    " · 能力位图 0x" + audit.gnssCapabilityBits.toString(16),
                detail = buildString {
                    append("minDistance 注册探测：")
                    append(
                        when (audit.minDistanceSupported) {
                            null -> "未验证"
                            true -> "系统接受"
                            false -> "失败"
                        },
                    )
                    append("\nProvider 精度属性：")
                    append(
                        when (audit.accuracySupported) {
                            null -> "未验证"
                            true -> "FINE"
                            false -> "COARSE"
                        },
                    )
                    append("\nNetwork / Passive：")
                    append(if (audit.networkProviderPresent) "有" else "无")
                    append(" / ")
                    append(if (audit.passiveProviderPresent) "有" else "无")
                    append("\n导航电文：").append(if (audit.supportsNavigationMessages) "支持" else "不支持 / 未验证")
                    append("\n完整字段见下方「完整能力审计」。")
                },
                detailTitle = "能力探测明细",
                tone = LabTone.Info,
                icon = LabIcon.Shield,
            )
        }
    }

    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "时间基准与同步诊断",
        subtitle = "时钟域对照 · 不重写原始戳",
        icon = LabIcon.Clock,
    ) {
        GnssTimebaseContent(state)
    }
    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "完整能力审计",
        subtitle = "Provider / 天线 / 位图 / 审计说明",
        icon = LabIcon.Shield,
    ) {
        CapabilityAuditContent(audit)
    }
    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "观测判据与字段说明",
        subtitle = "伪距 / ADR / 状态位 / 能力位图",
        icon = LabIcon.Info,
    ) {
        ObservationCriteriaContent()
    }
}

@Composable
private fun GnssTimebaseContent(state: GnssRepository.LiveState) {
    val location = state.lastLocation
    val clock = state.lastClock
    KeyValueRow("CLOCK_BOOTTIME", "定位/回调时间戳域 · 含休眠单调", mono = false)
    KeyValueRow("GNSS_TIME", "接收机硬件时钟 · 需 fullBiasNanos 换算", mono = false)
    KeyValueRow("UTC", "民用时间 · 可被系统校时跳变", mono = false)
    Spacer(Modifier.height(Space.m))
    GlassDivider()
    Spacer(Modifier.height(Space.xs))
    KeyValueRow("定位时间戳", location?.let { it.timestampNanos.toString() + " ns" } ?: "--")
    KeyValueRow("接收时刻", location?.let { it.receiveNanos.toString() + " ns" } ?: "--")
    KeyValueRow("会话内经过", Fmt.millisNanos(location?.sessionElapsedNanos))
    KeyValueRow("UTC（系统上报）", location?.let { Fmt.localTime(it.utcTimeMillis) } ?: "--")
    KeyValueRow("UTC ISO", location?.let { Fmt.utcIsoTime(it.utcTimeMillis) } ?: "--")
    KeyValueRow("GNSS_TIME (timeNanos)", clock?.let { it.timeNanos.toString() + " ns" } ?: "--")
    KeyValueRow("距上次定位", state.fixAgeSeconds?.let { Fmt.number(it, 1) + " s" } ?: "--")
    Spacer(Modifier.height(Space.m))
    Text(
        "GNSS→BOOTTIME 同步诊断",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(Modifier.height(Space.xs))
    KeyValueRow("诊断模型", "TimebaseMath.gnssToBoottimeOffsetNanos()", mono = false)
    val diagnostics = state.clockDiagnostics
    if (diagnostics == null) {
        Text(
            "尚未收到 GnssClock：暂无同步诊断。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        KeyValueRow("诊断原文", diagnostics, mono = false, valueMaxLines = 4)
        Spacer(Modifier.height(Space.xs))
        Text(
            "该偏移同时包含纪元固定差与 GNSS 回调延迟，只用于同步诊断，未用于改写原始时间戳。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// =================================================================================================
// 技术细节
// =================================================================================================

@Composable
private fun CapabilityAuditContent(audit: GnssAuditReport?) {
    if (audit == null) {
        LoadingState("读取 GNSS 能力…")
        return
    }
    KeyValueRow("LocationManager", if (audit.locationManagerPresent) "存在" else "不存在")
    KeyValueRow(
        "GPS Provider",
        when {
            audit.gpsProviderPresent && audit.gpsProviderEnabled -> "存在且开启"
            audit.gpsProviderPresent -> "存在但关闭"
            else -> "不存在"
        },
    )
    KeyValueRow(
        "Network / Passive",
        (if (audit.networkProviderPresent) "有" else "无") + " / " +
            (if (audit.passiveProviderPresent) "有" else "无"),
    )
    KeyValueRow("原始观测 measurements", if (audit.supportsMeasurements) "支持" else "不支持/未验证")
    KeyValueRow("导航电文", if (audit.supportsNavigationMessages) "支持" else "不支持/未验证")
    KeyValueRow(
        "天线信息",
        if (audit.supportsAntennaInfo) audit.antennaInfoCount.toString() + " 条" else "未提供",
    )
    KeyValueRow("GNSS 硬件年份", audit.yearOfHardware ?: "未报告")
    KeyValueRow("NMEA addNmeaListener", if (audit.nmeaSupported) "可用" else "不可用")
    KeyValueRow(
        "minDistance 注册探测",
        when (audit.minDistanceSupported) {
            null -> "未验证"
            true -> "系统接受"
            false -> "失败"
        },
    )
    KeyValueRow(
        "Provider 精度属性",
        when (audit.accuracySupported) {
            null -> "未验证"
            true -> "FINE"
            false -> "COARSE"
        },
    )
    KeyValueRow("能力位图", "0x" + audit.gnssCapabilityBits.toString(16))
    val capabilities = audit.gnssCapabilities
    if (capabilities.isNotEmpty()) {
        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))
        capabilities.take(30).forEach { line ->
            Text(
                text = line,
                style = LabType.monoMicro,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (capabilities.size > 30) {
            Text(
                "… 其余 " + (capabilities.size - 30) + " 项见 device_capabilities.json",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val notes = audit.notes
    if (notes.isNotEmpty()) {
        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))
        notes.take(10).forEach { note ->
            Text(
                text = "· " + note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ObservationCriteriaContent() {
    val entries = listOf(
        "伪距" to "pr = ((t_rx − t_tx) mod 回绕周期) × c；t_rx = timeNanos + timeOffset − (fullBias + bias)。",
        "回绕周期" to "GPS / Galileo / BDS / QZSS / IRNSS / SBAS 取 1 周，GLONASS 取 1 天（TOD）。",
        "GLONASS 单位" to "HAL 存在 ns 与 1 ms 两种实现，按 30–300 ms 物理传播窗口判定，绝不假设。",
        "有效性门槛" to "仅当 TOW/TOD 已知且解码、比特/子帧同步、fullBiasNanos 可用时输出伪距，否则 NaN 并写明原因。",
        "ADR" to "仅 ADR_STATE_VALID 且无 RESET / CYCLE_SLIP 时有效；AOSP 无 ADR 级 MULTIPATH 位，多路径取自独立字段。",
        "未施加改正" to "未做卫星钟差 / 电离层 / 对流层 / 地球自转改正，输出为原始几何伪距候选。",
        "状态位推断" to "GnssMeasurement 无每测量星历/历书位，对应列恒为 false；TOW_KNOWN_FROM_FULL_BIAS / TOW_SYNC 为等价推断。",
        "能力位图" to "Android 未公开 HAL 原始位掩码，gnss_capability_bits 是 App 按公开 has*() 映射的自定义位图。",
    )
    entries.forEach { entry ->
        Text(
            text = entry.first,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Spacer(Modifier.height(Space.xxs))
        Text(
            entry.second,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.s))
    }
}

// =================================================================================================
// 数据格式与窗口统计
// =================================================================================================

/** 格式化派生值的小工具（无副作用、可安全在重组中调用）。 */
private fun timeShort(utcMillis: Long): String = Fmt.localTime(utcMillis).substringAfter(" ").take(8)

private fun horizontalAccuracyText(location: GnssLocationRecord?): String =
    if (location != null && location.hasHorizontalAccuracy) Fmt.number(location.horizontalAccuracyM, 2) else "--"

/** Hero 环内数值：大精度用 0 位小数，避免把环心挤爆。 */
private fun horizontalAccuracyShort(location: GnssLocationRecord?): String = when {
    location == null || !location.hasHorizontalAccuracy || !location.horizontalAccuracyM.isFinite() -> "--"
    location.horizontalAccuracyM >= 100.0 -> Fmt.number(location.horizontalAccuracyM, 0)
    else -> Fmt.number(location.horizontalAccuracyM, 2)
}

private fun accuracyTone(hasAccuracy: Boolean, meters: Double): LabTone = when {
    !hasAccuracy || !meters.isFinite() -> LabTone.Neutral
    meters <= 5.0 -> LabTone.Ok
    meters <= 20.0 -> LabTone.Warn
    else -> LabTone.Bad
}

private fun ttffText(location: GnssLocationRecord?, state: GnssRepository.LiveState): String {
    val millis = location?.ttffMillis ?: state.lastTtffMillis
    return if (millis != null) Fmt.number(millis / 1000.0, 1) else "--"
}

private fun visibleSatelliteCount(state: GnssRepository.LiveState, location: GnssLocationRecord?): Int = when {
    location != null && location.satelliteCount >= 0 -> location.satelliteCount
    state.sky != null -> state.sky.satelliteCount
    else -> -1
}

private fun usedSatelliteCount(state: GnssRepository.LiveState, location: GnssLocationRecord?): Int = when {
    location != null && location.satellitesUsedInFix >= 0 -> location.satellitesUsedInFix
    state.sky != null -> state.sky.usedInFixCount
    else -> -1
}

private fun statusDetailText(location: GnssLocationRecord, state: GnssRepository.LiveState): String = buildString {
    append("椭球高：")
    append(if (location.hasAltitude) Fmt.number(location.altitudeEllipsoidM, 2) + " m" else "--")
    append("\nMSL 高：").append(location.mslAltitudeM?.let { Fmt.number(it, 2) + " m" } ?: "--")
    append("\n速度：").append(if (location.hasSpeed) Fmt.number(location.speedMps, 2) + " m/s" else "--")
    append("\n方向：").append(if (location.hasBearing) Fmt.number(location.bearingDeg, 0) + "°" else "--")
    append("\nTTFF：").append(ttffText(location, state)).append(" s")
    append("\nProvider：").append(location.provider)
    append("\nGPS/UTC 时间：").append(Fmt.localTime(location.utcTimeMillis))
    append("\nUTC ISO：").append(Fmt.utcIsoTime(location.utcTimeMillis))
    append("\n定位时间戳：").append(location.timestampNanos).append(" ns")
    append("\n时间戳时钟域：CLOCK_BOOTTIME（elapsedRealtimeNanos）")
    append("\n模拟位置：").append(if (location.isMock) "是（模拟 Provider）" else "否")
    append("\n最近更新距今：").append(state.fixAgeSeconds?.let { Fmt.number(it, 1) + " s" } ?: "--")
    if (state.startWarnings.isNotEmpty()) {
        append("\n\n启动提示：")
        state.startWarnings.forEach { append("\n· ").append(it) }
    }
}

/** 单次界面刷新窗口内的观测统计，用于"最近更新观测摘要"。 */
private data class MeasurementWindow(
    val records: Int = 0,
    val adrValid: Int = 0,
    val pseudorangeValid: Int = 0,
    val maxCn0: Double = Double.NaN,
    val lastSvid: Int = -1,
    val lastConstellation: String = "",
)

/**
 * 观测累加器：GNSS 回调线程写入、UI 轮询线程 [drain] 读取并清零。
 * 只统计真实回调，绝不填充默认值。
 */
private class MeasurementWindowAggregator {
    private val lock = Any()
    private var records = 0
    private var adrValid = 0
    private var pseudorangeValid = 0
    private var maxCn0 = Double.NaN
    private var lastSvid = -1
    private var lastConstellation = ""

    fun add(record: GnssMeasurementRecord) {
        synchronized(lock) {
            records++
            if (record.hasAccumulatedDeltaRangeMeters) adrValid++
            if (record.pseudorangeValid) pseudorangeValid++
            val cn0 = record.cn0DbHz
            if (cn0.isFinite() && (maxCn0.isNaN() || cn0 > maxCn0)) maxCn0 = cn0
            lastSvid = record.svid
            lastConstellation = record.constellationName
        }
    }

    fun drain(): MeasurementWindow = synchronized(lock) {
        val snapshot = MeasurementWindow(
            records = records,
            adrValid = adrValid,
            pseudorangeValid = pseudorangeValid,
            maxCn0 = maxCn0,
            lastSvid = lastSvid,
            lastConstellation = lastConstellation,
        )
        records = 0
        adrValid = 0
        pseudorangeValid = 0
        maxCn0 = Double.NaN
        lastSvid = -1
        lastConstellation = ""
        snapshot
    }
}
