package com.sensorlab.android.ui.inspector

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.model.MultiCameraAuditReport
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.camera.MultiCameraAudit
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.InfoNote
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 硬件审计页 — 多摄并发能力审计（Phase 2 任务 A，UI V2 重排）。
 *
 * 结构：1 张摘要卡（结论 TagChip + 4 个大数字 + 运行/导出）→ 权限降级提示 →
 * 5 个默认折叠的明细（相机清单 / 声明并发集合 / 实际 open 探测 / 会话上界 / 证据与限制）。
 * 结果只来自 Camera2 运行时事实，三后置镜头同时启用的结论在证据不足时显示「证据不足」，不猜造。
 */
@Composable
fun MultiCameraSection(
    cameraPermissionGranted: Boolean,
    onRequestCameraPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<MultiCameraAuditReport?>(null) }
    var running by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var pendingExport by remember { mutableStateOf<MultiCameraAuditReport?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val snapshot = pendingExport ?: report
        pendingExport = null
        when {
            uri == null -> statusText = "已取消导出"
            snapshot == null -> statusText = "没有可导出的审计结果"
            else -> {
                val outcome = runCatching { writeAuditJson(context, snapshot, uri) }
                statusText = outcome.fold(
                    onSuccess = { bytes -> "已导出 " + Fmt.bytes(bytes) + " · multi_camera_audit.json" },
                    onFailure = { t -> "导出失败：" + t.javaClass.simpleName + ": " + (t.message ?: "无详细信息") },
                )
            }
        }
    }

    fun runAudit(withProbe: Boolean) {
        if (running) return
        running = true
        errorText = null
        statusText = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    MultiCameraAudit.audit(
                        context = context.applicationContext ?: context,
                        cameraPermissionGranted = cameraPermissionGranted,
                        probeConcurrentOpen = withProbe,
                    )
                }
            }
            result.fold(
                onSuccess = {
                    report = it
                    statusText = if (withProbe) "审计完成（含并发 open 探测）" else "声明层审计完成（未做 open 探测）"
                },
                onFailure = { t ->
                    errorText = "审计失败：" + t.javaClass.simpleName + ": " + (t.message ?: "无详细信息")
                },
            )
            running = false
        }
    }

    val current = report
    val threeTone = when (current?.threeRearConcurrentPossible) {
        true -> LabTone.Ok
        false -> LabTone.Bad
        else -> LabTone.Neutral
    }
    val threeLabel = when (current?.threeRearConcurrentPossible) {
        true -> "可并发"
        false -> "不可并发"
        else -> "证据不足"
    }

    Column(modifier.fillMaxWidth()) {
        // ---- 摘要卡 -------------------------------------------------------------------------
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "多摄并发能力审计",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Camera2 运行时事实 · 未探测到即标注证据不足",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TagChip(text = if (current == null) "未审计" else threeLabel, tone = threeTone)
                Spacer(Modifier.width(Space.xs))
                IconButtonLab(
                    icon = LabIcon.Export,
                    contentDescription = "导出多摄审计 JSON",
                    onClick = {
                        if (current != null) {
                            pendingExport = current
                            saveLauncher.launch("multi_camera_audit.json")
                        }
                    },
                    tint = if (current != null && !running) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                    },
                )
            }
            Spacer(Modifier.height(Space.l))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "可见相机",
                    value = current?.appVisibleCameraIds?.size?.toString() ?: "--",
                    unit = "台",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "后置相机",
                    value = current?.rearCameraCount?.toString() ?: "--",
                    unit = "台",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "声明并发集",
                    value = current?.concurrentSetsDeclared?.size?.toString() ?: "--",
                    unit = "组",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "并发 open",
                    value = current?.concurrentOpenAttempts?.size?.toString() ?: "--",
                    unit = "次",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.l))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                PillAction(
                    text = if (running) "审计中…" else "运行审计",
                    onClick = { runAudit(true) },
                    enabled = !running,
                    icon = LabIcon.Refresh,
                )
                PillAction(
                    text = "声明层审计",
                    onClick = { runAudit(false) },
                    primary = false,
                    enabled = !running,
                )
            }
            if (running) {
                Spacer(Modifier.height(Space.s))
                Text(
                    "正在审计（并发 open 探测约需数秒）…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (current != null) {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "审计结论与证据边界",
                    detail = current.verdict +
                        (if (current.evidence.isEmpty()) "" else "\n\n证据：\n" + current.evidence.joinToString("\n")) +
                        (if (current.notes.isEmpty()) "" else "\n\n限制：\n" + current.notes.joinToString("\n")),
                    detailTitle = "多摄并发审计结论",
                    tone = LabTone.Info,
                )
            } else {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "尚未运行审计",
                    detail = "点击「运行审计」开始：结果包含每个 App 可见相机的物理参数、系统声明的可并发集合、" +
                        "实际同时 open 的结果，以及由 StreamConfigurationMap 推导的每相机会话上界。\n\n" +
                        "界面只报告 Camera2 公共 API 的运行时事实：未声明/未探测到的能力一律标注为证据不足，不做推断。",
                    detailTitle = "多摄审计说明",
                    tone = LabTone.Info,
                )
            }
        }

        if (!cameraPermissionGranted) {
            Spacer(Modifier.height(Space.m))
            InfoNote(
                text = "相机权限未授予：可以审计声明层信息，但无法执行实际并发 open 探测。",
                tone = LabTone.Warn,
                action = {
                    LabButton("授予相机权限", onRequestCameraPermission, variant = LabButtonVariant.Secondary)
                },
            )
        }
        (errorText ?: statusText)?.let { message ->
            Spacer(Modifier.height(Space.m))
            InfoNote(text = message, tone = if (errorText != null) LabTone.Bad else LabTone.Ok)
        }

        if (current == null) {
            Spacer(Modifier.height(Space.m))
            InfoNote(
                text = "尚无审计结果：运行后这里会出现相机参数、并发证据与会话上界。",
                tone = LabTone.Neutral,
            )
            return@Column
        }

        // ---- 明细：全部默认折叠 -------------------------------------------------------------
        Spacer(Modifier.height(Space.m))
        CollapsibleCard(
            title = "相机清单（App 可见）",
            subtitle = "${current.cameras.size} 台 · 物理 ID / YUV / RAW 上限",
            icon = LabIcon.Camera,
        ) {
            if (current.cameras.isEmpty()) {
                InfoNote(text = "未枚举到相机。", tone = LabTone.Warn)
            } else {
                DataTable(
                    headers = listOf("相机", "面向", "级别", "物理 ID", "最大 YUV", "最大 RAW"),
                    rows = current.cameras.map { camera ->
                        listOf(
                            camera.cameraId,
                            camera.lensFacing,
                            camera.hardwareLevel,
                            if (camera.physicalCameraIds.isEmpty()) "--" else camera.physicalCameraIds.joinToString(","),
                            if (camera.maxYuvWidth > 0) camera.maxYuvWidth.toString() + "x" + camera.maxYuvHeight else "--",
                            if (camera.maxRawWidth > 0) camera.maxRawWidth.toString() + "x" + camera.maxRawHeight else "--",
                        )
                    },
                    weights = listOf(0.6f, 0.8f, 0.9f, 1.2f, 1.2f, 1.2f),
                )
                Spacer(Modifier.height(Space.s))
                for (camera in current.cameras) {
                    KeyValueRow(
                        label = "相机 ${camera.cameraId} 能力",
                        value = (if (camera.supportsRaw) "RAW" else "无RAW") + " / " +
                            (if (camera.supportsManualSensor) "手动传感器" else "无手动") + " / " +
                            (if (camera.logicalMultiCameraDeclared) "LOGICAL_MULTI" else "非逻辑多摄") +
                            " / active ${camera.activeArrayWidth}x${camera.activeArrayHeight}",
                    )
                }
            }
        }

        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "系统声明可并发集合",
            subtitle = "CameraManager.getConcurrentCameraIds()（API 30+）",
            icon = LabIcon.Layers,
        ) {
            if (current.concurrentSetsDeclared.isEmpty()) {
                InfoNote(
                    text = "系统未声明任何可并发的逻辑相机集合（或 API < 30）。这不等于硬件不支持，" +
                        "只说明第三方 App 无法从声明层获得证据。",
                    tone = LabTone.Neutral,
                )
            } else {
                for (set in current.concurrentSetsDeclared) {
                    KeyValueRow(label = "集合", value = set.cameraIds.joinToString(", "))
                }
            }
        }

        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "实际并发 open 探测",
            subtitle = "同时发起 openCamera 并等待回调，超时 / 异常如实记录",
            icon = LabIcon.Record,
        ) {
            if (current.concurrentOpenAttempts.isEmpty()) {
                InfoNote(text = "未执行并发 open 探测（权限不足或没有可探测组合）。", tone = LabTone.Warn)
            } else {
                DataTable(
                    headers = listOf("请求相机", "成功打开", "失败原因", "耗时"),
                    rows = current.concurrentOpenAttempts.map { attempt ->
                        listOf(
                            attempt.requestedCameraIds.joinToString(","),
                            if (attempt.openedCameraIds.isEmpty()) "--" else attempt.openedCameraIds.joinToString(","),
                            if (attempt.failures.isEmpty()) "无" else attempt.failures.entries.joinToString("; ") { it.key + "=" + it.value },
                            attempt.elapsedMs.toString() + " ms",
                        )
                    },
                    weights = listOf(1.0f, 1.0f, 2.0f, 0.9f),
                )
            }
        }

        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "每会话分辨率 / FPS 上界",
            subtitle = "StreamConfigurationMap.getOutputMinFrameDuration 推导 · 非并发流组合保证",
            icon = LabIcon.Gauge,
        ) {
            if (current.perSessionLimits.isEmpty()) {
                InfoNote(text = "未读取到流配置信息。", tone = LabTone.Warn)
            } else {
                DataTable(
                    headers = listOf("相机", "格式", "最大分辨率", "最小帧间隔", "上界 FPS"),
                    rows = current.perSessionLimits.map { limit ->
                        listOf(
                            limit.cameraId,
                            limit.format,
                            limit.maxWidth.toString() + "x" + limit.maxHeight,
                            if (limit.minFrameDurationNsAtMaxSize != null) Fmt.millisNanos(limit.minFrameDurationNsAtMaxSize) else "--",
                            if (limit.maxFpsAtMaxSize != null) Fmt.number(limit.maxFpsAtMaxSize, 2) else "--",
                        )
                    },
                    weights = listOf(0.5f, 1.2f, 1.3f, 1.3f, 0.9f),
                )
                val highSpeed = current.perSessionLimits.filter { it.highSpeedConfigs.isNotEmpty() }
                if (highSpeed.isNotEmpty()) {
                    Spacer(Modifier.height(Space.s))
                    for (limit in highSpeed) {
                        KeyValueRow(
                            label = "相机 ${limit.cameraId} 高速配置",
                            value = limit.highSpeedConfigs.joinToString("; "),
                            valueMaxLines = 4,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "证据与限制",
            subtitle = "本报告只包含可核查的运行时证据",
            icon = LabIcon.Info,
        ) {
            if (current.evidence.isEmpty()) {
                Text(
                    "无证据条目。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                current.evidence.forEach { line ->
                    Text("· " + line, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp))
                }
            }
            if (current.notes.isNotEmpty()) {
                Spacer(Modifier.height(Space.s))
                current.notes.forEach { line ->
                    Text(
                        "· " + line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }
    }
}

private fun writeAuditJson(context: Context, report: MultiCameraAuditReport, uri: Uri): Long {
    val bytes = report.toJson().toJsonString(pretty = true).toByteArray(Charsets.UTF_8)
    val stream = context.contentResolver.openOutputStream(uri)
        ?: throw IllegalStateException("无法打开目标文件输出流（URI 可能已失效）")
    stream.use {
        it.write(bytes)
        it.flush()
    }
    return bytes.size.toLong()
}
