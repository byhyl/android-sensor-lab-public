@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.sensorlab.android.ui.quality

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.algorithm.AlgorithmRegistry
import com.sensorlab.android.core.model.ChannelQuality
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.QualityReport
import com.sensorlab.android.core.model.SessionSummary
import com.sensorlab.android.core.storage.SessionRepository
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.core.util.Logx
import com.sensorlab.android.quality.QualityAnalyzer
import com.sensorlab.android.ui.LabDest
import com.sensorlab.android.ui.LocalLabNavigation
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.InfoNote
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabBarChart
import com.sensorlab.android.ui.components.LabDivider
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.MiniSparkline
import com.sensorlab.android.ui.components.MonoText
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.ProgressBar
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatRing
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.components.ToneTag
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

private const val TAG = "QualityScreen"

private val QUALITY_TABS = listOf("总览", "通道统计", "定位视觉", "完整性")

private const val HEALTH_DETAIL =
    "「健康通道」= 该 CSV 通道的队列丢弃、写错误、非有限值、重复/逆序时间戳、长间隔全部为 0。" +
        "\n\n健康比例 = 健康通道数 / 有数据的通道数，由 QualityAnalyzer 对本地 CSV 的直接统计推导，" +
        "不是厂商评分，也不代表传感器精度；缺失值一律显示「--」，不会补 0。" +
        "\n\n采样率 / 间隔 / 零偏卡片里的迷你曲线是「每个 CSV 通道一个点」的横向分布，不是时间序列；" +
        "零偏向量模长在加速度与陀螺之间单位不同，只用于快速判断有无与量级。"

/**
 * 数据质量分析（UI V2）：选择本地会话，离线解析 CSV 并展示采样率 / 间隔 / 静态零偏 / GNSS /
 * 相机 / 完整性事件。所有数字来自 QualityAnalyzer 对磁盘真实数据的计算；没有数据时明确显示不可用。
 *
 * 结构：HeroPanel（健康通道环 + 结论 + 运行/导出）→ 会话选择 → 4 个子视图胶囊 →
 * 子视图内「摘要卡 + 折叠明细」。
 */
@Composable
fun QualityScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val nav = LocalLabNavigation.current
    val scope = rememberCoroutineScope()

    var sessions by remember { mutableStateOf<List<SessionSummary>>(emptyList()) }
    var sessionsLoading by remember { mutableStateOf(true) }
    var selectedDirectory by remember { mutableStateOf<String?>(null) }
    var showAllSessions by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<QualityReport?>(null) }
    var analysing by remember { mutableStateOf(false) }
    var analyseElapsedSec by remember { mutableIntStateOf(0) }
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    var selectedChannelRel by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, LabTone>?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var exportPayload by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val payload = exportPayload
        exportPayload = null
        when {
            uri == null -> feedback = "已取消导出" to LabTone.Warn
            payload == null -> feedback = "导出内容为空，请先生成质量报告" to LabTone.Bad
            else -> scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val stream = context.contentResolver.openOutputStream(uri)
                            ?: throw IllegalStateException("无法打开目标 Uri")
                        stream.use { output ->
                            output.write(payload.toByteArray(Charsets.UTF_8))
                            output.flush()
                        }
                    }
                }
                result.onSuccess { feedback = "quality_report.json 已导出到所选位置" to LabTone.Ok }
                    .onFailure {
                        feedback = "导出失败：" + it.javaClass.simpleName + " · " + it.message to LabTone.Bad
                        Logx.e(TAG, "export quality report failed", it)
                    }
            }
        }
    }

    fun loadSessions() {
        sessionsLoading = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SessionRepository.listSessions(context) }
            }
            sessionsLoading = false
            result.onSuccess { loaded ->
                sessions = loaded
                val current = selectedDirectory
                if (current == null || loaded.none { it.directory == current }) {
                    selectedDirectory = loaded.firstOrNull()?.directory
                    report = null
                    selectedChannelRel = null
                }
            }.onFailure {
                errorMessage = "会话列表读取失败：" + it.javaClass.simpleName + " · " + it.message
                Logx.e(TAG, "list sessions failed", it)
            }
        }
    }

    fun runAnalysis(directory: String) {
        if (analysing) return
        analysing = true
        errorMessage = null
        feedback = null
        val startedAt = System.currentTimeMillis()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(directory)
                    if (!dir.isDirectory) throw IllegalStateException("会话目录不存在")
                    val analyzed = QualityAnalyzer.analyze(dir)
                    val written = QualityAnalyzer.writeReport(dir, analyzed)
                    analyzed to written
                }
            }
            analysing = false
            val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
            result.onSuccess { pair ->
                report = pair.first
                selectedChannelRel = pair.first.channelQuality.firstOrNull()?.relPath
                feedback = if (pair.second) {
                    "质量报告已生成 · " + pair.first.channelQuality.size + " 个通道 · 用时 " + Fmt.duration(elapsed) to LabTone.Ok
                } else {
                    "分析完成，但报告文件写入失败（会话目录可能不可写）" to LabTone.Warn
                }
            }.onFailure {
                errorMessage = "质量分析失败：" + it.javaClass.simpleName + " · " + it.message
                Logx.e(TAG, "quality analysis failed", it)
            }
        }
    }

    fun exportReport(target: QualityReport) {
        exportPayload = target.toJson().toJsonString(pretty = true)
        val safeId = target.sessionId.map { c ->
            if (c.isLetterOrDigit() || c == '_' || c == '-' || c == '.') c else '_'
        }.joinToString("")
        val fileName = if (safeId.isEmpty()) "quality_report.json" else "quality_report_" + safeId + ".json"
        exportLauncher.launch(fileName)
    }

    LaunchedEffect(Unit) { loadSessions() }
    LaunchedEffect(analysing) {
        if (!analysing) return@LaunchedEffect
        val startedAt = System.currentTimeMillis()
        analyseElapsedSec = 0
        while (true) {
            delay(500L)
            analyseElapsedSec = ((System.currentTimeMillis() - startedAt) / 1000L).toInt()
        }
    }

    val selectedSession = sessions.firstOrNull { it.directory == selectedDirectory }
    val currentReport = report
    val channels = currentReport?.channelQuality.orEmpty()
    val health = channelHealth(channels)
    val problemChannels = channels.count { !it.isHealthy() }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.gutter, vertical = Space.m),
    ) {
        // ---- Hero: 健康通道环 + 结论 + 主操作 ------------------------------------------------
        QualityHero(
            session = selectedSession,
            report = currentReport,
            analysing = analysing,
            elapsedSeconds = analyseElapsedSec,
            health = health,
            problemChannels = problemChannels,
            onAnalyse = { selectedDirectory?.let { runAnalysis(it) } },
            onExport = { currentReport?.let { exportReport(it) } },
        )

        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "健康通道口径：无采样异常",
            detail = HEALTH_DETAIL,
            detailTitle = "质量口径与数据说明",
            tone = LabTone.Info,
        )

        feedback?.let { pair ->
            Spacer(Modifier.height(Space.m))
            InfoNote(
                text = pair.first,
                tone = pair.second,
                icon = if (pair.second == LabTone.Bad) LabIcon.Warning else LabIcon.Info,
            )
        }
        errorMessage?.let { message ->
            Spacer(Modifier.height(Space.m))
            ErrorState(
                message = message,
                onRetry = {
                    val dir = selectedDirectory
                    if (dir != null) runAnalysis(dir) else loadSessions()
                },
            )
        }

        // ---- 会话选择卡 ---------------------------------------------------------------------
        Spacer(Modifier.height(Space.section))
        SessionPicker(
            sessions = sessions,
            loading = sessionsLoading,
            analysing = analysing,
            selectedSession = selectedSession,
            showAll = showAllSessions,
            onRefresh = { loadSessions() },
            onToggleAll = { showAllSessions = !showAllSessions },
            onSelect = { session ->
                if (!analysing) {
                    selectedDirectory = session.directory
                    report = null
                    selectedChannelRel = null
                    feedback = null
                    errorMessage = null
                }
            },
            onGoRecord = { nav.go(LabDest.RECORD) },
        )

        if (sessions.isNotEmpty()) {
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "分析视图",
                icon = LabIcon.Gauge,
            )
            Spacer(Modifier.height(Space.s))
            SegmentedControl(
                options = QUALITY_TABS,
                selectedIndex = tabIndex,
                onSelect = { tabIndex = it },
                enabled = !analysing,
            )
            Spacer(Modifier.height(Space.m))

            if (currentReport == null) {
                GlassPanel {
                    if (analysing) {
                        LoadingState("正在解析 CSV · 已用 " + Fmt.duration(analyseElapsedSec.toDouble()))
                    } else {
                        EmptyState(
                            title = "开始质量分析",
                            message = "解析所选会话的 CSV；统计全部来自本地真实数据，缺失项标记为不可用。",
                            icon = LabIcon.Gauge,
                            actionLabel = "运行分析",
                            onAction = { selectedDirectory?.let { runAnalysis(it) } },
                        )
                    }
                }
            } else {
                val rep: QualityReport = currentReport
                when (tabIndex) {
                    0 -> OverviewTab(
                        report = rep,
                        channels = rep.channelQuality,
                        onOpenIntegrity = { tabIndex = 3 },
                    )
                    1 -> ChannelTab(
                        channels = rep.channelQuality,
                        selectedRel = selectedChannelRel,
                        onSelect = { selectedChannelRel = it },
                    )
                    2 -> LocationVisionTab(report = rep)
                    else -> IntegrityTab(report = rep)
                }
            }
        }

        Spacer(Modifier.height(Space.xxxl))
    }
}

// ---------------------------------------------------------------------------------------------
// Hero
// ---------------------------------------------------------------------------------------------

@Composable
private fun QualityHero(
    session: SessionSummary?,
    report: QualityReport?,
    analysing: Boolean,
    elapsedSeconds: Int,
    health: Float?,
    problemChannels: Int,
    onAnalyse: () -> Unit,
    onExport: () -> Unit,
) {
    val channels = report?.channelQuality.orEmpty()
    val statusText = when {
        analysing -> "分析中"
        report != null -> "报告已生成"
        else -> "未分析"
    }
    val statusTone = when {
        analysing -> LabTone.Accent
        report != null -> LabTone.Ok
        else -> LabTone.Neutral
    }
    val ringTone = when {
        health == null -> LabTone.Neutral
        health >= 0.999f -> LabTone.Ok
        health >= 0.8f -> LabTone.Warn
        else -> LabTone.Bad
    }

    HeroPanel(
        eyebrow = "QUALITY ANALYSIS",
        status = { TagChip(text = statusText, tone = statusTone) },
        title = when {
            analysing -> "正在解析本地 CSV"
            report == null -> if (session == null) "还没有可分析的会话" else "尚未生成质量报告"
            channels.isEmpty() -> "该会话没有可分析通道"
            problemChannels == 0 -> "全部 ${channels.size} 个通道无采样异常"
            else -> "$problemChannels / ${channels.size} 个通道存在异常"
        },
        subtitle = when {
            analysing -> "已用 " + Fmt.duration(elapsedSeconds.toDouble()) + " · IO 线程解析"
            report != null -> "${report.sessionId} · 生成于 " + Fmt.localTime(report.generatedAtUtcMillis)
            session != null -> Fmt.localTime(session.startUtcMillis) + " · " + Fmt.duration(session.durationSeconds)
            else -> "本地 CSV 离线解析 · 不联网、不伪造缺失项"
        },
        content = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatRing(
                    progress = health ?: 0f,
                    centerValue = health?.let { Fmt.number(it * 100.0, 0) + "%" } ?: "--",
                    centerLabel = "健康通道",
                    tone = ringTone,
                    size = Sizes.ringMedium,
                )
                Spacer(Modifier.width(Space.xl))
                Row(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    HeroStatTile(
                        label = "通道",
                        value = if (report == null) "--" else "${channels.size}",
                        unit = "个",
                        modifier = Modifier.weight(1f),
                    )
                    HeroStatTile(
                        label = "完整性事件",
                        value = report?.integrityEvents?.toString() ?: "--",
                        unit = "条",
                        tone = if ((report?.integrityEvents ?: 0) > 0) LabTone.Warn else LabTone.Ok,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            if (analysing) {
                Spacer(Modifier.height(Space.m))
                ProgressHint(elapsedSeconds)
            }
        },
        actions = {
            PillAction(
                text = if (analysing) "分析中…" else "运行分析",
                onClick = onAnalyse,
                enabled = !analysing && session != null,
                icon = if (analysing) LabIcon.Refresh else LabIcon.Play,
            )
            PillAction(
                text = "导出 JSON",
                onClick = onExport,
                primary = false,
                enabled = report != null && !analysing,
                icon = LabIcon.Export,
            )
        },
    )
}

@Composable
private fun ProgressHint(elapsedSeconds: Int) {
    // Indeterminate-style fill: the analyzer reports no progress, so never pretend a real percentage.
    val transition = rememberInfiniteTransition(label = "quality-progress")
    val fraction by transition.animateFloat(
        initialValue = 0.12f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
        label = "quality-progress-fraction",
    )
    ProgressBar(
        value = fraction,
        tone = LabTone.Accent,
        label = "正在解析 CSV · IO 线程执行",
        trailing = "已用 " + Fmt.duration(elapsedSeconds.toDouble()),
    )
}

// ---------------------------------------------------------------------------------------------
// Session picker
// ---------------------------------------------------------------------------------------------

@Composable
private fun SessionPicker(
    sessions: List<SessionSummary>,
    loading: Boolean,
    analysing: Boolean,
    selectedSession: SessionSummary?,
    showAll: Boolean,
    onRefresh: () -> Unit,
    onToggleAll: () -> Unit,
    onSelect: (SessionSummary) -> Unit,
    onGoRecord: () -> Unit,
) {
    SectionHeader(
        title = "选择会话",
        subtitle = if (loading) "读取本地会话目录…" else "共 " + sessions.size + " 个 · 默认选中最新会话",
        icon = LabIcon.Database,
        actionLabel = "刷新",
        onAction = onRefresh,
    )
    Spacer(Modifier.height(Space.m))
    when {
        loading -> GlassPanel { LoadingState("读取本地会话…") }
        sessions.isEmpty() -> GlassPanel {
            EmptyState(
                title = "还没有可分析的会话",
                message = "质量分析只读取本地真实数据。先在「采集」页完成一次会话，再回到这里。",
                icon = LabIcon.Database,
                actionLabel = "去采集",
                onAction = onGoRecord,
            )
        }
        else -> GlassPanel(padding = Space.l) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                val listed = if (showAll) sessions else sessions.take(8)
                listed.forEach { session ->
                    PillChip(
                        text = sessionTimeLabel(session),
                        selected = session.directory == selectedSession?.directory,
                        enabled = !analysing,
                        onClick = { onSelect(session) },
                        trailingText = Fmt.duration(session.durationSeconds),
                    )
                }
                if (sessions.size > 8) {
                    PillChip(
                        text = if (showAll) "收起" else "全部 " + sessions.size,
                        selected = showAll,
                        enabled = !analysing,
                        onClick = onToggleAll,
                    )
                }
            }
            selectedSession?.let { session ->
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "${session.sessionId} · ${Fmt.duration(session.durationSeconds)}",
                    detail = "会话 ID：${session.sessionId}\n" +
                        "开始时间：${Fmt.localTime(session.startUtcMillis)}\n" +
                        "时长 / 行数：${Fmt.duration(session.durationSeconds)} · ${session.totalRows} 行\n" +
                        "大小 / 状态：${Fmt.bytes(session.totalBytes)} · " +
                        (if (session.completedCleanly) "正常结束" else "未正常结束") + "\n" +
                        "目录：${session.directory}",
                    detailTitle = "当前会话详情",
                    tone = LabTone.Neutral,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Tab 0: overview
// ---------------------------------------------------------------------------------------------

@Composable
private fun OverviewTab(
    report: QualityReport,
    channels: List<ChannelQuality>,
    onOpenIntegrity: () -> Unit,
) {
    val totalDrops = channels.sumOf { it.queueDropped }
    val totalWriteErrors = channels.sumOf { it.writeErrors }
    val totalNonFinite = channels.sumOf { it.nonFiniteValues }
    val rates = channels.mapNotNull { channel ->
        channel.observedRateHz?.takeIf { it.isFinite() && it > 0.0 }
    }
    val jitters = channels.mapNotNull { channel ->
        val mean = channel.interval.meanNanos
        val std = channel.interval.stdNanos
        if (mean != null && std != null && mean > 0.0 && std.isFinite()) std / mean * 100.0 else null
    }
    val avgRate = if (rates.isEmpty()) null else rates.average()
    val avgJitter = if (jitters.isEmpty()) null else jitters.average()
    val biasMagnitudes = channels.mapNotNull { channel ->
        channel.staticBiasEstimate?.let { bias -> sqrt(bias.sumOf { it * it }) }
    }
    val problemCodes = report.integrityEventCodes.entries
        .filter { entry ->
            val tone = eventTone(entry.key)
            tone == LabTone.Warn || tone == LabTone.Bad
        }
        .sortedByDescending { it.value }

    // ---- 三个横向分布卡：采样率 / 间隔抖动 / 静态零偏 ---------------------------------------
    SparkStatCard(
        label = "采样率",
        value = if (avgRate == null) "--" else Fmt.number(avgRate, 2),
        unit = "Hz",
        hint = "连续通道均值",
        spark = rates.map { it.toFloat() },
        tone = LabTone.Ok,
    )
    Spacer(Modifier.height(Space.m))
    SparkStatCard(
        label = "间隔抖动",
        value = if (avgJitter == null) "--" else Fmt.number(avgJitter, 1),
        unit = "%",
        hint = "σ / mean 均值",
        spark = jitters.map { it.toFloat() },
        tone = if ((avgJitter ?: 0.0) > 25.0) LabTone.Warn else LabTone.Ok,
    )
    Spacer(Modifier.height(Space.m))
    SparkStatCard(
        label = "静态零偏",
        value = "${biasMagnitudes.size}",
        unit = "通道",
        hint = "三轴零偏向量模长",
        spark = biasMagnitudes.map { it.toFloat() },
        tone = LabTone.Info,
    )

    // ---- 异常事件：≤5 条 + 查看全部 --------------------------------------------------------
    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "异常事件",
        subtitle = if (problemCodes.isEmpty()) "无 WARN / ERROR 级别事件" else "${problemCodes.size} 种异常码 · 按次数排序",
        icon = LabIcon.Warning,
        actionLabel = "查看全部",
        onAction = onOpenIntegrity,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        if (problemCodes.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TagChip(text = "OK", tone = LabTone.Ok)
                Spacer(Modifier.width(Space.s))
                Text(
                    "没有 WARN / ERROR 级别的完整性事件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            problemCodes.take(5).forEachIndexed { index, entry ->
                if (index > 0) {
                    Spacer(Modifier.height(Space.xs))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    ToneTag(entry.key, eventTone(entry.key))
                    Spacer(Modifier.weight(1f))
                    MonoText(entry.value.toString() + " 次", tone = eventTone(entry.key))
                }
            }
            if (problemCodes.size > 5) {
                Spacer(Modifier.height(Space.xs))
                Caption("其余 ${problemCodes.size - 5} 种异常码见「完整性」子视图。")
            }
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "丢弃 $totalDrops · 写错误 $totalWriteErrors · 非有限 $totalNonFinite",
            detail = "队列丢弃与写错误来自采集写入队列的计数（通道级），非有限值指 CSV 中 NaN/Inf 的个数。" +
                "\n\n判定口径：on-change 传感器不适用连续采样丢帧判据；静态零偏为静止段三轴均值，" +
                "未经六位置标定 / 温度补偿 / Allan 方差验证，不得用于精密解算。",
            detailTitle = "异常与判定口径",
            tone = if (totalDrops > 0L || totalWriteErrors > 0L || totalNonFinite > 0) LabTone.Warn else LabTone.Ok,
        )
    }

    // ---- 折叠：总体结论 / 通道摘要 / 判定口径 ------------------------------------------------
    Spacer(Modifier.height(Space.section))
    CollapsibleCard(
        title = "报告总体结论",
        subtitle = "${report.overallNotes.size} 条 · overall_notes 原文",
        icon = LabIcon.Info,
    ) {
        if (report.overallNotes.isEmpty()) {
            Caption("报告未给出总体结论。")
        } else {
            report.overallNotes.forEachIndexed { index, note ->
                if (index > 0) Spacer(Modifier.height(Space.xs))
                Caption("• $note")
            }
        }
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "通道摘要",
        subtitle = "${channels.size} 个 CSV 通道 · 样本 / 频率 / 间隔 / 完整性",
        icon = LabIcon.Layers,
    ) {
        if (channels.isEmpty()) {
            Caption("该会话没有任何可分析的 CSV 通道。")
        } else {
            DataTable(
                headers = listOf("通道", "样本", "实测Hz", "间隔mean", "P95", "重复", "逆序", "长隔", "丢弃"),
                rows = channels.map { channel ->
                    listOf(
                        channel.channelKey,
                        channel.sampleCount.toString(),
                        hzCell(channel),
                        msCell(channel.interval.meanNanos),
                        msCell(channel.interval.p95Nanos),
                        channel.duplicateTimestamps.toString(),
                        channel.outOfOrderTimestamps.toString(),
                        channel.longGaps.toString(),
                        channel.queueDropped.toString(),
                    )
                },
                weights = listOf(2.2f, 1.1f, 1.1f, 1.2f, 1.1f, 0.8f, 0.8f, 0.8f, 0.8f),
                maxRows = 0,
            )
        }
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "判定口径与数据说明",
        subtitle = "技术细节 · 报告文件与总样本",
        icon = LabIcon.Info,
    ) {
        Caption(QualityAnalyzer.NO_HARDWARE_SEQUENCE_NOTE)
        Spacer(Modifier.height(Space.xs))
        Caption("on-change 传感器不适用连续采样丢帧判据，其频率只作为事件间隔提示，不代表采样周期。")
        Spacer(Modifier.height(Space.xs))
        Caption("静态零偏为静止段三轴均值，未经六位置标定 / 温度补偿 / Allan 方差验证，不得用于精密解算。")
        Spacer(Modifier.height(Space.s))
        KeyValueRow("总样本", channels.sumOf { it.sampleCount }.toString() + " 条")
        KeyValueRow(
            "报告文件",
            QualityAnalyzer.QUALITY_JSON_REL + " · " + QualityAnalyzer.QUALITY_TEXT_REL,
            mono = false,
        )
    }
}

/** 卡片：大数字 + 横向分布迷你曲线（每个 CSV 通道一个点）。 */
@Composable
private fun SparkStatCard(
    label: String,
    value: String,
    unit: String,
    hint: String,
    spark: List<Float>,
    tone: LabTone,
) {
    GlassPanel(padding = Space.l) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            DisplayStat(
                label = label,
                value = value,
                unit = unit,
                hint = hint,
                modifier = Modifier.weight(1f),
            )
            if (spark.size > 1) {
                Spacer(Modifier.width(Space.m))
                MiniSparkline(
                    values = spark,
                    tone = tone,
                    modifier = Modifier.width(96.dp).height(40.dp),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Tab 1: per channel statistics
// ---------------------------------------------------------------------------------------------

@Composable
private fun ChannelTab(channels: List<ChannelQuality>, selectedRel: String?, onSelect: (String) -> Unit) {
    if (channels.isEmpty()) {
        GlassPanel {
            EmptyState(
                title = "没有通道数据",
                message = "该会话目录中没有任何可分析的 CSV 文件（imu / environment / gnss / camera / system）。",
                icon = LabIcon.Layers,
            )
        }
        return
    }
    val effective = channels.firstOrNull { it.relPath == selectedRel } ?: channels.first()

    SectionHeader(
        title = "选择通道",
        subtitle = "共 " + channels.size + " 个通道 · 点击切换",
        icon = LabIcon.Layers,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel(padding = Space.m) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            channels.forEach { channel ->
                PillChip(
                    text = channel.channelKey,
                    selected = channel.relPath == effective.relPath,
                    onClick = { onSelect(channel.relPath) },
                    trailingText = if (channel.isOnChangeSensor) "事件" else null,
                )
            }
        }
    }

    Spacer(Modifier.height(Space.m))
    ChannelDetail(channel = effective)
}

@Composable
private fun ChannelDetail(channel: ChannelQuality) {
    val rate = channel.observedRateHz?.takeIf { it.isFinite() }
    val problemTotal = channel.queueDropped + channel.writeErrors
    val visibleNotes = channel.notes.filterNot { it == QualityAnalyzer.NO_HARDWARE_SEQUENCE_NOTE }

    // ---- 摘要卡：频率 / 样本 / 丢弃 --------------------------------------------------------
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    channel.channelKey,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    channel.relPath,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TagChip(
                text = channel.modality?.labelZh ?: "未知",
                tone = modalityTone(channel.modality),
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            DisplayStat(
                label = "实际频率",
                value = when {
                    channel.isOnChangeSensor -> "事件"
                    rate == null -> "--"
                    else -> Fmt.number(rate, 2)
                },
                unit = if (channel.isOnChangeSensor) null else "Hz",
                tone = rateTone(channel),
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "样本数",
                value = channel.sampleCount.toString(),
                unit = "条",
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "丢弃 / 写错误",
                value = problemTotal.toString(),
                unit = "条",
                tone = if (problemTotal > 0L) LabTone.Bad else LabTone.Ok,
                modifier = Modifier.weight(1f),
            )
        }
        if (channel.isOnChangeSensor) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "on-change · 事件驱动",
                detail = "该通道是 on-change 传感器：频率只作事件间隔提示，不代表采样周期；" +
                    "不适用连续采样丢帧判据。",
                tone = LabTone.Info,
            )
        }
    }

    // ---- 折叠：采样间隔 / 完整性与值统计 / 静态零偏 / 备注 ----------------------------------
    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "采样间隔",
        subtitle = "mean / median / std / P95 / min-max · 毫秒",
        icon = LabIcon.Waveform,
    ) {
        KeyValueRow("mean", msText(channel.interval.meanNanos))
        KeyValueRow("median", msText(channel.interval.medianNanos))
        KeyValueRow("std", msText(channel.interval.stdNanos))
        KeyValueRow("P95", msText(channel.interval.p95Nanos))
        KeyValueRow(
            "min / max",
            msText(channel.interval.minNanos?.toDouble()) + " / " + msText(channel.interval.maxNanos?.toDouble()),
        )
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "完整性与值统计",
        subtitle = "时间戳 / 非有限值 / 传感器元数据 / 逐列统计",
        icon = LabIcon.Shield,
    ) {
        KeyValueRow(
            "重复 / 逆序时间戳",
            channel.duplicateTimestamps.toString() + " / " + channel.outOfOrderTimestamps,
            tone = if (channel.duplicateTimestamps > 0 || channel.outOfOrderTimestamps > 0) LabTone.Warn else LabTone.Neutral,
        )
        KeyValueRow(
            "长间隔（疑似间隙）",
            channel.longGaps.toString(),
            tone = if (channel.longGaps > 0) LabTone.Warn else LabTone.Neutral,
        )
        KeyValueRow(
            "非有限值",
            channel.nonFiniteValues.toString(),
            tone = if (channel.nonFiniteValues > 0) LabTone.Warn else LabTone.Neutral,
        )
        KeyValueRow("传感器 / 单位", (channel.sensorName ?: "未知") + " · " + (channel.units ?: "未知"), mono = false)
        KeyValueRow("on-change", if (channel.isOnChangeSensor) "是（事件驱动，不判连续采样丢帧）" else "否", mono = false)
        Spacer(Modifier.height(Space.s))
        if (channel.valueColumns.isEmpty()) {
            Caption("该文件没有可统计的数值列（v* / b* 或已知 GNSS / 相机列）。")
        } else {
            DataTable(
                headers = listOf("列", "mean", "std", "min", "max"),
                rows = channel.valueColumns.mapIndexed { index, name ->
                    val stats = channel.valueStats.getOrNull(index)
                    listOf(
                        name,
                        fmt4(stats?.mean),
                        fmt4(stats?.stdDev),
                        fmt4(stats?.min),
                        fmt4(stats?.max),
                    )
                },
                weights = listOf(1.2f, 1f, 1f, 1f, 1f),
                maxRows = 0,
            )
        }
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "静态零偏估计",
        subtitle = "静止段三轴均值 · 未经六位置 / 温度补偿验证",
        icon = LabIcon.Target,
    ) {
        val bias = channel.staticBiasEstimate
        if (bias == null) {
            Caption("未给出静态零偏估计（样本不足 / 未检测到静态段，原因见备注）。")
        } else {
            MonoText("[" + bias.joinToString(", ") { Fmt.number(it, 6) } + "]", tone = LabTone.Info)
        }
        channel.staticBiasNote?.let { note ->
            Spacer(Modifier.height(Space.xxs))
            Caption(note)
        }
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "通道备注",
        subtitle = "${visibleNotes.size} 条 · 判据与告警",
        icon = LabIcon.Info,
    ) {
        Caption(QualityAnalyzer.NO_HARDWARE_SEQUENCE_NOTE)
        visibleNotes.forEachIndexed { index, note ->
            Spacer(Modifier.height(Space.xs))
            Caption((index + 1).toString() + ". " + note)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Tab 2: GNSS and camera
// ---------------------------------------------------------------------------------------------

@Composable
private fun LocationVisionTab(report: QualityReport) {
    val gnss = report.gnss
    val gnssHasData = gnss.locationFixes > 0 || gnss.satelliteObservations > 0 ||
        gnss.measurementRows > 0 || gnss.clockRows > 0 || gnss.nmeaRows > 0

    SectionHeader(title = "GNSS 质量", subtitle = "定位 / 卫星 / C-N0 / 原始观测", icon = LabIcon.Satellite)
    Spacer(Modifier.height(Space.s))
    if (!gnssHasData) {
        GlassPanel {
            EmptyState(
                title = "没有 GNSS 观测",
                message = "该会话未获得有效 GNSS 数据（可能为室内采集）。请到室外复测，报告不会伪造定位结果。",
                icon = LabIcon.Satellite,
            )
        }
    } else {
        val cn0 = gnss.cn0
        GlassPanel {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "定位次数",
                    value = gnss.locationFixes.toString(),
                    unit = "次",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "卫星观测",
                    value = gnss.satelliteObservations.toString(),
                    unit = "行",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "参与定位",
                    value = gnss.usedInFixObservations.toString(),
                    unit = "行",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "C/N0 中位数",
                    value = if (cn0 == null) "--" else Fmt.number(cn0.medianDbHz, 1),
                    unit = "dBHz",
                    tone = cn0Tone(cn0?.medianDbHz),
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "定位间隔 " + msValueText(gnss.meanFixIntervalMs) + " / P95 " + msValueText(gnss.p95FixIntervalMs),
                detail = "原始测量行：${gnss.measurementRows} · ADR 有效：${gnss.adrValidRows} · 伪距有效：${gnss.pseudorangeValidRows}" +
                    "\n时钟快照行：${gnss.clockRows} · 硬件时钟跳变：${gnss.clockDiscontinuities} · NMEA 行：${gnss.nmeaRows}" +
                    "\n星座分布（观测行）：" + gnss.constellations.entries.joinToString("、") { it.key + " ${it.value}" },
                detailTitle = "GNSS 定位与原始观测",
                tone = if (gnss.clockDiscontinuities > 0) LabTone.Warn else LabTone.Info,
            )
        }

        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "C/N0 按星座",
            subtitle = "各星座 C/N0 中位数 · 无有效观测则为空",
            icon = LabIcon.Gauge,
        ) {
            val bars = gnss.cn0ByConstellation.entries.sortedBy { it.key }
            if (bars.isEmpty()) {
                Caption("无有效 C/N0 观测（cn0_dbhz > 0 的行为 0）。")
            } else {
                LabBarChart(
                    values = bars.map { it.value.medianDbHz },
                    labels = bars.map { it.key },
                    colors = LocalLabColors.current.chart,
                    maxValue = 55.0,
                    unit = "dBHz",
                    height = 130.dp,
                )
            }
        }

        if (gnss.notes.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            CollapsibleCard(
                title = "GNSS 备注",
                subtitle = "${gnss.notes.size} 条 · 判据与告警",
                icon = LabIcon.Info,
            ) {
                gnss.notes.forEachIndexed { index, note ->
                    Spacer(Modifier.height(Space.xs))
                    Caption((index + 1).toString() + ". " + note)
                }
            }
        }
    }

    Spacer(Modifier.height(Space.section))
    val camera = report.camera
    SectionHeader(title = "相机质量", subtitle = "帧率 / 时间戳来源 / 元数据", icon = LabIcon.Camera)
    Spacer(Modifier.height(Space.s))
    if (camera.frames == 0) {
        GlassPanel {
            EmptyState(
                title = "没有相机帧",
                message = "该会话未写入 camera/frames.csv：采集时未启用相机或相机启动失败。",
                icon = LabIcon.Camera,
            )
        }
    } else {
        GlassPanel {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "帧数",
                    value = camera.frames.toString(),
                    unit = "帧",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "观测帧率",
                    value = if (camera.observedFps == null) "--" else Fmt.number(camera.observedFps, 2),
                    unit = "fps",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.m))
            DisplayStat(
                label = "总字节",
                value = Fmt.bytes(camera.totalBytes),
                hint = "camera/frames.csv 内帧总计",
            )
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "时间戳来源已知 " + camera.timestampSourceKnownFrames + " / " + camera.frames,
                detail = "帧间隔 mean / median / P95：${msValueText(camera.meanIntervalMs)} / " +
                    "${msValueText(camera.medianIntervalMs)} / ${msValueText(camera.p95IntervalMs)}" +
                    "\n重复 / 逆序 / 长间隔：${camera.duplicateTimestamps} / ${camera.outOfOrderTimestamps} / ${camera.longGaps}" +
                    "\nCaptureResult 匹配帧：${camera.captureResultMatchedFrames} / ${camera.frames} · " +
                    "曝光元数据帧：${camera.exposureMetadataFrames} / ${camera.frames}",
                detailTitle = "相机帧间隔与元数据",
                tone = if (camera.timestampSourceKnownFrames < camera.frames) LabTone.Warn else LabTone.Info,
            )
        }

        if (camera.notes.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            CollapsibleCard(
                title = "相机备注",
                subtitle = "${camera.notes.size} 条 · 判据与告警",
                icon = LabIcon.Info,
            ) {
                camera.notes.forEachIndexed { index, note ->
                    Spacer(Modifier.height(Space.xs))
                    Caption((index + 1).toString() + ". " + note)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Tab 3: integrity + reserved algorithms + report text
// ---------------------------------------------------------------------------------------------

@Composable
private fun IntegrityTab(report: QualityReport) {
    val codes = report.integrityEventCodes
    val problems = codes.entries
        .filter { entry ->
            val tone = eventTone(entry.key)
            tone == LabTone.Warn || tone == LabTone.Bad
        }
        .sortedByDescending { it.value }
    val allCodes = codes.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })

    SectionHeader(title = "完整性事件", subtitle = "system/events.csv · 事件码计数", icon = LabIcon.Shield)
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            DisplayStat(
                label = "事件总数",
                value = report.integrityEvents.toString(),
                unit = "条",
                tone = if (report.integrityEvents > 0) LabTone.Warn else LabTone.Ok,
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "事件码种类",
                value = codes.size.toString(),
                unit = "种",
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "异常码",
                value = problems.size.toString(),
                unit = "种",
                tone = if (problems.isEmpty()) LabTone.Ok else LabTone.Bad,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "级别按事件码关键字推断",
            detail = "WARN / ERROR 级别由事件码关键字推断（QUEUE / WRITE / FAILED / ERROR / DENIED / UNAVAILABLE 等）；" +
                "详细 detail 与时间戳见 system/events.csv，本节不作二次解释。",
            tone = LabTone.Info,
        )
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "全部事件码",
        subtitle = "${allCodes.size} 种 · 按次数排序",
        icon = LabIcon.Layers,
    ) {
        if (allCodes.isEmpty()) {
            Caption("未记录任何完整性事件。")
        } else {
            allCodes.forEachIndexed { index, entry ->
                if (index > 0) {
                    Spacer(Modifier.height(Space.xs))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    ToneTag(entry.key, eventTone(entry.key))
                    Spacer(Modifier.weight(1f))
                    MonoText(entry.value.toString() + " 次", tone = eventTone(entry.key))
                }
            }
        }
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "WARN / ERROR 事件",
        subtitle = if (problems.isEmpty()) "无异常事件" else "${problems.size} 种 · 建议优先排查",
        icon = LabIcon.Warning,
    ) {
        if (problems.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ToneTag("OK", LabTone.Ok)
                Spacer(Modifier.width(Space.s))
                Caption("没有 WARN / ERROR 级别的完整性事件。")
            }
        } else {
            problems.forEachIndexed { index, entry ->
                if (index > 0) {
                    Spacer(Modifier.height(Space.xs))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    ToneTag(entry.key, eventTone(entry.key))
                    Spacer(Modifier.weight(1f))
                    MonoText(entry.value.toString() + " 次", tone = eventTone(entry.key))
                }
            }
        }
    }

    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "预留算法接口",
        subtitle = "V1.0 全部 RESERVED · 不产生数值结果",
        icon = LabIcon.Sliders,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        AlgorithmRegistry.descriptors().forEachIndexed { index, descriptor ->
            if (index > 0) {
                Spacer(Modifier.height(Space.s))
                LabDivider()
                Spacer(Modifier.height(Space.s))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    descriptor.displayNameZh,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(Space.s))
                ToneTag(descriptor.status.labelZh, LabTone.Neutral)
            }
            Spacer(Modifier.height(Space.xxs))
            Text(
                descriptor.descriptionZh,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "算法输入 / 输出契约",
        subtitle = "V1.x 预留接口定义",
        icon = LabIcon.Layers,
    ) {
        AlgorithmRegistry.descriptors().forEachIndexed { index, descriptor ->
            if (index > 0) {
                Spacer(Modifier.height(Space.s))
                LabDivider()
                Spacer(Modifier.height(Space.s))
            }
            Text(
                descriptor.displayNameZh,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(Space.xxs))
            Caption("输入：" + descriptor.requiredInputs.joinToString("；"))
            Spacer(Modifier.height(Space.xxs))
            Caption("输出：" + descriptor.outputs.joinToString("；"))
        }
    }

    if (report.textReport.isNotBlank()) {
        Spacer(Modifier.height(Space.s))
        ReportTextCollapsible(report.textReport)
    }
}

@Composable
private fun ReportTextCollapsible(text: String) {
    val lab = LocalLabColors.current
    CollapsibleCard("报告原文", "quality_report.txt · 纯文本", icon = LabIcon.Database) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .clip(RoundedCornerShape(Radius.xs))
                .background(lab.surfaceAlt)
                .padding(Space.s),
        ) {
            Text(
                text,
                style = LabType.monoMicro,
                color = lab.monoText,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Health helpers
// ---------------------------------------------------------------------------------------------

/** 无采样异常的通道占比；null = 没有可分析的通道（不显示 0%，也不伪造分数）。 */
private fun channelHealth(channels: List<ChannelQuality>): Float? {
    if (channels.isEmpty()) return null
    val healthy = channels.count { it.isHealthy() }
    return healthy.toFloat() / channels.size.toFloat()
}

private fun ChannelQuality.isHealthy(): Boolean =
    queueDropped == 0L && writeErrors == 0L && nonFiniteValues == 0 &&
        duplicateTimestamps == 0 && outOfOrderTimestamps == 0 && longGaps == 0


/** Hero 内的紧凑统计格：标签在上、数值在下，固定行高（避免 display 行高造成值悬空）。 */
@Composable
private fun HeroStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    unit: String? = null,
    tone: LabTone = LabTone.Neutral,
) {
    Column(modifier) {
        Text(
            label.uppercase(),
            style = LabType.eyebrow,
            color = LocalLabColors.current.textTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = LabType.monoLarge,
                color = if (tone == LabTone.Neutral) MaterialTheme.colorScheme.onSurface else toneColor(tone),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (unit != null) {
                Spacer(Modifier.width(3.dp))
                Text(
                    unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Formatting helpers
// ---------------------------------------------------------------------------------------------

private fun sessionTimeLabel(session: SessionSummary): String {
    val time = Fmt.localTime(session.startUtcMillis)
    val afterDate = time.substringAfter(" ")
    return if (afterDate.isEmpty()) time else afterDate
}

private fun rateTone(channel: ChannelQuality): LabTone {
    if (channel.isOnChangeSensor) return LabTone.Neutral
    val rate = channel.observedRateHz
    if (rate == null || !rate.isFinite() || rate <= 0.0) return LabTone.Warn
    return LabTone.Ok
}

private fun cn0Tone(medianDbHz: Double?): LabTone {
    if (medianDbHz == null || medianDbHz.isNaN()) return LabTone.Neutral
    return when {
        medianDbHz >= 35.0 -> LabTone.Ok
        medianDbHz >= 20.0 -> LabTone.Warn
        else -> LabTone.Bad
    }
}

private fun eventTone(code: String): LabTone {
    return when {
        code.contains("ERROR") -> LabTone.Bad
        code.contains("ABNORMAL") -> LabTone.Bad
        code.contains("DENIED") -> LabTone.Bad
        code.contains("UNAVAILABLE") -> LabTone.Warn
        code.contains("LOW") -> LabTone.Bad
        code.contains("QUEUE") -> LabTone.Warn
        code.contains("WRITE") -> LabTone.Warn
        code.contains("FAILED") -> LabTone.Warn
        code.contains("STARTED") -> LabTone.Ok
        code.contains("STOPPED") -> LabTone.Ok
        else -> LabTone.Info
    }
}

private fun modalityTone(modality: Modality?): LabTone = when (modality) {
    Modality.IMU -> LabTone.Info
    Modality.ENVIRONMENT -> LabTone.Ok
    Modality.GNSS -> LabTone.Accent
    Modality.CAMERA -> LabTone.Warn
    Modality.SYSTEM -> LabTone.Neutral
    null -> LabTone.Neutral
}

private fun hzCell(channel: ChannelQuality): String {
    if (channel.isOnChangeSensor) return "事件"
    val rate = channel.observedRateHz
    if (rate == null || !rate.isFinite()) return "--"
    return Fmt.number(rate, 2)
}

private fun msCell(nanos: Double?): String {
    if (nanos == null || nanos.isNaN() || nanos.isInfinite()) return "--"
    return Fmt.number(nanos / 1_000_000.0, 2)
}

private fun msText(nanos: Double?): String {
    if (nanos == null || nanos.isNaN() || nanos.isInfinite()) return "-- ms"
    return Fmt.number(nanos / 1_000_000.0, 3) + " ms"
}

private fun msValueText(millis: Double?): String {
    if (millis == null || millis.isNaN() || millis.isInfinite()) return "-- ms"
    return Fmt.number(millis, 2) + " ms"
}

private fun fmt4(value: Double?): String {
    if (value == null || value.isNaN() || value.isInfinite()) return "--"
    return Fmt.number(value, 4)
}
