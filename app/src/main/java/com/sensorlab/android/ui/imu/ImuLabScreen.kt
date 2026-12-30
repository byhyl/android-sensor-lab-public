@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.sensorlab.android.ui.imu

import android.hardware.SensorManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.viz.ChartSeries
import com.sensorlab.android.sensor.imu.AttitudeIntegrator
import com.sensorlab.android.sensor.imu.AttitudeMath
import com.sensorlab.android.sensor.imu.ImuLabController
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
import com.sensorlab.android.ui.components.LabLineChart
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.MetricTile
import com.sensorlab.android.ui.components.MiniSparkline
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val CHART_POINTS = 240
private const val TAB_LIVE = 0
private const val TAB_WAVE = 1
private const val TAB_ATTITUDE = 2
private const val TAB_ATTITUDE_3D = 3
private const val TAB_DETAILS = 4

/**
 * IMU Lab —— 实时惯性传感器工作台（UI V2 "Aurora"）。
 *
 * 信息结构：HeroPanel（状态 + 三个 Hz/通道大数字 + 开始/停止 + 配置入口）→ 胶囊页签
 * （实时 / 波形 / 姿态 / 3D 姿态 / 通道详情）。通道与采样率、高频权限说明全部收进「配置」BottomSheet；
 * 精度 / bias / 时间戳等长文本默认不可见，点击行内 InfoLine 后弹出详情。
 *
 * 采集逻辑完全在 [ImuLabController] 中：传感器回调只写环形缓冲，本界面 50 ms 轮询一次不可变
 * 快照，波形每 100 ms 刷新（即每两次轮询取一次降采样序列），不会因为 UI 提高回调频率。
 */
@Composable
fun ImuLabScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val controller = remember(appContext) { ImuLabController(appContext) }

    var loading by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var available by remember { mutableStateOf<List<ImuLabController.ChannelState>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 100 = 固定频率；-1 = 设备声明最高；0 = minDelay 最快（samplingPeriodUs = 0）
    var rateChoice by remember { mutableIntStateOf(100) }
    var live by remember {
        mutableStateOf(ImuLabController.LiveState(false, 0, null, emptyList(), null, null))
    }
    var charts by remember { mutableStateOf<Map<String, List<ChartSeries>>>(emptyMap()) }
    var chartKey by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableIntStateOf(TAB_LIVE) }
    var initError by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var vendorSensors by remember { mutableStateOf<List<ImuLabController.VendorSensorInfo>>(emptyList()) }
    var probeResults by remember {
        mutableStateOf<Map<Int, ImuLabController.VendorProbeResult>>(emptyMap())
    }
    var probingType by remember { mutableStateOf<Int?>(null) }
    var vendorNote by remember { mutableStateOf<String?>(null) }
    // 「配置」BottomSheet：通道选择 / 请求频率 / 高频权限提示。
    var configOpen by remember { mutableStateOf(false) }
    // 3D 姿态页签的陀螺积分运行态：与 50 ms 轮询循环解耦，状态由 Attitude3DRuntime 统一维护。
    val attitudeRuntime = remember { Attitude3DRuntime() }

    // 通道枚举：只在进入页面 / 手动刷新时执行，不在轮询里重复做。
    LaunchedEffect(refreshKey) {
        loading = true
        initError = null
        try {
            val list = withContext(Dispatchers.IO) { controller.refreshChannels() }
            val vendors = withContext(Dispatchers.IO) { controller.vendorCustomSensors() }
            available = list
            vendorSensors = vendors
            val stillAvailable = list.filter { it.available }.map { it.channelKey }.toSet()
            val kept = selected intersect stillAvailable
            selected = when {
                kept.isNotEmpty() -> kept
                else -> defaultImuSelection(list)
            }
        } catch (t: Throwable) {
            initError = "IMU 通道枚举失败：${t.javaClass.simpleName}: ${t.message}"
        } finally {
            loading = false
        }
    }

    // 50 ms 快照轮询；波形每 100 ms（每 2 次）更新一次降采样序列。
    // 同一循环按传感器速率消费 3D 姿态积分用的陀螺样本（回调线程只入队，主线程在这里积分）。
    LaunchedEffect(Unit) {
        var tick = 0
        while (true) {
            try {
                val snapshot = controller.snapshot()
                live = snapshot
                val gyroSamples = controller.drainAttitudeGyroSamples()
                attitudeRuntime.observe(snapshot, gyroSamples, SystemClock.elapsedRealtimeNanos())
                if (tick % 2 == 0) {
                    val next = LinkedHashMap<String, List<ChartSeries>>()
                    for (channel in snapshot.channels) {
                        if (channel.sampleCount <= 0L) continue
                        val series = controller.chartSeries(channel.channelKey, CHART_POINTS)
                        if (series.any { it.values.isNotEmpty() }) next[channel.channelKey] = series
                    }
                    charts = next
                }
            } catch (t: Throwable) {
                // 保留上一帧快照：轮询循环不能把界面打崩。
            }
            tick++
            delay(50)
        }
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { controller.stop() } }
    }

    val availableList = available.filter { it.available }
    val selectedChannels = availableList.filter { it.channelKey in selected }
    val maxDeclared = selectedChannels.mapNotNull { it.declaredMaxRateHz }.maxOrNull()
    val deviceMaxRate = maxDeclared?.roundToInt()?.coerceAtLeast(1)
    val effectiveRate = when (rateChoice) {
        -1 -> deviceMaxRate ?: 415
        0 -> 0
        else -> rateChoice
    }
    val rateLabel = when (rateChoice) {
        0 -> "最快"
        -1 -> deviceMaxRate?.toString() ?: "--"
        else -> rateChoice.toString()
    }
    val declaredLabel = maxDeclared?.let { Fmt.number(it, 0) } ?: "--"
    val observedCandidate = live.channels
        .filter { it.channelKey in selected && it.sampleCount >= 3L }
        .mapNotNull { state -> state.observedRateHz.takeIf { it > 0.0 } }
        .maxOrNull()
    // Hero 三列大数字的列宽有限：整数值即可，避免单位 Hz 被挤掉（通道卡片 / 详情里保留两位小数）。
    val observedLabel = observedCandidate?.let { Fmt.number(it, 0) } ?: "--"
    val highRateSubject = if (effectiveRate > 0) effectiveRate else (deviceMaxRate ?: 0)
    val highRateGranted = Permissions.hasHighSamplingRate(appContext)
    val rateNote = if (highRateSubject > 0) Permissions.highRateNote(appContext, highRateSubject) else null
    val highRateInfo: Pair<String, String>? = if (highRateSubject > Permissions.HIGH_RATE_THRESHOLD_HZ) {
        (if (highRateGranted) "高频采样权限可用" else "高频采样权限未授予") to
            (rateNote ?: "请求频率高于 ${Permissions.HIGH_RATE_THRESHOLD_HZ} Hz，实际以滑动窗口实测为准。")
    } else {
        null
    }
    val highRateWarn = if (
        highRateSubject > Permissions.HIGH_RATE_THRESHOLD_HZ &&
        !highRateGranted
    ) {
        Permissions.highRateNote(appContext, highRateSubject)
    } else {
        null
    }

    fun toggleRun() {
        if (live.running) {
            controller.stop()
            return
        }
        actionError = null
        val error = try {
            controller.start(selected.toList(), effectiveRate)
        } catch (t: Throwable) {
            "启动异常：${t.javaClass.simpleName}: ${t.message}"
        }
        if (error != null) actionError = error
    }

    fun probe(sensor: ImuLabController.VendorSensorInfo) {
        vendorNote = null
        probingType = sensor.sensorType
        val accepted = controller.probeVendorSensor(sensor.sensorType, 1500L) { result ->
            probeResults = probeResults + (sensor.sensorType to result)
            probingType = null
        }
        if (!accepted) {
            probingType = null
            vendorNote = "探测未开始：传感器不存在或注册调用失败。"
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.gutter, vertical = Space.m),
    ) {
        ImuHero(
            live = live,
            selectedCount = selectedChannels.size,
            availableCount = availableList.size,
            rateLabel = rateLabel,
            declaredLabel = declaredLabel,
            observedLabel = observedLabel,
            observedAvailable = observedCandidate != null,
            canStart = selected.isNotEmpty() && !loading,
            onRefresh = { refreshKey++ },
            onOpenConfig = { configOpen = true },
            onToggleRun = { toggleRun() },
        )

        initError?.let {
            Spacer(Modifier.height(Space.m))
            ErrorState(it, onRetry = { refreshKey++ })
        }
        actionError?.let {
            Spacer(Modifier.height(Space.m))
            ErrorState(it)
        }
        live.errorMessage?.let {
            Spacer(Modifier.height(Space.m))
            ErrorState(it)
        }
        highRateInfo?.let { (text, detail) ->
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = text,
                detail = detail,
                detailTitle = "高频采样权限",
                tone = if (highRateWarn != null) LabTone.Warn else LabTone.Info,
                icon = if (highRateWarn != null) LabIcon.Warning else LabIcon.Shield,
            )
        }

        when {
            loading -> {
                Spacer(Modifier.height(Space.section))
                LoadingState("正在枚举 IMU 传感器…")
            }
            availableList.isEmpty() -> {
                Spacer(Modifier.height(Space.section))
                GlassPanel {
                    EmptyState(
                        title = "本机无可用 IMU 传感器",
                        message = "标准 IMU 通道均未枚举到；本 App 不使用模拟数据。可尝试重新枚举或查看「硬件审计」。",
                        icon = LabIcon.Warning,
                        actionLabel = "重新枚举",
                        onAction = { refreshKey++ },
                    )
                }
            }
            else -> {
                Spacer(Modifier.height(Space.section))
                // 360dp 宽度下 5 个等宽胶囊：标签统一 2 字，完整名称由各页 SectionHeader 给出。
                SegmentedControl(
                    options = listOf("实时", "波形", "姿态", "3D", "通道"),
                    selectedIndex = tab,
                    onSelect = { tab = it },
                )
                Spacer(Modifier.height(Space.l))
                if (tab == TAB_LIVE || tab == TAB_WAVE) {
                    val linearAvailable = available.any { it.available && it.channelKey == "linear_accel" }
                    InfoLine(
                        text = if (linearAvailable) "静止运动看「线性加速度」" else "本机未提供线性加速度",
                        detail = "原始加速度包含重力。手机平放时，Z 轴通常接近 ±9.8 m/s²，正负取决于朝向。" +
                            if (linearAvailable) "线性加速度由系统去除重力，静止时应接近 0。" else
                                "当前只展示可用的真实传感器数据。",
                    )
                    Spacer(Modifier.height(Space.m))
                }
                when (tab) {
                    TAB_WAVE -> ImuWaveformTab(
                        charts = charts,
                        live = live,
                        chartKey = chartKey,
                        onChartKey = { chartKey = it },
                    )
                    TAB_ATTITUDE -> ImuAttitudeTab(live = live)
                    TAB_ATTITUDE_3D -> ImuAttitude3DTab(live = live, runtime = attitudeRuntime)
                    TAB_DETAILS -> ImuDetailsTab(
                        available = available,
                        live = live,
                        vendorSensors = vendorSensors,
                        probeResults = probeResults,
                        probingType = probingType,
                        vendorNote = vendorNote,
                        onProbe = { probe(it) },
                    )
                    else -> ImuLiveTab(channels = selectedChannels, live = live, charts = charts)
                }
            }
        }

        Spacer(Modifier.height(Space.xxl))
    }

    if (configOpen && available.isNotEmpty()) {
        ImuConfigSheet(
            available = available,
            selected = selected,
            rateChoice = rateChoice,
            running = live.running,
            maxDeclaredHz = maxDeclared,
            effectiveRate = effectiveRate,
            rateNote = rateNote,
            highRateGranted = highRateGranted,
            highRateSubject = highRateSubject,
            onToggleChannel = { key ->
                selected = if (key in selected) selected - key else selected + key
            },
            onSelectAll = { selected = availableList.map { it.channelKey }.toSet() },
            onClearAll = { selected = emptySet() },
            onSelectRate = { rateChoice = it },
            onDismiss = { configOpen = false },
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Hero
// ---------------------------------------------------------------------------------------------

@Composable
private fun ImuHero(
    live: ImuLabController.LiveState,
    selectedCount: Int,
    availableCount: Int,
    rateLabel: String,
    declaredLabel: String,
    observedLabel: String,
    observedAvailable: Boolean,
    canStart: Boolean,
    onRefresh: () -> Unit,
    onOpenConfig: () -> Unit,
    onToggleRun: () -> Unit,
) {
    val running = live.running
    HeroPanel(
        eyebrow = "IMU LAB",
        title = if (running) "正在采集惯性数据" else "惯性传感器实验台",
        subtitle = if (running) {
            "已注册 ${live.registeredChannelCount} 路 · 实测 ${observedLabel} Hz"
        } else {
            "已选 ${selectedCount} 路 · 请求 ${rateLabel} Hz"
        },
        status = {
            StatusPill(
                text = if (running) "采集中" else "待命",
                tone = if (running) LabTone.Ok else LabTone.Neutral,
                pulsing = running,
                compact = true,
            )
        },
        actions = {
            PillAction(
                text = if (running) "停止采集" else "开始采集",
                onClick = onToggleRun,
                icon = if (running) LabIcon.Stop else LabIcon.Play,
                enabled = running || canStart,
                modifier = Modifier.weight(1f),
            )
            PillAction("配置", onOpenConfig, primary = false, icon = LabIcon.Sliders)
            IconButtonLab(
                icon = LabIcon.Refresh,
                contentDescription = "刷新 IMU 通道",
                onClick = onRefresh,
                size = Sizes.touch,
            )
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            DisplayStat(
                label = "实测频率",
                value = observedLabel,
                unit = "Hz",
                tone = if (observedAvailable) LabTone.Ok else LabTone.Neutral,
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "请求频率",
                value = rateLabel,
                unit = "Hz",
                tone = LabTone.Accent,
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "声明上限",
                value = declaredLabel,
                unit = "Hz",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 采集配置 BottomSheet（通道 / 频率 / 高频权限）
// ---------------------------------------------------------------------------------------------

@Composable
private fun ImuConfigSheet(
    available: List<ImuLabController.ChannelState>,
    selected: Set<String>,
    rateChoice: Int,
    running: Boolean,
    maxDeclaredHz: Double?,
    effectiveRate: Int,
    rateNote: String?,
    highRateGranted: Boolean,
    highRateSubject: Int,
    onToggleChannel: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    onSelectRate: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.xl, vertical = Space.l),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "采集配置",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                PillChip("完成", selected = true, onClick = onDismiss)
            }
            Spacer(Modifier.height(Space.l))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "通道",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "${(selected.size)} / ${available.count { it.available }}",
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(Space.s))
                PillChip("全选", enabled = !running, onClick = onSelectAll)
                Spacer(Modifier.width(Space.xs))
                PillChip("清空", enabled = !running, onClick = onClearAll)
            }
            Spacer(Modifier.height(Space.s))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                available.forEach { channel ->
                    PillChip(
                        text = channel.labelZh,
                        selected = channel.channelKey in selected,
                        enabled = !running && channel.available,
                        onClick = { onToggleChannel(channel.channelKey) },
                        trailingText = channel.declaredMaxRateHz?.let { "${Fmt.number(it, 0)}Hz" }
                            ?: if (channel.available) null else "不可用",
                    )
                }
            }
            val missing = available.filterNot { it.available }
            if (missing.isNotEmpty()) {
                Spacer(Modifier.height(Space.xs))
                Text(
                    "不可用：${missing.joinToString("、") { it.labelZh }}（不提供模拟数据）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(Space.l))
            GlassDivider()
            Spacer(Modifier.height(Space.l))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "请求采样率",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (maxDeclaredHz != null) "设备上限 ${Fmt.number(maxDeclaredHz, 1)} Hz" else "未选可用通道",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(Space.s))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                listOf(10, 25, 50, 100, 200, 415).forEach { rate ->
                    PillChip(
                        "${rate}Hz",
                        selected = rateChoice == rate,
                        enabled = !running,
                        onClick = { onSelectRate(rate) },
                    )
                }
                if (maxDeclaredHz != null) {
                    PillChip(
                        "设备最高",
                        selected = rateChoice == -1,
                        enabled = !running,
                        onClick = { onSelectRate(-1) },
                    )
                }
                PillChip(
                    "minDelay 最快",
                    selected = rateChoice == 0,
                    enabled = !running,
                    onClick = { onSelectRate(0) },
                )
            }
            Spacer(Modifier.height(Space.s))
            Text(
                when {
                    effectiveRate > 0 -> "请求 ${effectiveRate} Hz（samplingPeriodUs=${(1_000_000.0 / effectiveRate).roundToInt()}），实际以滑动窗口实测为准。"
                    else -> "samplingPeriodUs = 0：框架按传感器 minDelay 采样，实测频率以滑动窗口为准。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (highRateSubject > 0) {
                Spacer(Modifier.height(Space.s))
                Text(
                    (if (highRateGranted) "高频采样权限可用。" else "高频采样权限未授予。") +
                        (rateNote ?: "API 31+ 超过 ${Permissions.HIGH_RATE_THRESHOLD_HZ} Hz 会被系统限幅。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (highRateGranted) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                )
            }
            if (running) {
                Spacer(Modifier.height(Space.xs))
                Text(
                    "采集进行中：通道与采样率已锁定，停止后可修改。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 子视图：实时
// ---------------------------------------------------------------------------------------------

@Composable
private fun ImuLiveTab(
    channels: List<ImuLabController.ChannelState>,
    live: ImuLabController.LiveState,
    charts: Map<String, List<ChartSeries>>,
) {
    val liveByKey = live.channels.associateBy { it.channelKey }
    val resolved = channels.map { channel -> liveByKey[channel.channelKey] ?: channel }
    val hasAnyData = resolved.any { it.lastValues.isNotEmpty() || it.sampleCount > 0L }
    SectionHeader(
        title = "实时读数",
        subtitle = when {
            live.running -> "三轴读数 + 迷你趋势"
            hasAnyData -> "已停止 · 保留最后读数"
            else -> "等待采集 · 三轴读数"
        },
        icon = LabIcon.Eye,
    )
    Spacer(Modifier.height(Space.s))
    if (channels.isEmpty()) {
        GlassPanel {
            EmptyState(
                title = "尚未选择通道",
                message = "点开右上角「配置」选择至少一个可用通道后再开始采集。",
                icon = LabIcon.Sliders,
            )
        }
        return
    }
    if (!hasAnyData) {
        // 未采集：一张卡内每通道一行紧凑占位，避免出现 X/Y/Z 空方块与空趋势（看起来像加载失败）。
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LabIcon(
                    LabIcon.Waveform,
                    tint = MaterialTheme.colorScheme.primary,
                    size = 16.dp,
                    strokeWidth = 1.7.dp,
                )
                Spacer(Modifier.width(Space.s))
                Column(Modifier.weight(1f)) {
                    Text(
                        "等待采集",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "点上方「开始采集」后显示三轴读数与迷你趋势",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(Space.m))
            GlassDivider()
            resolved.forEach { state ->
                Spacer(Modifier.height(Space.s))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LabIcon(
                        channelIcon(state.channelKey),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        size = 14.dp,
                        strokeWidth = 1.6.dp,
                    )
                    Spacer(Modifier.width(Space.s))
                    Text(
                        state.labelZh,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "等待样本",
                        style = LabType.monoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
        resolved.forEach { state ->
            ImuChannelCard(
                state = state,
                series = charts[state.channelKey],
                running = live.running,
            )
        }
    }
}

@Composable
private fun ImuChannelCard(
    state: ImuLabController.ChannelState,
    series: List<ChartSeries>?,
    running: Boolean,
) {
    val values = state.lastValues
    val labels = state.valueLabels
    val isQuaternion = state.unit == "unit_quaternion"
    val decimals = if (isQuaternion) 4 else 3
    val rateText = when {
        state.sampleCount >= 3L -> Fmt.hz(state.observedRateHz)
        state.sampleCount > 0L -> "样本不足"
        else -> "等待样本"
    }
    if (values.isEmpty()) {
        // 采集中但该通道尚无样本：一行紧凑占位，不画空 tile / 空趋势。
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LabIcon(
                    channelIcon(state.channelKey),
                    tint = MaterialTheme.colorScheme.primary,
                    size = 16.dp,
                    strokeWidth = 1.7.dp,
                )
                Spacer(Modifier.width(Space.s))
                Text(
                    state.labelZh,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "等待样本",
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        return
    }
    val detail = channelDetailText(state, isQuaternion)
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LabIcon(
                channelIcon(state.channelKey),
                tint = MaterialTheme.colorScheme.primary,
                size = 16.dp,
                strokeWidth = 1.7.dp,
            )
            Spacer(Modifier.width(Space.s))
            Text(
                state.labelZh,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.isUncalibrated) {
                TagChip("未校准", LabTone.Violet)
            } else if (state.isOnChange) {
                TagChip("事件", LabTone.Info)
            }
            Spacer(Modifier.width(Space.s))
            Text(
                rateText,
                style = LabType.monoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(Space.m))
        ImuValueGrid(labels = labels, values = values, decimals = decimals)
        if (running && !isQuaternion && values.size >= 3) {
            Spacer(Modifier.height(Space.m))
            ImuAxisSparks(series = series, labels = labels)
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "${accuracyLabel(state.lastAccuracy)} · ${imuUnitLabel(state.unit)}",
            detail = detail,
            detailTitle = "${state.labelZh} 通道详情",
            tone = accuracyTone(state.lastAccuracy),
            icon = LabIcon.Info,
        )
    }
}

@Composable
private fun ImuValueGrid(labels: List<String>, values: DoubleArray, decimals: Int) {
    // 2 列网格：360dp 屏上 3 列放不下 6 位小数（会被省略号截断）。三轴通道补一个实测模长 |v|，
    // 保证 x / y / z 三个分量都完整可读；四元数 4 个分量直接 2×2。
    val cells: List<Pair<String, String>> = when {
        values.isEmpty() -> (0 until 3).map { labels.getOrElse(it) { "v${it}" } to "--" }
        values.size >= 3 -> {
            val base = (0 until minOf(values.size, 4)).map { i ->
                labels.getOrElse(i) { "v${i}" } to Fmt.number(values[i], decimals)
            }
            if (values.size == 3) {
                val magnitude = sqrt(values[0] * values[0] + values[1] * values[1] + values[2] * values[2])
                base + ("|v|" to Fmt.number(magnitude, decimals))
            } else {
                base
            }
        }
        else -> (0 until values.size).map { i -> labels.getOrElse(i) { "v${i}" } to Fmt.number(values[i], decimals) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        cells.chunked(2).forEach { rowCells ->
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                rowCells.forEach { (label, value) ->
                    MetricTile(
                        label = label,
                        value = value,
                        unit = "",
                        modifier = Modifier.weight(1f),
                        emphasized = true,
                    )
                }
                if (rowCells.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ImuAxisSparks(series: List<ChartSeries>?, labels: List<String>) {
    val tones = listOf(LabTone.Ok, LabTone.Info, LabTone.Violet)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        for (i in 0 until 3) {
            val spark = series?.getOrNull(i)?.toSparkValues()
            Column(Modifier.weight(1f)) {
                Text(
                    labels.getOrElse(i) { "v${i}" }.uppercase(),
                    style = LabType.monoMicro,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(Modifier.height(2.dp))
                if (spark != null && spark.size > 1) {
                    MiniSparkline(
                        values = spark,
                        tone = tones[i],
                        modifier = Modifier.height(26.dp),
                        lineWidth = 1.4.dp,
                    )
                } else {
                    Spacer(Modifier.height(26.dp))
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 子视图：波形
// ---------------------------------------------------------------------------------------------

@Composable
private fun ImuWaveformTab(
    charts: Map<String, List<ChartSeries>>,
    live: ImuLabController.LiveState,
    chartKey: String?,
    onChartKey: (String) -> Unit,
) {
    SectionHeader(
        title = "波形",
        subtitle = "min/max 包络 · 100 ms 刷新",
        icon = LabIcon.Waveform,
    )
    Spacer(Modifier.height(Space.s))
    val keys = charts.keys.toList()
    if (keys.isEmpty()) {
        GlassPanel {
            EmptyState(
                title = "暂无波形数据",
                message = "开始采集后显示 x / y / z 三轴曲线；未收到样本时不绘制任何模拟波形。",
                icon = LabIcon.Waveform,
            )
        }
        return
    }
    val active = chartKey?.takeIf { charts.containsKey(it) } ?: keys.first()
    val channelLabels = keys.map { key -> live.channels.firstOrNull { it.channelKey == key }?.labelZh ?: key }
    val state = live.channels.firstOrNull { it.channelKey == active }
    val observed = state?.sampleCount?.let { count ->
        if (count >= 3L) Fmt.hz(state.observedRateHz) else "样本不足"
    } ?: "等待样本"
    GlassPanel {
        if (keys.size > 1) {
            SegmentedControl(
                options = channelLabels,
                selectedIndex = keys.indexOf(active).coerceAtLeast(0),
                onSelect = { index -> keys.getOrNull(index)?.let(onChartKey) },
                scrollable = true,
            )
            Spacer(Modifier.height(Space.m))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    state?.labelZh ?: active,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "${active} · 实测 ${observed} · 单位 ${imuUnitLabel(state?.unit ?: "")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StatusPill(
                text = if (live.running) "刷新中" else "已暂停",
                tone = if (live.running) LabTone.Ok else LabTone.Neutral,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.m))
        val palette = com.sensorlab.android.ui.theme.LocalLabColors.current
        androidx.compose.runtime.CompositionLocalProvider(
            com.sensorlab.android.ui.theme.LocalLabColors provides palette.copy(
                surfaceAlt = androidx.compose.ui.graphics.Color(0xFF101B31),
                axis = androidx.compose.ui.graphics.Color(0xFFB3C5DF),
                grid = androidx.compose.ui.graphics.Color(0xFF344460),
                chart = listOf(
                    androidx.compose.ui.graphics.Color(0xFF5CE4FA),
                    androidx.compose.ui.graphics.Color(0xFFBB9BFF),
                    androidx.compose.ui.graphics.Color(0xFF8EFFBE),
                ),
            ),
        ) {
            LabLineChart(
                series = charts[active] ?: emptyList(),
                labels = listOf("x", "y", "z"),
                unit = imuUnitLabel(state?.unit ?: ""),
                height = Sizes.chartHeightLarge,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 子视图：姿态
// ---------------------------------------------------------------------------------------------

@Composable
private fun ImuAttitudeTab(live: ImuLabController.LiveState) {
    SectionHeader(
        title = "姿态",
        subtitle = "旋转矢量 → 四元数 / ZYX 欧拉角",
        icon = LabIcon.Gauge,
    )
    Spacer(Modifier.height(Space.s))
    val attitude = live.attitude
    if (attitude == null) {
        GlassPanel {
            EmptyState(
                title = "暂无姿态数据",
                message = live.attitudeNote ?: "开始采集后自动注册旋转矢量姿态源；没有数据时不做任何姿态推算。",
                icon = LabIcon.Gauge,
            )
        }
        return
    }
    val gravity = remember(attitude.quaternion) { AttitudeMath.gravityDeviceFrame(attitude.quaternion) }
    val androidAzimuth = remember(attitude.quaternion) { AttitudeMath.androidAzimuthDeg(attitude.quaternion) }
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "欧拉角",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            StatusPill("源 ${attitude.sourceChannel}", tone = LabTone.Info, compact = true)
        }
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "方位 ψ",
                value = Fmt.number(attitude.euler.azimuthDeg, 2),
                unit = "°",
                modifier = Modifier.weight(1f),
                emphasized = true,
                tone = LabTone.Accent,
            )
            MetricTile(
                label = "俯仰 θ",
                value = Fmt.number(attitude.euler.pitchDeg, 2),
                unit = "°",
                modifier = Modifier.weight(1f),
                emphasized = true,
            )
            MetricTile(
                label = "横滚 φ",
                value = Fmt.number(attitude.euler.rollDeg, 2),
                unit = "°",
                modifier = Modifier.weight(1f),
                emphasized = true,
            )
        }
        Spacer(Modifier.height(Space.l))
        GlassDivider()
        Spacer(Modifier.height(Space.l))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "四元数",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            Text(
                "w / x / y / z",
                style = LabType.monoMicro,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("w", Fmt.number(attitude.quaternion.w, 5), "", modifier = Modifier.weight(1f), emphasized = true)
            MetricTile("x", Fmt.number(attitude.quaternion.x, 5), "", modifier = Modifier.weight(1f), emphasized = true)
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile("y", Fmt.number(attitude.quaternion.y, 5), "", modifier = Modifier.weight(1f), emphasized = true)
            MetricTile("z", Fmt.number(attitude.quaternion.z, 5), "", modifier = Modifier.weight(1f), emphasized = true)
        }
        Spacer(Modifier.height(Space.m))
        InfoLine(
            text = "罗盘 " +
                Fmt.number(AttitudeMath.compassHeadingDeg(attitude.euler), 1) + "° · Android azimuth " +
                (androidAzimuth?.let { Fmt.number(it, 1) + "°" } ?: "--"),
            detail = buildString {
                append("姿态精度 accuracy：")
                append(
                    attitude.accuracyRad?.let {
                        "${Fmt.number(it, 4)} rad ≈ ${Fmt.number(Math.toDegrees(it), 2)}°"
                    } ?: "平台未提供（仅 5 元旋转矢量带 heading accuracy）",
                )
                append("\n重力方向（设备系）：")
                append("${Fmt.number(gravity[0], 3)} / ${Fmt.number(gravity[1], 3)} / ${Fmt.number(gravity[2], 3)} m/s²")
                append("\n来源 / 时间戳：${attitude.sourceChannel} · ${attitude.timestampNanos} ns")
                append("\n\n罗盘方位 = -ψ 归一化；Android azimuth 由旋转矩阵 R 计算，命名/符号与 ψ 不同，两组数值并列但不混用。")
            },
            detailTitle = "姿态精度与来源",
            tone = LabTone.Info,
            icon = LabIcon.Gauge,
        )
    }
    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "坐标系与旋转顺序",
        subtitle = "设备系 + ENU · Z-Y-X 内旋 · 角度单位为度",
        icon = LabIcon.Layers,
    ) {
        Text(
            "设备系：X 右 / Y 上 / Z 指向屏幕外；ENU：X 东 / Y 北 / Z 天顶。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            "四元数 q 把设备系映射到 ENU；平放朝天且顶部朝北时 q=(1,0,0,0)。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            "欧拉角 R = Rz(ψ)Ry(θ)Rx(φ)，θ∈[-90°,90°]；±90° 附近为万向锁，ψ 逆时针为正。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 子视图：3D 姿态（自研 Canvas 透视投影 + 纯陀螺积分 + 漂移对比）
// ---------------------------------------------------------------------------------------------

/**
 * 3D 姿态页签的可变运行态。
 *
 * 传感器回调线程只把陀螺样本放入 [ImuLabController] 的队列；本类在 50 ms 轮询协程里消费样本、
 * 推进 [AttitudeIntegrator]，并维护漂移曲线与零偏校准状态。所有"漂移"数值都是参考姿态
 * （系统 rotation_vector）与纯陀螺积分姿态的实测夹角，绝不用理论值或模拟值填充。
 */
private class Attitude3DRuntime {

    companion object {
        /** 漂移曲线保留的点数（20 Hz 轮询下约 60 s）。 */
        const val DRIFT_CAPACITY = 1200
        /** 静止零偏校准采样时长。 */
        const val CALIBRATION_DURATION_MS = 1_500L
    }

    val integrator = AttitudeIntegrator()

    var state by mutableStateOf(AttitudeIntegrator.idleState())
    var driftSeries by mutableStateOf<ChartSeries?>(null)
    var biasNote by mutableStateOf<String?>(null)
    var droppedSamples by mutableStateOf(0L)

    private val driftTimestamps = ArrayList<Long>(DRIFT_CAPACITY)
    private val driftValues = ArrayList<Double>(DRIFT_CAPACITY)
    private val calibrationSamples = ArrayList<DoubleArray>()
    private var calibrationEndNanos = 0L
    private var seedTimestampNanos = 0L
    private var resetTimestampNanos = 0L
    private var wasRunning = false

    /** 开始一次静止零偏校准（只保留约 1.5 s 的陀螺样本）。 */
    fun beginCalibration(nowNanos: Long) {
        if (!state.seeded) {
            biasNote = "积分尚未投用：请先开始采集并等到系统参考姿态到达后再校准。"
            return
        }
        calibrationSamples.clear()
        calibrationEndNanos = nowNanos + CALIBRATION_DURATION_MS * 1_000_000L
        biasNote = "正在采集静止样本（约 1.5 s）：请把设备放稳，不要转动…"
    }

    /** 重置积分姿态与漂移统计（零偏保留）。 */
    fun resetDrift() {
        resetTimestampNanos = SystemClock.elapsedRealtimeNanos()
        integrator.reset()
        state = integrator.state()
        driftTimestamps.clear()
        driftValues.clear()
        driftSeries = null
        biasNote = "已重置积分姿态与漂移统计：下一次参考姿态到达后重新投用。"
    }

    /**
     * 每个轮询周期调用一次：消费陀螺样本、推进积分、更新漂移曲线与校准状态。
     * @param snapshot 本周期 IMU 快照（含参考姿态与积分源信息）。
     * @param samples 自上次轮询以来的陀螺样本（已由控制器按框架 bias 去偏）。
     */
    fun observe(
        snapshot: ImuLabController.LiveState,
        samples: List<ImuLabController.AttitudeGyroSample>,
        nowNanos: Long,
    ) {
        droppedSamples = snapshot.attitudeIntegrationDropped
        if (snapshot.running != wasRunning) {
            wasRunning = snapshot.running
            if (snapshot.running) {
                integrator.reset()
                driftTimestamps.clear()
                driftValues.clear()
                driftSeries = null
                biasNote = null
                seedTimestampNanos = 0L
                resetTimestampNanos = 0L
                calibrationEndNanos = 0L
                calibrationSamples.clear()
            }
        }
        if (!snapshot.running) {
            state = integrator.state()
            return
        }
        val reference = snapshot.attitude?.quaternion
        if (!integrator.isSeeded()) {
            val seed = if (resetTimestampNanos == 0L) {
                snapshot.initialAttitude
            } else {
                snapshot.attitude?.takeIf { it.timestampNanos >= resetTimestampNanos }
            }
            if (seed != null) {
                seedTimestampNanos = seed.timestampNanos
                integrator.seed(seed.quaternion, seedTimestampNanos)
            }
        }
        if (integrator.isSeeded()) {
            for (sample in samples) {
                if (sample.timestampNanos < seedTimestampNanos) continue
                integrator.update(sample.valuesRadPerSec, sample.timestampNanos, reference)
                if (calibrationEndNanos > 0L && sample.timestampNanos <= calibrationEndNanos) {
                    calibrationSamples.add(sample.valuesRadPerSec.copyOf())
                }
            }
        }
        if (reference != null && integrator.isSeeded()) integrator.setReference(reference)
        if (calibrationEndNanos > 0L && nowNanos >= calibrationEndNanos) finishCalibration()
        val next = integrator.state()
        state = next
        appendDriftPoint(next, nowNanos)
    }

    private fun finishCalibration() {
        val estimate = AttitudeIntegrator.estimateStaticBias(calibrationSamples.toList())
        calibrationEndNanos = 0L
        calibrationSamples.clear()
        if (estimate.success) {
            integrator.setGyroBias(estimate.biasRadPerSec)
            val biasText = estimate.biasRadPerSec.joinToString(" / ") { Fmt.number(it, 5) }
            val stdText = estimate.stdRadPerSec.joinToString(" / ") { Fmt.number(it, 5) }
            biasNote = "已应用静止零偏 $biasText rad/s（${estimate.sampleCount} 样本，σ $stdText rad/s）。" +
                "零偏只影响之后的积分，不会改写已有姿态。"
        } else {
            biasNote = estimate.reason
        }
    }

    private fun appendDriftPoint(next: AttitudeIntegrator.State, nowNanos: Long) {
        val separation = next.separationDeg ?: return
        if (next.integratedSamples < 2L) return
        if (driftTimestamps.size >= DRIFT_CAPACITY) {
            driftTimestamps.removeAt(0)
            driftValues.removeAt(0)
        }
        driftTimestamps.add(nowNanos)
        driftValues.add(separation)
        // 每个轮询周期重建一次不可变曲线（≤1200 点，开销可控），绘制只读快照。
        driftSeries = ChartSeries(
            timestampsNanos = LongArray(driftTimestamps.size) { driftTimestamps[it] },
            values = DoubleArray(driftValues.size) { driftValues[it] },
            totalAdded = driftValues.size.toLong(),
        )
    }
}

@Composable
private fun ImuAttitude3DTab(live: ImuLabController.LiveState, runtime: Attitude3DRuntime) {
    SectionHeader(
        title = "3D 姿态",
        subtitle = "参考 vs 积分 · 实测漂移",
        icon = LabIcon.Spark,
    )
    Spacer(Modifier.height(Space.s))
    val attitude = live.attitude
    val state = runtime.state
    val gyroChannel = live.attitudeIntegrationChannel

    if (gyroChannel == null) {
        InfoLine(
            text = "本机无陀螺：仅显示系统参考姿态",
            detail = "本机未枚举到陀螺仪：3D 视图只能显示系统 rotation_vector 参考姿态，无法做陀螺积分（不提供模拟积分数据）。",
            detailTitle = "为什么没有积分姿态",
            tone = LabTone.Warn,
            icon = LabIcon.Warning,
        )
        Spacer(Modifier.height(Space.s))
    }

    val driftText = when {
        !state.seeded -> "积分未投用：等待参考姿态与陀螺样本…"
        state.separationDeg == null -> "已积分 ${state.integratedSamples} 个样本 · 暂无参考姿态可对比"
        else -> {
            val rate = state.driftRateDegPerMinute
            val rateText = if (rate != null) "${Fmt.number(rate, 2)}°/min" else "累计不足 1 s"
            "积分漂移 ${Fmt.number(state.separationDeg ?: 0.0, 2)}° · $rateText"
        }
    }
    val sourceText = "陀螺 ${gyroChannel ?: "不可用"} · 参考 ${attitude?.sourceChannel ?: "不可用"}"

    GlassPanel(padding = Space.s) {
        Attitude3DView(
            integral = if (state.seeded) state.integral else null,
            reference = attitude?.quaternion,
            driftText = driftText,
            sourceText = sourceText,
            height = 280.dp,
        )
    }

    live.initialAttitude?.euler?.let { initial ->
        Spacer(Modifier.height(Space.s))
        Text(
            "起始姿态 · 航向 ${Fmt.number(initial.azimuthDeg, 1)}° / " +
                "俯仰 ${Fmt.number(initial.pitchDeg, 1)}° / 横滚 ${Fmt.number(initial.rollDeg, 1)}°",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (attitude == null && !state.seeded) {
        Spacer(Modifier.height(Space.m))
        GlassPanel {
            EmptyState(
                title = "暂无姿态数据",
                message = live.attitudeNote ?: "开始采集后自动注册旋转矢量参考源与陀螺积分源。",
                icon = LabIcon.Gauge,
            )
        }
        return
    }

    Spacer(Modifier.height(Space.m))
    GlassPanel {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "参考-积分夹角",
                value = state.separationDeg?.let { Fmt.number(it, 2) } ?: "--",
                unit = "°",
                modifier = Modifier.weight(1f),
                emphasized = true,
                tone = if (state.separationDeg != null) LabTone.Warn else LabTone.Neutral,
            )
            MetricTile(
                label = "漂移速率",
                value = state.driftRateDegPerMinute?.let { Fmt.number(it, 2) } ?: "--",
                unit = "°/min",
                modifier = Modifier.weight(1f),
                tone = if (state.driftRateDegPerMinute != null) LabTone.Warn else LabTone.Neutral,
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "积分时长",
                value = Fmt.number(state.elapsedSeconds, 1),
                unit = "s",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "样本 / 跳过",
                value = "${state.integratedSamples} / ${state.skippedIntervals}",
                unit = "",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.m))
        val bias = runtime.integrator.gyroBias()
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            PillAction(
                text = "静止零偏校准",
                onClick = { runtime.beginCalibration(SystemClock.elapsedRealtimeNanos()) },
                icon = LabIcon.Shield,
                primary = false,
                enabled = state.seeded,
                modifier = Modifier.weight(1f),
            )
            PillAction(
                text = "重置漂移",
                onClick = { runtime.resetDrift() },
                icon = LabIcon.Refresh,
                primary = false,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "零偏 " + bias.joinToString(" / ") { Fmt.number(it, 5) } + " rad/s · 源 " +
                (gyroChannel ?: "不可用") + " / " + (attitude?.sourceChannel ?: "不可用"),
            detail = buildString {
                append("零偏只影响之后的积分，不会改写已有姿态；校准要求设备静止约 1.5 s，判定失败会给出原因且不套用零偏。")
                append("\n\n积分姿态 = 纯陀螺角速度积分：q ← normalize(q ⊗ exp((ω-零偏)·dt))，不融合加速度计/磁力计。")
                append("\n系统 rotation_vector 参考姿态只用于对比与显示，绝不回灌积分，因此漂移是真实可测的。")
                append("\n漂移速率 = 当前夹角 / 自投用以来时间；夹角与速率都是实测值，不填理论/模拟值。")
                append("\ndt 由 BOOTTIME 纳秒时间戳差分得到；倒退、重复或 >250 ms 的缺口被跳过并计数，缺口期间不外推。")
                append("\n未校准陀螺（gyro_uncal）样本先减去框架 bias 估计，页内静止校准只消除残余零偏。")
                append("\n渲染使用独立帧循环（约 60 fps）对四元数 slerp 平滑：数据 10–100 Hz，渲染与数据解耦。")
            },
            detailTitle = "积分方法与漂移语义",
            tone = LabTone.Info,
            icon = LabIcon.Layers,
        )
        runtime.biasNote?.let { note ->
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = if (note.length > 24) note.take(24) + "…" else note,
                detail = note,
                detailTitle = "零偏校准结果",
                tone = if (note.startsWith("已应用") || note.startsWith("已重置")) LabTone.Ok else LabTone.Info,
                icon = LabIcon.Info,
            )
        }
        if (runtime.droppedSamples > 0L) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "积分数据源丢弃 ${runtime.droppedSamples} 个样本",
                detail = "积分数据源因 UI 轮询过慢丢弃了 ${runtime.droppedSamples} 个陀螺样本：" +
                    "漂移曲线在对应时段存在缺口（已如实计数，未插值伪造）。",
                detailTitle = "积分数据源缺口",
                tone = LabTone.Warn,
                icon = LabIcon.Warning,
            )
        }
    }

    val series = runtime.driftSeries
    if (series != null && series.values.size >= 2) {
        Spacer(Modifier.height(Space.section))
        SectionHeader(
            title = "累计积分漂移",
            subtitle = "参考姿态与积分姿态夹角（°）· 20 Hz 采样",
            icon = LabIcon.TrendUp,
        )
        Spacer(Modifier.height(Space.s))
        GlassPanel {
            LabLineChart(
                series = listOf(series),
                labels = listOf("夹角"),
                unit = "°",
                height = 130.dp,
            )
        }
    }

    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "3D 视图图例与渲染说明",
        subtitle = "实线积分姿态 · 虚线参考姿态 · 网格世界水平面",
        icon = LabIcon.Layers,
    ) {
        Text(
            "实线亮色 = 陀螺积分姿态；虚线紫色 = 系统 rotation_vector 参考姿态；网格 = 世界水平面。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            "机体系 +X 手机底边 / +Y 手机右边 / +Z 屏幕向外。世界系 X 东 / Y 北 / Z 天顶。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 子视图：通道详情
// ---------------------------------------------------------------------------------------------

@Composable
private fun ImuDetailsTab(
    available: List<ImuLabController.ChannelState>,
    live: ImuLabController.LiveState,
    vendorSensors: List<ImuLabController.VendorSensorInfo>,
    probeResults: Map<Int, ImuLabController.VendorProbeResult>,
    probingType: Int?,
    vendorNote: String?,
    onProbe: (ImuLabController.VendorSensorInfo) -> Unit,
) {
    SectionHeader(
        title = "通道详情",
        subtitle = "声明上限 / 实测频率",
        icon = LabIcon.Sliders,
    )
    Spacer(Modifier.height(Space.s))
    if (available.isEmpty()) {
        GlassPanel {
            EmptyState("没有通道信息", "IMU 通道枚举结果为空。", icon = LabIcon.Warning)
        }
    } else {
        GlassPanel(padding = Space.m) {
            val rows = available.map { channel ->
                val state = live.channels.firstOrNull { it.channelKey == channel.channelKey }
                val samples = state?.sampleCount ?: 0L
                listOf(
                    channel.labelZh,
                    channel.channelKey,
                    if (channel.minDelayUs > 0) "${channel.minDelayUs}µs" else "--",
                    channel.declaredMaxRateHz?.let { Fmt.number(it, 0) } ?: "--",
                    if (samples >= 3L && state != null) Fmt.number(state.observedRateHz, 1) else "--",
                    samples.toString(),
                    when {
                        !channel.available -> "不可用"
                        channel.isOnChange -> "事件"
                        else -> "连续"
                    },
                )
            }
            DataTable(
                headers = listOf("通道", "key", "minDelay", "声明Hz", "实测Hz", "样本", "模式"),
                rows = rows,
                weights = listOf(1.2f, 1.3f, 1.0f, 0.8f, 0.8f, 0.7f, 0.8f),
            )
        }
    }
    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "厂商私有传感器探测",
        subtitle = if (vendorSensors.isEmpty()) "本机无私有类型" else "${vendorSensors.size} 个 TYPE_DEVICE_PRIVATE_BASE+ 类型",
        icon = LabIcon.Memory,
    ) {
        if (vendorSensors.isEmpty()) {
            Text(
                "本机未枚举到厂商私有传感器类型：自定义接口不可用，本区不启用。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                "厂商私有类型可能暴露 IMU 温度等接口；不猜单位、不做温度换算。仅当注册成功且真实收到数据时才标记为可用。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.s))
            vendorSensors.forEachIndexed { index, sensor ->
                if (index > 0) {
                    Spacer(Modifier.height(Space.s))
                    GlassDivider()
                    Spacer(Modifier.height(Space.s))
                }
                val result = probeResults[sensor.sensorType]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            sensor.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "type=${sensor.sensorType} · ${sensor.vendor} · ${sensor.reportingMode}",
                            style = LabType.monoSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(Space.s))
                    val status = when {
                        result == null -> "未探测" to LabTone.Neutral
                        result.hasData -> "可用 · ${result.samplesReceived} 条" to LabTone.Ok
                        result.registerSucceeded -> "无数据" to LabTone.Warn
                        else -> "注册失败" to LabTone.Bad
                    }
                    StatusPill(status.first, status.second, compact = true)
                    Spacer(Modifier.width(Space.xs))
                    IconButtonLab(
                        icon = LabIcon.Search,
                        contentDescription = "探测 ${sensor.name}",
                        onClick = { onProbe(sensor) },
                        active = probingType == sensor.sensorType,
                        size = Sizes.touch,
                    )
                }
                result?.let { probe ->
                    if (probe.hasData) {
                        Text(
                            "原始值：" + probe.lastValues.joinToString(" / ") { Fmt.number(it, 4) } + "（单位未解释）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        probe.error?.let {
                            Text(
                                "失败原因：$it",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            vendorNote?.let {
                Spacer(Modifier.height(Space.s))
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "运行提示与限幅记录",
        subtitle = if (live.notes.isEmpty()) "暂无" else "${live.notes.size} 条",
        icon = LabIcon.Info,
    ) {
        if (live.notes.isEmpty()) {
            Text(
                "本次启动没有权限 / 限幅 / 注册提示。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            live.notes.forEach { line ->
                Text(
                    line,
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.xs))
            }
        }
    }
    Spacer(Modifier.height(Space.s))
    InfoLine(
        text = "CLOCK_BOOTTIME · 动态枚举 · 原始 timestamp",
        detail = buildString {
            append("timestamp 为 SensorEvent.timestamp 原值（CLOCK_BOOTTIME，ns），不重写。")
            append("\nreceive 时间戳在回调进入 App 时读取；两者差值即回调延迟。")
            append("\n未校准传感器 6 个 float 拆成 values[3] + biasEstimate[3] 分列记录。")
            append("\n旋转矢量保留 4 元；第 5 元 heading accuracy 以弧度显示。")
            append("\n通道按 Android 标准类型动态枚举，无硬编码机型 / 传感器名。")
        },
        detailTitle = "数据语义说明",
        tone = LabTone.Info,
        icon = LabIcon.Layers,
    )
}

// ---------------------------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------------------------

private fun ChartSeries.toSparkValues(maxPoints: Int = 48): List<Float> =
    values.takeLast(maxPoints).filter { it.isFinite() }.map { it.toFloat() }

private fun channelDetailText(state: ImuLabController.ChannelState, isQuaternion: Boolean): String = buildString {
    append("通道 key：").append(state.channelKey)
    state.sensorName?.let { append("\n传感器：").append(it) }
    append("\n单位：").append(imuUnitLabel(state.unit))
    append("\n采样模式：").append(if (state.isOnChange) "on-change 事件（观测值为事件率，不是采样率）" else "连续采样")
    append("\n实测频率：").append(if (state.sampleCount >= 3L) Fmt.hz(state.observedRateHz) else "样本不足")
    append("\n累计样本：").append(state.sampleCount)
    append("\n精度状态：").append(accuracyLabel(state.lastAccuracy))
    append("\n末次时间戳：").append(
        if (state.lastTimestampNanos > 0L) "${state.lastTimestampNanos} ns（CLOCK_BOOTTIME）" else "等待样本",
    )
    if (state.isUncalibrated) {
        val bias = state.lastBias
        append("\n框架 bias 估计：")
        append(if (bias == null || bias.isEmpty()) "--" else bias.joinToString(" / ") { Fmt.number(it, 4) })
        append("\n未校准通道：values 与 bias 分列记录，框架偏差估计 ≠ 芯片 ADC 原始值。")
    }
    if (isQuaternion) {
        append("\n旋转矢量保留 4 元；第 5 分量 heading accuracy 以弧度显示。")
        val fifth = state.lastValues.getOrNull(4)
        if (fifth != null && fifth.isFinite()) {
            append("\nheading accuracy：").append(Fmt.number(fifth, 4)).append(" rad（第 5 分量）")
        }
    }
}

private fun defaultImuSelection(channels: List<ImuLabController.ChannelState>): Set<String> {
    val available = channels.filter { it.available }
    val preferred = available
        .filter { it.channelKey in setOf("accel", "linear_accel", "gyro", "mag", "rotation_vector") }
        .map { it.channelKey }
        .toSet()
    return preferred.ifEmpty { available.take(3).map { it.channelKey }.toSet() }
}

private fun channelIcon(channelKey: String): LabIcon = when (channelKey) {
    "accel", "accel_uncal", "linear_accel", "gravity" -> LabIcon.TrendUp
    "gyro", "gyro_uncal" -> LabIcon.Refresh
    "mag", "mag_uncal" -> LabIcon.Gauge
    "rotation_vector", "game_rotation_vector", "geomagnetic_rotation_vector" -> LabIcon.Spark
    else -> LabIcon.Waveform
}

private fun accuracyLabel(accuracy: Int): String = when (accuracy) {
    SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> "精度高"
    SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> "精度中"
    SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "精度低"
    else -> "精度不可靠"
}

private fun accuracyTone(accuracy: Int): LabTone = when (accuracy) {
    SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> LabTone.Ok
    SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> LabTone.Info
    SensorManager.SENSOR_STATUS_ACCURACY_LOW -> LabTone.Warn
    else -> LabTone.Bad
}

private fun imuUnitLabel(unit: String): String = if (unit == "unit_quaternion") "无量纲" else unit
