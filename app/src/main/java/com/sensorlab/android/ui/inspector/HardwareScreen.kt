package com.sensorlab.android.ui.inspector

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.model.CapabilityEvidence
import com.sensorlab.android.core.model.HardwareReport
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.inspector.HardwareInspector
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.InfoNote
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.ProgressBar
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatRing
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.components.toneColor
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Per sensor probe budget used by the full audit button. */
private const val PROBE_TIMEOUT_MS = 1500L

/** Number of sensor table rows shown before the list is folded. */
internal const val SENSOR_TABLE_PAGE = 12

/**
 * Process scoped cache of the last completed audit.
 *
 * The screen sits behind the overflow menu and can be disposed at any time (tab switch, rotation).
 * Caching the report here means a finished audit is never thrown away and is not re-run accidentally.
 */
internal object HardwareAuditCache {
    @Volatile
    var latest: HardwareReport? = null

    @Volatile
    var latestFullProbe: Boolean = false

    @Volatile
    var lastElapsedMs: Long = 0L
}

/** Sub views of the hardware audit page. */
private enum class HardwareTab(
    val fullLabel: String,
    val compactLabel: String,
    val icon: LabIcon,
) {
    OVERVIEW("概览", "概览", LabIcon.Overview),
    SENSORS("传感器", "清单", LabIcon.Chip),
    CAMERA("相机", "相机", LabIcon.Camera),
    MULTI("多摄并发", "多摄", LabIcon.Camera),
    GNSS("GNSS", "卫星", LabIcon.Satellite),
    CONNECTIVITY("连接性", "连接", LabIcon.Bluetooth),
    PERMISSIONS("权限", "权限", LabIcon.Shield),
}

private const val EVIDENCE_DETAIL =
    "「全面审计」逐枚传感器注册监听并等待回调：只有真正收到数据才记为「实际收到数据」（A 级证据），" +
        "注册成功但无回调记为「注册无回调」，系统可见但未注册记为「仅枚举」。\n\n" +
        "「快速枚举」不注册监听，证据最高到「App 可枚举」，不会得出「数据可读」的结论。\n\n" +
        "证据分级不推断、不补全：失败与降级逐条写入「审计备注」，并随 JSON 报告一起导出。"

/**
 * 全量硬件审计页（UI V2）。
 *
 * 结构：HeroPanel（一次审计的结论 + 环形完成度 + 4 个关键数 + 主操作）→ 证据分级 InfoLine →
 * 子视图胶囊 → 每个子视图「1 张摘要卡 + 默认折叠的明细」。所有硬件结论均来自
 * HardwareInspector 的真实运行时枚举与注册探针，界面不会推断或补全任何数据。
 */
@Composable
fun HardwareScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var report by remember { mutableStateOf(HardwareAuditCache.latest) }
    var fullProbe by remember { mutableStateOf(HardwareAuditCache.latestFullProbe) }
    var lastElapsedMs by remember { mutableLongStateOf(HardwareAuditCache.lastElapsedMs) }
    var running by remember { mutableStateOf(false) }
    var runningFull by remember { mutableStateOf(HardwareAuditCache.latestFullProbe) }
    var progressDone by remember { mutableIntStateOf(0) }
    var progressTotal by remember { mutableIntStateOf(0) }
    var progressCurrent by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var exportStatus by remember { mutableStateOf<String?>(null) }
    var pendingExport by remember { mutableStateOf<HardwareReport?>(null) }
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    var onlyReceived by rememberSaveable { mutableStateOf(false) }
    var sensorsExpanded by rememberSaveable { mutableStateOf(false) }

    val permissionRequester = rememberPermissionRequester(
        android.Manifest.permission.CAMERA,
        android.Manifest.permission.ACCESS_FINE_LOCATION,
    )

    // Export goes through the Storage Access Framework: the user owns the destination file.
    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        // Fall back to the live state so a rotation while the picker is open cannot lose the report.
        val snapshot = pendingExport ?: report
        pendingExport = null
        when {
            uri == null -> exportStatus = "已取消导出"
            snapshot == null -> exportStatus = "没有可导出的报告"
            else -> scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { writeReportJson(context, snapshot, uri) }
                }
                exportStatus = outcome.fold(
                    onSuccess = { bytes -> "已导出 ${Fmt.bytes(bytes)} · hardware_report.json" },
                    onFailure = { t -> "导出失败：${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}" },
                )
            }
        }
    }

    fun startAudit(full: Boolean) {
        if (running) return
        running = true
        runningFull = full
        message = null
        errorText = null
        exportStatus = null
        progressDone = 0
        progressTotal = 0
        progressCurrent = if (full) "正在枚举传感器并逐个注册探针…" else "正在枚举传感器与各子系统能力…"
        scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val result = withContext(NonCancellable + Dispatchers.IO) {
                    HardwareInspector.inspectWithProgress(
                        context = context.applicationContext ?: context,
                        probeSensors = full,
                        probeTimeoutMs = PROBE_TIMEOUT_MS,
                        onProgress = { done, total, descriptor ->
                            // Probe runs on an IO thread: move state writes to the main thread.
                            mainHandler.post {
                                progressDone = done
                                progressTotal = total
                                progressCurrent = descriptor.channelKey
                            }
                        },
                    )
                }
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                HardwareAuditCache.latest = result
                HardwareAuditCache.latestFullProbe = full
                HardwareAuditCache.lastElapsedMs = elapsed
                report = result
                fullProbe = full
                lastElapsedMs = elapsed
                val dataCount = result.sensors.count { it.evidence == CapabilityEvidence.DATA_RECEIVED }
                message = if (full) {
                    "全面审计完成 · ${result.sensors.size} 枚传感器 · $dataCount 枚实际收到数据"
                } else {
                    "快速枚举完成 · ${result.sensors.size} 枚传感器可见（未注册监听）"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // inspect() never throws by contract; this guards unexpected UI-layer failures only.
                errorText = "审计异常：${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}"
            } finally {
                running = false
                progressCurrent = ""
            }
        }
    }

    fun exportReport() {
        val snapshot = report ?: return
        if (running) return
        pendingExport = snapshot
        val fileName = "hardware_report_" +
            Fmt.utcIsoTime(System.currentTimeMillis()).replace(':', '-') + ".json"
        runCatching { saveLauncher.launch(fileName) }
            .onFailure { errorText = "无法打开系统文件选择器：${it.javaClass.simpleName}: ${it.message ?: "无详细信息"}" }
    }

    val sensors = report?.sensors
    val total = sensors?.size ?: 0
    val dataCount = sensors?.count { it.evidence == CapabilityEvidence.DATA_RECEIVED } ?: 0
    val cameraCount = report?.camera?.cameras?.size ?: 0
    val gnssReady = report?.gnss?.let { it.locationManagerPresent && it.gpsProviderPresent } == true
    val degraded = report?.let {
        it.camera.errorMessage != null || it.gnss.errorMessage != null ||
            it.sensors.any { probe -> probe.errorMessage != null }
    } == true
    val heroTone = when {
        running -> LabTone.Info
        report == null -> LabTone.Neutral
        degraded -> LabTone.Warn
        else -> LabTone.Ok
    }
    val canExport = report != null && !running
    // Local snapshot: delegated state cannot be smart cast, the val can.
    val reportSnapshot = report
    val ringProgress = if (total > 0) dataCount.toFloat() / total.toFloat() else 0f

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.gutter, vertical = Space.m),
    ) {
        // ---- Hero: one audit conclusion + completion ring + primary actions -----------------
        HeroPanel(
            eyebrow = "HARDWARE AUDIT",
            status = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TagChip(
                        text = when {
                            running -> if (runningFull) "全面审计中" else "枚举中"
                            report == null -> "未审计"
                            fullProbe -> "全面审计"
                            else -> "快速枚举"
                        },
                        tone = heroTone,
                    )
                    Spacer(Modifier.width(Space.xs))
                    IconButtonLab(
                        icon = LabIcon.Export,
                        contentDescription = "导出 JSON",
                        onClick = { if (canExport) exportReport() },
                        tint = if (canExport) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                        },
                        size = Sizes.touch,
                    )
                }
            },
            title = when {
                running -> if (runningFull) "正在逐枚验证传感器" else "正在枚举可见硬件"
                report == null -> "尚未执行硬件审计"
                fullProbe -> "$dataCount / $total 枚传感器实际收到数据"
                else -> "$total 枚传感器可枚举 · 未验证读数"
            },
            subtitle = when {
                running -> progressCurrent.ifBlank { "读取系统硬件清单…" }
                reportSnapshot != null -> buildString {
                    append(Fmt.localTime(reportSnapshot.generatedAtUtcMillis))
                    if (lastElapsedMs > 0) append(" · 耗时 $lastElapsedMs ms")
                    if (!fullProbe) append(" · 未注册探针")
                }
                else -> "枚举系统可见硬件，或逐枚注册监听验证数据是否可读"
            },
            content = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatRing(
                        progress = ringProgress,
                        centerValue = if (report == null) "--" else "$dataCount/$total",
                        centerLabel = "收到数据",
                        tone = heroTone,
                        size = Sizes.ringMedium,
                    )
                    Spacer(Modifier.width(Space.xl))
                    Column(Modifier.weight(1f)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            HeroStatTile(
                                label = "传感器",
                                value = if (report == null) "--" else "$total",
                                unit = "枚",
                                modifier = Modifier.weight(1f),
                            )
                            HeroStatTile(
                                label = "A 级证据",
                                value = if (report == null) "--" else "$dataCount",
                                unit = "枚",
                                tone = LabTone.Ok,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Spacer(Modifier.height(Space.m))
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            HeroStatTile(
                                label = "相机",
                                value = if (report == null) "--" else "$cameraCount",
                                unit = "台",
                                modifier = Modifier.weight(1f),
                            )
                            HeroStatTile(
                                label = "GNSS",
                                value = when {
                                    report == null -> "--"
                                    gnssReady -> "可用"
                                    else -> "降级"
                                },
                                tone = if (gnssReady) LabTone.Ok else LabTone.Warn,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                if (running) {
                    Spacer(Modifier.height(Space.m))
                    if (progressTotal > 0) {
                        ProgressBar(
                            value = (progressDone.toFloat() / progressTotal.toFloat()).coerceIn(0f, 1f),
                            tone = LabTone.Info,
                            label = "注册探针",
                            trailing = "$progressDone/$progressTotal",
                        )
                    } else {
                        val transition = rememberInfiniteTransition(label = "audit-enum")
                        val sweep by transition.animateFloat(
                            initialValue = 0.08f,
                            targetValue = 1f,
                            animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
                            label = "audit-sweep",
                        )
                        ProgressBar(value = sweep, tone = LabTone.Info, label = "正在枚举")
                    }
                }
            },
            actions = {
                PillAction(
                    text = "全面审计",
                    onClick = { startAudit(true) },
                    enabled = !running,
                    icon = LabIcon.Play,
                )
                PillAction(
                    text = "快速枚举",
                    onClick = { startAudit(false) },
                    primary = false,
                    enabled = !running,
                    icon = LabIcon.Refresh,
                )
            },
        )

        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "证据分级：枚举 ≠ 实际可读",
            detail = EVIDENCE_DETAIL,
            detailTitle = "证据分级判据",
            tone = LabTone.Info,
        )

        errorText?.let {
            Spacer(Modifier.height(Space.m))
            ErrorState(message = it, onRetry = { startAudit(runningFull) })
        }
        (exportStatus ?: message)?.let { note ->
            Spacer(Modifier.height(Space.m))
            InfoNote(
                text = note,
                tone = if (note.startsWith("已导出") || note.contains("完成")) LabTone.Ok else LabTone.Warn,
                icon = if (note.startsWith("已导出") || note.contains("完成")) LabIcon.Check else LabIcon.Info,
            )
        }

        val current = report
        if (current == null) {
            Spacer(Modifier.height(Space.section))
            GlassPanel(padding = Space.l) {
                if (running) {
                    LoadingState(text = progressCurrent.ifBlank { "正在枚举硬件…" })
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "开始第一次审计",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "快速枚举列硬件，全面审计验证读数",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(Space.m))
                        PillAction(
                            text = "快速枚举",
                            onClick = { startAudit(false) },
                            icon = LabIcon.Refresh,
                        )
                    }
                }
            }
            Spacer(Modifier.height(Space.xxxl))
            return@Column
        }

        Spacer(Modifier.height(Space.section))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 400.dp
            val labels = HardwareTab.entries.map { if (compact) it.compactLabel else it.fullLabel }
            SegmentedControl(
                options = labels,
                selectedIndex = tabIndex.coerceIn(0, HardwareTab.entries.size - 1),
                onSelect = { tabIndex = it },
                modifier = Modifier.fillMaxWidth(),
                scrollable = true,
            )
        }
        Spacer(Modifier.height(Space.m))

        when (HardwareTab.entries[tabIndex.coerceIn(0, HardwareTab.entries.size - 1)]) {
            HardwareTab.OVERVIEW -> OverviewView(
                report = current,
                onOpenPermissions = { tabIndex = HardwareTab.PERMISSIONS.ordinal },
            )
            HardwareTab.SENSORS -> SensorsView(
                sensors = current.sensors,
                fullProbe = fullProbe,
                onlyReceived = onlyReceived,
                onOnlyReceivedChange = { onlyReceived = it },
                expanded = sensorsExpanded,
                onToggleExpanded = { sensorsExpanded = !sensorsExpanded },
            )
            HardwareTab.CAMERA -> CameraView(report = current.camera)
            HardwareTab.MULTI -> MultiCameraSection(
                cameraPermissionGranted = current.permissions.camera,
                onRequestCameraPermission = { permissionRequester.request() },
            )
            HardwareTab.GNSS -> GnssView(report = current.gnss)
            HardwareTab.CONNECTIVITY -> ConnectivityView(audit = current.connectivity)
            HardwareTab.PERMISSIONS -> PermissionsView(
                status = current.permissions,
                onRequestMissing = { permissionRequester.request() },
            )
        }
        Spacer(Modifier.height(Space.xxxl))
    }
}

private fun writeReportJson(context: Context, report: HardwareReport, uri: Uri): Long {
    val bytes = report.toJson().toJsonString(pretty = true).toByteArray(Charsets.UTF_8)
    val stream = context.contentResolver.openOutputStream(uri)
        ?: throw IllegalStateException("无法打开目标文件输出流（URI 可能已失效）")
    stream.use {
        it.write(bytes)
        it.flush()
    }
    return bytes.size.toLong()
}

/**
 * Hero 内的紧凑统计格：标签在上、数值在下，行高固定，避免 [DisplayStat] 的 display 行高
 * 在「--」占位时留下明显空白（真机截图中值看起来悬空）。
 */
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
