@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.sensorlab.android.ui.vision

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.model.CameraDeviceAudit
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.camera.CaptureMath
import com.sensorlab.android.sensor.camera.ProCaptureController
import com.sensorlab.android.sensor.camera.ProCaptureRecord
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.LabSwitchRow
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
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 专业采集面板（UI V2）。
 *
 * 职责不变：
 *  - 运行时探测所选相机的专业能力（RAW / 手动曝光 / 手动 ISO / 手动对焦 / 数码变焦 / AE-AF）；
 *  - 全分辨率 YUV→无损 PNG、RAW→DNG、JPEG 三种单帧采集；
 *  - 手动参数：3 个关键滑杆常驻，AF 模式 / MF 锁焦 / AE 锁定 / AF 触发收纳进「更多参数」BottomSheet；
 *  - 最近一次采集结果卡（复制路径 / 分享路径 / 完整元数据），能力缺失时给出中文降级提示。
 *
 * 专业采集使用独立的 Camera2 会话，进入本页前 VisionScreen 会先释放预览会话；
 * 本面板没有预览画面（单帧采集会话没有预览 Surface）。
 */
@Composable
fun ProCapturePanel(
    cameraIds: List<String>,
    audits: Map<String, CameraDeviceAudit>,
    selectedId: String?,
    onSelectCamera: (String) -> Unit,
    permissionGranted: Boolean,
    onReleaseCamera: () -> Unit,
    tabs: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val controller = remember(appContext) { ProCaptureController(appContext) }
    val outputRoot = remember(appContext) { ProCaptureController.defaultOutputRoot(appContext) }
    val scope = rememberCoroutineScope()

    val activeCameraId = selectedId ?: cameraIds.firstOrNull()

    var capabilities by remember { mutableStateOf<ProCaptureController.Capabilities?>(null) }
    var probing by remember { mutableStateOf(true) }
    var probeError by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    var manualExposureEnabled by remember { mutableStateOf(false) }
    var exposureFraction by remember { mutableFloatStateOf(0.35f) }
    var isoFraction by remember { mutableFloatStateOf(0f) }
    var focusMode by remember { mutableStateOf(ProCaptureController.FocusMode.AUTO) }
    var focusFraction by remember { mutableFloatStateOf(0.35f) }
    var aeLock by remember { mutableStateOf(false) }
    var afLock by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }

    var capturing by remember { mutableStateOf(false) }
    var capturingFormat by remember { mutableStateOf<ProCaptureController.ProFormat?>(null) }
    var captureError by remember { mutableStateOf<String?>(null) }
    var lastResult by remember { mutableStateOf<ProCaptureController.ProCaptureResult?>(null) }
    var savedCount by remember { mutableLongStateOf(0L) }
    var moreSheetOpen by remember { mutableStateOf(false) }
    var resultSheetOpen by remember { mutableStateOf(false) }

    // 运行时探测：相机 ID / 能力 / 输出尺寸全部来自 CameraCharacteristics，不硬编码。
    LaunchedEffect(activeCameraId, refreshKey) {
        val id = activeCameraId
        if (id == null) {
            capabilities = null
            probing = false
            return@LaunchedEffect
        }
        probing = true
        probeError = null
        val loaded = withContext(Dispatchers.IO) {
            try {
                controller.probe(id)
            } catch (t: Throwable) {
                null
            }
        }
        capabilities = loaded
        if (loaded == null) {
            probeError = "读取相机 $id 的专业采集能力失败：CameraCharacteristics 不可用或相机服务异常。"
        } else {
            // 状态与能力对齐：不支持的参数立即回到可用状态，避免 UI 展示不可执行的值。
            zoom = CaptureMath.clampZoom(zoom, loaded.manual.maxDigitalZoom)
            if (focusMode == ProCaptureController.FocusMode.MANUAL && !loaded.manual.manualFocusAvailable) {
                focusMode = ProCaptureController.FocusMode.AUTO
            }
            if (!loaded.manual.manualExposureAvailable && !loaded.manual.manualIsoAvailable) {
                manualExposureEnabled = false
                aeLock = false
            }
            if (!loaded.manual.afLockAvailable) afLock = false
        }
        probing = false
    }

    DisposableEffect(Unit) {
        onDispose { controller.close() }
    }

    fun buildManualSettings(caps: ProCaptureController.Capabilities): ProCaptureController.ManualSettings {
        val manual = caps.manual
        val exposureNs = if (manualExposureEnabled && manual.manualExposureAvailable) {
            CaptureMath.exposureFractionToNanos(exposureFraction, manual.exposureTimeMinNs, manual.exposureTimeMaxNs)
        } else {
            null
        }
        val iso = if (manualExposureEnabled && manual.manualIsoAvailable) {
            CaptureMath.isoFractionToIso(isoFraction, manual.isoMin, manual.isoMax)
        } else {
            null
        }
        val focusDistance = if (focusMode == ProCaptureController.FocusMode.MANUAL && manual.manualFocusAvailable) {
            CaptureMath.clampFocusDistanceDiopters(
                manual.minimumFocusDistanceDiopters * focusFraction,
                manual.minimumFocusDistanceDiopters,
            )
        } else {
            null
        }
        return ProCaptureController.ManualSettings(
            exposureTimeNs = exposureNs,
            iso = iso,
            focusMode = focusMode,
            focusDistanceDiopters = focusDistance,
            aeLock = aeLock,
            afLock = afLock,
            zoom = zoom,
        )
    }

    fun startCapture(format: ProCaptureController.ProFormat) {
        val caps = capabilities ?: return
        if (capturing) return
        if (!permissionGranted) {
            captureError = "缺少 CAMERA 权限：无法进行专业采集。请先在「预览」页授予相机权限。"
            return
        }
        captureError = null
        capturing = true
        capturingFormat = format
        // 同一台相机只能有一个打开的 CameraDevice：先释放预览会话，再打开专业采集会话。
        onReleaseCamera()
        val settings = buildManualSettings(caps)
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    controller.openAndCapture(caps.cameraId, format, settings, outputRoot)
                } catch (t: Throwable) {
                    ProCaptureController.CaptureOutcome(
                        null,
                        "专业采集异常：${t.javaClass.simpleName}${t.message?.let { ": $it" } ?: ""}",
                    )
                }
            }
            capturing = false
            capturingFormat = null
            val result = outcome.result
            if (result != null) {
                lastResult = result
                savedCount += 1
            } else {
                captureError = outcome.errorMessage ?: "专业采集失败（原因未知）。"
            }
        }
    }

    fun copyToClipboard(label: String, text: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        manager?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    fun shareText(label: String, text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, label)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, "分享路径"))
    }

    val caps = capabilities
    val manual = caps?.manual
    val preferredFormat = caps?.let { loaded ->
        listOf(
            ProCaptureController.ProFormat.RAW,
            ProCaptureController.ProFormat.YUV,
            ProCaptureController.ProFormat.JPEG,
        ).firstOrNull { loaded.supports(it) }
    }
    val settings = caps?.let { buildManualSettings(it) }
    val preferredSize = preferredFormat?.let { caps?.fullSizeFor(it) }
    val exposureNsValue = settings?.exposureTimeNs
    val exposureValue = exposureNsValue?.let {
        if (it >= 1_000_000L) Fmt.number(it / 1_000_000.0, 2) else Fmt.number(it / 1_000.0, 1)
    } ?: "AUTO"
    val exposureUnit = exposureNsValue?.let { if (it >= 1_000_000L) "ms" else "µs" }
    val isoDisplay = settings?.iso?.toString() ?: "AUTO"

    Column(modifier.fillMaxWidth()) {
        // ---------- Hero：当前能力 + 主按钮「全分辨率拍摄」 ----------
        if (caps != null && manual != null) {
            val heroTitle = when (preferredFormat) {
                ProCaptureController.ProFormat.RAW -> "全分辨率 RAW 采集"
                ProCaptureController.ProFormat.YUV -> "全分辨率 YUV 采集"
                ProCaptureController.ProFormat.JPEG -> "仅 JPEG 对照采集"
                null -> "专业采集不可用"
            }
            val manualParts = buildList {
                if (manual.manualExposureAvailable) add("手动曝光")
                if (manual.manualIsoAvailable) add("手动 ISO")
                if (manual.manualFocusAvailable) add("MF")
                if (manual.aeLockAvailable) add("AE 锁")
                if (manual.afLockAvailable) add("AF 触发")
            }
            HeroPanel(
                eyebrow = "PRO CAPTURE · CAMERA2",
                title = heroTitle,
                subtitle = "Cam ${caps.cameraId} · ${facingZhPro(caps.lensFacing)} · ${caps.hardwareLevel} · 单帧独占会话",
                status = {
                    StatusPill(
                        when {
                            !permissionGranted -> "缺权限"
                            capturing -> "采集中"
                            preferredFormat == null -> "无输出通道"
                            else -> "就绪"
                        },
                        tone = when {
                            !permissionGranted -> LabTone.Warn
                            capturing -> LabTone.Warn
                            preferredFormat == null -> LabTone.Bad
                            else -> LabTone.Ok
                        },
                        pulsing = capturing,
                        compact = true,
                    )
                },
                content = {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        TagChip(
                            if (manual.rawAvailable) "RAW/DNG" else "无 RAW",
                            tone = if (manual.rawAvailable) LabTone.Ok else LabTone.Neutral,
                        )
                        TagChip(
                            if (manualParts.isEmpty()) "仅自动" else manualParts.take(3).joinToString("/") + " 等",
                            tone = if (manualParts.isEmpty()) LabTone.Warn else LabTone.Ok,
                        )
                    }
                },
                actions = {
                    PillAction(
                        text = if (capturing) "采集中…" else "全分辨率拍摄",
                        onClick = {
                            val format = preferredFormat ?: return@PillAction
                            startCapture(format)
                        },
                        primary = true,
                        icon = LabIcon.Camera,
                        enabled = preferredFormat != null && !capturing && permissionGranted,
                        modifier = Modifier.weight(1f),
                    )
                    PillAction(
                        text = "更多参数",
                        onClick = { moreSheetOpen = true },
                        primary = false,
                        icon = LabIcon.Sliders,
                        modifier = Modifier.weight(1f),
                    )
                },
            )
        } else {
            val heroTitle = if (probing) "正在读取采集能力" else "专业采集不可用"
            HeroPanel(
                eyebrow = "PRO CAPTURE · CAMERA2",
                title = heroTitle,
                subtitle = if (cameraIds.isEmpty()) "未检测到可用相机" else "CameraCharacteristics 运行时探测",
                status = {
                    StatusPill(
                        if (probing) "读取中" else "不可用",
                        tone = if (probing) LabTone.Warn else LabTone.Bad,
                        compact = true,
                    )
                },
            )
        }

        // ---------- 页签（Hero 之下） ----------
        if (tabs != null) {
            Spacer(Modifier.height(Space.l))
            tabs()
        }

        // ---------- 错误 / 权限 / 降级提示 ----------
        if (!permissionGranted) {
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = "缺少 CAMERA 权限：无法打开专业采集会话",
                detail = "请先在「预览」页授予相机权限；专业采集与预览共用同一台相机，CAMERA 权限被拒绝时不会伪造任何采集结果。",
                tone = LabTone.Warn,
                icon = LabIcon.Shield,
            )
        }
        val runtimeError = captureError
        if (runtimeError != null) {
            Spacer(Modifier.height(Space.m))
            ErrorState(runtimeError)
        }

        when {
            probing -> {
                Spacer(Modifier.height(Space.section))
                GlassPanel { LoadingState("正在读取 CameraCharacteristics（手动能力 / 输出尺寸 / 变焦范围）…") }
            }
            capabilities == null -> {
                Spacer(Modifier.height(Space.section))
                ErrorState(
                    probeError ?: "无法读取所选相机的专业采集能力。",
                    onRetry = { refreshKey++ },
                )
            }
            else -> {
                val loaded = capabilities!!
                val loadedManual = loaded.manual

                // ---------- 镜头选择 ----------
                if (cameraIds.isNotEmpty()) {
                    Spacer(Modifier.height(Space.section))
                    SectionHeader(
                        title = "镜头",
                        subtitle = "${cameraIds.size} 个运行时相机 · 能力来自 CameraCharacteristics",
                        icon = LabIcon.Camera,
                    )
                    Spacer(Modifier.height(Space.s))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        for (id in cameraIds) {
                            val audit = audits[id]
                            PillChip(
                                text = "${facingZhPro(audit?.lensFacing)} · Cam $id",
                                selected = id == activeCameraId,
                                onClick = { if (id != activeCameraId) onSelectCamera(id) },
                                trailingText = audit?.hardwareLevel,
                            )
                        }
                    }
                }

                // ---------- 能力限制（长解释折叠） ----------
                val degradationNotes = loadedManual.degradationNotes()
                if (degradationNotes.isNotEmpty()) {
                    Spacer(Modifier.height(Space.m))
                    InfoLine(
                        text = "能力限制 ${degradationNotes.size} 条 · 均为运行时判定",
                        detail = degradationNotes.joinToString("\n\n"),
                        tone = LabTone.Warn,
                        icon = LabIcon.Warning,
                    )
                }

                // ---------- 采集格式与全分辨率 ----------
                Spacer(Modifier.height(Space.section))
                GlassPanel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "采集格式",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.weight(1f))
                        when {
                            capturing -> StatusPill("采集中…", tone = LabTone.Warn, pulsing = true, compact = true)
                            savedCount > 0L -> StatusPill("已保存 $savedCount 帧", tone = LabTone.Ok, compact = true)
                        }
                    }
                    Spacer(Modifier.height(Space.xs))
                    ProCaptureController.ProFormat.entries.forEachIndexed { index, format ->
                        if (index > 0) {
                            Spacer(Modifier.height(Space.s))
                            GlassDivider()
                            Spacer(Modifier.height(Space.s))
                        }
                        val fullSize = loaded.fullSizeFor(format)
                        val supported = loaded.supports(format)
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    format.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    if (fullSize != null) {
                                        "全分辨率 ${fullSize.width}×${fullSize.height} · ${loaded.sizesFor(format).size} 档尺寸"
                                    } else {
                                        "无可用输出尺寸"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(Space.s))
                            if (supported) {
                                PillAction(
                                    text = if (capturing && capturingFormat == format) "采集…" else "拍摄",
                                    onClick = { startCapture(format) },
                                    primary = false,
                                    enabled = !capturing && permissionGranted,
                                )
                            } else {
                                TagChip("不可用", LabTone.Warn)
                            }
                        }
                    }
                    Spacer(Modifier.height(Space.s))
                    InfoLine(
                        text = "YUV→无损 PNG · RAW→DNG · JPEG 有损对照",
                        detail = "采集固定使用该格式的最大输出尺寸（全分辨率），YUV 不做降采样：" +
                            "YUV_420_888 → BT.601 limited range → 无损 PNG；RAW_SENSOR → DngCreator → DNG；" +
                            "JPEG 为设备内编码 quality=100（有损，仅对照）。" +
                            "保存目录：${outputRoot.absolutePath}/<captureId>/（App 私有目录，含 image.* 与 meta.json）。",
                        tone = LabTone.Info,
                        icon = LabIcon.Info,
                    )
                }

                // ---------- 独立会话说明（长解释折叠；放在格式卡之后，让首屏先看到采集格式） ----------
                Spacer(Modifier.height(Space.m))
                InfoLine(
                    text = "独立会话 · 无预览画面",
                    detail = "专业采集使用独立的 Camera2 会话（进入本页自动释放预览）。单帧采集只配置一个输出 Surface，" +
                        "没有预览画面；采集失败或超时会返回中文错误并放弃本次采集，不保存任何伪数据。",
                    tone = LabTone.Info,
                    icon = LabIcon.Info,
                )

                // ---------- 当前参数：2×2 大数字（从 Hero 移出，保证首屏 Hero + 采集格式卡可见） ----------
                Spacer(Modifier.height(Space.section))
                GlassPanel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "当前参数",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.weight(1f))
                        StatusPill(
                            if (manualExposureEnabled) "手动" else "自动",
                            tone = if (manualExposureEnabled) LabTone.Accent else LabTone.Neutral,
                            compact = true,
                        )
                    }
                    Spacer(Modifier.height(Space.m))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        DisplayStat(
                            label = "全分辨率",
                            value = if (preferredSize != null) Fmt.number(preferredSize.width.toDouble() * preferredSize.height / 1_000_000.0, 1) else "--",
                            unit = "MP",
                            hint = preferredSize?.let { "${it.width}×${it.height}" },
                            modifier = Modifier.weight(1f),
                        )
                        DisplayStat(
                            label = "曝光",
                            value = exposureValue,
                            unit = exposureUnit,
                            tone = if (settings?.exposureTimeNs != null) LabTone.Accent else LabTone.Neutral,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(Space.m))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        DisplayStat(
                            label = "ISO",
                            value = isoDisplay,
                            tone = if (settings?.iso != null) LabTone.Accent else LabTone.Neutral,
                            modifier = Modifier.weight(1f),
                        )
                        DisplayStat(
                            label = "变焦",
                            value = Fmt.number(zoom.toDouble(), 2),
                            unit = "×",
                            tone = if (zoom > 1.001f) LabTone.Info else LabTone.Neutral,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(Space.xs))
                    InfoLine(
                        text = "实际生效参数以 CaptureResult 回读为准",
                        detail = "手动参数超出设备范围会被钳位；实际曝光 / ISO / 对焦值以 CaptureResult 回读写入 sidecar meta.json，不可回读则写 null，绝不伪造。",
                        tone = LabTone.Info,
                        icon = LabIcon.Info,
                    )
                }

                // ---------- 手动参数：3 个关键滑杆 ----------
                Spacer(Modifier.height(Space.section))
                GlassPanel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "手动参数",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.weight(1f))
                        StatusPill(
                            if (manualExposureEnabled) "手动曝光/ISO" else "自动曝光",
                            tone = if (manualExposureEnabled) LabTone.Accent else LabTone.Neutral,
                            compact = true,
                        )
                    }
                    Spacer(Modifier.height(Space.xs))
                    LabSwitchRow(
                        title = "手动曝光 / ISO",
                        checked = manualExposureEnabled,
                        onCheckedChange = { manualExposureEnabled = it },
                        subtitle = when {
                            !loadedManual.manualExposureAvailable && !loadedManual.manualIsoAvailable ->
                                "该相机不支持手动曝光/ISO（无 MANUAL_SENSOR 或未上报范围）"
                            loadedManual.manualExposureAvailable && loadedManual.manualIsoAvailable ->
                                "曝光 ${exposureRangeText(loaded)} · ISO ${loadedManual.isoMin}..${loadedManual.isoMax}"
                            loadedManual.manualExposureAvailable -> "仅支持手动曝光时间（ISO 仍自动）"
                            else -> "仅支持手动 ISO（曝光时间仍自动）"
                        },
                        enabled = loadedManual.manualExposureAvailable || loadedManual.manualIsoAvailable,
                        icon = LabIcon.Sun,
                    )
                    val exposureNs = CaptureMath.exposureFractionToNanos(
                        exposureFraction,
                        loadedManual.exposureTimeMinNs,
                        loadedManual.exposureTimeMaxNs,
                    )
                    ParamSlider(
                        label = "曝光时间 · 对数滑杆",
                        valueText = if (loadedManual.manualExposureAvailable) exposureText(exposureNs) else "不支持",
                        value = exposureFraction,
                        valueRange = 0f..1f,
                        enabled = manualExposureEnabled && loadedManual.manualExposureAvailable,
                        onValueChange = { exposureFraction = it },
                    )
                    val iso = CaptureMath.isoFractionToIso(isoFraction, loadedManual.isoMin, loadedManual.isoMax)
                    ParamSlider(
                        label = "ISO · 线性滑杆",
                        valueText = if (loadedManual.manualIsoAvailable) "ISO $iso" else "不支持",
                        value = isoFraction,
                        valueRange = 0f..1f,
                        enabled = manualExposureEnabled && loadedManual.manualIsoAvailable,
                        onValueChange = { isoFraction = it },
                    )
                    ParamSlider(
                        label = if (loadedManual.zoomAvailable) {
                            "数码变焦 · 上限 ${Fmt.number(loadedManual.maxDigitalZoom.toDouble(), 2)}×"
                        } else {
                            "该相机不支持数码变焦"
                        },
                        valueText = Fmt.number(zoom.toDouble(), 2) + "×",
                        value = zoom,
                        valueRange = 1f..(if (loadedManual.zoomAvailable) loadedManual.maxDigitalZoom.coerceAtLeast(1.01f) else 1.01f),
                        enabled = loadedManual.zoomAvailable,
                        onValueChange = { zoom = CaptureMath.clampZoom(it, loadedManual.maxDigitalZoom) },
                    )
                    Spacer(Modifier.height(Space.s))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        LabButton(
                            text = "更多参数",
                            onClick = { moreSheetOpen = true },
                            variant = LabButtonVariant.Secondary,
                            icon = LabIcon.Sliders,
                            modifier = Modifier.weight(1f),
                            fill = true,
                        )
                    }
                    Spacer(Modifier.height(Space.xs))
                    InfoLine(
                        text = "对焦 / AE / AF 锁在「更多参数」",
                        detail = "对焦模式（AF-S / AF-C / MF 锁焦）、AE 锁定、AF 触发锁定与完整范围均收纳在「更多参数」底部弹层；" +
                            "手动参数超出设备范围会被钳位，实际生效值以 CaptureResult 回读写入 sidecar meta.json。",
                        tone = LabTone.Info,
                        icon = LabIcon.Info,
                    )
                }

                // ---------- 最近一次采集 ----------
                val result = lastResult
                if (result != null) {
                    Spacer(Modifier.height(Space.section))
                    RecentResultCard(
                        result = result,
                        onCopyPath = { copyToClipboard("采集路径", resultPathText(result)) },
                        onSharePath = { shareText("专业采集文件路径", resultPathText(result)) },
                        onDetails = { resultSheetOpen = true },
                    )
                }

                Spacer(Modifier.height(Space.xxl))
            }
        }
    }

    // ---------- 「更多参数」BottomSheet：AF 模式 / MF 滑杆 / AE 锁定 / AF 触发 ----------
    val loadedCaps = capabilities
    if (moreSheetOpen && loadedCaps != null) {
        val loadedManual = loadedCaps.manual
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { moreSheetOpen = false },
            sheetState = sheetState,
            containerColor = LocalLabColors.current.surfaceHigh,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Space.xl)
                    .padding(bottom = Space.xxxl),
            ) {
                Text(
                    "对焦与锁定",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Space.s))
                Text(
                    "对焦模式",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.s))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    PillChip(
                        text = "自动 AF",
                        selected = focusMode == ProCaptureController.FocusMode.AUTO,
                        onClick = { focusMode = ProCaptureController.FocusMode.AUTO },
                    )
                    PillChip(
                        text = "连续 AF",
                        selected = focusMode == ProCaptureController.FocusMode.CONTINUOUS_PICTURE,
                        onClick = { focusMode = ProCaptureController.FocusMode.CONTINUOUS_PICTURE },
                    )
                    PillChip(
                        text = "手动 MF",
                        selected = focusMode == ProCaptureController.FocusMode.MANUAL,
                        enabled = loadedManual.manualFocusAvailable,
                        onClick = {
                            if (loadedManual.manualFocusAvailable) {
                                focusMode = ProCaptureController.FocusMode.MANUAL
                            } else {
                                captureError = "该相机不支持手动锁焦（AF 可用模式不含 OFF 或最小对焦距离为 0）。"
                                moreSheetOpen = false
                            }
                        },
                    )
                }
                if (focusMode == ProCaptureController.FocusMode.MANUAL && loadedManual.manualFocusAvailable) {
                    val diopters = loadedManual.minimumFocusDistanceDiopters * focusFraction
                    ParamSlider(
                        label = "对焦距离 · 0 = 无穷远，最大值 = 最近对焦",
                        valueText = focusText(diopters),
                        value = focusFraction,
                        valueRange = 0f..1f,
                        enabled = true,
                        onValueChange = { focusFraction = it },
                    )
                    Caption(
                        "LENS_FOCUS_DISTANCE = ${Fmt.number(diopters.toDouble(), 4)} diopter（上限 ${Fmt.number(loadedManual.minimumFocusDistanceDiopters.toDouble(), 4)}）"
                    )
                }
                Spacer(Modifier.height(Space.m))
                LabSwitchRow(
                    title = "AE 锁定",
                    checked = aeLock && !manualExposureEnabled,
                    onCheckedChange = { aeLock = it },
                    subtitle = when {
                        manualExposureEnabled -> "手动曝光/ISO 生效时 AE 已关闭，此项无需开启"
                        !loadedManual.aeLockAvailable -> "该相机没有可用的 AE 自动模式"
                        else -> "CONTROL_AE_LOCK=true，AE 保持当前曝光"
                    },
                    enabled = loadedManual.aeLockAvailable && !manualExposureEnabled,
                    icon = LabIcon.Gauge,
                )
                LabSwitchRow(
                    title = "AF 触发锁定",
                    checked = afLock && focusMode != ProCaptureController.FocusMode.MANUAL,
                    onCheckedChange = { afLock = it },
                    subtitle = when {
                        focusMode == ProCaptureController.FocusMode.MANUAL -> "MF 模式下 AF 已关闭（真正的锁焦由对焦距离决定）"
                        !loadedManual.afLockAvailable -> "该相机没有可用的 AF 自动模式"
                        else -> "CONTROL_AF_TRIGGER_START 单次触发（AF_MODE_AUTO 下对焦后保持）；Camera2 无独立 AF_LOCK 键"
                    },
                    enabled = loadedManual.afLockAvailable && focusMode != ProCaptureController.FocusMode.MANUAL,
                    icon = LabIcon.Eye,
                )
                Spacer(Modifier.height(Space.m))
                GlassDivider()
                Spacer(Modifier.height(Space.m))
                Text(
                    "能力范围",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Space.xs))
                KeyValueRow("曝光范围", exposureRangeText(loadedCaps))
                KeyValueRow("ISO 范围", "${loadedManual.isoMin} .. ${loadedManual.isoMax}")
                KeyValueRow(
                    "最小对焦距离",
                    if (loadedManual.minimumFocusDistanceDiopters > 0f) {
                        "${Fmt.number(loadedManual.minimumFocusDistanceDiopters.toDouble(), 3)} diopter · " +
                            focusText(loadedManual.minimumFocusDistanceDiopters)
                    } else {
                        "固定焦距 / 未上报"
                    },
                )
                KeyValueRow(
                    "最大数码变焦",
                    if (loadedManual.zoomAvailable) Fmt.number(loadedManual.maxDigitalZoom.toDouble(), 2) + "×" else "不支持（≤1.0×）",
                )
                Spacer(Modifier.height(Space.s))
                Caption("能力清单（CameraCharacteristics 运行时判定）")
                KeyValueRow("RAW / DNG", if (loadedManual.rawAvailable) "可用" else "不可用")
                KeyValueRow("手动曝光", if (loadedManual.manualExposureAvailable) "可用" else "不可用")
                KeyValueRow("手动 ISO", if (loadedManual.manualIsoAvailable) "可用" else "不可用")
                KeyValueRow("MF 锁焦", if (loadedManual.manualFocusAvailable) "可用" else "不可用")
                KeyValueRow("AE 锁定", if (loadedManual.aeLockAvailable) "可用" else "不可用")
                KeyValueRow("AF 触发", if (loadedManual.afLockAvailable) "可用" else "不可用")
                KeyValueRow("数码变焦", if (loadedManual.zoomAvailable) "可用" else "不可用")
                KeyValueRow("时间戳来源", "${loadedCaps.timestampSource} · known=${loadedCaps.timestampSourceKnown}")
                KeyValueRow("对焦距离标定", loadedCaps.focusDistanceCalibration)
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "参数以 CaptureResult 回读为准",
                    detail = "手动参数超出设备范围会被钳位并在采集警告中说明；实际曝光 / ISO / 对焦值以 CaptureResult 回读写入 sidecar meta.json，不可回读则写 null，绝不伪造。",
                    tone = LabTone.Info,
                    icon = LabIcon.Info,
                )
            }
        }
    }

    // ---------- 采集结果完整元数据 BottomSheet ----------
    if (resultSheetOpen) {
        val result = lastResult
        if (result != null) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { resultSheetOpen = false },
                sheetState = sheetState,
                containerColor = LocalLabColors.current.surfaceHigh,
                shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
            ) {
                ProResultDetailContent(result)
            }
        }
    }
}

// -------------------------------------------------------------------------------------------------
// 最近一次采集结果卡
// -------------------------------------------------------------------------------------------------

@Composable
private fun RecentResultCard(
    result: ProCaptureController.ProCaptureResult,
    onCopyPath: () -> Unit,
    onSharePath: () -> Unit,
    onDetails: () -> Unit,
) {
    val record = result.record
    GlassPanel(accent = LabTone.Ok) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LabIcon(LabIcon.Check, tint = MaterialTheme.colorScheme.primary, size = 18.dp)
            Spacer(Modifier.width(Space.s))
            Text(
                "最近采集",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            TagChip(record.format, if (record.fullResolution) LabTone.Ok else LabTone.Warn)
        }
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            DisplayStat(
                label = "分辨率",
                value = "${record.width}×${record.height}",
                tone = if (record.fullResolution) LabTone.Ok else LabTone.Warn,
                hint = if (record.fullResolution) "全分辨率" else "非最大尺寸",
                modifier = Modifier.weight(1.2f),
            )
            DisplayStat(
                label = "文件大小",
                value = Fmt.bytes(result.imageFile.length()),
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            LabButton(
                text = "复制路径",
                onClick = onCopyPath,
                variant = LabButtonVariant.Secondary,
                icon = LabIcon.Export,
                fill = true,
                modifier = Modifier.weight(1f),
            )
            LabButton(
                text = "分享路径",
                onClick = onSharePath,
                variant = LabButtonVariant.Secondary,
                icon = LabIcon.Export,
                fill = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        LabButton(
            text = "完整元数据",
            onClick = onDetails,
            variant = LabButtonVariant.Secondary,
            icon = LabIcon.Eye,
            fill = true,
        )
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "sidecar meta.json 已写入",
            detail = resultPathText(result),
            tone = LabTone.Neutral,
            icon = LabIcon.Storage,
        )
    }
}

// -------------------------------------------------------------------------------------------------
// 采集结果完整元数据
// -------------------------------------------------------------------------------------------------

@Composable
private fun ProResultDetailContent(result: ProCaptureController.ProCaptureResult) {
    val record = result.record
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.xl)
            .padding(bottom = Space.xxxl),
    ) {
        Text(
            "采集元数据",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            TagChip(record.format, if (record.fullResolution) LabTone.Ok else LabTone.Warn)
            TagChip(
                if (record.captureResultMatched) "CaptureResult 已匹配" else "未匹配",
                tone = if (record.captureResultMatched) LabTone.Ok else LabTone.Warn,
            )
        }
        Spacer(Modifier.height(Space.m))
        KeyValueRow("采集 ID", record.captureId, valueMaxLines = 1)
        KeyValueRow("图像文件", result.imageFile.absolutePath, valueMaxLines = 2)
        KeyValueRow("Sidecar JSON", result.sidecarFile.absolutePath, valueMaxLines = 2)
        KeyValueRow("分辨率", "${record.width}×${record.height} · ${if (record.fullResolution) "全分辨率" else "非最大尺寸"}", valueMaxLines = 1)
        KeyValueRow("图像时间戳", "${record.imageTimestampNanos} ns（Image.getTimestamp）", valueMaxLines = 1)
        KeyValueRow(
            "CaptureResult 时间戳",
            if (record.captureResultTimestampAvailable) "${record.captureResultTimestampNanos} ns" else "未上报",
            valueMaxLines = 1,
        )
        KeyValueRow("时间戳来源", "${record.timestampSource} · known=${record.timestampSourceKnown}")
        KeyValueRow("曝光 / ISO", "${exposureMeasureText(record)} · ${isoMeasureText(record)}", valueMaxLines = 1)
        KeyValueRow("对焦", "${CaptureMath.afStateName(record.afState)} · ${focusMeasureText(record)}", valueMaxLines = 1)
        KeyValueRow("AE 状态", CaptureMath.aeStateName(record.aeState), valueMaxLines = 1)
        KeyValueRow("实际生效参数", appliedSettingsText(record.applied), valueMaxLines = 2)
        KeyValueRow(
            "变焦 / 裁剪",
            if (record.cropRegion != null) {
                Fmt.number(record.applied.zoomRatio.toDouble(), 2) + "× · [" +
                    record.cropRegion!!.left + "," + record.cropRegion!!.top + "] - [" +
                    record.cropRegion!!.right + "," + record.cropRegion!!.bottom + "]"
            } else {
                "1.00×（未裁剪）"
            },
            valueMaxLines = 2,
        )
        KeyValueRow("镜头", "${facingZhPro(record.lensFacing)} · ${record.hardwareLevel}")
        KeyValueRow("传感器 activeArray", "${record.sensorActiveArrayWidth}×${record.sensorActiveArrayHeight}")
        KeyValueRow("帧时长", if (record.frameDurationAvailable) "${record.frameDurationNanos} ns" else "未上报")
        KeyValueRow("对焦距离", if (record.focusDistanceAvailable) "${record.focusDistanceDiopters} diopter" else "未上报")
        KeyValueRow("结果匹配", "capture_result_matched=${record.captureResultMatched}")
        KeyValueRow(
            "流配置",
            record.streamConfigurations.joinToString("; ") {
                "${it.surface}/${it.format} ${it.width}×${it.height}"
            },
            valueMaxLines = 2,
        )
        KeyValueRow("后处理", record.postProcessing.joinToString(" ⏎ "), valueMaxLines = 4)
        KeyValueRow(
            "文件",
            record.files.joinToString("; ") { "${it.role}: ${it.relativePath}（${Fmt.bytes(it.bytes)}）" },
            valueMaxLines = 2,
        )
        if (record.notes.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            Caption("本次采集说明")
            for (note in record.notes.take(8)) {
                Caption("· " + note)
                Spacer(Modifier.height(Space.xxs))
            }
            if (record.notes.size > 8) {
                Caption("… 其余 ${record.notes.size - 8} 条见 sidecar meta.json 的 notes 字段")
            }
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "schema=${com.sensorlab.android.sensor.camera.PRO_CAPTURE_SCHEMA}",
            detail = "sidecar meta.json 含全部字段（schema、设备、镜头、流配置、手动参数回读、后处理步骤、文件清单与 notes），用于离线复核。",
            tone = LabTone.Info,
            icon = LabIcon.Chip,
        )
    }
}

// -------------------------------------------------------------------------------------------------
// 子组件
// -------------------------------------------------------------------------------------------------

@Composable
private fun ParamSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.s))
            Text(
                valueText,
                style = LabType.mono,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// -------------------------------------------------------------------------------------------------
// 文案 / 格式化
// -------------------------------------------------------------------------------------------------

private fun resultPathText(result: ProCaptureController.ProCaptureResult): String =
    "图像：${result.imageFile.absolutePath}\n" +
        "Sidecar：${result.sidecarFile.absolutePath}\n" +
        "采集 ID：${result.record.captureId}\n" +
        "分辨率：${result.record.width}×${result.record.height} · 格式 ${result.record.format}"

private fun facingZhPro(raw: String?): String = when (raw) {
    "back" -> "后置"
    "front" -> "前置"
    "external" -> "外接"
    null -> "未知"
    else -> raw
}

private fun exposureRangeText(caps: ProCaptureController.Capabilities): String {
    val manual = caps.manual
    return if (manual.manualExposureAvailable) {
        "${Fmt.millisNanos(manual.exposureTimeMinNs)} .. ${Fmt.millisNanos(manual.exposureTimeMaxNs)}"
    } else {
        "不可用"
    }
}

private fun exposureText(nanos: Long): String {
    if (nanos <= 0L) return "--"
    return if (nanos >= 1_000_000L) {
        Fmt.number(nanos / 1_000_000.0, 2) + " ms"
    } else {
        Fmt.number(nanos / 1_000.0, 1) + " µs"
    }
}

private fun focusText(diopters: Float): String {
    if (!diopters.isFinite() || diopters <= 0f) return "∞（无穷远）"
    val meters = 1.0 / diopters.toDouble()
    return if (meters < 1.0) {
        Fmt.number(meters * 100.0, 1) + " cm"
    } else {
        Fmt.number(meters, 2) + " m"
    }
}

private fun exposureMeasureText(record: ProCaptureRecord): String =
    if (record.exposureTimeAvailable) exposureText(record.exposureTimeNanos) else "未上报"

private fun isoMeasureText(record: ProCaptureRecord): String =
    if (record.sensitivityAvailable) "ISO " + record.sensitivityIso else "ISO 未上报"

private fun focusMeasureText(record: ProCaptureRecord): String =
    if (record.focusDistanceAvailable) {
        focusText(record.focusDistanceDiopters) + " / " + Fmt.number(record.focusDistanceDiopters.toDouble(), 3) + " diopter"
    } else {
        "对焦距离未上报"
    }

private fun appliedSettingsText(applied: com.sensorlab.android.sensor.camera.AppliedManualSettings): String {
    val parts = ArrayList<String>(7)
    parts.add("曝光=" + (applied.exposureTimeNanos?.let { exposureText(it) } ?: "自动"))
    parts.add("ISO=" + (applied.iso?.toString() ?: "自动"))
    parts.add("对焦=" + applied.focusMode)
    applied.focusDistanceDiopters?.let { parts.add("对焦距离=" + Fmt.number(it.toDouble(), 3) + " diopter") }
    parts.add("AE锁=" + applied.aeLocked)
    parts.add("AF触发=" + applied.afLocked)
    parts.add("变焦=" + Fmt.number(applied.zoomRatio.toDouble(), 2) + "×")
    return parts.joinToString(" · ")
}
