@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.sensorlab.android.ui.environment

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.viz.ChartSeries
import com.sensorlab.android.sensor.environment.EnvironmentLabController
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.LabLineChart
import com.sensorlab.android.ui.components.LiveDot
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.components.toneColor
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Environment lab (UI V2 "Aurora").
 *
 * One hero number (ambient light in lux) + running state; the other four channels become a 2x2
 * DisplayStat grid (unavailable channels are labelled 「不可用」 with a semantic colour), the light
 * waveform keeps its own card, and a compact "最近上报" timeline lists the latest event per channel.
 * Channel selection + request period moved into the "采样配置" bottom sheet; all five channels,
 * on-change semantics and the honest "event rate is not a sampling rate" wording are preserved.
 */
@Composable
fun EnvironmentScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val controller = remember(appContext) { EnvironmentLabController(appContext) }

    var loading by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var available by remember { mutableStateOf<List<EnvironmentLabController.ChannelState>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var rateHz by remember { mutableIntStateOf(10) }
    var live by remember {
        mutableStateOf(EnvironmentLabController.LiveState(false, emptyList(), 0, null))
    }
    var lightSeries by remember { mutableStateOf<ChartSeries?>(null) }
    var initError by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var configSheetOpen by remember { mutableStateOf(false) }

    // Channel enumeration: page entry / manual refresh.
    LaunchedEffect(refreshKey) {
        loading = true
        initError = null
        try {
            val list = withContext(Dispatchers.IO) { controller.refreshChannels() }
            available = list
            val stillAvailable = list.filter { it.available }.map { it.channelKey }.toSet()
            val kept = selected intersect stillAvailable
            selected = kept.ifEmpty { stillAvailable }
        } catch (t: Throwable) {
            initError = "环境传感器枚举失败：" + t.javaClass.simpleName + ": " + t.message
        } finally {
            loading = false
        }
    }

    // 50 ms snapshot polling; the light waveform refreshes every other tick (100 ms).
    LaunchedEffect(Unit) {
        var tick = 0
        while (true) {
            try {
                live = controller.snapshot()
                if (tick % 2 == 0) {
                    val buffer = controller.chartBuffer("light")
                    lightSeries = if (buffer != null && buffer.count() > 0) buffer.decimate(300) else null
                }
            } catch (t: Throwable) {
                // Keep the previous frame: a failed poll must never crash the UI.
            }
            tick++
            delay(50)
        }
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { controller.stop() } }
    }

    val availableList = available.filter { it.available }
    val missing = available.filterNot { it.available }

    fun toggleRun() {
        if (live.running) {
            controller.stop()
            return
        }
        actionError = null
        val error = try {
            controller.start(selected.toList(), rateHz)
        } catch (t: Throwable) {
            "启动异常：" + t.javaClass.simpleName + ": " + t.message
        }
        if (error != null) actionError = error
    }

    val lightInstalled = availableList.any { it.channelKey == "light" }
    val lightState = live.channels.firstOrNull { it.channelKey == "light" }
    val lightRaw = lightState?.lastValue
    val enumerating = loading && available.isEmpty()
    val lightValue = when {
        enumerating -> "--"
        !lightInstalled -> "不可用"
        lightRaw == null || lightRaw.isNaN() -> "--"
        lightRaw >= 1000.0 -> Fmt.number(lightRaw, 0)
        else -> Fmt.number(lightRaw, 1)
    }
    val lightColor = when {
        enumerating || !lightInstalled || lightRaw == null || lightRaw.isNaN() ->
            MaterialTheme.colorScheme.onSurfaceVariant
        else -> toneColor(LabTone.Warn)
    }
    val series = lightSeries
    val observedRate = lightState?.let { if (it.sampleCount >= 3L) Fmt.hz(it.observedRateHz) else "样本不足" }
        ?: "等待样本"

    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = Sizes.contentMaxWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter, vertical = Space.s),
        ) {
            // ---- Hero: ambient light as the one big number + run state ---------------------
            HeroPanel(
                eyebrow = "环境传感器",
                title = if (live.running) "环境采集中" else "环境实验台",
                subtitle = when {
                    enumerating -> "正在枚举环境通道"
                    lightInstalled -> "请求 " + rateHz + " Hz · 光照实时"
                    else -> "本机无光照通道"
                },
                status = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(
                            text = if (live.running) "采集中" else "待命",
                            tone = if (live.running) LabTone.Ok else LabTone.Neutral,
                            pulsing = live.running,
                            compact = true,
                        )
                        Spacer(Modifier.width(Space.xs))
                        IconButtonLab(LabIcon.Refresh, "重新枚举环境通道", { refreshKey++ }, size = Sizes.touch)
                    }
                },
                content = {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            lightValue,
                            style = LabType.hero,
                            color = lightColor,
                            maxLines = 1,
                        )
                        Spacer(Modifier.width(Space.s))
                        Text(
                            "lux",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = Space.s),
                        )
                        Spacer(Modifier.weight(1f))
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                "环境光",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                when {
                                    !lightInstalled -> "无此通道"
                                    (lightState?.sampleCount ?: 0L) > 0L -> "${lightState?.sampleCount ?: 0L} 样本"
                                    else -> "等待样本"
                                },
                                style = LabType.monoMicro,
                                color = LocalLabColors.current.textTertiary,
                            )
                        }
                    }
                },
                actions = {
                    PillAction(
                        text = if (live.running) "停止采集" else "开始采集",
                        onClick = { toggleRun() },
                        enabled = live.running || (selected.isNotEmpty() && !loading),
                        modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
                        icon = if (live.running) LabIcon.Stop else LabIcon.Play,
                    )
                    PillAction(
                        text = "采样配置",
                        onClick = { configSheetOpen = true },
                        primary = false,
                        icon = LabIcon.Sliders,
                        modifier = Modifier.heightIn(min = Sizes.touch),
                    )
                },
            )

            initError?.let {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "环境传感器枚举失败",
                    detail = it,
                    tone = LabTone.Bad,
                    icon = LabIcon.Warning,
                )
            }
            actionError?.let {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "环境采集未能启动",
                    detail = it,
                    tone = LabTone.Bad,
                    icon = LabIcon.Warning,
                )
            }
            live.errorMessage?.let {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "环境采集异常",
                    detail = it,
                    tone = LabTone.Bad,
                    icon = LabIcon.Warning,
                )
            }

            when {
                loading -> {
                    Spacer(Modifier.height(Space.section))
                    LoadingState("正在枚举环境传感器…")
                }
                availableList.isEmpty() -> {
                    Spacer(Modifier.height(Space.section))
                    GlassPanel {
                        EmptyState(
                            title = "本机无环境传感器",
                            message = "光照 / 接近 / 气压 / 温度 / 湿度均未枚举到；本 App 不使用模拟数据。",
                            icon = LabIcon.Warning,
                            actionLabel = "重新枚举",
                            onAction = { refreshKey++ },
                        )
                    }
                }
                else -> {
                    // ---- Other four channels as a 2x2 stat grid ---------------------------
                    Spacer(Modifier.height(Space.section))
                    SectionHeader(
                        title = "其他通道",
                        subtitle = "接近 / 气压 / 温度 / 湿度",
                        icon = LabIcon.Gauge,
                    )
                    Spacer(Modifier.height(Space.s))
                    GlassPanel {
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            ChannelStat("proximity", "接近", available, live, Modifier.weight(1f))
                            ChannelStat("pressure", "气压", available, live, Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(Space.l))
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            ChannelStat("ambient_temperature", "温度", available, live, Modifier.weight(1f))
                            ChannelStat("relative_humidity", "湿度", available, live, Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(Space.m))
                        GlassDivider()
                        Spacer(Modifier.height(Space.s))
                        InfoLine(
                            text = "量程 / 分辨率来自传感器声明",
                            detail = channelMetaDetail(available, live),
                            tone = LabTone.Info,
                        )
                    }

                    // ---- Light waveform ---------------------------------------------------
                    Spacer(Modifier.height(Space.section))
                    SectionHeader(
                        title = "环境光波形",
                        subtitle = "light · 实测 " + observedRate,
                        icon = LabIcon.Sun,
                    )
                    Spacer(Modifier.height(Space.s))
                    GlassPanel {
                        when {
                            !lightInstalled -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "本机无光照传感器",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.width(Space.s))
                                    TagChip(text = "无此通道", tone = LabTone.Neutral)
                                }
                            }
                            series == null || series.values.isEmpty() -> {
                                Text(
                                    "选择 light 通道并开始采集后显示照度波形",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            else -> {
                                LabLineChart(
                                    series = listOf(series),
                                    labels = listOf("lux"),
                                    unit = "lux",
                                    height = 170.dp,
                                )
                            }
                        }
                    }

                    // ---- Latest report per channel (compact timeline) ---------------------
                    Spacer(Modifier.height(Space.section))
                    SectionHeader(
                        title = "最近上报",
                        subtitle = "每通道最近一次",
                        icon = LabIcon.Clock,
                    )
                    Spacer(Modifier.height(Space.s))
                    GlassPanel {
                        val nowNanos = SystemClock.elapsedRealtimeNanos()
                        val recent = live.channels
                            .filter { it.available && it.lastTimestampNanos > 0L }
                            .sortedByDescending { it.lastTimestampNanos }
                        if (recent.isEmpty()) {
                            Text(
                                "开始采集后显示各通道最近一次上报",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            recent.forEach { channel ->
                                ReportRow(channel, nowNanos)
                            }
                        }
                        Spacer(Modifier.height(Space.m))
                        GlassDivider()
                        Spacer(Modifier.height(Space.s))
                        InfoLine(
                            text = "事件率不等于采样率",
                            detail = "on-change 通道（典型为 proximity）只在数值变化时上报，事件率 = 滑动窗口内事件数 / 时间跨度。" +
                                "连续型通道按请求周期注册，实测频率同样由滑动窗口计算。时间戳为 CLOCK_BOOTTIME。",
                            tone = LabTone.Info,
                        )
                    }

                    if (missing.isNotEmpty()) {
                        Spacer(Modifier.height(Space.s))
                        InfoLine(
                            text = "本机缺少 " + missing.size + " 个环境通道",
                            detail = "未枚举到：" + missing.joinToString("、") { it.labelZh } +
                                "。对应通道正常降级，不伪造 0 值。",
                            tone = LabTone.Warn,
                            icon = LabIcon.Warning,
                        )
                    }
                }
            }

            Spacer(Modifier.height(Space.xxl))
        }
    }

    if (configSheetOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { configSheetOpen = false },
            sheetState = sheetState,
            containerColor = LocalLabColors.current.surfaceHigh,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
        ) {
            EnvConfigSheet(
                available = available,
                selected = selected,
                rateHz = rateHz,
                running = live.running,
                notes = live.notes,
                onToggle = { key ->
                    selected = if (key in selected) selected - key else selected + key
                },
                onSelectAll = { selected = availableList.map { it.channelKey }.toSet() },
                onClear = { selected = emptySet() },
                onRate = { rateHz = it },
                onClose = { configSheetOpen = false },
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Components
// ---------------------------------------------------------------------------------------------

@Composable
private fun ChannelStat(
    channelKey: String,
    label: String,
    available: List<EnvironmentLabController.ChannelState>,
    live: EnvironmentLabController.LiveState,
    modifier: Modifier = Modifier,
) {
    val installed = available.firstOrNull { it.channelKey == channelKey && it.available }
    // Missing channels are a normal device fact, not an error: muted small text + one quiet chip
    // instead of a large rose-coloured number.
    if (installed == null) {
        Column(modifier) {
            Text(
                label.uppercase(),
                style = LabType.eyebrow,
                color = LocalLabColors.current.textTertiary,
                maxLines = 1,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "不可用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.height(Space.xs))
            TagChip(text = "本机无此传感器", tone = LabTone.Neutral)
        }
        return
    }
    val state = live.channels.firstOrNull { it.channelKey == channelKey } ?: installed
    val hasSamples = state.sampleCount > 0L && !state.lastValue.isNaN()
    DisplayStat(
        label = label,
        value = if (hasSamples) envValueText(state) else "--",
        unit = state.unit,
        tone = if (hasSamples) LabTone.Ok else LabTone.Neutral,
        hint = if (state.isOnChange) "事件驱动" else "连续采样",
        modifier = modifier,
    )
}

@Composable
private fun ReportRow(
    channel: EnvironmentLabController.ChannelState,
    nowNanos: Long,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(Sizes.touch),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(14.dp).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(LocalLabColors.current.hairline.copy(alpha = 0.7f)),
            )
            LiveDot(tone = if (channel.isOnChange) LabTone.Warn else LabTone.Info, size = 6.dp)
        }
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(
                channel.labelZh,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (channel.isOnChange) "事件驱动" else "连续采样",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    if (channel.lastValue.isNaN()) "--" else envValueText(channel),
                    style = LabType.monoBig,
                    color = if (channel.lastValue.isNaN()) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        toneColor(LabTone.Ok)
                    },
                    maxLines = 1,
                )
                Spacer(Modifier.width(2.dp))
                Text(
                    channel.unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 1.dp),
                    maxLines = 1,
                )
            }
            Text(
                relativeNanos((nowNanos - channel.lastTimestampNanos).coerceAtLeast(0L)),
                style = LabType.monoMicro,
                color = LocalLabColors.current.textTertiary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun EnvConfigSheet(
    available: List<EnvironmentLabController.ChannelState>,
    selected: Set<String>,
    rateHz: Int,
    running: Boolean,
    notes: List<String>,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onRate: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val availableList = available.filter { it.available }
    val missing = available.filterNot { it.available }
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.xl)
            .padding(bottom = Space.xxxl),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "采样配置",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "已选 " + selected.size + " / " + availableList.size + " 个通道",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            IconButtonLab(LabIcon.Close, "关闭采样配置", onClose, size = Sizes.touch)
        }

        EnvSheetLabel(
            title = "通道",
            trailing = {
                PillChip("全选", enabled = !running, onClick = onSelectAll)
                Spacer(Modifier.width(Space.xs))
                PillChip("清空", enabled = !running, onClick = onClear)
            },
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            availableList.forEach { channel ->
                PillChip(
                    text = channel.labelZh + (if (channel.isOnChange) " · 事件" else ""),
                    selected = channel.channelKey in selected,
                    enabled = !running,
                    onClick = { onToggle(channel.channelKey) },
                )
            }
        }
        if (availableList.isEmpty()) {
            Spacer(Modifier.height(Space.s))
            Caption("本机没有可用环境通道。")
        }
        if (missing.isNotEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Caption("不可用：" + missing.joinToString("、") { it.labelZh })
        }

        EnvSheetLabel(title = "连续型请求周期", trailingText = "on-change 通道忽略该周期")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            listOf(1, 5, 10, 50).forEach { hz ->
                PillChip(
                    text = hz.toString() + "Hz",
                    selected = rateHz == hz,
                    enabled = !running,
                    onClick = { onRate(hz) },
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        Caption("连续型按该周期注册；on-change 通道注册时只用 0 周期，数值变化时才上报事件。")
        if (running) {
            Spacer(Modifier.height(Space.xs))
            Caption("采集进行中：通道与周期已锁定")
        }

        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))
        EnvSheetLabel(title = "通道能力", trailingText = "单位 / 语义 / 真实传感器名")
        available.forEach { channel ->
            Text(
                channel.labelZh + " · " + channel.unit + " · " +
                    (if (channel.isOnChange) "事件驱动" else "连续") + " · " + (channel.sensorName ?: "--"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(vertical = 3.dp),
            )
        }

        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))
        EnvSheetLabel(
            title = "运行提示",
            trailingText = if (notes.isEmpty()) "本次启动无提示" else notes.size.toString() + " 条",
        )
        if (notes.isEmpty()) {
            Caption("注册 / 限幅提示会显示在这里。")
        } else {
            notes.forEach { line ->
                Text(
                    line,
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(vertical = 2.dp),
                )
            }
        }

        Spacer(Modifier.height(Space.xl))
        PillAction(
            text = "完成",
            onClick = onClose,
            modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touch),
            icon = LabIcon.Check,
        )
    }
}

@Composable
private fun EnvSheetLabel(
    title: String,
    trailingText: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = Space.l, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = LabType.eyebrow,
            color = LocalLabColors.current.textTertiary,
            modifier = Modifier.weight(1f),
        )
        if (trailingText != null) {
            Text(
                trailingText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (trailing != null) Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

// ---------------------------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------------------------

private fun envValueText(state: EnvironmentLabController.ChannelState?): String {
    if (state == null || state.lastValue.isNaN()) return "--"
    val decimals = when (state.unit) {
        "lux" -> 1
        "%" -> 1
        else -> 2
    }
    return Fmt.number(state.lastValue, decimals)
}

private fun relativeNanos(nanosAgo: Long): String = when {
    nanosAgo < 1_000_000_000L -> "刚刚"
    nanosAgo < 60_000_000_000L -> Fmt.number(nanosAgo / 1_000_000_000.0, 1) + "s 前"
    nanosAgo < 3_600_000_000_000L -> Fmt.number(nanosAgo / 60_000_000_000.0, 1) + "min 前"
    else -> Fmt.number(nanosAgo / 3_600_000_000_000.0, 1) + "h 前"
}

private fun channelMetaDetail(
    available: List<EnvironmentLabController.ChannelState>,
    live: EnvironmentLabController.LiveState,
): String {
    if (available.isEmpty()) return "尚未枚举到任何环境通道。"
    return buildString {
        available.forEach { channel ->
            val range = if (channel.maxRange.isFinite()) Fmt.number(channel.maxRange, 3) + " " + channel.unit else "--"
            val resolution = if (channel.resolution.isFinite()) Fmt.number(channel.resolution, 5) else "--"
            val declared = channel.declaredMaxRateHz?.let { Fmt.hz(it) } ?: "--"
            val observed = live.channels.firstOrNull { it.channelKey == channel.channelKey }
                ?.let { st -> if (st.sampleCount >= 3L) Fmt.hz(st.observedRateHz) else "样本不足" }
                ?: "未启动"
            appendLine(
                channel.labelZh + "（" + channel.channelKey + "）· " + channel.unit +
                    " · " + (if (channel.isOnChange) "事件驱动（事件率 " + observed.replace(" Hz", " 事件/秒") + "）" else "连续 · 实测 " + observed) +
                    " · 量程 " + range + " · 分辨率 " + resolution + " · 声明上限 " + declared +
                    " · " + (channel.vendor ?: "--") + " · " + (channel.sensorName ?: "--"),
            )
        }
        append("量程 / 分辨率来自 Sensor.maximumRange / resolution；缺失时显示 --，不补默认值。")
    }
}
