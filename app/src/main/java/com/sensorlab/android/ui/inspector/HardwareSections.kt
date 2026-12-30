@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.sensorlab.android.ui.inspector

import android.content.pm.PackageManager
import android.hardware.Sensor
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.model.CameraAuditReport
import com.sensorlab.android.core.model.CameraDeviceAudit
import com.sensorlab.android.core.model.CapabilityEvidence
import com.sensorlab.android.core.model.ConnectivityAudit
import com.sensorlab.android.core.model.GnssAuditReport
import com.sensorlab.android.core.model.HardwareReport
import com.sensorlab.android.core.model.PermissionStatus
import com.sensorlab.android.core.model.SensorProbeReport
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.inspector.ConnectivityAuditor
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.InfoNote
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabBarChart
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.LabDivider
import com.sensorlab.android.ui.components.LiveDot
import com.sensorlab.android.ui.components.MetricTile
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.components.ToneTag
import com.sensorlab.android.ui.components.toneColor
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Space

// =============================================================================================
// Evidence helpers
// =============================================================================================

internal fun evidenceTone(evidence: CapabilityEvidence): LabTone = when (evidence) {
    CapabilityEvidence.UNAVAILABLE -> LabTone.Bad
    CapabilityEvidence.DECLARED -> LabTone.Neutral
    CapabilityEvidence.ENUMERATED -> LabTone.Info
    CapabilityEvidence.PERMISSION_GRANTED -> LabTone.Info
    CapabilityEvidence.REGISTERED -> LabTone.Warn
    CapabilityEvidence.DATA_RECEIVED -> LabTone.Ok
    CapabilityEvidence.QUALITY_VERIFIED -> LabTone.Ok
}

private fun evidenceTagLabel(evidence: CapabilityEvidence): String = when (evidence) {
    CapabilityEvidence.UNAVAILABLE -> "不可用"
    CapabilityEvidence.DECLARED -> "系统声明"
    CapabilityEvidence.ENUMERATED -> "仅枚举"
    CapabilityEvidence.PERMISSION_GRANTED -> "权限已授予"
    CapabilityEvidence.REGISTERED -> "注册无回调"
    CapabilityEvidence.DATA_RECEIVED -> "数据到达"
    CapabilityEvidence.QUALITY_VERIFIED -> "已校验"
}

private class EvidenceLevel(val evidence: CapabilityEvidence, val caption: String)

/** The six verifiable levels; UNAVAILABLE is a conclusion, not a level. */
private val EVIDENCE_LEVELS = listOf(
    EvidenceLevel(CapabilityEvidence.DECLARED, "PackageManager 等系统层声明"),
    EvidenceLevel(CapabilityEvidence.ENUMERATED, "框架 API 枚举到对象"),
    EvidenceLevel(CapabilityEvidence.PERMISSION_GRANTED, "运行时权限已授予"),
    EvidenceLevel(CapabilityEvidence.REGISTERED, "监听注册成功但无回调"),
    EvidenceLevel(CapabilityEvidence.DATA_RECEIVED, "限定窗口内实际收到数据"),
    EvidenceLevel(CapabilityEvidence.QUALITY_VERIFIED, "由质量分析模块独立给出"),
)

// =============================================================================================
// Overview
// =============================================================================================

/**
 * 概览子视图（V2）：首屏只有 1 张「证据分级 4 格」摘要卡，设备 / 权限 / 分布图 / 分级说明 /
 * 系统声明 / 审计备注全部默认折叠，需要时才展开。
 */
@Composable
internal fun OverviewView(report: HardwareReport, onOpenPermissions: () -> Unit) {
    val device = report.device
    val permissions = report.permissions
    val declaredFeatures = report.packageManagerFeatures.count { it.value }
    val total = report.sensors.size
    val dataCount = report.sensors.count { it.evidence == CapabilityEvidence.DATA_RECEIVED }
    val registeredCount = report.sensors.count { it.evidence == CapabilityEvidence.REGISTERED }
    val enumeratedCount = report.sensors.count { it.evidence == CapabilityEvidence.ENUMERATED }
    val unavailableCount = report.sensors.count { it.evidence == CapabilityEvidence.UNAVAILABLE }

    // ---- 首屏摘要卡：证据分级 4 格 ---------------------------------------------------------
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "本次审计证据分布",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "$dataCount / $total 枚实际收到数据",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TagChip(
                text = if (unavailableCount == 0) "无不可用" else "$unavailableCount 枚不可用",
                tone = if (unavailableCount == 0) LabTone.Ok else LabTone.Bad,
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "数据到达",
                value = "$dataCount",
                unit = "枚",
                tone = LabTone.Ok,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "仅注册",
                value = "$registeredCount",
                unit = "枚",
                tone = if (registeredCount > 0) LabTone.Warn else LabTone.Neutral,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "仅枚举",
                value = "$enumeratedCount",
                unit = "枚",
                tone = LabTone.Info,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "不可用",
                value = "$unavailableCount",
                unit = "枚",
                tone = if (unavailableCount > 0) LabTone.Bad else LabTone.Neutral,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "设备详情",
        subtitle = "${device.manufacturer} ${device.model} · API ${device.sdkInt} · 点击展开",
        icon = LabIcon.Memory,
    ) {
        KeyValueRow("系统", "Android ${device.androidRelease} · API ${device.sdkInt}")
        KeyValueRow("安全补丁", device.securityPatch ?: "未报告", valueMaxLines = 1)
        KeyValueRow(
            "SoC / ABI",
            listOfNotNull(device.socManufacturer, device.socModel).joinToString(" ").ifEmpty { "未报告" } +
                " · " + device.primaryAbi,
            valueMaxLines = 2,
        )
        KeyValueRow("内存", "${Fmt.bytes(device.availableRamBytes)} 可用 / ${Fmt.bytes(device.totalRamBytes)}")
        KeyValueRow("存储", "${Fmt.bytes(device.availableStorageBytes)} 可用 / ${Fmt.bytes(device.totalStorageBytes)}")
        KeyValueRow("屏幕", "${device.screenWidthPx}×${device.screenHeightPx} @ ${device.screenDensityDpi}dpi")
        KeyValueRow("语言 / 时区", "${device.locale} · ${device.timeZoneId}", valueMaxLines = 1)
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "权限状态",
        subtitle = "权限层证据 · 授予不等于实际可用",
        icon = LabIcon.Shield,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            StatusPill(
                "相机",
                if (permissions.camera) LabTone.Ok else LabTone.Warn,
                icon = if (permissions.camera) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "精确定位",
                if (permissions.fineLocation) LabTone.Ok else LabTone.Warn,
                icon = if (permissions.fineLocation) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "粗略定位",
                if (permissions.coarseLocation) LabTone.Ok else LabTone.Neutral,
                icon = if (permissions.coarseLocation) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                highRatePillText(permissions),
                highRatePillTone(permissions),
                icon = when {
                    !permissions.highSamplingRateSensorsApplies -> LabIcon.Info
                    permissions.highSamplingRateSensorsGranted -> LabIcon.Check
                    else -> LabIcon.Close
                },
                compact = true,
            )
            StatusPill(
                "通知",
                if (permissions.notification) LabTone.Ok else LabTone.Neutral,
                icon = if (permissions.notification) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        CaptionLines(permissions.storageNote)
        Spacer(Modifier.height(Space.m))
        LabButton(
            text = "查看权限视图",
            onClick = onOpenPermissions,
            variant = LabButtonVariant.Ghost,
            icon = LabIcon.ChevronRight,
        )
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "证据分布图",
        subtitle = "本次审计的传感器证据等级统计",
        icon = LabIcon.TrendUp,
    ) {
        if (report.sensors.isEmpty()) {
            Caption("本次报告没有传感器条目，无法统计证据分布。")
        } else {
            LabBarChart(
                values = listOf(
                    dataCount.toDouble(),
                    registeredCount.toDouble(),
                    enumeratedCount.toDouble(),
                    unavailableCount.toDouble(),
                ),
                labels = listOf("数据到达", "仅注册", "仅枚举", "不可用"),
                colors = LocalLabColors.current.chart,
                unit = "枚",
                showValueLabels = true,
            )
            Spacer(Modifier.height(Space.xs))
            CaptionLines("仅统计传感器条目的证据等级；「不可用」是结论而非等级，详情见「传感器」子视图。")
        }
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "证据分级说明",
        subtitle = "六种可核实等级 · 本页最高「实际收到数据」",
        icon = LabIcon.Layers,
    ) {
        EVIDENCE_LEVELS.forEachIndexed { index, level ->
            if (index > 0) {
                Spacer(Modifier.height(Space.xs))
                LabDivider()
                Spacer(Modifier.height(Space.xs))
            }
            EvidenceLevelRow(index = index, level = level)
        }
        Spacer(Modifier.height(Space.s))
        CaptionLines("「不可用」不是等级而是结论：注册失败 / 权限拒绝 / 服务缺失；质量校验由质量分析模块独立给出。")
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "系统特性声明",
        subtitle = "$declaredFeatures / ${report.packageManagerFeatures.size} 项已声明 · 声明存在不代表 App 可访问",
        icon = LabIcon.Layers,
    ) {
        if (report.packageManagerFeatures.isEmpty()) {
            Caption("未读取到任何 PackageManager 特性声明")
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                report.packageManagerFeatures.forEach { (key, supported) ->
                    StatusPill(
                        text = hardwareFeatureLabelZh(key),
                        tone = if (supported) LabTone.Ok else LabTone.Neutral,
                        icon = if (supported) LabIcon.Check else LabIcon.Close,
                        compact = true,
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "审计备注",
        subtitle = "${report.notes.size} 条 · 失败 / 降级 / 权限缺失均已如实记录",
        icon = LabIcon.Info,
    ) {
        if (report.notes.isEmpty()) {
            Caption("无备注")
        } else {
            report.notes.forEach { note ->
                Caption("· $note")
                Spacer(Modifier.height(Space.xs))
            }
        }
    }
}

/** 证据等级一行（非卡片，避免卡片嵌套）。 */
@Composable
private fun EvidenceLevelRow(index: Int, level: EvidenceLevel) {
    val tone = evidenceTone(level.evidence)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        LiveDot(tone = tone, size = 7.dp)
        Spacer(Modifier.width(Space.s))
        Text(
            "0${index + 1}",
            style = LabType.monoMicro,
            color = toneColor(tone),
            modifier = Modifier.width(24.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                level.evidence.labelZh,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                level.caption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// =============================================================================================
// Sensor list
// =============================================================================================

/**
 * 传感器子视图：摘要卡只放「收到数据 / 不可用」两个大数字 + 筛选；完整表格默认折叠。
 */
@Composable
internal fun SensorsView(
    sensors: List<SensorProbeReport>,
    fullProbe: Boolean,
    onlyReceived: Boolean,
    onOnlyReceivedChange: (Boolean) -> Unit,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    val dataCount = sensors.count { it.evidence == CapabilityEvidence.DATA_RECEIVED }
    val unavailableCount = sensors.count { it.evidence == CapabilityEvidence.UNAVAILABLE }
    val filtered = if (onlyReceived) sensors.filter { it.evidence == CapabilityEvidence.DATA_RECEIVED } else sensors
    val visible = if (expanded) filtered else filtered.take(SENSOR_TABLE_PAGE)

    GlassPanel {
        Column {
            Text(
                "传感器清单",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                "${sensors.size} 枚枚举 · ${dataCount} 枚实际收到数据",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            DisplayStat(
                label = "收到数据",
                value = "$dataCount",
                unit = "枚",
                tone = LabTone.Ok,
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "不可用",
                value = "$unavailableCount",
                unit = "枚",
                tone = if (unavailableCount > 0) LabTone.Bad else LabTone.Neutral,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            PillChip(
                text = "全部 ${sensors.size}",
                selected = !onlyReceived,
                onClick = { onOnlyReceivedChange(false) },
            )
            PillChip(
                text = "只看读数 $dataCount",
                selected = onlyReceived,
                onClick = { onOnlyReceivedChange(true) },
                leading = if (dataCount > 0) LabTone.Ok else null,
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = if (fullProbe) "全面审计：逐枚注册监听" else "快速枚举：未注册监听",
            detail = if (fullProbe) {
                "全面审计逐传感器注册监听并统计回调：数值列仅作证据统计，不解释物理语义。"
            } else {
                "快速枚举未注册监听，证据最高「App 可枚举」；执行全面审计才能验证真实可读性。"
            },
            tone = if (fullProbe) LabTone.Info else LabTone.Warn,
        )
    }

    if (filtered.isEmpty()) {
        Spacer(Modifier.height(Space.m))
        GlassPanel {
            EmptyState(
                title = if (onlyReceived) "没有传感器返回数据" else "未枚举到传感器",
                message = when {
                    onlyReceived && !fullProbe ->
                        "快速枚举未注册监听，因此不可能有「收到数据」结论；请执行全面审计。"
                    onlyReceived ->
                        "本次审计没有任何传感器返回数据；可执行全面审计，或检查传感器服务与权限状态。"
                    else ->
                        "SensorManager 未返回任何传感器：可能是模拟器、传感器服务缺失或被系统策略屏蔽。"
                },
                icon = LabIcon.Chip,
            )
        }
        return
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "传感器明细",
        subtitle = "${filtered.size} / ${sensors.size} 枚 · 表格可左右滑动",
        icon = LabIcon.Chip,
    ) {
        SensorTable(rows = visible)
        if (filtered.size > SENSOR_TABLE_PAGE) {
            Spacer(Modifier.height(Space.s))
            LabButton(
                text = if (expanded) "收起列表" else "显示全部 ${filtered.size} 枚",
                onClick = onToggleExpanded,
                variant = LabButtonVariant.Ghost,
                icon = if (expanded) LabIcon.Layers else LabIcon.ChevronDown,
            )
        }
        Spacer(Modifier.height(Space.s))
        CaptionLines(
            "厂商私有类型（type ≥ 10000）只枚举、不解释数值；" +
                (if (unavailableCount > 0) "$unavailableCount 枚不可用，原因见导出 JSON。" else "无不可用条目。")
        )
    }
}

@Composable
private fun SensorTable(rows: List<SensorProbeReport>) {
    val scrollState = rememberScrollState()
    Box(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState)
    ) {
        Column(Modifier.width(590.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = Space.xs)) {
                SensorHeaderCell("通道", 1.7f)
                SensorHeaderCell("类型", 1.5f)
                SensorHeaderCell("模式", 0.9f)
                SensorHeaderCell("minDelay", 1.0f)
                SensorHeaderCell("声明Hz", 0.9f)
                SensorHeaderCell("实测Hz", 0.9f)
                SensorHeaderCell("样本", 0.75f)
                SensorHeaderCell("证据", 1.35f)
            }
            LabDivider()
            rows.forEachIndexed { index, probe ->
                SensorRow(probe = probe, zebra = index % 2 == 1)
            }
        }
    }
}

@Composable
private fun RowScope.SensorHeaderCell(text: String, weight: Float) {
    Text(
        text,
        modifier = Modifier.weight(weight),
        style = LabType.monoLabel,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun SensorRow(probe: SensorProbeReport, zebra: Boolean) {
    val descriptor = probe.descriptor
    val rowModifier = Modifier
        .fillMaxWidth()
        .then(
            if (zebra) {
                Modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            } else {
                Modifier
            }
        )
        .padding(vertical = Space.xs, horizontal = 2.dp)

    Row(rowModifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1.7f)) {
            Text(
                descriptor.channelKey,
                style = LabType.monoSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (descriptor.isVendorCustomType) {
                Caption("厂商私有 · 仅枚举")
            }
        }
        Box(Modifier.weight(1.5f)) {
            if (descriptor.isVendorCustomType) {
                ToneTag("仅枚举", LabTone.Warn)
            } else {
                Text(
                    descriptor.typeName,
                    style = LabType.monoMicro,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            reportingModeShort(descriptor.reportingModeCode),
            modifier = Modifier.weight(0.9f),
            style = LabType.monoMicro,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(
            if (descriptor.minDelayUs > 0) "${Fmt.number(descriptor.minDelayUs / 1000.0, 1)}ms" else "—",
            modifier = Modifier.weight(1.0f),
            style = LabType.monoMicro,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(
            descriptor.declaredMaxRateHz?.let { Fmt.number(it, 0) } ?: "—",
            modifier = Modifier.weight(0.9f),
            style = LabType.monoMicro,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        val observed = probe.observedRateHz
        Text(
            if (observed != null) Fmt.number(observed, 1) else "—",
            modifier = Modifier.weight(0.9f),
            style = LabType.monoMicro,
            color = if (observed != null) LocalLabColors.current.monoText else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(
            "${probe.samplesReceived}",
            modifier = Modifier.weight(0.75f),
            style = LabType.monoMicro,
            color = LocalLabColors.current.monoText,
            maxLines = 1,
        )
        Box(Modifier.weight(1.35f)) {
            ToneTag(evidenceTagLabel(probe.evidence), evidenceTone(probe.evidence))
        }
    }
}

private fun reportingModeShort(modeCode: Int): String = when (modeCode) {
    Sensor.REPORTING_MODE_CONTINUOUS -> "连续"
    Sensor.REPORTING_MODE_ON_CHANGE -> "事件"
    Sensor.REPORTING_MODE_ONE_SHOT -> "单次"
    Sensor.REPORTING_MODE_SPECIAL_TRIGGER -> "特殊"
    else -> "其他"
}

// =============================================================================================
// Camera
// =============================================================================================

/** 相机子视图：摘要卡 = 相机数 / 支持 RAW / 内参可用；每台相机与备注默认折叠。 */
@Composable
internal fun CameraView(report: CameraAuditReport) {
    val rawCount = report.cameras.count { it.supportsRaw }
    val intrinsicsCount = report.cameras.count { it.intrinsicsAvailable }

    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Camera2 相机",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "运行时枚举 · 无硬编码 Camera ID",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                TagChip(
                    text = if (report.permissionGranted) "权限已授予" else "权限未授予",
                    tone = if (report.permissionGranted) LabTone.Ok else LabTone.Warn,
                )
                TagChip(
                    text = if (report.auditCompleted) "审计完成" else "审计未完成",
                    tone = if (report.auditCompleted) LabTone.Ok else LabTone.Bad,
                )
            }
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            DisplayStat(
                label = "相机",
                value = "${report.cameras.size}",
                unit = "台",
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "支持 RAW",
                value = "$rawCount",
                unit = "台",
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "内参可用",
                value = "$intrinsicsCount",
                unit = "台",
                tone = if (intrinsicsCount > 0) LabTone.Ok else LabTone.Neutral,
                modifier = Modifier.weight(1f),
            )
        }
        report.errorMessage?.let { error ->
            Spacer(Modifier.height(Space.m))
            InfoNote(error, tone = LabTone.Bad, icon = LabIcon.Warning)
        }
    }

    if (report.cameras.isEmpty()) {
        Spacer(Modifier.height(Space.m))
        GlassPanel {
            EmptyState(
                title = "未枚举到相机",
                message = report.errorMessage
                    ?: "设备可能没有相机、CAMERA 权限未授予，或 Camera2 服务不可用。",
                icon = LabIcon.Camera,
            )
        }
        return
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "相机清单",
        subtitle = "ID / 朝向 / 级别 / RAW / 内参",
        icon = LabIcon.Camera,
    ) {
        DataTable(
            headers = listOf("ID", "朝向", "级别", "RAW", "内参"),
            rows = report.cameras.map { camera ->
                listOf(
                    camera.cameraId,
                    camera.lensFacing,
                    camera.hardwareLevel,
                    if (camera.supportsRaw) "支持" else "不支持",
                    if (camera.intrinsicsAvailable) "可用" else "不可用",
                )
            },
            weights = listOf(1f, 1.3f, 1.5f, 0.9f, 0.9f),
            maxRows = 12,
        )
        Spacer(Modifier.height(Space.s))
        CaptionLines("Camera2 公共 API 不提供标定内参 / 畸变 / 外参；完整尺寸与 FPS 列表见各相机详情。")
    }

    report.cameras.forEach { camera ->
        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "Camera ${camera.cameraId}",
            subtitle = "${camera.lensFacing} · ${camera.hardwareLevel} · 能力与参数",
            icon = LabIcon.Camera,
        ) {
            CameraDetails(camera)
        }
    }

    if (report.notes.isNotEmpty()) {
        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "相机审计备注",
            subtitle = "${report.notes.size} 条 · 权限 / 枚举 / 能力读取过程",
            icon = LabIcon.Info,
        ) {
            report.notes.forEach { note ->
                Caption("· $note")
                Spacer(Modifier.height(Space.xs))
            }
        }
    }
}

/** 单台相机的能力明细（非卡片，放进折叠区）。 */
@Composable
private fun CameraDetails(camera: CameraDeviceAudit) {
    KeyValueRow(
        "能力",
        "RAW ${yesNo(camera.supportsRaw)} · 手动 ${yesNo(camera.supportsManualSensor)} · 后处理 ${yesNo(camera.supportsManualPostProcessing)}",
        mono = false,
        valueMaxLines = 1,
    )
    KeyValueRow("时间戳来源", timestampText(camera), valueMaxLines = 2)
    KeyValueRow("焦距", camera.focalLengthsMm.joinToString { "${Fmt.number(it, 2)} mm" }.ifEmpty { "未报告" }, valueMaxLines = 1)
    KeyValueRow("光圈", camera.apertureValues.joinToString { "f/${Fmt.number(it, 1)}" }.ifEmpty { "未报告" }, valueMaxLines = 1)
    KeyValueRow(
        "ISO 范围",
        if (camera.isoRangeAvailable) "${camera.isoRangeMin}–${camera.isoRangeMax}" else "不可用",
        valueMaxLines = 1,
    )
    KeyValueRow(
        "曝光时间",
        if (camera.exposureTimeRangeAvailable) {
            "${Fmt.number(camera.exposureTimeRangeMinNs / 1_000_000.0, 3)}–${Fmt.number(camera.exposureTimeRangeMaxNs / 1_000_000.0, 3)} ms"
        } else {
            "不可用"
        },
        valueMaxLines = 1,
    )
    KeyValueRow("有效像素", effectivePixelsText(camera), valueMaxLines = 1)
    KeyValueRow("传感器尺寸", physicalSizeText(camera), valueMaxLines = 1)
    KeyValueRow(
        "输出格式",
        "${camera.outputFormats.size} 种 · JPEG ${camera.jpegSizes.size} / YUV ${camera.yuvSizes.size} / RAW ${camera.rawSizes.size} 档",
        valueMaxLines = 1,
    )
    KeyValueRow("最高帧率", maxFpsText(camera.fpsRanges), valueMaxLines = 1)
    KeyValueRow(
        "闪光灯 / 数码变焦",
        "${yesNo(camera.flashAvailable)} · ${Fmt.number(camera.maxDigitalZoom, 1)}×",
        valueMaxLines = 1,
    )
    Spacer(Modifier.height(Space.s))
    LabDivider()
    Spacer(Modifier.height(Space.xs))
    Caption("内参：不可用 — Camera2 不提供标定内参矩阵，需离线标定；本 App 不填充任何估计值。")
}

private fun timestampText(camera: CameraDeviceAudit): String = when {
    camera.timestampSource == "REALTIME" -> "REALTIME · 可与 CLOCK_BOOTTIME 对齐"
    camera.timestampSourceKnown -> "${camera.timestampSource} · 不可假设与 IMU 对齐"
    else -> "${camera.timestampSource} · 来源未知，不可对齐"
}

private fun effectivePixelsText(camera: CameraDeviceAudit): String {
    val w = if (camera.activeArrayWidth > 0) camera.activeArrayWidth else camera.sensorPixelArrayWidth
    val h = if (camera.activeArrayHeight > 0) camera.activeArrayHeight else camera.sensorPixelArrayHeight
    if (w <= 0 || h <= 0) return "未报告"
    val megapixels = w.toLong() * h.toLong() / 1_000_000.0
    return "${Fmt.number(megapixels, 1)} MP · ${w}×$h"
}

private fun physicalSizeText(camera: CameraDeviceAudit): String {
    if (camera.sensorPhysicalWidthMm <= 0f || camera.sensorPhysicalHeightMm <= 0f) return "未报告"
    return "${Fmt.number(camera.sensorPhysicalWidthMm, 2)} × ${Fmt.number(camera.sensorPhysicalHeightMm, 2)} mm"
}

private fun maxFpsText(ranges: List<String>): String {
    if (ranges.isEmpty()) return "未报告"
    val candidates = ArrayList<Double>()
    for (line in ranges) {
        val approx = line.substringAfter("maxFps≈", "")
        approx.takeWhile { it.isDigit() || it == '.' }.toDoubleOrNull()?.let(candidates::add)
        val left = line.indexOf('[')
        val right = line.indexOf(']')
        if (left >= 0 && right > left) {
            line.substring(left + 1, right).split('-').getOrNull(1)?.toDoubleOrNull()?.let(candidates::add)
        }
    }
    val best = candidates.maxOrNull() ?: return "未报告"
    return "${Fmt.number(best, 1)} fps"
}

// =============================================================================================
// GNSS
// =============================================================================================

/** GNSS 子视图：摘要卡 4 个状态格；9 个 Provider 与能力位图默认折叠。 */
@Composable
internal fun GnssView(report: GnssAuditReport) {
    GlassPanel {
        Column {
            Text(
                "卫星导航能力",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                "Provider / 原始观测 / 天线 · 运行时查询",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "定位服务",
                value = if (report.locationManagerPresent) "可用" else "缺失",
                tone = if (report.locationManagerPresent) LabTone.Ok else LabTone.Bad,
                icon = LabIcon.Satellite,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "GPS Provider",
                value = when {
                    !report.gpsProviderPresent -> "缺失"
                    report.gpsProviderEnabled -> "已开启"
                    else -> "已关闭"
                },
                tone = when {
                    !report.gpsProviderPresent -> LabTone.Bad
                    report.gpsProviderEnabled -> LabTone.Ok
                    else -> LabTone.Warn
                },
                icon = LabIcon.Satellite,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "原始测量",
                value = if (report.supportsMeasurements) "支持" else "不支持",
                tone = if (report.supportsMeasurements) LabTone.Accent else LabTone.Neutral,
                icon = LabIcon.Waveform,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "天线信息",
                value = if (report.supportsAntennaInfo) "支持" else "不支持",
                tone = if (report.supportsAntennaInfo) LabTone.Accent else LabTone.Neutral,
                icon = LabIcon.Satellite,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        report.errorMessage?.let { error ->
            Spacer(Modifier.height(Space.m))
            InfoNote(error, tone = LabTone.Bad, icon = LabIcon.Warning)
        }
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "Provider 与探测参数",
        subtitle = "9 项运行时能力 · 硬件年份 / 精度参数",
        icon = LabIcon.Satellite,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            StatusPill(
                "GPS Provider",
                if (report.gpsProviderPresent) LabTone.Ok else LabTone.Neutral,
                icon = if (report.gpsProviderPresent) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "GPS 已开启",
                when {
                    !report.gpsProviderPresent -> LabTone.Neutral
                    report.gpsProviderEnabled -> LabTone.Ok
                    else -> LabTone.Warn
                },
                icon = if (report.gpsProviderEnabled) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "网络定位",
                if (report.networkProviderPresent) LabTone.Ok else LabTone.Neutral,
                icon = if (report.networkProviderPresent) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "被动 Provider",
                if (report.passiveProviderPresent) LabTone.Ok else LabTone.Neutral,
                icon = if (report.passiveProviderPresent) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "NMEA",
                if (report.nmeaSupported) LabTone.Ok else LabTone.Neutral,
                icon = if (report.nmeaSupported) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "原始测量",
                if (report.supportsMeasurements) LabTone.Accent else LabTone.Neutral,
                icon = if (report.supportsMeasurements) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "导航电文",
                if (report.supportsNavigationMessages) LabTone.Accent else LabTone.Neutral,
                icon = if (report.supportsNavigationMessages) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
            StatusPill(
                "天线信息",
                if (report.supportsAntennaInfo) LabTone.Accent else LabTone.Neutral,
                icon = if (report.supportsAntennaInfo) LabIcon.Check else LabIcon.Close,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        LabDivider()
        Spacer(Modifier.height(Space.xs))
        KeyValueRow("天线信息条数", "${report.antennaInfoCount}")
        KeyValueRow("硬件年份", report.yearOfHardware ?: "未报告")
        KeyValueRow(
            "最小距离参数",
            when (report.minDistanceSupported) { true -> "系统接受"; false -> "系统拒绝"; null -> "未探测" },
            valueMaxLines = 1,
        )
        KeyValueRow(
            "精度参数",
            when (report.accuracySupported) { true -> "FINE"; false -> "COARSE"; null -> "未报告" },
            valueMaxLines = 1,
        )
    }

    Spacer(Modifier.height(Space.s))
    CollapsibleCard(
        title = "能力位图与原始能力项",
        subtitle = "0x${report.gnssCapabilityBits.toString(16)} · ${report.gnssCapabilities.size} 项",
        icon = LabIcon.Layers,
    ) {
        KeyValueRow("能力位", "0x${report.gnssCapabilityBits.toString(16)}（${report.gnssCapabilityBits}）", valueMaxLines = 1)
        Spacer(Modifier.height(Space.s))
        if (report.gnssCapabilities.isEmpty()) {
            Caption("本机 / 当前 API 级别未返回可用的能力项（统一映射为 App 自定义位图，见 notes）")
        } else {
            report.gnssCapabilities.forEach { capability ->
                Caption("· $capability")
                Spacer(Modifier.height(2.dp))
            }
        }
    }

    if (report.notes.isNotEmpty()) {
        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "GNSS 审计备注",
            subtitle = "${report.notes.size} 条 · 权限与 API 差异",
            icon = LabIcon.Info,
        ) {
            report.notes.forEach { note ->
                Caption("· $note")
                Spacer(Modifier.height(Space.xs))
            }
        }
    }
}

// =============================================================================================
// Connectivity
// =============================================================================================

/** 连接性子视图：摘要卡 = 5 个接口状态；特性表与备注默认折叠。 */
@Composable
internal fun ConnectivityView(audit: ConnectivityAudit) {
    val btUnreadable = audit.notes.any { it.startsWith(ConnectivityAuditor.NOTE_BLUETOOTH_UNREADABLE) }
    val bleUnreadable = audit.notes.any { it.startsWith(ConnectivityAuditor.NOTE_BLE_SCANNER_UNREADABLE) }
    val wifiUnreadable = audit.notes.any { it.startsWith(ConnectivityAuditor.NOTE_WIFI_UNREADABLE) }
    val nfcUnreadable = audit.notes.any { it.startsWith(ConnectivityAuditor.NOTE_NFC_UNREADABLE) }

    GlassPanel {
        Column {
            Text(
                "连接性接口",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                "USB / 蓝牙 / BLE / Wi-Fi / NFC · 只读审计",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "USB Host",
                value = if (audit.usbHostSupported) "支持" else "不支持",
                tone = if (audit.usbHostSupported) LabTone.Ok else LabTone.Neutral,
                hint = if (audit.usbHostSupported) "${audit.usbDeviceCount} 个设备" else null,
                icon = LabIcon.Usb,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "蓝牙",
                value = when {
                    !audit.bluetoothSupported -> "不支持"
                    btUnreadable -> "不可读"
                    audit.bluetoothEnabled -> "已开启"
                    else -> "已关闭"
                },
                tone = when {
                    !audit.bluetoothSupported -> LabTone.Neutral
                    btUnreadable -> LabTone.Warn
                    audit.bluetoothEnabled -> LabTone.Ok
                    else -> LabTone.Neutral
                },
                hint = if (audit.bluetoothSupported && btUnreadable) "缺少蓝牙权限" else null,
                icon = LabIcon.Bluetooth,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "BLE",
                value = when {
                    !audit.bleSupported -> "不支持"
                    bleUnreadable -> "不可读"
                    audit.bleScannerAvailable -> "可用"
                    else -> "扫描器不可用"
                },
                tone = when {
                    !audit.bleSupported -> LabTone.Neutral
                    bleUnreadable -> LabTone.Warn
                    audit.bleScannerAvailable -> LabTone.Ok
                    else -> LabTone.Warn
                },
                icon = LabIcon.Bluetooth,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "Wi-Fi",
                value = when {
                    !audit.wifiSupported -> "不支持"
                    wifiUnreadable -> "不可读"
                    audit.wifiEnabled -> "已开启"
                    else -> "已关闭"
                },
                tone = when {
                    !audit.wifiSupported -> LabTone.Neutral
                    wifiUnreadable -> LabTone.Warn
                    audit.wifiEnabled -> LabTone.Ok
                    else -> LabTone.Neutral
                },
                icon = LabIcon.Waveform,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "NFC",
                value = when {
                    !audit.nfcSupported -> "不支持"
                    nfcUnreadable -> "不可读"
                    audit.nfcEnabled -> "已开启"
                    else -> "已关闭"
                },
                tone = when {
                    !audit.nfcSupported -> LabTone.Neutral
                    nfcUnreadable -> LabTone.Warn
                    audit.nfcEnabled -> LabTone.Ok
                    else -> LabTone.Neutral
                },
                icon = LabIcon.Chip,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "只读审计 · 无扫描、无标识读取",
            detail = "开关状态不可读通常与权限缺失有关；本页不主动扫描设备、不读取任何硬件标识。" +
                (if (audit.notes.isNotEmpty()) "\n\n备注：\n" + audit.notes.joinToString("\n") else ""),
            tone = LabTone.Info,
        )
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "系统特性声明",
        subtitle = "PackageManager 声明层证据（DECLARED）",
        icon = LabIcon.Layers,
    ) {
        DataTable(
            headers = listOf("特性", "系统声明"),
            rows = connectivityFeatureRows(audit),
            weights = listOf(3f, 1f),
            maxRows = 20,
        )
        Spacer(Modifier.height(Space.xs))
        CaptionLines("声明存在只说明系统声明了该能力，不代表 App 可访问；开关状态不可读通常与权限缺失有关。")
    }

    if (audit.notes.isNotEmpty()) {
        Spacer(Modifier.height(Space.s))
        CollapsibleCard(
            title = "连接性备注",
            subtitle = "${audit.notes.size} 条 · 只读审计，无扫描、无标识读取",
            icon = LabIcon.Info,
        ) {
            audit.notes.forEach { note ->
                Caption("· $note")
                Spacer(Modifier.height(Space.xs))
            }
        }
    }
}

private fun connectivityFeatureRows(audit: ConnectivityAudit): List<List<String>> = listOf(
    "GPS" to audit.gpsFeature,
    "加速度计" to audit.accelerometerFeature,
    "陀螺仪" to audit.gyroscopeFeature,
    "磁力计" to audit.compassFeature,
    "气压计" to audit.barometerFeature,
    "光线传感器" to audit.lightSensorFeature,
    "接近传感器" to audit.proximitySensorFeature,
    "相机" to audit.cameraFeature,
    "相机（任意）" to audit.cameraAnyFeature,
    "蜂窝通信" to audit.telephonyFeature,
    "高频传感器" to audit.sensorHighRateFeature,
).map { (label, supported) -> listOf(label, if (supported) "已声明" else "未声明") }

// =============================================================================================
// Permissions
// =============================================================================================

/** 权限子视图：摘要卡 = 4 个关键权限状态 + 请求按钮；5 项完整明细默认折叠。 */
@Composable
internal fun PermissionsView(status: PermissionStatus, onRequestMissing: () -> Unit) {
    val missingCritical = !status.camera || !status.fineLocation

    GlassPanel {
        Column {
            Text(
                "运行时权限",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                "权限层证据 · 授予不等于实际可用",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "相机",
                value = if (status.camera) "已授予" else "未授予",
                tone = if (status.camera) LabTone.Ok else LabTone.Warn,
                icon = LabIcon.Camera,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "精确定位",
                value = if (status.fineLocation) "已授予" else "未授予",
                tone = if (status.fineLocation) LabTone.Ok else LabTone.Warn,
                icon = LabIcon.Satellite,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "高频采样",
                value = when {
                    !status.highSamplingRateSensorsApplies -> "不适用"
                    status.highSamplingRateSensorsGranted -> "已授予"
                    else -> "未授予"
                },
                tone = when {
                    !status.highSamplingRateSensorsApplies -> LabTone.Neutral
                    status.highSamplingRateSensorsGranted -> LabTone.Ok
                    else -> LabTone.Warn
                },
                icon = LabIcon.Waveform,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "通知",
                value = if (status.notification) "已授予" else "未授予",
                tone = if (status.notification) LabTone.Ok else LabTone.Neutral,
                icon = LabIcon.Info,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        if (missingCritical) {
            Spacer(Modifier.height(Space.m))
            LabButton(
                text = "授予相机与定位权限",
                onClick = onRequestMissing,
                variant = LabButtonVariant.Secondary,
                icon = LabIcon.Shield,
                fill = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "权限已授予 ≠ 实际可用",
            detail = status.storageNote + "\n\n授权后请重新执行「快速枚举」或「全面审计」，以刷新权限证据等级。",
            detailTitle = "权限与存储说明",
            tone = LabTone.Info,
        )
    }

    Spacer(Modifier.height(Space.m))
    CollapsibleCard(
        title = "全部权限明细",
        subtitle = "5 项运行时权限 · 判据与影响",
        icon = LabIcon.Shield,
    ) {
        PermissionRow(
            icon = LabIcon.Camera,
            title = "相机",
            description = "Camera2 审计与周期取图",
            statusText = if (status.camera) "已授予" else "未授予",
            tone = if (status.camera) LabTone.Ok else LabTone.Warn,
        )
        LabDivider()
        PermissionRow(
            icon = LabIcon.Satellite,
            title = "精确位置",
            description = "GNSS 原始观测 / Provider 探测",
            statusText = if (status.fineLocation) "已授予" else "未授予",
            tone = if (status.fineLocation) LabTone.Ok else LabTone.Warn,
        )
        LabDivider()
        PermissionRow(
            icon = LabIcon.Satellite,
            title = "粗略位置",
            description = "网络定位 / 粗略位置",
            statusText = if (status.coarseLocation) "已授予" else "未授予",
            tone = if (status.coarseLocation) LabTone.Ok else LabTone.Neutral,
        )
        LabDivider()
        PermissionRow(
            icon = LabIcon.Waveform,
            title = "高频采样（HIGH_SAMPLING_RATE_SENSORS）",
            description = if (status.highSamplingRateSensorsApplies) {
                "缺失时 >200 Hz 请求会被系统限幅；Manifest 声明=" + yesNo(status.highSamplingRateSensorsDeclared)
            } else {
                "API < 31 不需要该权限；Manifest 声明=" + yesNo(status.highSamplingRateSensorsDeclared)
            },
            statusText = when {
                !status.highSamplingRateSensorsApplies -> "不适用"
                status.highSamplingRateSensorsGranted -> "已授予"
                else -> "未授予"
            },
            tone = when {
                !status.highSamplingRateSensorsApplies -> LabTone.Neutral
                status.highSamplingRateSensorsGranted -> LabTone.Ok
                else -> LabTone.Warn
            },
        )
        LabDivider()
        PermissionRow(
            icon = LabIcon.Info,
            title = "通知（POST_NOTIFICATIONS）",
            description = "API 33+ 的采集状态通知",
            statusText = if (status.notification) "已授予" else "未授予",
            tone = if (status.notification) LabTone.Ok else LabTone.Neutral,
        )
    }
}

@Composable
private fun PermissionRow(
    icon: LabIcon,
    title: String,
    description: String,
    statusText: String,
    tone: LabTone,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp)
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                description,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(Space.s))
        StatusPill(
            text = statusText,
            tone = tone,
            icon = if (tone == LabTone.Ok) LabIcon.Check else LabIcon.Info,
            compact = true,
        )
    }
}

// A caption capped at two lines: long explanations stay inside the density budget.
@Composable
private fun CaptionLines(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

// =============================================================================================
// Shared formatting helpers
// =============================================================================================

private fun yesNo(value: Boolean): String = if (value) "是" else "否"

private fun highRatePillText(status: PermissionStatus): String = when {
    !status.highSamplingRateSensorsApplies -> "高频采样 不适用"
    status.highSamplingRateSensorsGranted -> "高频采样 已授予"
    else -> "高频采样 未授予"
}

private fun highRatePillTone(status: PermissionStatus): LabTone = when {
    !status.highSamplingRateSensorsApplies -> LabTone.Neutral
    status.highSamplingRateSensorsGranted -> LabTone.Ok
    else -> LabTone.Warn
}

private fun hardwareFeatureLabelZh(key: String): String = when (key) {
    PackageManager.FEATURE_CAMERA_ANY -> "相机（任意）"
    PackageManager.FEATURE_CAMERA -> "相机（主摄）"
    PackageManager.FEATURE_CAMERA_FLASH -> "相机闪光灯"
    PackageManager.FEATURE_LOCATION -> "定位"
    PackageManager.FEATURE_LOCATION_GPS -> "GPS 定位"
    PackageManager.FEATURE_SENSOR_ACCELEROMETER -> "加速度计"
    PackageManager.FEATURE_SENSOR_GYROSCOPE -> "陀螺仪"
    PackageManager.FEATURE_SENSOR_COMPASS -> "磁力计"
    PackageManager.FEATURE_SENSOR_BAROMETER -> "气压计"
    PackageManager.FEATURE_SENSOR_LIGHT -> "光线"
    PackageManager.FEATURE_SENSOR_PROXIMITY -> "接近"
    PackageManager.FEATURE_SENSOR_STEP_COUNTER -> "计步"
    "android.hardware.sensor.high_sampling_rate" -> "高频传感器"
    PackageManager.FEATURE_USB_HOST -> "USB Host"
    PackageManager.FEATURE_BLUETOOTH -> "蓝牙"
    PackageManager.FEATURE_BLUETOOTH_LE -> "BLE"
    PackageManager.FEATURE_WIFI -> "Wi-Fi"
    PackageManager.FEATURE_NFC -> "NFC"
    PackageManager.FEATURE_TELEPHONY -> "蜂窝通信"
    else -> key.removePrefix("android.hardware.")
}
