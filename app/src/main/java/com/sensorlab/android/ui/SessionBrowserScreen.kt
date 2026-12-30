@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.sensorlab.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.ensureActive
import com.sensorlab.android.quality.QualityAnalyzer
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.SessionSummary
import com.sensorlab.android.core.storage.SessionExporter
import com.sensorlab.android.core.storage.SessionRepository
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.toneColor
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Session history browser (UI V2 "Aurora").
 *
 * Hero = session count + total size, then a filter row and one card per session: first line name +
 * date, metrics line, export / delete icon buttons on the right. File structure and the quality
 * report stay behind the per-card expander; the storage/CSV explanation lives in an InfoLine sheet.
 */
@Composable
fun SessionBrowserScreen(app: SensorLabApplication, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val nav = LocalLabNavigation.current
    val scope = rememberCoroutineScope()
    var sessions by remember { mutableStateOf<List<SessionSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var refresh by remember { mutableIntStateOf(0) }
    var filter by remember { mutableStateOf("全部") }
    var expanded by remember { mutableStateOf<String?>(null) }
    var filesOfExpanded by remember { mutableStateOf<List<SessionRepository.SessionFileEntry>>(emptyList()) }
    var filesLoading by remember { mutableStateOf(false) }
    var qualityText by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var analyzingSession by remember { mutableStateOf<String?>(null) }
    val exportCancelled = remember { java.util.concurrent.atomic.AtomicBoolean() }
    val exportProgress = remember { kotlinx.coroutines.flow.MutableStateFlow(0) }
    val percentage by exportProgress.collectAsState()
    var pendingExport by remember { mutableStateOf<File?>(null) }
    var pendingDelete by remember { mutableStateOf<File?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val dir = pendingExport
        pendingExport = null
        if (uri == null || dir == null) {
            message = "已取消导出"
        } else {
            exportCancelled.set(false)
            exportProgress.value = 0
            exporting = true
            scope.launch {
                val result = try {
                    withContext(Dispatchers.IO) {
                        val exportContext = coroutineContext
                        SessionExporter.exportToUri(
                            context, dir, uri, newlyCreated = true,
                            checkCancelled = {
                                exportContext.ensureActive()
                                if (exportCancelled.get()) {
                                    throw java.util.concurrent.CancellationException()
                                }
                            },
                            onProgress = { exportProgress.value = it },
                        )
                    }
                } catch (e: java.util.concurrent.CancellationException) {
                    coroutineContext.ensureActive()
                    message = e.message ?: "已取消导出"
                    return@launch
                } finally {
                    exporting = false
                }
                message = if (result.success) {
                    "导出成功 · " + result.entries + " 个文件 · " + Fmt.bytes(result.bytes)
                } else {
                    "导出失败 · " + result.message
                }
            }
        }
    }

    LaunchedEffect(refresh) {
        loading = true
        sessions = withContext(Dispatchers.IO) { SessionRepository.listSessions(context) }
        loading = false
    }

    val filters = listOf("全部", "惯性", "定位", "相机", "环境", "未完成")
    val filtered = sessions.filter { s ->
        when (filter) {
            "全部" -> true
            "未完成" -> !s.completedCleanly
            "惯性" -> Modality.IMU in s.modalities
            "定位" -> Modality.GNSS in s.modalities
            "相机" -> Modality.CAMERA in s.modalities
            "环境" -> Modality.ENVIRONMENT in s.modalities
            else -> true
        }
    }
    val totalBytes = sessions.sumOf { it.totalBytes }
    val totalRows = sessions.sumOf { it.totalRows }
    val (totalSizeText, totalSizeUnit) = sizeParts(totalBytes)

    Box(modifier.fillMaxSize()) {
        LazyColumn(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = Sizes.contentMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = Space.gutter, vertical = Space.s),
        ) {
            item {
                if (exporting) {
                    LoadingState("正在生成 ZIP · ${percentage}%")
                    TextButton(onClick = { exportCancelled.set(true) }) { Text("取消导出") }
                }
                HeroPanel(
                    eyebrow = "历史数据",
                    title = "会话库",
                    subtitle = "共 " + compactCount(totalRows) + " 行 · 本地存储",
                    status = {
                        IconButtonLab(LabIcon.Refresh, "刷新会话列表", { refresh++ }, size = Sizes.touch)
                    },
                    content = {
                        Row {
                            DisplayStat(
                                label = "会话",
                                value = sessions.size.toString(),
                                unit = "个",
                                modifier = Modifier.weight(1f),
                            )
                            DisplayStat(
                                label = "总大小",
                                value = if (loading) "--" else totalSizeText,
                                unit = totalSizeUnit,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    },
                    actions = {
                        PillAction(
                            text = "开始采集",
                            onClick = { nav.go(LabDest.RECORD) },
                            modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
                            icon = LabIcon.Play,
                        )
                    },
                )

                message?.let { msg ->
                    Spacer(Modifier.height(Space.s))
                    val ok = msg.startsWith("导出成功") || msg.startsWith("已删除") || msg == "质量报告已生成"
                    InfoLine(
                        text = when {
                            msg.startsWith("导出成功") -> "导出完成"
                            msg.startsWith("已删除") -> "会话已删除"
                            msg == "质量报告已生成" -> msg
                            msg.startsWith("质量分析失败") -> "质量分析失败"
                            msg.startsWith("导出失败") || msg.startsWith("删除失败") -> "操作失败"
                            else -> "操作已取消"
                        },
                        detail = msg,
                        tone = if (ok) LabTone.Ok else LabTone.Warn,
                        icon = if (ok) LabIcon.Check else LabIcon.Warning,
                    )
                }

                Spacer(Modifier.height(Space.section))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    filters.forEach { f ->
                        PillChip(
                            text = f,
                            selected = filter == f,
                            onClick = { filter = f },
                            trailingText = if (f == "全部") sessions.size.toString() else null,
                        )
                    }
                }

                Spacer(Modifier.height(Space.section))
            }
            when {
                loading -> {
                    item { GlassPanel { LoadingState("正在读取会话目录…") } }
                }
                filtered.isEmpty() -> item {
                    GlassPanel {
                        EmptyState(
                            title = if (sessions.isEmpty()) "还没有采集会话" else "该筛选下没有会话",
                            message = if (sessions.isEmpty()) {
                                "进入「采集」页或使用总览的快速实验创建第一个会话"
                            } else {
                                "切换筛选条件试试"
                            },
                            icon = LabIcon.Database,
                        )
                        if (sessions.isEmpty()) {
                            Spacer(Modifier.height(Space.m))
                            PillAction(
                                text = "开始采集",
                                onClick = { nav.go(LabDest.RECORD) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touch),
                                icon = LabIcon.Play,
                            )
                        }
                    }
                }
                else -> {
                    items(filtered, key = { it.sessionId }) { session ->
                        SessionRow(
                            session = session,
                            expanded = expanded == session.sessionId,
                            files = if (expanded == session.sessionId) filesOfExpanded else emptyList(),
                            filesLoading = filesLoading && expanded == session.sessionId,
                            qualityText = if (expanded == session.sessionId &&
                                com.sensorlab.android.account.AccountManager.hasFeature("quality")) qualityText else null,
                            onToggle = {
                                if (expanded == session.sessionId) {
                                    expanded = null
                                    filesOfExpanded = emptyList()
                                    qualityText = null
                                } else {
                                    expanded = session.sessionId
                                    filesLoading = true
                                    scope.launch {
                                        val dir = File(session.directory)
                                        filesOfExpanded = withContext(Dispatchers.IO) { SessionRepository.listFiles(dir) }
                                        qualityText = withContext(Dispatchers.IO) {
                                            val q = File(dir, "quality/quality_report.txt")
                                            if (q.exists()) q.readText(Charsets.UTF_8) else null
                                        }
                                        filesLoading = false
                                    }
                                }
                            },
                            onExport = export@{
                                if (exporting || analyzingSession != null) return@export
                                if (!com.sensorlab.android.account.AccountManager.hasFeature("reports")) {
                                    message = "导出失败 · 未获得报告导出授权"
                                    return@export
                                }
                                pendingExport = File(session.directory)
                                exportLauncher.launch(session.sessionId + ".zip")
                            },
                            onAnalyze = analyze@{
                                if (analyzingSession != null || exporting) return@analyze
                                if (!com.sensorlab.android.account.AccountManager.hasFeature("quality")) {
                                    message = "质量分析失败 · 未获得质量分析授权"
                                    return@analyze
                                }
                                analyzingSession = session.sessionId
                                scope.launch {
                                    try {
                                        val report = withContext(Dispatchers.IO) {
                                            val dir = File(session.directory)
                                            check(SessionRepository.manifestFile(dir).isFile) { "会话未封存" }
                                            check(QualityAnalyzer.writeReport(dir, QualityAnalyzer.analyze(dir))) {
                                                "无法写入质量报告，请检查剩余存储空间"
                                            }
                                            File(dir, "quality/quality_report.txt").readText(Charsets.UTF_8)
                                        }
                                        if (expanded == session.sessionId) qualityText = report
                                        message = "质量报告已生成"
                                    } catch (e: java.util.concurrent.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        message = "质量分析失败 · ${e.message}"
                                    } finally {
                                        analyzingSession = null
                                    }
                                }
                            },
                            analyzing = analyzingSession == session.sessionId,
                            onDelete = {
                                if (!exporting && analyzingSession == null) pendingDelete = File(session.directory)
                            },
                        )
                        Spacer(Modifier.height(Space.s))
                    }
                }
            }

            item {
                Spacer(Modifier.height(Space.section))
                InfoLine(
                    text = "导出 ZIP 后在 PC 端读取",
                    detail = "数据保存在 App 私有外部目录：" + SessionStorage.rootDir(context).absolutePath +
                        "。导出 ZIP 后可用数据线或 adb pull 拷到 PC 端，用 pandas / MATLAB / C++ 直接读取 CSV。",
                    tone = LabTone.Info,
                    icon = LabIcon.Info,
                )
                Spacer(Modifier.height(Space.xxl))
            }
        }
    }

    pendingDelete?.let { dir ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除会话") },
            text = { Text("确认永久删除 " + dir.name + " 及其全部数据？该操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { SessionRepository.deleteSession(context, dir) }
                        pendingDelete = null
                        if (expanded == dir.name) {
                            expanded = null
                            filesOfExpanded = emptyList()
                            qualityText = null
                        }
                        refresh++
                        message = if (ok) "已删除 " + dir.name else "删除失败"
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
        )
    }
}

// ---------------------------------------------------------------------------------------------
// One session card
// ---------------------------------------------------------------------------------------------

@Composable
private fun SessionRow(
    session: SessionSummary,
    expanded: Boolean,
    files: List<SessionRepository.SessionFileEntry>,
    filesLoading: Boolean,
    qualityText: String?,
    onToggle: () -> Unit,
    onExport: () -> Unit,
    onAnalyze: () -> Unit,
    analyzing: Boolean,
    onDelete: () -> Unit,
) {
    val lab = LocalLabColors.current
    val (sizeText, sizeUnit) = sizeParts(session.totalBytes)
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    session.sessionId,
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    Fmt.localTime(session.startUtcMillis),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            IconButtonLab(
                icon = LabIcon.Export,
                contentDescription = "导出 " + session.sessionId,
                onClick = onExport,
                size = Sizes.touch,
            )
            IconButtonLab(
                icon = LabIcon.Trash,
                contentDescription = "删除 " + session.sessionId,
                onClick = onDelete,
                tint = toneColor(LabTone.Bad),
                size = Sizes.touch,
            )
        }
        Spacer(Modifier.height(Space.m))
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusPill(
                text = if (session.completedCleanly) "完整" else "未完成",
                tone = if (session.completedCleanly) LabTone.Ok else LabTone.Warn,
                compact = true,
            )
            Spacer(Modifier.weight(1f))
            Text(
                Fmt.duration(session.durationSeconds) + " · " + sizeText + " " + sizeUnit +
                    " · " + compactCount(session.totalRows) + " 行",
                style = LabType.monoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.xs))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.s))
                .clickable(role = Role.Button) { onToggle() }
                .padding(vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (expanded) "收起文件结构" else "文件结构 · 质量报告",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.weight(1f))
            LabIcon(
                if (expanded) LabIcon.ChevronDown else LabIcon.ChevronRight,
                tint = lab.textTertiary,
                size = 16.dp,
            )
        }
        if (expanded) {
            GlassDivider()
            Spacer(Modifier.height(Space.s))
            if (session.modalities.isNotEmpty()) {
                Text(
                    "模态：" + session.modalities.joinToString(" · ") { it.labelZh },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(Space.xs))
            }
            val fileEntries = files.filter { !it.isDirectory }
            Text(
                "文件结构（" + fileEntries.size + " 个文件）",
                style = LabType.eyebrow,
                color = lab.textTertiary,
            )
            Spacer(Modifier.height(Space.xs))
            when {
                filesLoading -> Caption("读取中…")
                fileEntries.isEmpty() -> Caption("目录为空")
                else -> {
                    fileEntries.take(12).forEach { entry ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text(
                                entry.relPath,
                                style = LabType.monoMicro,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                Fmt.bytes(entry.bytes),
                                style = LabType.monoMicro,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (fileEntries.size > 12) {
                        Text(
                            "其余 " + (fileEntries.size - 12) + " 个文件已折叠",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            TextButton(onClick = onAnalyze, enabled = !analyzing && !filesLoading) {
                Text(if (analyzing) "正在分析…" else if (qualityText == null) "生成或重试质量分析" else "重新分析")
            }
            qualityText?.let { report ->
                Spacer(Modifier.height(Space.m))
                Text(
                    "质量报告摘要",
                    style = LabType.eyebrow,
                    color = lab.textTertiary,
                )
                Spacer(Modifier.height(Space.xs))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .clip(RoundedCornerShape(Radius.xs))
                        .background(lab.surfaceAlt)
                        .padding(Space.s),
                ) {
                    Text(
                        report.take(4000),
                        style = LabType.monoMicro.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------------------------

private fun sizeParts(bytes: Long): Pair<String, String> {
    if (bytes < 1024L) return bytes.toString() to "B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var index = 0
    while (value >= 1024.0 && index < units.size - 1) {
        value /= 1024.0
        index++
    }
    val decimals = when {
        value >= 100 -> 0
        value >= 10 -> 1
        else -> 2
    }
    return Fmt.number(value, decimals) to units[index]
}

private fun compactCount(value: Long): String = when {
    value >= 10_000_000L -> Fmt.number(value / 1_000_000.0, 1) + "M"
    value >= 10_000L -> Fmt.number(value / 1_000.0, 1) + "k"
    else -> value.toString()
}
