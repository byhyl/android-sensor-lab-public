@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.sensorlab.android.ui.home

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.core.capability.DeviceInfoProvider
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.DeviceInfo
import com.sensorlab.android.core.model.PermissionStatus
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.RecordingState
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.model.SessionSummary
import com.sensorlab.android.core.storage.SessionRepository
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.ui.LabDest
import com.sensorlab.android.ui.LabPage
import com.sensorlab.android.ui.LocalLabNavigation
import com.sensorlab.android.ui.components.ActionTile
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.MiniSparkline
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.StatRing
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class QuickPreset(
    val title: String,
    val caption: String,
    val icon: LabIcon,
    val tone: LabTone,
    val config: () -> RecordingConfig,
)

/**
 * Overview dashboard (UI V2 "Aurora").
 *
 * One hero conclusion (ready / recording) + capability ring + 2 key numbers, then quick experiment
 * tiles, the latest session and a compact capability summary. Everything is live runtime data; long
 * explanations are folded into InfoLine bottom sheets so the page stays one-glance readable.
 */
@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as SensorLabApplication
    val nav = LocalLabNavigation.current
    val scope = rememberCoroutineScope()
    val status by app.recordingEngine.status.collectAsState()
    val lab = LocalLabColors.current

    var device by remember { mutableStateOf<DeviceInfo?>(null) }
    var permissions by remember { mutableStateOf<PermissionStatus?>(null) }
    var sensors by remember { mutableStateOf<List<SensorDescriptor>>(emptyList()) }
    var cameraCount by remember { mutableIntStateOf(-1) }
    var gnssState by remember { mutableStateOf("检测中") }
    var sessions by remember { mutableStateOf<List<SessionSummary>>(emptyList()) }
    var probing by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var startMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshKey) {
        probing = true
        withContext(Dispatchers.IO) {
            device = DeviceInfoProvider.collect(context)
            permissions = Permissions.snapshot(context)
            sensors = SensorCatalog.enumerate(context)
            cameraCount = runCatching {
                com.sensorlab.android.sensor.camera.CameraCatalog.cameraIds(context).size
            }.getOrDefault(-1)
            gnssState = runCatching {
                val lm = context.getSystemService(android.content.Context.LOCATION_SERVICE)
                    as android.location.LocationManager
                val present = lm.allProviders.contains(android.location.LocationManager.GPS_PROVIDER)
                val enabled = lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                when {
                    !present -> "无 Provider"
                    enabled -> "就绪"
                    else -> "已关闭"
                }
            }.getOrElse { "检测失败" }
            sessions = SessionRepository.listSessions(context, limit = 6)
        }
        probing = false
    }

    val recording = status.state == RecordingState.RECORDING || status.state == RecordingState.PREPARING
    val imuCount = sensors.count { SensorCatalog.isImuType(it.type) }
    val envCount = sensors.count { SensorCatalog.isEnvironmentType(it.type) }

    val checks = listOf(
        imuCount > 0,
        envCount > 0,
        cameraCount > 0,
        permissions?.camera == true,
        permissions?.fineLocation == true,
        gnssState == "就绪",
    )
    val capReady = checks.count { it }
    val capTotal = checks.size
    val capTone = when {
        capReady >= capTotal - 1 -> LabTone.Ok
        capReady >= capTotal - 3 -> LabTone.Warn
        else -> LabTone.Bad
    }
    val freeGb = (device?.availableStorageBytes ?: 0L) / 1_000_000_000.0

    val presets = listOf(
        QuickPreset(
            title = "静态 IMU",
            caption = "100 Hz · 60 s",
            icon = LabIcon.Waveform,
            tone = LabTone.Accent,
        ) {
            RecordingConfig(
                label = "preset_imu_static",
                imuChannels = listOf("accel", "accel_uncal", "gyro", "gyro_uncal"),
                imuRequestedRateHz = 100,
                environmentChannels = listOf("light"),
                environmentRequestedRateHz = 10,
                maxDurationSec = 60,
            )
        },
        QuickPreset(
            title = "环境光",
            caption = "光 / 接近 · 30 s",
            icon = LabIcon.Sun,
            tone = LabTone.Warn,
        ) {
            RecordingConfig(
                label = "preset_environment",
                environmentChannels = listOf("light", "proximity"),
                environmentRequestedRateHz = 5,
                maxDurationSec = 30,
            )
        },
        QuickPreset(
            title = "相机",
            caption = "视频 · 12 秒",
            icon = LabIcon.Camera,
            tone = LabTone.Info,
        ) {
            RecordingConfig(
                label = "preset_camera",
                imuChannels = listOf("accel"),
                imuRequestedRateHz = 100,
                enableCamera = true,
                cameraFormat = RecordingConfig.CAMERA_VIDEO_FORMAT,
                maxDurationSec = 12,
            )
        },
        QuickPreset(
            title = "全模态",
            caption = "IMU+环境+相机+GNSS",
            icon = LabIcon.Layers,
            tone = LabTone.Violet,
        ) {
            RecordingConfig(
                label = "preset_all",
                imuChannels = listOf("accel", "accel_uncal", "gyro", "gyro_uncal", "mag", "rotation_vector"),
                imuRequestedRateHz = 100,
                environmentChannels = listOf("light", "proximity"),
                environmentRequestedRateHz = 5,
                enableGnss = true,
                enableNmea = true,
                enableCamera = true,
                cameraFormat = RecordingConfig.CAMERA_VIDEO_FORMAT,
                maxDurationSec = 30,
            )
        },
    )

    fun startPreset(preset: QuickPreset) {
        if (recording) {
            startMessage = "已有会话在进行中，请先到「监测 → 录制」停止。"
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { app.recordingEngine.start(preset.config()) }
            if (outcome.started) {
                startMessage = "已启动：${outcome.sessionId}"
                nav.go(LabDest.RECORD)
            } else {
                startMessage = outcome.message ?: "启动失败"
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = Sizes.contentMaxWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter, vertical = Space.s),
        ) {
            // ---- Hero: one conclusion + capability ring + two key numbers -----------------
            HeroPanel(
                eyebrow = "录制状态",
                title = when (status.state) {
                    RecordingState.RECORDING -> "正在采集"
                    RecordingState.PREPARING -> "正在准备"
                    RecordingState.STOPPING -> "正在收尾"
                    RecordingState.COMPLETED -> "录制完成"
                    RecordingState.ERROR -> "异常结束"
                    RecordingState.IDLE -> "设备就绪"
                },
                subtitle = if (recording) "已写入 ${status.totalWritten} 条数据" else "所有模块待命",
                status = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(
                            text = homeStateLabel(status.state),
                            tone = homeStateTone(status.state),
                            pulsing = recording,
                            compact = true,
                        )
                        Spacer(Modifier.width(Space.xs))
                        IconButtonLab(
                            LabIcon.Refresh,
                            "刷新设备状态",
                            { refreshKey++ },
                            size = Sizes.touch,
                        )
                    }
                },
                content = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatRing(
                            progress = if (probing) 0f else capReady.toFloat() / capTotal.toFloat(),
                            centerValue = if (probing) "--" else "${capReady}/${capTotal}",
                            centerLabel = "就绪",
                            tone = capTone,
                            size = Sizes.ringSmall,
                            strokeWidth = 6.dp,
                        )
                        Spacer(Modifier.width(Space.l))
                        Row(
                            Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(Space.m),
                        ) {
                            HeroStat(
                                label = "传感器",
                                value = if (probing) "--" else sensors.size.toString(),
                                unit = "个",
                                modifier = Modifier.weight(1f),
                            )
                            HeroStat(
                                label = "可用存储",
                                value = when {
                                    device == null -> "--"
                                    freeGb >= 100.0 -> Fmt.number(freeGb, 0)
                                    else -> Fmt.number(freeGb, 1)
                                },
                                unit = "GB",
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                },
                actions = {
                    PillAction(
                        text = if (recording) "查看实时" else "开始采集",
                        onClick = { nav.go(LabDest.RECORD) },
                        modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
                        icon = if (recording) LabIcon.Eye else LabIcon.Play,
                    )
                    PillAction(
                        text = "最近数据",
                        onClick = { nav.open(LabPage.SESSIONS) },
                        primary = false,
                        icon = LabIcon.Database,
                        modifier = Modifier.heightIn(min = Sizes.touch),
                    )
                },
            )

            startMessage?.let { message ->
                Spacer(Modifier.height(Space.s))
                val ok = message.startsWith("已启动")
                InfoLine(
                    text = if (ok) "已启动采集会话" else "本次未能启动采集",
                    detail = if (ok) message else message + "\n\n请到「监测 → 录制」检查权限、通道选择与剩余存储后重试。",
                    tone = if (ok) LabTone.Ok else LabTone.Bad,
                    icon = if (ok) LabIcon.Check else LabIcon.Warning,
                )
            }

            // ---- Quick experiment presets (2x2) -------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "快速录制",
                subtitle = "一键启动预置采集方案",
                icon = LabIcon.Spark,
                actionLabel = "采集页",
                onAction = { nav.go(LabDest.RECORD) },
            )
            Spacer(Modifier.height(Space.s))
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                presets.chunked(2).forEach { rowPresets ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        rowPresets.forEach { preset ->
                            ActionTile(
                                icon = preset.icon,
                                title = preset.title,
                                caption = preset.caption,
                                tone = preset.tone,
                                enabled = !recording,
                                onClick = { startPreset(preset) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowPresets.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            if (recording) {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "采集进行中：快速录制已锁定",
                    detail = "同一时间只允许一个采集会话；请到「监测 → 录制」停止当前会话后再启动预设录制。",
                    tone = LabTone.Warn,
                    icon = LabIcon.Warning,
                )
            }

            // ---- Latest session ------------------------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "最近会话",
                subtitle = "数据保存在 App 私有目录",
                icon = LabIcon.Database,
                actionLabel = "全部",
                onAction = { nav.open(LabPage.SESSIONS) },
            )
            Spacer(Modifier.height(Space.s))
            val recent = sessions.firstOrNull()
            GlassPanel(onClick = { nav.open(LabPage.SESSIONS) }) {
                if (recent == null) {
                    EmptyState(
                        title = "还没有采集会话",
                        message = "使用上方快速录制，或进入采集页创建第一个会话",
                        icon = LabIcon.Database,
                    )
                    Spacer(Modifier.height(Space.m))
                    PillAction(
                        text = "打开采集页",
                        onClick = { nav.go(LabDest.RECORD) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touch),
                        icon = LabIcon.Play,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                recent.sessionId,
                                style = LabType.monoSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                Fmt.localTime(recent.startUtcMillis),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        StatusPill(
                            text = if (recent.completedCleanly) "完整" else "未完成",
                            tone = if (recent.completedCleanly) LabTone.Ok else LabTone.Warn,
                            compact = true,
                        )
                        Spacer(Modifier.width(Space.xs))
                        LabIcon(LabIcon.ChevronRight, tint = lab.textTertiary, size = 16.dp)
                    }
                    Spacer(Modifier.height(Space.l))
                    val (sizeText, sizeUnit) = sizeParts(recent.totalBytes)
                    Row {
                        DisplayStat(
                            label = "时长",
                            value = Fmt.duration(recent.durationSeconds),
                            modifier = Modifier.weight(1f),
                        )
                        DisplayStat(
                            label = "数据量",
                            value = sizeText,
                            unit = sizeUnit,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (sessions.size > 1) {
                        Spacer(Modifier.height(Space.l))
                        Text(
                            "最近 ${sessions.size} 次数据量",
                            style = LabType.eyebrow,
                            color = lab.textTertiary,
                        )
                        Spacer(Modifier.height(Space.xs))
                        MiniSparkline(
                            values = sessions.reversed().map { it.totalBytes.toFloat() },
                            tone = LabTone.Accent,
                            modifier = Modifier.height(34.dp),
                        )
                    }
                }
            }

            // ---- Runtime capability summary ------------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "运行时能力",
                subtitle = "实时探测 · 非硬编码",
                icon = LabIcon.Shield,
                actionLabel = "硬件审计",
                onAction = { nav.open(LabPage.HARDWARE) },
            )
            Spacer(Modifier.height(Space.s))
            GlassPanel {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    TagChip(
                        text = "IMU · " + if (probing) "…" else imuCount.toString(),
                        tone = if (imuCount > 0) LabTone.Ok else LabTone.Bad,
                    )
                    TagChip(
                        text = "环境 · " + if (probing) "…" else if (envCount > 0) envCount.toString() else "无",
                        tone = if (envCount > 0) LabTone.Ok else LabTone.Warn,
                    )
                    TagChip(
                        text = "相机 · " + when {
                            cameraCount < 0 -> "…"
                            cameraCount == 0 -> "无"
                            else -> cameraCount.toString()
                        },
                        tone = when {
                            cameraCount > 0 -> LabTone.Ok
                            cameraCount < 0 -> LabTone.Neutral
                            else -> LabTone.Warn
                        },
                    )
                    TagChip(
                        text = "GNSS · " + gnssState,
                        tone = if (gnssState == "就绪") LabTone.Ok else LabTone.Warn,
                    )
                }
                Spacer(Modifier.height(Space.m))
                InfoLine(
                    text = "权限与探测方式说明",
                    detail = capabilityDetail(permissions, gnssState, cameraCount, imuCount, envCount),
                    tone = LabTone.Info,
                )
            }

            Spacer(Modifier.height(Space.section))
            InfoLine(
                text = "本地处理，无网络上传",
                detail = "V1.0 完全本地运行：无网络权限、不上传图像/位置/传感器数据、不采集设备唯一标识。" +
                    "采集仅在前台进行，离开 App 会显式停止会话。",
                tone = LabTone.Info,
                icon = LabIcon.Shield,
            )
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

private fun homeStateLabel(state: RecordingState): String = when (state) {
    RecordingState.RECORDING -> "采集中"
    RecordingState.PREPARING -> "准备中"
    RecordingState.STOPPING -> "收尾中"
    RecordingState.COMPLETED -> "已完成"
    RecordingState.ERROR -> "异常结束"
    RecordingState.IDLE -> "就绪"
}

private fun homeStateTone(state: RecordingState): LabTone = when (state) {
    RecordingState.RECORDING -> LabTone.Bad
    RecordingState.ERROR -> LabTone.Bad
    RecordingState.COMPLETED -> LabTone.Ok
    RecordingState.IDLE -> LabTone.Neutral
    else -> LabTone.Warn
}

/** Compact hero number: eyebrow label + 24sp monospaced value, keeps the hero short. */
@Composable
private fun HeroStat(
    label: String,
    value: String,
    unit: String?,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(
            label.uppercase(),
            style = LabType.eyebrow,
            color = LocalLabColors.current.textTertiary,
            maxLines = 1,
        )
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = LabType.monoLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            if (unit != null) {
                Spacer(Modifier.width(2.dp))
                Text(
                    unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 3.dp),
                    maxLines = 1,
                )
            }
        }
    }
}

/** "2.42 MB" split into value + unit so DisplayStat can render the unit smaller. */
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

private fun capabilityDetail(
    permissions: PermissionStatus?,
    gnssState: String,
    cameraCount: Int,
    imuCount: Int,
    envCount: Int,
): String {
    fun yn(value: Boolean?): String = when (value) {
        true -> "已授予"
        false -> "未授予"
        null -> "读取中"
    }
    return buildString {
        appendLine("权限：相机 " + yn(permissions?.camera) + " · 精确定位 " + yn(permissions?.fineLocation) +
            " · 高频采样 " + yn(permissions?.highSamplingRateSensorsGranted))
        val cameraText = if (cameraCount < 0) "检测失败" else cameraCount.toString() + " 个可访问镜头"
        appendLine("相机：Camera2 枚举 " + cameraText)
        appendLine("传感器：IMU ${imuCount} 路 · 环境 ${envCount} 路；GNSS Provider：" + gnssState)
        appendLine()
        appendLine("能力由 PackageManager / SensorManager / Camera2 / LocationManager 在页面打开时实时读取，不硬编码机型。")
        appendLine("传感器「系统声明可见」不等于「App 可读取」；证据分级（可枚举 / 权限已授予 / 注册成功 / 收到数据 / 质量校验）见「硬件审计」。")
        append("权限在各功能页按需申请；设备信息见「硬件审计 → 设备信息」。")
    }
}
