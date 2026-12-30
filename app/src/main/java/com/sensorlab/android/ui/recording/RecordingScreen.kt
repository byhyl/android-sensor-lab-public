@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.sensorlab.android.ui.recording

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.core.capability.Permissions
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.RecordingState
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.model.SessionProfileRef
import com.sensorlab.android.core.model.SessionSummary
import com.sensorlab.android.recorder.RecordingEngine
import com.sensorlab.android.core.recording.ProfileParseResult
import com.sensorlab.android.core.recording.ProfileSource
import com.sensorlab.android.core.recording.RecordingProfile
import com.sensorlab.android.core.recording.RecordingProfileAssets
import com.sensorlab.android.core.recording.RecordingProfileMapping
import com.sensorlab.android.recorder.StorageMonitor
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.camera.CameraCatalog
import com.sensorlab.android.sensor.camera.CameraManualPlanner
import com.sensorlab.android.sensor.camera.CameraManualRequest
import com.sensorlab.android.sensor.camera.ManualCapabilities
import com.sensorlab.android.ui.LabPage
import com.sensorlab.android.ui.LocalLabNavigation
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.LabSwitchRow
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.ProgressBar
import com.sensorlab.android.ui.components.SectionHeader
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

/**
 * Capture console (UI V2 "Aurora").
 *
 * Hero = one conclusion (idle / recording) with a large monospaced timer and the single primary
 * start/stop action. Session counters live in one card, per-channel counters in a second card, the
 * last finished session in a third. Every configuration option (channels, rates, GNSS, camera,
 * duration, permissions) moved into the "采集配置" bottom sheet; nothing was removed.
 */
@Composable
fun RecordingScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as SensorLabApplication
    val engine = app.recordingEngine
    val nav = LocalLabNavigation.current
    val status by engine.status.collectAsState()
    val scope = rememberCoroutineScope()

    var imuChannels by remember { mutableStateOf<List<SensorDescriptor>>(emptyList()) }
    var envChannels by remember { mutableStateOf<List<SensorDescriptor>>(emptyList()) }
    var selectedImu by remember { mutableStateOf(setOf<String>()) }
    var selectedEnv by remember { mutableStateOf(setOf<String>()) }
    var rateHz by remember { mutableIntStateOf(100) }
    var envRateHz by remember { mutableIntStateOf(10) }
    var enableGnss by remember { mutableStateOf(false) }
    var gnssIntervalMs by remember { mutableLongStateOf(1000L) }
    var enableCamera by remember { mutableStateOf(false) }
    var cameraId by remember { mutableStateOf<String?>(null) }
    var cameraIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var cameraFormat by remember { mutableStateOf(RecordingConfig.CAMERA_VIDEO_FORMAT) }
    var cameraPeriodMs by remember { mutableLongStateOf(1000L) }
    // 固定手动相机参数（只增状态，不影响原有自动采集流程；profile 不含这些字段，应用方案会重置为自动）
    var manualCamera by remember { mutableStateOf(false) }
    var cameraExposureNs by remember { mutableStateOf<Long?>(null) }
    var cameraIso by remember { mutableStateOf<Int?>(null) }
    var cameraFocusDiopters by remember { mutableStateOf<Float?>(null) }
    var cameraAeLock by remember { mutableStateOf(false) }
    var cameraAfLock by remember { mutableStateOf(false) }
    var cameraAwbLock by remember { mutableStateOf(false) }
    var cameraManualCaps by remember { mutableStateOf<ManualCapabilities?>(null) }
    var cameraAwbLockSupported by remember { mutableStateOf<Boolean?>(null) }
    var durationSec by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var warnings by remember { mutableStateOf<List<String>>(emptyList()) }
    var lastSummary by remember { mutableStateOf<SessionSummary?>(null) }
    var lastQualityGenerated by remember { mutableStateOf(false) }
    var configSheetOpen by remember { mutableStateOf(false) }
    // 采集方案（P1）：内置 profile 只读加载 + 当前选择 + 最近一次映射说明。
    var profiles by remember { mutableStateOf<List<RecordingProfile>>(emptyList()) }
    var profileLoadErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedProfileId by remember { mutableStateOf<String?>(null) }
    var profileApplied by remember { mutableStateOf<List<String>>(emptyList()) }
    var profileWarnings by remember { mutableStateOf<List<String>>(emptyList()) }
    var cameraFacingById by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    val cameraPermission = rememberPermissionRequester(android.Manifest.permission.CAMERA)
    val locationPermission = rememberPermissionRequester(android.Manifest.permission.ACCESS_FINE_LOCATION)

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val all = SensorCatalog.enumerate(context)
            imuChannels = all.filter { SensorCatalog.isImuType(it.type) }
                .distinctBy { it.channelKey }
                .sortedBy { it.type }
            envChannels = all.filter { SensorCatalog.isEnvironmentType(it.type) }
                .distinctBy { it.channelKey }
                .sortedBy { it.type }
            val ids = runCatching { CameraCatalog.cameraIds(context) }.getOrDefault(emptyList())
            cameraIds = ids
            val facing = LinkedHashMap<String, String>()
            for (id in ids) facing[id] = cameraFacingOf(context, id)
            cameraFacingById = facing
            cameraId = ids.firstOrNull()
            // 采集方案只读加载：解析失败保留文字错误，交给配置页如实展示，不静默跳过。
            val loadedProfiles = RecordingProfileAssets.loadAll(context)
            profiles = loadedProfiles.mapNotNull { (_, result) ->
                (result as? ProfileParseResult.Success)?.profile
            }
            profileLoadErrors = loadedProfiles.mapNotNull { (assetName, result) ->
                (result as? ProfileParseResult.Failure)?.let { assetName + "：" + it.error.message }
            }
        }
        if (selectedImu.isEmpty() && imuChannels.isNotEmpty()) {
            selectedImu = imuChannels.filter { it.channelKey in setOf("accel", "gyro", "mag", "rotation_vector") }
                .map { it.channelKey }
                .toSet()
                .ifEmpty { setOf(imuChannels.first().channelKey) }
        }
        if (selectedEnv.isEmpty() && envChannels.isNotEmpty()) {
            selectedEnv = envChannels.map { it.channelKey }.toSet()
        }
    }

    // 读取所选相机的手动能力（供配置页显示范围与 clamp 提示）；相机不存在/特性读取失败时如实置空。
    LaunchedEffect(enableCamera, cameraId) {
        val targetId = cameraId
        if (!enableCamera || targetId == null) {
            cameraManualCaps = null
            cameraAwbLockSupported = null
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) {
            val caps = runCatching { CameraCatalog.manualCapabilities(context, targetId) }.getOrNull()
            val awb = runCatching { CameraCatalog.awbLockSupported(context, targetId) }.getOrNull()
            caps to awb
        }
        cameraManualCaps = loaded.first
        cameraAwbLockSupported = loaded.second
    }

    val recording = status.state == RecordingState.RECORDING ||
        status.state == RecordingState.PREPARING ||
        status.state == RecordingState.STOPPING ||
        (status.state == RecordingState.ERROR && engine.currentSessionDir() != null)
    val maxRate = imuChannels.filter { it.channelKey in selectedImu }.mapNotNull { it.declaredMaxRateHz }.maxOrNull()
    val effectiveRate = if (rateHz == -1) (maxRate ?: 200.0).toInt() else rateHz
    val highRateNote = Permissions.highRateNote(context, effectiveRate)
    val (sizeText, sizeUnit) = sizeParts(status.bytesWritten)
    val activeProfile = profiles.firstOrNull { it.id == selectedProfileId }

    /** 手动微调任一参数后自动切回“自定义”，避免把与方案不一致的配置错误标成 profile 采集。 */
    fun markCustomConfiguration() {
        if (selectedProfileId != null) {
            selectedProfileId = null
            profileApplied = emptyList()
            profileWarnings = emptyList()
            message = "已切换为自定义配置"
        }
    }

    /** 应用内置采集方案：把 profile 的 sources / duration 映射到当前配置状态。 */
    fun applyProfile(profile: RecordingProfile?) {
        if (profile == null) {
            selectedProfileId = null
            profileApplied = emptyList()
            profileWarnings = emptyList()
            message = "已切换为自定义配置"
            return
        }
        val mapping = RecordingProfileMapping.toRecordingConfig(
            profile = profile,
            availableImuChannels = imuChannels.map { it.channelKey }.toSet(),
            availableEnvironmentChannels = envChannels.map { it.channelKey }.toSet(),
            cameraRoleResolver = { role -> resolveCameraIdForRole(role, cameraIds, cameraFacingById) },
        )
        val cfg = mapping.config
        selectedImu = cfg.imuChannels.toSet()
        selectedEnv = cfg.environmentChannels.toSet()
        rateHz = cfg.imuRequestedRateHz
        envRateHz = cfg.environmentRequestedRateHz
        enableGnss = cfg.enableGnss
        enableCamera = cfg.enableCamera
        if (cfg.enableCamera) cameraId = cfg.cameraId
        cameraPeriodMs = cfg.cameraJpegPeriodMs
        cameraFormat = cfg.cameraFormat
        durationSec = cfg.maxDurationSec ?: 0
        // Profile 契约不含固定手动相机参数：应用方案即重置为自动，避免残留参数与方案不一致。
        manualCamera = false
        cameraExposureNs = null
        cameraIso = null
        cameraFocusDiopters = null
        cameraAeLock = false
        cameraAfLock = false
        cameraAwbLock = false
        selectedProfileId = profile.id
        profileApplied = mapping.applied
        profileWarnings = mapping.warnings
        message = "已应用采集方案 · " + profile.name
    }

    fun start() {
        val cfg = RecordingConfig(
            label = "session-" + Fmt.localTime(System.currentTimeMillis()),
            imuChannels = selectedImu.toList(),
            imuRequestedRateHz = effectiveRate,
            environmentChannels = selectedEnv.toList(),
            environmentRequestedRateHz = envRateHz,
            enableGnss = enableGnss && locationPermission.granted,
            gnssMinIntervalMs = gnssIntervalMs,
            enableGnssMeasurements = true,
            enableNmea = true,
            enableCamera = enableCamera && cameraPermission.granted,
            cameraId = cameraId,
            cameraJpegPeriodMs = cameraPeriodMs,
            cameraFormat = cameraFormat,
            // 只有“启用相机 + 手动参数开关”同时成立时才把固定参数写入配置；manifest config 记录请求值。
            cameraExposureTimeNs = if (enableCamera && cameraFormat == "JPEG" && manualCamera) cameraExposureNs else null,
            cameraIso = if (enableCamera && cameraFormat == "JPEG" && manualCamera) cameraIso else null,
            cameraFocusDistanceDiopters = if (enableCamera && cameraFormat == "JPEG" && manualCamera) cameraFocusDiopters else null,
            cameraAeLock = enableCamera && cameraFormat == "JPEG" && manualCamera && cameraAeLock,
            cameraAfLock = enableCamera && cameraFormat == "JPEG" && manualCamera && cameraAfLock,
            cameraAwbLock = enableCamera && cameraFormat == "JPEG" && manualCamera && cameraAwbLock,
            maxDurationSec = durationSec.takeIf { it > 0 },
        )
        message = null
        warnings = emptyList()
        lastSummary = null
        // 仅当当前确实选择了方案时把 profile 引用交给引擎（写入 manifest 的 profile_id 等字段）。
        val profileRef = profiles.firstOrNull { it.id == selectedProfileId }?.let { profile ->
            SessionProfileRef(id = profile.id, name = profile.name, schema = profile.schema)
        }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { engine.start(cfg, profileRef) }
            if (outcome.started) {
                warnings = outcome.warnings
                message = "会话已启动 · " + (outcome.sessionId ?: "")
            } else {
                message = outcome.message ?: "启动失败"
            }
        }
    }

    fun stop() {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { engine.stop() }
            lastSummary = outcome.summary
            lastQualityGenerated = outcome.qualityReportGenerated
            message = if (outcome.stopped) {
                "会话已结束 · 质量报告" + (if (outcome.qualityReportGenerated) "已生成" else "未生成")
            } else {
                outcome.message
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
            // ---- Hero: state + large timer + start/stop + config entry ---------------------
            HeroPanel(
                eyebrow = "录制控制",
                title = when (status.state) {
                    RecordingState.RECORDING -> "正在录制"
                    RecordingState.PREPARING -> "正在准备"
                    RecordingState.STOPPING -> "正在收尾"
                    RecordingState.COMPLETED -> "录制完成"
                    RecordingState.ERROR -> "异常结束"
                    RecordingState.IDLE -> "采集待命"
                },
                subtitle = status.sessionId ?: "尚未创建会话",
                status = {
                    StatusPill(
                        text = recordStateLabel(status.state),
                        tone = recordStateTone(status.state),
                        pulsing = recording,
                        compact = true,
                    )
                },
                content = {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            Fmt.duration(status.elapsedSeconds),
                            style = LabType.hero,
                            color = if (recording) toneColor(LabTone.Bad) else MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.width(Space.m))
                        Column(Modifier.padding(bottom = Space.xs)) {
                            Text(
                                "写入 ${status.totalWritten} 条",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            Text(
                                Fmt.bytes(status.bytesWritten),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                    if (recording && durationSec > 0) {
                        Spacer(Modifier.height(Space.m))
                        ProgressBar(
                            value = (status.elapsedSeconds / durationSec.toDouble()).toFloat().coerceIn(0f, 1f),
                            tone = LabTone.Warn,
                            label = "自动停止倒计时",
                            trailing = Fmt.duration(status.elapsedSeconds) + " / " + durationSec + "s",
                        )
                    }
                },
                actions = {
                    PillAction(
                        text = when {
                            status.state == RecordingState.STOPPING -> "正在保存"
                            status.state == RecordingState.ERROR && recording -> "重试保存"
                            recording -> "停止采集"
                            else -> "开始采集"
                        },
                        enabled = status.state != RecordingState.STOPPING &&
                            status.state != RecordingState.PREPARING,
                        onClick = { if (recording) stop() else start() },
                        modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
                        icon = if (recording) LabIcon.Stop else LabIcon.Play,
                    )
                    PillAction(
                        text = "采集配置",
                        onClick = { configSheetOpen = true },
                        primary = false,
                        icon = LabIcon.Settings,
                        modifier = Modifier.heightIn(min = Sizes.touch),
                    )
                },
            )

            message?.let { msg ->
                Spacer(Modifier.height(Space.s))
                val ok = msg.startsWith("会话已启动") || msg.startsWith("会话已结束") ||
                    msg.startsWith("已应用采集方案") || msg.startsWith("已切换为自定义")
                InfoLine(
                    text = if (ok) "操作完成" else "操作未完成",
                    detail = msg,
                    tone = if (ok) LabTone.Ok else LabTone.Bad,
                    icon = if (ok) LabIcon.Check else LabIcon.Warning,
                )
            }
            if (warnings.isNotEmpty()) {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "启动完成 · ${warnings.size} 条降级提示",
                    detail = warnings.joinToString("\n"),
                    tone = LabTone.Warn,
                    icon = LabIcon.Warning,
                )
            }
            if (!recording) {
                val channels = listOf(
                    "惯性 ${imuChannels.count { it.channelKey in selectedImu }} 路",
                    "环境 ${envChannels.count { it.channelKey in selectedEnv }} 路",
                    when {
                        !enableGnss -> "定位未启用"
                        !locationPermission.granted -> "定位需授权，本次跳过"
                        else -> "定位已选择"
                    },
                    when {
                        !enableCamera -> "相机未启用"
                        !cameraPermission.granted -> "相机需授权，本次跳过"
                        else -> "相机已选择"
                    },
                )
                InfoLine(
                    text = channels.joinToString(" · "),
                    detail = "实际采集能力和权限将在启动时检查。可在采集配置中调整通道或补充权限。",
                )
            }
            // ---- 采集方案（P1）：当前方案 + 映射摘要，长说明折叠进 InfoLine 底部弹层 -------------
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "采集方案 · " + (activeProfile?.name ?: "自定义"),
                detail = buildString {
                    if (activeProfile != null) {
                        appendLine(activeProfile.description)
                        appendLine()
                        appendLine("已映射到采集配置：")
                        if (profileApplied.isEmpty()) {
                            appendLine("· （无）")
                        } else {
                            profileApplied.forEach { appendLine("· " + it) }
                        }
                        if (profileWarnings.isNotEmpty()) {
                            appendLine()
                            appendLine("降级 / 忽略：")
                            profileWarnings.forEach { appendLine("· " + it) }
                        }
                        appendLine()
                        append("本次采集会把该方案写入 session_manifest.json（profile_id / profile_name / profile_schema），保证数据可复现。")
                    } else {
                        append("当前使用手动配置（自定义）。在「采集配置」顶部可选择内置采集方案（assets/profiles/），")
                        append("选择后会覆盖 IMU / GNSS / 相机 / 时长设置；选择后再手动微调会自动切回自定义。")
                    }
                },
                tone = if (activeProfile != null) LabTone.Ok else LabTone.Info,
                icon = LabIcon.Settings,
                detailTitle = "采集方案说明",
            )
            status.warningMessage?.let { warn ->
                Spacer(Modifier.height(Space.s))
                val lowSpace = status.storageFreeBytes > 0 && status.storageFreeBytes < StorageMonitor.RESERVE_BYTES
                InfoLine(
                    text = if (lowSpace) StorageMonitor.LOW_SPACE_WARNING else "采集提示",
                    detail = warn + "\n\n当前可用 " + Fmt.bytes(status.storageFreeBytes),
                    tone = if (lowSpace) LabTone.Bad else LabTone.Warn,
                    icon = LabIcon.Warning,
                )
            }

            // ---- 实时监看（录制旁路：只用录制相机源写出的帧，不额外打开相机）---------------------
            val showLiveMonitor = status.sessionId != null &&
                (recording || status.state == RecordingState.COMPLETED || status.state == RecordingState.ERROR)
            if (showLiveMonitor) {
                Spacer(Modifier.height(Space.section))
                SectionHeader(
                    title = "实时监看",
                    subtitle = if (recording) {
                        "相机画面 / 姿态 / 定位（录制相机源旁路，不额外打开相机）"
                    } else {
                        "会话已结束 · 保留最后姿态与定位摘要"
                    },
                    icon = LabIcon.Eye,
                )
                Spacer(Modifier.height(Space.s))
                LiveMonitorSection(engine = engine)
            }

            // ---- Last finished session ---------------------------------------------------
            lastSummary?.let { summary ->
                Spacer(Modifier.height(Space.section))
                SectionHeader(
                    title = "最近文件",
                    subtitle = "刚结束的会话",
                    icon = LabIcon.Database,
                    actionLabel = "历史数据",
                    onAction = { nav.open(LabPage.SESSIONS) },
                )
                Spacer(Modifier.height(Space.s))
                GlassPanel(onClick = { nav.open(LabPage.SESSIONS) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                summary.sessionId,
                                style = LabType.monoSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                Fmt.duration(summary.durationSeconds) + " · " +
                                    (if (summary.completedCleanly) "完整结束" else "未完整结束") + " · 质量报告" +
                                    (if (lastQualityGenerated) "已生成" else "未生成"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        LabIcon(LabIcon.ChevronRight, tint = LocalLabColors.current.textTertiary, size = 16.dp)
                    }
                    Spacer(Modifier.height(Space.l))
                    val (lastSizeText, lastSizeUnit) = sizeParts(summary.totalBytes)
                    Row {
                        DisplayStat(
                            label = "数据量",
                            value = lastSizeText,
                            unit = lastSizeUnit,
                            modifier = Modifier.weight(1f),
                        )
                        DisplayStat(
                            label = "行数",
                            value = compactCount(summary.totalRows),
                            unit = "行",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // ---- Session counters ----------------------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "会话指标",
                subtitle = "本次会话实时计数",
                icon = LabIcon.Gauge,
            )
            Spacer(Modifier.height(Space.s))
            GlassPanel {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    DisplayStat(
                        label = "时长",
                        value = status.elapsedSeconds.toInt().toString(),
                        unit = "s",
                        hint = if (durationSec > 0) "上限 ${durationSec}s" else "不限时",
                        modifier = Modifier.weight(1f),
                    )
                    DisplayStat(
                        label = "数据量",
                        value = sizeText,
                        unit = sizeUnit,
                        hint = if (recording) Fmt.bytes(status.writeRateBytesPerSec.toLong()) + "/s" else "本次写入",
                        modifier = Modifier.weight(1f),
                    )
                    DisplayStat(
                        label = "通道",
                        value = status.counters.size.toString(),
                        unit = "路",
                        hint = if (status.counters.isEmpty()) "启动后计数" else "计数中",
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(Space.m))
                GlassDivider()
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "写入 " + status.totalWritten + " · 丢弃 " + status.totalDropped +
                        " · 队列 " + status.queueDepth + "/" + status.queueCapacity,
                    detail = buildString {
                        appendLine("offered = written + dropped（队列满 + 写错误），不会静默丢数据。")
                        appendLine("写入队列 ${status.queueDepth} / ${status.queueCapacity} · 写入速率 " +
                            Fmt.bytes(status.writeRateBytesPerSec.toLong()) + "/s")
                        appendLine("可用存储 " + Fmt.bytes(status.storageFreeBytes) +
                            " · 低于 256 MB 时拒绝启动采集")
                        append("采集仅在前台进行；离开 App 会显式停止会话并写入 system 事件。")
                    },
                    tone = if (status.totalDropped > 0) LabTone.Bad else LabTone.Ok,
                )
            }

            // ---- Per channel counters -----------------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "通道计数",
                subtitle = "分通道写入与丢弃",
                icon = LabIcon.TrendUp,
            )
            Spacer(Modifier.height(Space.s))
            GlassPanel {
                if (status.counters.isEmpty()) {
                    // Compact empty state: small icon + one line (no bare text block).
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(LocalLabColors.current.surfaceAlt),
                            contentAlignment = Alignment.Center,
                        ) {
                            LabIcon(
                                LabIcon.TrendUp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                size = 16.dp,
                                strokeWidth = 1.6.dp,
                            )
                        }
                        Spacer(Modifier.width(Space.m))
                        Text(
                            "开始采集后显示各通道写入计数",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    DataTable(
                        headers = listOf("模态", "通道", "写入", "丢弃"),
                        rows = status.counters.map { c ->
                            listOf(c.modality.labelZh, c.channelKey, c.written.toString(), c.droppedTotal.toString())
                        },
                        weights = listOf(1.1f, 1.5f, 0.9f, 0.9f),
                        maxRows = 12,
                    )
                }
            }

            Spacer(Modifier.height(Space.section))
            InfoLine(
                text = "会话文件结构说明",
                detail = "每个会话生成 metadata.json / device_capabilities.json / timebase.json / session_manifest.json " +
                    "以及 imu、environment、gnss、camera、quality、system 子目录；字段与单位见 DATA_FORMAT.md。",
                tone = LabTone.Info,
                icon = LabIcon.Database,
            )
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
            RecordingConfigSheet(
                recording = recording,
                imuChannels = imuChannels,
                envChannels = envChannels,
                selectedImu = selectedImu,
                selectedEnv = selectedEnv,
                rateHz = rateHz,
                envRateHz = envRateHz,
                maxRate = maxRate,
                highRateNote = highRateNote,
                enableGnss = enableGnss,
                gnssIntervalMs = gnssIntervalMs,
                enableCamera = enableCamera,
                cameraId = cameraId,
                cameraIds = cameraIds,
                cameraPeriodMs = cameraPeriodMs,
                cameraFormat = cameraFormat,
                manualCamera = manualCamera,
                cameraExposureNs = cameraExposureNs,
                cameraIso = cameraIso,
                cameraFocusDiopters = cameraFocusDiopters,
                cameraAeLock = cameraAeLock,
                cameraAfLock = cameraAfLock,
                cameraAwbLock = cameraAwbLock,
                cameraManualCaps = cameraManualCaps,
                cameraAwbLockSupported = cameraAwbLockSupported,
                durationSec = durationSec,
                locationGranted = locationPermission.granted,
                cameraGranted = cameraPermission.granted,
                storageFreeBytes = status.storageFreeBytes,
                profiles = profiles,
                profileLoadErrors = profileLoadErrors,
                selectedProfileId = selectedProfileId,
                profileApplied = profileApplied,
                profileWarnings = profileWarnings,
                onSelectProfile = { applyProfile(it) },
                onSelectAllImu = { markCustomConfiguration(); selectedImu = imuChannels.map { it.channelKey }.toSet() },
                onClearImu = { markCustomConfiguration(); selectedImu = emptySet() },
                onToggleImu = { key ->
                    markCustomConfiguration()
                    selectedImu = if (key in selectedImu) selectedImu - key else selectedImu + key
                },
                onRate = { markCustomConfiguration(); rateHz = it },
                onToggleEnv = { key ->
                    markCustomConfiguration()
                    selectedEnv = if (key in selectedEnv) selectedEnv - key else selectedEnv + key
                },
                onEnvRate = { markCustomConfiguration(); envRateHz = it },
                onEnableGnss = { markCustomConfiguration(); enableGnss = it },
                onGnssInterval = { markCustomConfiguration(); gnssIntervalMs = it },
                onEnableCamera = { markCustomConfiguration(); enableCamera = it },
                onCameraId = { markCustomConfiguration(); cameraId = it },
                onCameraFormat = { markCustomConfiguration(); cameraFormat = it },
                onCameraPeriod = { markCustomConfiguration(); cameraPeriodMs = it },
                onManualCamera = { markCustomConfiguration(); manualCamera = it },
                onCameraExposure = { markCustomConfiguration(); cameraExposureNs = it },
                onCameraIso = { markCustomConfiguration(); cameraIso = it },
                onCameraFocus = { markCustomConfiguration(); cameraFocusDiopters = it },
                onCameraAeLock = { markCustomConfiguration(); cameraAeLock = it },
                onCameraAfLock = { markCustomConfiguration(); cameraAfLock = it },
                onCameraAwbLock = { markCustomConfiguration(); cameraAwbLock = it },
                onDuration = { markCustomConfiguration(); durationSec = it },
                onRequestLocation = { locationPermission.request() },
                onRequestCamera = { cameraPermission.request() },
                onClose = { configSheetOpen = false },
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Configuration sheet: every capture parameter lives here.
// ---------------------------------------------------------------------------------------------

@Composable
private fun RecordingConfigSheet(
    recording: Boolean,
    imuChannels: List<SensorDescriptor>,
    envChannels: List<SensorDescriptor>,
    selectedImu: Set<String>,
    selectedEnv: Set<String>,
    rateHz: Int,
    envRateHz: Int,
    maxRate: Double?,
    highRateNote: String?,
    enableGnss: Boolean,
    gnssIntervalMs: Long,
    enableCamera: Boolean,
    cameraId: String?,
    cameraIds: List<String>,
    cameraPeriodMs: Long,
    cameraFormat: String,
    manualCamera: Boolean,
    cameraExposureNs: Long?,
    cameraIso: Int?,
    cameraFocusDiopters: Float?,
    cameraAeLock: Boolean,
    cameraAfLock: Boolean,
    cameraAwbLock: Boolean,
    cameraManualCaps: ManualCapabilities?,
    cameraAwbLockSupported: Boolean?,
    durationSec: Int,
    locationGranted: Boolean,
    cameraGranted: Boolean,
    storageFreeBytes: Long,
    profiles: List<RecordingProfile>,
    profileLoadErrors: List<String>,
    selectedProfileId: String?,
    profileApplied: List<String>,
    profileWarnings: List<String>,
    onSelectProfile: (RecordingProfile?) -> Unit,
    onSelectAllImu: () -> Unit,
    onClearImu: () -> Unit,
    onToggleImu: (String) -> Unit,
    onRate: (Int) -> Unit,
    onToggleEnv: (String) -> Unit,
    onEnvRate: (Int) -> Unit,
    onEnableGnss: (Boolean) -> Unit,
    onGnssInterval: (Long) -> Unit,
    onEnableCamera: (Boolean) -> Unit,
    onCameraId: (String) -> Unit,
    onCameraPeriod: (Long) -> Unit,
    onCameraFormat: (String) -> Unit,
    onManualCamera: (Boolean) -> Unit,
    onCameraExposure: (Long?) -> Unit,
    onCameraIso: (Int?) -> Unit,
    onCameraFocus: (Float?) -> Unit,
    onCameraAeLock: (Boolean) -> Unit,
    onCameraAfLock: (Boolean) -> Unit,
    onCameraAwbLock: (Boolean) -> Unit,
    onDuration: (Int) -> Unit,
    onRequestLocation: () -> Unit,
    onRequestCamera: () -> Unit,
    onClose: () -> Unit,
) {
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
                    "采集配置",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "IMU ${selectedImu.size} · 环境 ${selectedEnv.size} · 时长 " +
                        (if (durationSec > 0) "${durationSec}s" else "不限"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButtonLab(LabIcon.Close, "关闭采集配置", onClose, size = Sizes.touch)
        }

        // ---- 采集方案（Profile）：只读内置方案 → 一键映射到下方所有采集参数 ---------------------
        SheetLabel(
            title = "采集方案 / Profile",
            trailingText = if (recording) "采集中已锁定" else null,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            PillChip(
                text = "自定义",
                selected = selectedProfileId == null,
                enabled = !recording,
                onClick = { onSelectProfile(null) },
            )
            profiles.forEach { profile ->
                PillChip(
                    text = profile.name,
                    selected = selectedProfileId == profile.id,
                    enabled = !recording,
                    onClick = { onSelectProfile(profile) },
                    trailingText = profile.id,
                )
            }
        }
        if (profiles.isEmpty() && profileLoadErrors.isEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Caption("未发现内置采集方案（assets/profiles/ 为空）。")
        }
        if (profileLoadErrors.isNotEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Caption("内置方案读取失败 " + profileLoadErrors.size + " 项：" + profileLoadErrors.joinToString("；"))
        }
        val selectedProfile = profiles.firstOrNull { it.id == selectedProfileId }
        if (selectedProfile != null) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "已应用 · " + selectedProfile.name + "（" + selectedProfile.id + "）",
                detail = buildString {
                    appendLine(selectedProfile.description)
                    appendLine()
                    appendLine("已映射到采集配置：")
                    if (profileApplied.isEmpty()) {
                        appendLine("· （无）")
                    } else {
                        profileApplied.forEach { appendLine("· " + it) }
                    }
                    if (profileWarnings.isNotEmpty()) {
                        appendLine()
                        appendLine("降级 / 忽略：")
                        profileWarnings.forEach { appendLine("· " + it) }
                    }
                    appendLine()
                    append("方案来自 assets/profiles/；选择后仍可在下方手动微调，手动改动会自动切回“自定义”并不再写入 profile_id。")
                },
                tone = if (profileWarnings.isEmpty()) LabTone.Ok else LabTone.Warn,
                icon = if (profileWarnings.isEmpty()) LabIcon.Check else LabIcon.Warning,
                detailTitle = "采集方案说明",
            )
        } else {
            Spacer(Modifier.height(Space.xs))
            Caption("自定义：下方所有参数可手动调整；选择内置方案会覆盖 IMU / GNSS / 相机 / 时长设置。")
        }
        Spacer(Modifier.height(Space.m))
        GlassDivider()

        SheetLabel(
            title = "IMU 通道",
            trailing = {
                PillChip("全选", enabled = !recording, onClick = onSelectAllImu)
                Spacer(Modifier.width(Space.xs))
                PillChip("清空", enabled = !recording, onClick = onClearImu)
            },
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            imuChannels.forEach { d ->
                PillChip(
                    text = imuLabel(d.channelKey),
                    selected = d.channelKey in selectedImu,
                    enabled = !recording,
                    onClick = { onToggleImu(d.channelKey) },
                    trailingText = d.declaredMaxRateHz?.let { Fmt.number(it, 0) + "Hz" },
                )
            }
        }
        if (imuChannels.isEmpty()) {
            Spacer(Modifier.height(Space.s))
            Caption("本机未枚举到 IMU 传感器")
        }

        SheetLabel(
            title = "IMU 采样率",
            trailingText = maxRate?.let { "设备上限 " + Fmt.number(it, 1) + " Hz" },
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            listOf(10, 25, 50, 100, 200, 415).forEach { hz ->
                PillChip(
                    text = hz.toString() + "Hz",
                    selected = rateHz == hz,
                    enabled = !recording,
                    onClick = { onRate(hz) },
                )
            }
            PillChip(
                text = "设备最高",
                selected = rateHz == -1,
                enabled = !recording,
                onClick = { onRate(-1) },
            )
        }
        Spacer(Modifier.height(Space.xs))
        Caption(highRateNote ?: "请求频率超过 200 Hz 时需要 HIGH_SAMPLING_RATE_SENSORS（本机已具备）")

        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))

        SheetLabel(title = "环境传感器", trailingText = if (recording) "采集中已锁定" else null)
        if (envChannels.isEmpty()) {
            Caption("本机无环境光/接近/气压/温度/湿度传感器")
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                envChannels.forEach { d ->
                    PillChip(
                        text = envLabel(d.channelKey) + (if (d.isOnChange) " · 事件" else ""),
                        selected = d.channelKey in selectedEnv,
                        enabled = !recording,
                        onClick = { onToggleEnv(d.channelKey) },
                    )
                }
            }
            Spacer(Modifier.height(Space.s))
            Caption("连续型请求周期 " + envRateHz + " Hz（on-change 仅记录事件）")
            Spacer(Modifier.height(Space.xs))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                listOf(1, 5, 10, 50).forEach { hz ->
                    PillChip(
                        text = hz.toString() + "Hz",
                        selected = envRateHz == hz,
                        enabled = !recording,
                        onClick = { onEnvRate(hz) },
                    )
                }
            }
        }

        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))

        SheetLabel(title = "定位与视觉")
        LabSwitchRow(
            title = "GNSS 原始观测",
            checked = enableGnss,
            onCheckedChange = onEnableGnss,
            subtitle = if (locationGranted) {
                "位置 / 卫星状态 / GnssClock / GnssMeasurement / NMEA"
            } else {
                "缺少精确定位权限，开启后会降级跳过"
            },
            enabled = !recording,
            icon = LabIcon.Satellite,
        )
        if (!locationGranted) {
            Spacer(Modifier.height(Space.xs))
            LabButton(
                text = "授予定位权限",
                onClick = onRequestLocation,
                variant = LabButtonVariant.Secondary,
                icon = LabIcon.Shield,
                enabled = !recording,
            )
        }
        if (enableGnss) {
            Spacer(Modifier.height(Space.xs))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                listOf(200L, 500L, 1000L, 5000L).forEach { ms ->
                    PillChip(
                        text = ms.toString() + "ms",
                        selected = gnssIntervalMs == ms,
                        enabled = !recording,
                        onClick = { onGnssInterval(ms) },
                    )
                }
            }
        }

        Spacer(Modifier.height(Space.m))
        LabSwitchRow(
            title = "相机采集",
            checked = enableCamera,
            onCheckedChange = onEnableCamera,
            subtitle = if (cameraFormat == "JPEG") "定时 JPEG 与曝光元数据" else "连续 MP4，供录制后按需抽帧",
            enabled = !recording,
            icon = LabIcon.Camera,
        )
        if (!cameraGranted) {
            Spacer(Modifier.height(Space.xs))
            LabButton(
                text = "授予相机权限",
                onClick = onRequestCamera,
                variant = LabButtonVariant.Secondary,
                icon = LabIcon.Shield,
                enabled = !recording,
            )
        }
        if (enableCamera) {
            Spacer(Modifier.height(Space.xs))
            if (cameraIds.isEmpty()) {
                Caption("未发现可用相机，该模态将被跳过")
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    cameraIds.forEach { id ->
                        PillChip(
                            text = "Camera " + id,
                            selected = cameraId == id,
                            enabled = !recording,
                            onClick = { onCameraId(id) },
                        )
                    }
                }
                Spacer(Modifier.height(Space.xs))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    PillChip("连续视频", selected = cameraFormat != "JPEG", enabled = !recording,
                        onClick = { onCameraFormat(RecordingConfig.CAMERA_VIDEO_FORMAT) })
                    PillChip("定时 JPEG", selected = cameraFormat == "JPEG", enabled = !recording,
                        onClick = { onCameraFormat("JPEG") })
                }
                if (cameraFormat != "JPEG") {
                    Caption("静音 H.264 视频，最高 720p。曝光时间另存，视频帧与 IMU 未自动对齐。")
                } else {
                    Caption("JPEG 周期：上一帧完成后再计时")
                    Spacer(Modifier.height(Space.xs))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        listOf(200L, 500L, 1000L, 2000L, 5000L).forEach { ms ->
                            PillChip(
                                text = ms.toString() + "ms",
                                selected = cameraPeriodMs == ms,
                                enabled = !recording,
                                onClick = { onCameraPeriod(ms) },
                            )
                        }
                    }

                    // ---- 固定手动相机参数（录制时逐帧写入 CaptureRequest；不支持则降级并提示）----------
                    Spacer(Modifier.height(Space.m))
                    GlassDivider()
                    Spacer(Modifier.height(Space.xs))
                    LabSwitchRow(
                        title = "手动固定相机参数",
                        checked = manualCamera,
                        onCheckedChange = onManualCamera,
                        subtitle = "曝光 / ISO / 对焦距离 + AE/AF/AWB 锁定（按设备能力 clamp，不能用的参数自动降级）",
                        enabled = !recording,
                        icon = LabIcon.Sliders,
                    )
                    if (manualCamera) {
                        Spacer(Modifier.height(Space.xs))
                        Caption(cameraCapabilityText(cameraManualCaps))

                        SheetLabel(
                            title = "曝光时间",
                            trailingText = if (cameraExposureNs == null) "自动" else CameraManualPlanner.formatExposureNs(cameraExposureNs!!),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            PillChip(
                                text = "自动",
                                selected = cameraExposureNs == null,
                                enabled = !recording,
                                onClick = { onCameraExposure(null) },
                            )
                            listOf(1L, 2L, 5L, 10L, 20L, 50L).forEach { ms ->
                                val ns = ms * 1_000_000L
                                PillChip(
                                    text = ms.toString() + "ms",
                                    selected = cameraExposureNs == ns,
                                    enabled = !recording,
                                    onClick = { onCameraExposure(ns) },
                                )
                            }
                        }

                        SheetLabel(
                            title = "ISO",
                            trailingText = if (cameraIso == null) "自动" else cameraIso.toString(),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            PillChip(
                                text = "自动",
                                selected = cameraIso == null,
                                enabled = !recording,
                                onClick = { onCameraIso(null) },
                            )
                            listOf(100, 200, 400, 800, 1600).forEach { iso ->
                                PillChip(
                                    text = iso.toString(),
                                    selected = cameraIso == iso,
                                    enabled = !recording,
                                    onClick = { onCameraIso(iso) },
                                )
                            }
                        }

                        val caps = cameraManualCaps
                        SheetLabel(
                            title = "对焦距离",
                            trailingText = when {
                                cameraFocusDiopters == null -> "自动"
                                cameraFocusDiopters == 0f -> "无穷远"
                                else -> CameraManualPlanner.formatDiopters(cameraFocusDiopters!!) + " dpt"
                            },
                        )
                        if (caps == null || !caps.manualFocusAvailable) {
                            Caption("该相机不支持手动对焦（AF_MODE_OFF 不可用或最小对焦距离为 0），对焦保持自动。")
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(Space.s),
                                verticalArrangement = Arrangement.spacedBy(Space.xs),
                            ) {
                                PillChip(
                                    text = "自动",
                                    selected = cameraFocusDiopters == null,
                                    enabled = !recording,
                                    onClick = { onCameraFocus(null) },
                                )
                                PillChip(
                                    text = "∞ 无穷远",
                                    selected = cameraFocusDiopters == 0f,
                                    enabled = !recording,
                                    onClick = { onCameraFocus(0f) },
                                )
                                val nearest = caps.minimumFocusDistanceDiopters
                                PillChip(
                                    text = "最近 " + CameraManualPlanner.formatDiopters(nearest) + " dpt",
                                    selected = cameraFocusDiopters == nearest,
                                    enabled = !recording,
                                    onClick = { onCameraFocus(nearest) },
                                )
                                val middle = nearest / 2f
                                if (middle > 0f) {
                                    PillChip(
                                        text = "中间 " + CameraManualPlanner.formatDiopters(middle) + " dpt",
                                        selected = cameraFocusDiopters == middle,
                                        enabled = !recording,
                                        onClick = { onCameraFocus(middle) },
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(Space.xs))
                        Caption("3A 锁定（手动曝光/对焦已固定时对应锁定无需额外设置）")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            PillChip(
                                text = "AE 锁定",
                                selected = cameraAeLock,
                                enabled = !recording,
                                onClick = { onCameraAeLock(!cameraAeLock) },
                            )
                            PillChip(
                                text = "AF 锁定",
                                selected = cameraAfLock,
                                enabled = !recording,
                                onClick = { onCameraAfLock(!cameraAfLock) },
                            )
                            PillChip(
                                text = "AWB 锁定",
                                selected = cameraAwbLock,
                                enabled = !recording,
                                onClick = { onCameraAwbLock(!cameraAwbLock) },
                            )
                        }

                        val manualRequest = CameraManualRequest(
                            exposureTimeNs = cameraExposureNs,
                            iso = cameraIso,
                            focusDistanceDiopters = cameraFocusDiopters,
                            aeLock = cameraAeLock,
                            afLock = cameraAfLock,
                            awbLock = cameraAwbLock,
                        )
                        val manualPlan = CameraManualPlanner.plan(
                            request = manualRequest,
                            capabilities = cameraManualCaps,
                            awbLockSupported = cameraAwbLockSupported,
                        )
                        if (manualPlan.warningNotes.isNotEmpty()) {
                            Spacer(Modifier.height(Space.s))
                            InfoLine(
                                text = "手动参数将降级 / 钳位",
                                detail = buildString {
                                    appendLine("实际生效：")
                                    if (manualPlan.appliedNotes.isEmpty()) {
                                        appendLine("· （无，全部保持自动）")
                                    } else {
                                        manualPlan.appliedNotes.forEach { appendLine("· " + it) }
                                    }
                                    appendLine()
                                    appendLine("降级 / 忽略：")
                                    manualPlan.warningNotes.forEach { appendLine("· " + it) }
                                },
                                tone = LabTone.Warn,
                                icon = LabIcon.Warning,
                            )
                        } else if (manualPlan.appliedNotes.isNotEmpty()) {
                            Spacer(Modifier.height(Space.s))
                            InfoLine(
                                text = "手动参数将生效",
                                detail = manualPlan.appliedNotes.joinToString("\n") { "· " + it },
                                tone = LabTone.Ok,
                                icon = LabIcon.Check,
                            )
                        }
                        Spacer(Modifier.height(Space.xs))
                        InfoLine(
                            text = "Camera2 手动参数说明",
                            detail = "曝光/ISO 需要相机声明 MANUAL_SENSOR 与有效范围；对焦写 LENS_FOCUS_DISTANCE（屈光度 1/m，0=无穷远），" +
                                "需要 AF_MODE_OFF 且最小对焦距离 > 0；AE/AF/AWB 锁定分别写 CONTROL_AE_LOCK / AF_MODE=OFF（Camera2 无独立 AF_LOCK）/ CONTROL_AWB_LOCK。" +
                                "超范围会被 clamp，不支持则忽略并降级为自动；实际生效值与降级原因写入会话 manifest 的相机 source notes，" +
                                "manifest config 保留请求值（便于离线复现）。",
                            tone = LabTone.Info,
                            icon = LabIcon.Info,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.xs))

        SheetLabel(
            title = "会话时长",
            trailingText = if (storageFreeBytes > 0) "可用 " + Fmt.bytes(storageFreeBytes) else null,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            listOf(0, 30, 60, 300, 600).forEach { sec ->
                PillChip(
                    text = if (sec == 0) "不限时" else sec.toString() + "s",
                    selected = durationSec == sec,
                    enabled = !recording,
                    onClick = { onDuration(sec) },
                )
            }
        }
        Spacer(Modifier.height(Space.xs))
        Caption("到点自动停止；可用存储低于 256 MB 时拒绝启动采集。")
        if (recording) {
            Spacer(Modifier.height(Space.xs))
            Caption("采集进行中：配置已锁定，实际频率见「质量分析」")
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
private fun SheetLabel(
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

private fun recordStateLabel(state: RecordingState): String = when (state) {
    RecordingState.RECORDING -> "采集中"
    RecordingState.PREPARING -> "准备中"
    RecordingState.STOPPING -> "收尾中"
    RecordingState.COMPLETED -> "已完成"
    RecordingState.ERROR -> "异常结束"
    RecordingState.IDLE -> "待命"
}

private fun recordStateTone(state: RecordingState): LabTone = when (state) {
    RecordingState.RECORDING -> LabTone.Bad
    RecordingState.COMPLETED -> LabTone.Ok
    RecordingState.ERROR -> LabTone.Bad
    RecordingState.IDLE -> LabTone.Neutral
    else -> LabTone.Warn
}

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

private fun imuLabel(key: String): String = when (key) {
    "accel" -> "加速度计"
    "accel_uncal" -> "加速度计未校准"
    "gyro" -> "陀螺仪"
    "gyro_uncal" -> "陀螺仪未校准"
    "mag" -> "磁力计"
    "mag_uncal" -> "磁力计未校准"
    "gravity" -> "重力"
    "linear_accel" -> "线性加速度"
    "rotation_vector" -> "旋转矢量"
    "game_rotation_vector" -> "游戏旋转矢量"
    "geomagnetic_rotation_vector" -> "地磁旋转矢量"
    else -> key
}

private fun envLabel(key: String): String = when (key) {
    "light" -> "环境光"
    "proximity" -> "接近"
    "pressure" -> "气压"
    "ambient_temperature" -> "环境温度"
    "relative_humidity" -> "相对湿度"
    else -> key
}

/**
 * Camera2 LENS_FACING 的可读名称；读取失败返回 "unknown"（不猜测）。
 * 只应在 IO 线程调用（CameraManager IPC），结果缓存到 [RecordingScreen] 的状态里。
 */
/** 相机手动能力的一行人话摘要（配置页显示；null 表示读取失败，启动时按设备能力降级）。 */
private fun cameraCapabilityText(caps: ManualCapabilities?): String {
    if (caps == null) return "未能读取相机手动能力：启动时将按设备能力自动降级，并把原因写入会话提示。"
    val exposure = if (caps.manualExposureAvailable) {
        CameraManualPlanner.formatExposureNs(caps.exposureTimeMinNs) + " – " +
            CameraManualPlanner.formatExposureNs(caps.exposureTimeMaxNs)
    } else {
        "不可手动"
    }
    val iso = if (caps.manualIsoAvailable) caps.isoMin.toString() + " – " + caps.isoMax else "不可手动"
    val focus = if (caps.manualFocusAvailable) {
        "最近 " + CameraManualPlanner.formatDiopters(caps.minimumFocusDistanceDiopters) + " diopters"
    } else {
        "不可手动"
    }
    return "能力范围：曝光 " + exposure + " · ISO " + iso + " · 对焦 " + focus
}

private fun cameraFacingOf(context: Context, cameraId: String): String {
    val characteristics = CameraCatalog.characteristics(context, cameraId) ?: return "unknown"
    val facing = try {
        characteristics.get(CameraCharacteristics.LENS_FACING)
    } catch (t: Throwable) {
        null
    } ?: return "unknown"
    return CameraCatalog.lensFacingName(facing)
}

/** profile 的 camera role → 本机 cameraId；any 优先后置相机，再退回第一个；找不到返回 null。 */
private fun resolveCameraIdForRole(
    role: String,
    cameraIds: List<String>,
    facingById: Map<String, String>,
): String? {
    if (cameraIds.isEmpty()) return null
    if (role == ProfileSource.Camera.ROLE_ANY) {
        return cameraIds.firstOrNull { facingById[it] == ProfileSource.Camera.ROLE_BACK } ?: cameraIds.first()
    }
    return cameraIds.firstOrNull { facingById[it] == role }
}
