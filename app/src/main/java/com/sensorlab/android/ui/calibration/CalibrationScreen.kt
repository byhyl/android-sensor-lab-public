@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.sensorlab.android.ui.calibration

import android.Manifest
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.calibration.CalibImportOutcome
import com.sensorlab.android.calibration.CalibImportStore
import com.sensorlab.android.calibration.CalibIntrinsics
import com.sensorlab.android.calibration.CalibJsonCodec
import com.sensorlab.android.calibration.CalibMath
import com.sensorlab.android.calibration.CalibrationImport
import com.sensorlab.android.calibration.CalibrationCameraOption
import com.sensorlab.android.calibration.CalibrationCaptureController
import com.sensorlab.android.calibration.CalibrationCaptureState
import com.sensorlab.android.calibration.CaptureBoardSpec
import com.sensorlab.android.calibration.CaptureSessionRequest
import com.sensorlab.android.calibration.CaptureStartResult
import com.sensorlab.android.calibration.CaptureTriggerResult
import com.sensorlab.android.calibration.CapturedFrameSummary
import com.sensorlab.android.calibration.FrameReprojection
import com.sensorlab.android.calibration.ManualCaptureSettings
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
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
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatRing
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val TAB_CAPTURE = 0
private const val TAB_IMPORT = 1
private const val TAB_AR = 2
private val CALIB_TABS = listOf("采集", "导入展示", "AR 验证")

/** 已导入的 calibration.json（含本地副本信息），在三个标签页之间共享。 */
private data class LoadedCalibration(
    val fileName: String,
    val calibration: CalibrationImport,
    val savedFile: File?,
)

/**
 * 标定 Lab（UI V2）：Hero 三步进度（采集 → 导入 → AR）+ 三个胶囊页签。
 *
 *  1. 采集：Camera2 全分辨率 YUV → 无损 PNG，锁定/手动曝光、ISO、手动对焦，记录 IMU/GNSS 元数据；
 *  2. 导入展示：SAF 导入 calibration.json，严格校验后展示内/外方位元素与杆臂状态；
 *  3. AR 投影验证：用导入内参 + 每帧棋盘位姿**独立复算** corners_2d 投影，给出 App 侧 RMS，
 *     并把重投影网格/坐标轴叠加到数据集图像上；数据集缺失时明确降级提示。
 *
 * 诚实边界：无真机环境下所有 Camera2/传感器路径仅编译验证；没有真实标定数据时 App 不展示任何
 * "已验证精度"；内参/外参/杆臂一律按 calibration.json 与运行时能力如实标注。
 */
@Composable
fun CalibrationScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val captureController = remember { CalibrationCaptureController(appContext) }
    val importStore = remember { CalibImportStore(appContext) }
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose { captureController.dispose() }
    }

    var tab by rememberSaveable { mutableIntStateOf(TAB_CAPTURE) }
    var imported by remember { mutableStateOf<LoadedCalibration?>(null) }
    var importErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var importBusy by remember { mutableStateOf(false) }
    var importNotice by remember { mutableStateOf<String?>(null) }
    var recentFiles by remember { mutableStateOf<List<File>>(emptyList()) }
    var recentRefresh by remember { mutableIntStateOf(0) }
    var manualLeverArm by remember { mutableStateOf<List<Double>?>(null) }
    var manualLeverNote by remember { mutableStateOf<String?>(null) }
    var selectedFrameIndex by rememberSaveable { mutableIntStateOf(0) }
    var overrideBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var overrideName by remember { mutableStateOf<String?>(null) }
    var overrideError by remember { mutableStateOf<String?>(null) }
    var captureFrameCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        manualLeverArm = withContext(Dispatchers.IO) { importStore.loadManualLeverArm() }
    }
    LaunchedEffect(recentRefresh) {
        recentFiles = withContext(Dispatchers.IO) { importStore.listImportedFiles() }
    }

    val applyOutcome: (CalibImportOutcome) -> Unit = { outcome ->
        when (outcome) {
            is CalibImportOutcome.Loaded -> {
                imported = LoadedCalibration(outcome.fileName, outcome.calibration, outcome.savedFile)
                importErrors = emptyList()
                importNotice = if (outcome.savedFile == null) {
                    "解析成功，但本地副本保存失败：本次仅内存可见，重启后需重新导入。"
                } else {
                    "已导入并保存本地副本：" + outcome.fileName
                }
                selectedFrameIndex = 0
                overrideBitmap = null
                overrideName = null
                overrideError = null
                recentRefresh += 1
            }
            is CalibImportOutcome.Rejected -> {
                importErrors = outcome.errors
                importNotice = "文件未通过严格校验，未保存本地副本（" + (outcome.fileName ?: "未知文件") + "）。"
            }
        }
        importBusy = false
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            importBusy = true
            importErrors = emptyList()
            importNotice = null
            val outcome = withContext(Dispatchers.IO) { importStore.importFromUri(uri) }
            applyOutcome(outcome)
        }
    }

    val imageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) { importStore.decodeImageUri(uri) }
            if (bitmap == null) {
                overrideError = "所选图像解码失败（可能不是 PNG/JPEG 图片）。"
            } else {
                overrideBitmap = bitmap
                overrideName = uri.lastPathSegment ?: "手动选择的图像"
                overrideError = null
            }
        }
    }

    val loadRecent: (File) -> Unit = { file ->
        scope.launch {
            importBusy = true
            importErrors = emptyList()
            importNotice = null
            applyOutcome(withContext(Dispatchers.IO) { importStore.loadFile(file) })
        }
    }

    val saveLeverArm: (List<Double>) -> Unit = { values ->
        scope.launch {
            val error = withContext(Dispatchers.IO) { importStore.saveManualLeverArm(values) }
            if (error == null) {
                manualLeverArm = values
                manualLeverNote = "已保存手工杆臂（USER_MEASURED，仅本机，不参与自动计算）。"
            } else {
                manualLeverNote = error
            }
        }
    }

    val clearLeverArm: () -> Unit = {
        scope.launch {
            withContext(Dispatchers.IO) { importStore.clearManualLeverArm() }
            manualLeverArm = null
            manualLeverNote = "已删除手工录入杆臂。"
        }
    }

    val calibration = imported?.calibration
    val stepCapture = captureFrameCount > 0
    val stepImport = imported != null
    val stepAr = calibration?.framesWithPose?.isNotEmpty() == true
    val completedSteps = (if (stepCapture) 1 else 0) + (if (stepImport) 1 else 0) + (if (stepAr) 1 else 0)
    val progress = completedSteps / 3f
    val progressTone = when (completedSteps) {
        3 -> LabTone.Ok
        0 -> LabTone.Neutral
        else -> LabTone.Info
    }
    val stepText = when {
        stepAr -> "第 3 步"
        stepImport -> "第 2 步"
        stepCapture -> "第 2 步"
        else -> "第 1 步"
    }
    val primaryLabel: String
    val primaryAction: () -> Unit
    val secondaryLabel: String
    val secondaryAction: () -> Unit
    val pickJson: () -> Unit = {
        importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
    }
    when {
        stepAr -> {
            primaryLabel = "打开 AR 验证"
            primaryAction = { tab = TAB_AR }
            secondaryLabel = "重新导入"
            secondaryAction = pickJson
        }
        stepImport -> {
            primaryLabel = "查看导入结果"
            primaryAction = { tab = TAB_IMPORT }
            secondaryLabel = "重新导入"
            secondaryAction = pickJson
        }
        stepCapture -> {
            primaryLabel = "导入 JSON"
            primaryAction = pickJson
            secondaryLabel = "开始采集"
            secondaryAction = { tab = TAB_CAPTURE }
        }
        else -> {
            primaryLabel = "开始采集"
            primaryAction = { tab = TAB_CAPTURE }
            secondaryLabel = "导入 JSON"
            secondaryAction = pickJson
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.gutter)
            .padding(top = Space.m, bottom = Space.xxxl),
    ) {
        // ---------- Hero：三步进度 + 完成度环形 + 当前主操作 ----------
        HeroPanel(
            eyebrow = "CALIBRATION · 3 STEPS",
            title = when {
                stepAr -> "标定链路已打通，可做 AR 复算"
                stepImport -> "标定结果已导入"
                stepCapture -> "已采集 " + captureFrameCount + " 帧，等待导入"
                else -> "从棋盘格采集开始标定"
            },
            status = {
                StatusPill(
                    when (completedSteps) {
                        3 -> "已完成"
                        0 -> "未开始"
                        else -> stepText + " · 进行中"
                    },
                    tone = progressTone,
                    compact = true,
                )
            },
            content = {
                // 紧凑三步状态：标题 + 状态同一行；Ring 缩小并放右侧，避免 360dp 下与步骤争宽度。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        StepLine(1, "采集标定数据", stepCapture, if (stepCapture) captureFrameCount.toString() + " 帧" else "未采集")
                        Spacer(Modifier.height(Space.xs))
                        StepLine(2, "导入 calibration.json", stepImport, if (stepImport) "已导入" else "未导入")
                        Spacer(Modifier.height(Space.xs))
                        StepLine(
                            3,
                            "AR 投影验证",
                            stepAr,
                            if (stepAr) (calibration?.framesWithPose?.size ?: 0).toString() + " 帧可复算" else "等待导入",
                        )
                    }
                    Spacer(Modifier.width(Space.m))
                    StatRing(
                        progress = progress,
                        centerValue = completedSteps.toString() + "/3",
                        centerLabel = "完成",
                        tone = progressTone,
                        size = 80.dp,
                    )
                }
            },
            actions = {
                PillAction(
                    text = primaryLabel,
                    onClick = primaryAction,
                    primary = true,
                    icon = when {
                        stepAr -> LabIcon.Eye
                        stepImport -> LabIcon.Database
                        stepCapture -> LabIcon.Export
                        else -> LabIcon.Camera
                    },
                    modifier = Modifier.weight(1f),
                )
                PillAction(
                    text = secondaryLabel,
                    onClick = secondaryAction,
                    primary = false,
                    icon = LabIcon.Export,
                    modifier = Modifier.weight(1f),
                )
            },
        )

        Spacer(Modifier.height(Space.section))

        SegmentedControl(
            options = CALIB_TABS,
            selectedIndex = tab.coerceIn(0, 2),
            onSelect = { tab = it },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Space.l))

        when (tab.coerceIn(0, 2)) {
            TAB_CAPTURE -> CaptureTab(
                controller = captureController,
                onSnapshot = { snapshot -> captureFrameCount = snapshot.imageCount },
            )
            TAB_IMPORT -> ImportTab(
                loaded = imported,
                errors = importErrors,
                busy = importBusy,
                notice = importNotice,
                recentFiles = recentFiles,
                onPickFile = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                onLoadRecent = loadRecent,
                manualLeverArm = manualLeverArm,
                manualLeverNote = manualLeverNote,
                onSaveLeverArm = saveLeverArm,
                onClearLeverArm = clearLeverArm,
            )
            else -> ArTab(
                loaded = imported,
                selectedFrameIndex = selectedFrameIndex,
                onSelectFrame = { selectedFrameIndex = it },
                overrideBitmap = overrideBitmap,
                overrideName = overrideName,
                overrideError = overrideError,
                onPickImage = { imageLauncher.launch(arrayOf("image/*")) },
                onClearOverride = {
                    overrideBitmap = null
                    overrideName = null
                    overrideError = null
                },
            )
        }
    }
}

/** Hero 内的紧凑步骤行：编号/勾选 + 标题 + 右侧状态（单行，360dp 下不与 Ring 挤成两栏）。 */
@Composable
private fun StepLine(index: Int, title: String, done: Boolean, status: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(Radius.xs))
                .background(
                    if (done) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                    else LocalLabColors.current.surfaceAlt
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (done) {
                LabIcon(LabIcon.Check, tint = MaterialTheme.colorScheme.primary, size = 12.dp, strokeWidth = 2.2.dp)
            } else {
                Text(index.toString(), style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(Space.s))
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(Space.s))
        Text(
            status,
            style = MaterialTheme.typography.labelSmall,
            color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

// =============================================================================================
// 采集页
// =============================================================================================

@Composable
private fun CaptureTab(
    controller: CalibrationCaptureController,
    onSnapshot: (CalibrationCaptureState) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cameraPermission = rememberPermissionRequester(Manifest.permission.CAMERA)
    val locationPermission = rememberPermissionRequester(Manifest.permission.ACCESS_FINE_LOCATION)

    var state by remember { mutableStateOf(controller.snapshot()) }
    var cameras by remember { mutableStateOf<List<CalibrationCameraOption>>(emptyList()) }
    var cameraLoading by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var cameraRefresh by remember { mutableIntStateOf(0) }
    var selectedCameraId by rememberSaveable { mutableStateOf<String?>(null) }
    var paramsSheetOpen by remember { mutableStateOf(false) }

    var colsText by rememberSaveable { mutableStateOf("9") }
    var rowsText by rememberSaveable { mutableStateOf("6") }
    var squareText by rememberSaveable { mutableStateOf("25.0") }
    var useManualExposure by rememberSaveable { mutableStateOf(false) }
    var exposureText by rememberSaveable { mutableStateOf("8000000") }
    var isoText by rememberSaveable { mutableStateOf("100") }
    var useManualFocus by rememberSaveable { mutableStateOf(false) }
    var focusText by rememberSaveable { mutableStateOf("10.0") }
    var lockAe by rememberSaveable { mutableStateOf(true) }
    var triggerAf by rememberSaveable { mutableStateOf(true) }
    var zoomText by rememberSaveable { mutableStateOf("1.0") }
    var actionBusy by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            val snapshot = controller.snapshot()
            state = snapshot
            onSnapshot(snapshot)
            delay(250)
        }
    }
    LaunchedEffect(cameraPermission.granted, cameraRefresh) {
        if (!cameraPermission.granted) {
            cameras = emptyList()
            return@LaunchedEffect
        }
        cameraLoading = true
        cameraError = null
        try {
            val list = withContext(Dispatchers.IO) { controller.listCameras() }
            cameras = list
            if (selectedCameraId == null || list.none { it.cameraId == selectedCameraId }) {
                selectedCameraId = list.firstOrNull()?.cameraId
            }
        } catch (t: Throwable) {
            cameraError = "读取相机能力失败：" + (t.message ?: t.javaClass.simpleName)
        } finally {
            cameraLoading = false
        }
    }
    LaunchedEffect(selectedCameraId) {
        val camera = cameras.firstOrNull { it.cameraId == selectedCameraId } ?: return@LaunchedEffect
        camera.exposureRangeNs?.let { range ->
            val preferred = 8_000_000L.coerceIn(range.first, range.last)
            exposureText = preferred.toString()
        }
        camera.isoRange?.let { range ->
            isoText = 100.coerceIn(range.first, range.last).toString()
        }
        val minFocus = camera.minFocusDistanceDiopters
        if (minFocus != null && minFocus > 0f) {
            focusText = Fmt.number(minFocus.toDouble(), 2)
        }
    }

    val selectedCamera = cameras.firstOrNull { it.cameraId == selectedCameraId }
    val boardResult = validateBoardInputs(colsText, rowsText, squareText)
    val board = boardResult.first
    val boardError = boardResult.second
    val startEnabled = !state.running && !actionBusy

    fun requestStartSession() {
        if (actionBusy || state.running) return
        if (!cameraPermission.granted) {
            actionError = "缺少 CAMERA 权限。"
            return
        }
        if (selectedCamera == null) {
            actionError = "请先选择相机。"
            return
        }
        if (board == null) {
            actionError = boardError ?: "棋盘规格非法。"
            return
        }
        if (useManualExposure && (exposureText.toLongOrNull() == null || isoText.toIntOrNull() == null)) {
            actionError = "手动曝光/ISO 需要填写有效整数。"
            return
        }
        if (useManualFocus && focusText.toFloatOrNull() == null) {
            actionError = "手动对焦距离需要填写有效数值。"
            return
        }
        val zoom = zoomText.toFloatOrNull()
        val request = CaptureSessionRequest(
            cameraId = selectedCamera.cameraId,
            board = board,
            manual = ManualCaptureSettings(
                exposureNs = if (useManualExposure) exposureText.toLongOrNull() else null,
                iso = if (useManualExposure) isoText.toIntOrNull() else null,
                focusDistanceDiopters = if (useManualFocus) focusText.toFloatOrNull() else null,
                lockAe = lockAe,
                triggerAfOnce = triggerAf,
                zoomRatio = zoom,
            ),
        )
        scope.launch {
            actionBusy = true
            actionError = null
            val result = withContext(Dispatchers.IO) { controller.startSession(request) }
            if (result is CaptureStartResult.Failed) actionError = result.messageZh
            state = controller.snapshot()
            onSnapshot(state)
            actionBusy = false
        }
    }

    fun requestCaptureFrame() {
        if (!state.running) {
            actionError = "尚未开始采集会话。"
            return
        }
        actionError = null
        when (val result = controller.captureFrame()) {
            is CaptureTriggerResult.Rejected -> actionError = result.messageZh
            CaptureTriggerResult.Accepted -> Unit
        }
        state = controller.snapshot()
        onSnapshot(state)
    }

    fun requestStopSession() {
        if (actionBusy) return
        scope.launch {
            actionBusy = true
            val error = withContext(Dispatchers.IO) { controller.stopSession() }
            if (error != null) actionError = error
            state = controller.snapshot()
            onSnapshot(state)
            actionBusy = false
        }
    }

    Column(Modifier.fillMaxWidth()) {
        if (actionError != null) {
            ErrorState(actionError!!, onRetry = null)
            Spacer(Modifier.height(Space.s))
        }

        // ---------- 卡 1：采集会话 ----------
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "采集会话",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                StatusPill(
                    if (state.running) (if (state.busy) "处理中" else "采集中") else "空闲",
                    tone = if (state.running) LabTone.Ok else LabTone.Neutral,
                    pulsing = state.running && state.busy,
                    compact = true,
                )
            }
            Spacer(Modifier.height(Space.xs))
            Text(
                state.datasetId ?: "尚未开始采集",
                style = LabType.monoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                LabButton(
                    text = if (actionBusy) "处理中…" else "开始采集",
                    onClick = { requestStartSession() },
                    enabled = startEnabled,
                    icon = LabIcon.Play,
                    fill = true,
                    modifier = Modifier.weight(1f),
                )
                LabButton(
                    text = "拍摄一帧",
                    onClick = { requestCaptureFrame() },
                    enabled = state.running && !state.busy,
                    variant = LabButtonVariant.Secondary,
                    icon = LabIcon.Camera,
                    fill = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            LabButton(
                text = "停止并保存",
                onClick = { requestStopSession() },
                enabled = state.running && !actionBusy,
                variant = LabButtonVariant.Danger,
                icon = LabIcon.Stop,
                fill = true,
            )
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "已采帧",
                    value = state.imageCount.toString(),
                    tone = if (state.imageCount > 0) LabTone.Ok else LabTone.Neutral,
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "IMU 样本",
                    value = if (state.imuAvailable) state.imuSampleCount.toString() else "—",
                    tone = if (state.imuAvailable) LabTone.Info else LabTone.Neutral,
                    hint = if (state.imuAvailable) "imu.csv" else "当前会话不可用",
                    modifier = Modifier.weight(1f),
                )
            }
            if (state.running) {
                Spacer(Modifier.height(Space.s))
                val error = state.lastError
                if (error != null) {
                    InfoLine(text = "拍摄遇到问题，请重拍这一帧", detail = error, tone = LabTone.Warn)
                }
                Caption(if (state.imageCount < 6) {
                    "建议先拍至少 6 帧，还差 ${6 - state.imageCount} 帧。让整张棋盘入镜，每次改变角度和位置。"
                } else {
                    "检查是否覆盖正视、倾斜、近远和画面四角。模糊或棋盘被裁切的姿态请补拍。"
                })
            }
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "GNSS 定位",
                    value = if (state.gnssAvailable) state.gnssFixCount.toString() else "—",
                    tone = if (state.hasGnssFix) LabTone.Ok else LabTone.Neutral,
                    hint = if (!state.gnssAvailable) "当前会话不可用" else if (state.hasGnssFix) "has_fix=true" else "无定位解",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "累计转动",
                    value = Fmt.number(state.accumulatedRotationRad, 2),
                    unit = "rad",
                    hint = "陀螺积分，仅采集引导",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                TagChip(
                    if (state.imuAvailable) "IMU 写入" else "IMU 不可用",
                    tone = if (state.imuAvailable) LabTone.Ok else LabTone.Warn,
                )
                TagChip(
                    if (state.hasGnssFix) "GNSS 有定位" else if (state.gnssAvailable) "GNSS 无定位" else "GNSS 不可用",
                    tone = if (state.hasGnssFix) LabTone.Ok else LabTone.Warn,
                )
            }
            if (!locationPermission.granted) {
                Spacer(Modifier.height(Space.s))
                Caption("未授予位置权限：采集不会记录 GNSS（gnss.csv 不生成）。")
                Spacer(Modifier.height(Space.xs))
                LabButton(
                    text = "授予位置权限",
                    onClick = { locationPermission.request() },
                    variant = LabButtonVariant.Secondary,
                    icon = LabIcon.Satellite,
                    fill = true,
                )
            }
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "会话状态：" + state.statusTextZh,
                detail = "数据集目录：" + (state.datasetPath ?: "<external-files>/calibration/<datasetId>/") +
                    "\n状态由采集控制器实时上报；开始采集后点「拍摄一帧」逐帧采集全分辨率 YUV，停止时写入 capture_manifest.json。",
                tone = LabTone.Info,
            )
        }

        Spacer(Modifier.height(Space.section))

        // ---------- 卡 2：相机与棋盘 ----------
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "相机与棋盘",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                if (board != null) {
                    TagChip("棋盘 " + board.cols + "×" + board.rows, LabTone.Neutral)
                }
            }
            Spacer(Modifier.height(Space.s))
            when {
                !cameraPermission.granted -> {
                    Caption("授予 CAMERA 权限后才能枚举相机并开始标定采集。")
                    Spacer(Modifier.height(Space.s))
                    LabButton(
                        text = "授予相机权限",
                        onClick = { cameraPermission.request() },
                        variant = LabButtonVariant.Primary,
                        icon = LabIcon.Shield,
                        fill = true,
                    )
                }
                cameraLoading -> LoadingState("读取相机能力…")
                cameraError != null -> ErrorState(cameraError!!, onRetry = { cameraRefresh += 1 })
                cameras.isEmpty() -> ErrorState("未检测到可用相机（CameraManager.cameraIdList 为空）。", onRetry = { cameraRefresh += 1 })
                else -> {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        cameras.forEach { camera ->
                            PillChip(
                                text = "相机 " + camera.cameraId + " · " + camera.lensFacing,
                                selected = camera.cameraId == selectedCameraId,
                                enabled = !state.running,
                                onClick = { selectedCameraId = camera.cameraId },
                                trailingText = if (camera.supportsManualSensor) "MANUAL" else null,
                            )
                        }
                    }
                    if (selectedCamera != null) {
                        Spacer(Modifier.height(Space.s))
                        Text(
                            selectedCamera.captureSizeText + " YUV_420_888 · 全分辨率",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(Space.xs))
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            TagChip(
                                if (selectedCamera.supportsManualSensor) "MANUAL_SENSOR" else "仅自动曝光",
                                tone = if (selectedCamera.supportsManualSensor) LabTone.Ok else LabTone.Warn,
                            )
                        }
                        Spacer(Modifier.height(Space.m))
                        LabButton(
                            text = "棋盘与手动参数",
                            onClick = { paramsSheetOpen = true },
                            variant = LabButtonVariant.Secondary,
                            icon = LabIcon.Sliders,
                            fill = true,
                        )
                        Spacer(Modifier.height(Space.xs))
                        InfoLine(
                            text = "棋盘 " + (board?.let { it.cols.toString() + "×" + it.rows + " · " + it.squareSizeMm + " mm" } ?: "规格非法") +
                                " · 手动参数可调",
                            detail = "棋盘内角点列/行、方格边长、手动曝光/ISO/对焦、AE 锁定、AF 触发、数码变焦与相机能力全部在「棋盘与手动参数」弹层中，" +
                                "参数超出设备范围会被钳位，实际生效值以 CaptureResult 回读写入 manifest。",
                            tone = if (board != null) LabTone.Info else LabTone.Warn,
                            icon = LabIcon.Sliders,
                        )
                    }
                }
            }
            if (boardError != null && cameraPermission.granted) {
                Spacer(Modifier.height(Space.xs))
                Caption("棋盘规格错误：" + boardError)
            }
        }

        // ---------- 采集警告（折叠） ----------
        if (state.warnings.isNotEmpty()) {
            Spacer(Modifier.height(Space.m))
            InfoLine(
                text = "采集警告 " + state.warnings.size + " 条 · 点击查看",
                detail = state.warnings.joinToString("\n\n"),
                tone = LabTone.Warn,
                icon = LabIcon.Warning,
            )
        }

        // ---------- 卡 3：已采集帧（折叠技术表） ----------
        if (state.frames.isNotEmpty()) {
            Spacer(Modifier.height(Space.section))
            CollapsibleCard(
                title = "已采集帧 · " + state.frames.size,
                subtitle = "字段与 capture_manifest.json 对应",
                icon = LabIcon.Database,
            ) {
                DataTable(
                    headers = listOf("#", "文件", "分辨率", "曝光 ns", "ISO", "对焦", "IMU idx"),
                    rows = state.frames.map { frame -> frameRow(frame) },
                    weights = listOf(0.4f, 1.6f, 1.1f, 1.1f, 0.7f, 1.3f, 0.9f),
                    maxRows = 20,
                )
            }
        }

        Spacer(Modifier.height(Space.section))
        InfoLine(
            text = "无实时预览：全分辨率 YUV 采集",
            detail = "采集使用全分辨率 YUV_420_888 流，界面只显示统计信息；取景请先对准棋盘再拍摄。" +
                "角度覆盖提示仅提供文字引导与陀螺积分参考，本版本不做视觉跟踪/位姿估计，因而不能宣称真实角度覆盖。",
            tone = LabTone.Info,
        )
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "数据目录 <external-files>/calibration/",
            detail = "数据写入 App 私有外部目录 <external-files>/calibration/<datasetId>/" +
                "（capture_manifest.json、images/IMG_*.png、imu.csv、gnss.csv），不上传、不需要存储权限；PC 侧通过文件拷贝读取数据集。",
            tone = LabTone.Neutral,
            icon = LabIcon.Storage,
        )
        Spacer(Modifier.height(Space.l))
    }

    // ---------- 棋盘 / 手动参数 BottomSheet（保留全部参数） ----------
    if (paramsSheetOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { paramsSheetOpen = false },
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
                    "棋盘与手动参数",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Space.s))
                Text(
                    "棋盘规格（内角点）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.xs))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    NumberField(colsText, { colsText = it }, "内角点列", Modifier.width(96.dp), enabled = !state.running)
                    NumberField(rowsText, { rowsText = it }, "内角点行", Modifier.width(96.dp), enabled = !state.running)
                    NumberField(squareText, { squareText = it }, "方格 mm", Modifier.width(108.dp), enabled = !state.running)
                }
                if (boardError != null) {
                    Spacer(Modifier.height(Space.xs))
                    Caption("棋盘规格错误：" + boardError)
                } else if (board != null) {
                    Spacer(Modifier.height(Space.xs))
                    Caption("棋盘：" + board.cols + "×" + board.rows + " 内角点，方格 " + board.squareSizeMm + " mm")
                }
                Spacer(Modifier.height(Space.m))
                GlassDivider()
                Spacer(Modifier.height(Space.m))
                Text(
                    "手动曝光 / ISO / 对焦",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.xs))
                LabSwitchRow(
                    title = "手动曝光 + ISO",
                    checked = useManualExposure,
                    onCheckedChange = { useManualExposure = it },
                    subtitle = if (selectedCamera?.supportsManualSensor == true) {
                        "CONTROL_AE_MODE_OFF + SENSOR_EXPOSURE_TIME/SENSITIVITY"
                    } else {
                        "该相机未报告 MANUAL_SENSOR：设置被忽略，自动降级为 AE"
                    },
                    enabled = !state.running && selectedCamera?.supportsManualSensor == true,
                )
                if (useManualExposure) {
                    Spacer(Modifier.height(Space.s))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        NumberField(exposureText, { exposureText = it }, "曝光 ns", Modifier.width(140.dp), enabled = !state.running)
                        NumberField(isoText, { isoText = it }, "ISO", Modifier.width(96.dp), enabled = !state.running)
                    }
                }
                LabSwitchRow(
                    title = "手动对焦（对焦距离 diopters）",
                    checked = useManualFocus,
                    onCheckedChange = { useManualFocus = it },
                    subtitle = "CONTROL_AF_MODE_OFF + LENS_FOCUS_DISTANCE；仅在 MANUAL_SENSOR 且设备上报最小对焦距离时生效",
                    enabled = !state.running && selectedCamera?.supportsManualSensor == true &&
                        (selectedCamera?.minFocusDistanceDiopters ?: 0f) > 0f,
                )
                if (useManualFocus) {
                    Spacer(Modifier.height(Space.s))
                    NumberField(focusText, { focusText = it }, "对焦距离 diopters", Modifier.width(170.dp), enabled = !state.running)
                }
                Spacer(Modifier.height(Space.s))
                LabSwitchRow(
                    title = "AE 锁定",
                    checked = lockAe,
                    onCheckedChange = { lockAe = it },
                    subtitle = "自动曝光模式下锁定当前曝光（CONTROL_AE_LOCK）",
                    enabled = !state.running && !useManualExposure,
                )
                LabSwitchRow(
                    title = "单帧 AF 触发",
                    checked = triggerAf,
                    onCheckedChange = { triggerAf = it },
                    subtitle = "自动对焦模式下发送 CONTROL_AF_TRIGGER_START，不等待收敛；实际对焦值以 CaptureResult 回读",
                    enabled = !state.running && !useManualFocus,
                )
                Spacer(Modifier.height(Space.s))
                NumberField(zoomText, { zoomText = it }, "数码变焦倍数", Modifier.width(140.dp), enabled = !state.running)
                Spacer(Modifier.height(Space.xs))
                Caption("手动参数超出设备范围会被钳位，并在采集会话的警告中说明；实际曝光/ISO/对焦值以 CaptureResult 回读写入 manifest，不可回读则写 null。")
                if (selectedCamera != null) {
                    Spacer(Modifier.height(Space.m))
                    GlassDivider()
                    Spacer(Modifier.height(Space.m))
                    Text(
                        "相机能力（CameraCharacteristics）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(Space.xs))
                    KeyValueRow("全分辨率 YUV", selectedCamera.captureSizeText + " (YUV_420_888)")
                    KeyValueRow(
                        "手动能力",
                        selectedCamera.manualText,
                        tone = if (selectedCamera.supportsManualSensor) LabTone.Ok else LabTone.Warn,
                    )
                    KeyValueRow("曝光范围", formatRange(selectedCamera.exposureRangeNs?.first, selectedCamera.exposureRangeNs?.last, " ns"))
                    KeyValueRow("ISO 范围", formatIntRange(selectedCamera.isoRange))
                    KeyValueRow(
                        "最小对焦距离",
                        if (selectedCamera.minFocusDistanceDiopters == null || selectedCamera.minFocusDistanceDiopters!! <= 0f) {
                            "固定焦距/未上报"
                        } else {
                            Fmt.number(selectedCamera.minFocusDistanceDiopters!!.toDouble(), 2) + " diopters"
                        },
                    )
                    KeyValueRow("传感器方向", selectedCamera.sensorOrientationDeg.toString() + "°")
                    KeyValueRow("最大数码变焦", Fmt.number(selectedCamera.maxDigitalZoom.toDouble(), 2) + "x")
                }
                Spacer(Modifier.height(Space.s))
                LabButton(
                    text = "完成",
                    onClick = { paramsSheetOpen = false },
                    fill = true,
                    icon = LabIcon.Check,
                )
            }
        }
    }
}

// =============================================================================================
// 导入展示页
// =============================================================================================

@Composable
private fun ImportTab(
    loaded: LoadedCalibration?,
    errors: List<String>,
    busy: Boolean,
    notice: String?,
    recentFiles: List<File>,
    onPickFile: () -> Unit,
    onLoadRecent: (File) -> Unit,
    manualLeverArm: List<Double>?,
    manualLeverNote: String?,
    onSaveLeverArm: (List<Double>) -> Unit,
    onClearLeverArm: () -> Unit,
) {
    val calibration = loaded?.calibration
    Column(Modifier.fillMaxWidth()) {
        // ---------- 卡 1：导入操作 ----------
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "导入 calibration.json",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                if (loaded != null) {
                    StatusPill(
                        if (calibration?.validCameraIds?.isNotEmpty() == true) "校验通过" else "INVALID",
                        tone = if (calibration?.validCameraIds?.isNotEmpty() == true) LabTone.Ok else LabTone.Warn,
                        compact = true,
                    )
                }
            }
            Spacer(Modifier.height(Space.m))
            LabButton(
                text = if (busy) "正在校验…" else "选择 calibration.json",
                onClick = onPickFile,
                enabled = !busy,
                icon = LabIcon.Export,
                fill = true,
            )
            if (busy) {
                Spacer(Modifier.height(Space.s))
                LoadingState("正在读取并严格校验 calibration.json…")
            }
            if (notice != null) {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = notice,
                    detail = "导入前执行严格校验：schema 必须为 " + CalibJsonCodec.EXPECTED_SCHEMA +
                        "；R 必须为行主序 9 元素、t_m 为 3 元素；所有数值必须有限；每个相机/外参必须有 valid 标志。校验失败不会保存任何副本。",
                    tone = if (loaded != null) LabTone.Ok else LabTone.Warn,
                )
            }
        }

        if (errors.isNotEmpty()) {
            Spacer(Modifier.height(Space.m))
            ErrorState(
                "calibration.json 校验失败（" + errors.size + " 条）：\n" + errors.joinToString("\n"),
                onRetry = null,
            )
        }

        if (loaded == null || calibration == null) {
            Spacer(Modifier.height(Space.section))
            GlassPanel {
                EmptyState(
                    title = "尚未导入标定结果",
                    message = "PC 侧 tools/calib 生成 calibration.json 后，通过系统文件选择器导入。" +
                        "文件先经过 schema / 矩阵长度 / 数值有限性 / valid 标志严格校验，通过后才保存到 App 私有目录。",
                    icon = LabIcon.Database,
                    actionLabel = "选择 calibration.json",
                    onAction = onPickFile,
                )
            }
        } else {
            // ---------- 卡 2：标定摘要 ----------
            Spacer(Modifier.height(Space.section))
            GlassPanel(accent = if (calibration.validCameraIds.isNotEmpty()) LabTone.Ok else LabTone.Warn) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            loaded.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (loaded.savedFile != null) "已保存本地副本" else "仅内存可见（未持久化）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TagChip(
                        "有效相机 " + calibration.validCameraIds.size + "/" + calibration.intrinsics.size,
                        tone = if (calibration.validCameraIds.isNotEmpty()) LabTone.Ok else LabTone.Bad,
                    )
                }
                Spacer(Modifier.height(Space.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    DisplayStat(
                        label = "可复算帧",
                        value = calibration.framesWithPose.size.toString(),
                        tone = if (calibration.framesWithPose.isNotEmpty()) LabTone.Ok else LabTone.Neutral,
                        modifier = Modifier.weight(1f),
                    )
                    DisplayStat(
                        label = "棋盘",
                        value = calibration.board.cols.toString() + "×" + calibration.board.rows,
                        hint = calibration.board.squareSizeMm.toString() + " mm",
                        modifier = Modifier.weight(1f),
                    )
                    DisplayStat(
                        label = "图像帧",
                        value = calibration.images.size.toString(),
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(Space.m))
                InfoLine(
                    text = "标定文件摘要 · 点击查看",
                    detail = buildString {
                        append("schema = ").append(calibration.schema).append('\n')
                        append("source_dataset = ").append(calibration.sourceDataset ?: "--").append('\n')
                        append("tool = ").append(calibration.tool ?: "--").append('\n')
                        append("生成时间 = ").append(
                            calibration.generatedUtcMillis?.let { Fmt.utcIsoTime(it) }
                                ?: (calibration.generatedUtcIso ?: "--")
                        ).append('\n')
                        append("设备 = ").append(calibration.device?.displayName ?: "--").append('\n')
                        append("棋盘 = ").append(calibration.board.displayText).append('\n')
                        append("可复算帧 = ").append(calibration.framesWithPose.size)
                            .append(" / ").append(calibration.images.size)
                    },
                    tone = LabTone.Info,
                    icon = LabIcon.Info,
                )
            }

            // ---------- 卡 3：最近导入的本地副本 ----------
            if (recentFiles.isNotEmpty()) {
                Spacer(Modifier.height(Space.section))
                GlassPanel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "最近导入的本地副本",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.weight(1f))
                        Caption(recentFiles.size.toString() + " 个文件")
                    }
                    Spacer(Modifier.height(Space.s))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        recentFiles.forEach { file ->
                            PillChip(
                                text = file.name,
                                selected = loaded.fileName == file.name,
                                onClick = { onLoadRecent(file) },
                            )
                        }
                    }
                }
            }

            // ---------- 折叠：全部标定数据 ----------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "标定数据详情",
                subtitle = "默认折叠 · 数值全部来自 calibration.json",
                icon = LabIcon.Database,
            )
            Spacer(Modifier.height(Space.s))

            if (calibration.warnings.isNotEmpty()) {
                CollapsibleCard(
                    title = "校验警告（" + calibration.warnings.size + "）",
                    subtitle = "警告不阻止导入，但需要人工确认",
                    icon = LabIcon.Warning,
                ) {
                    calibration.warnings.forEachIndexed { index, warning ->
                        Row(Modifier.padding(vertical = 2.dp)) {
                            TagChip((index + 1).toString(), LabTone.Warn)
                            Spacer(Modifier.width(Space.s))
                            Text(
                                warning,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(Space.s))
            }

            CollapsibleCard(
                title = "内方位元素 · " + calibration.intrinsics.size + " 相机",
                subtitle = "fx / fy / cx / cy / 畸变 / RMS",
                icon = LabIcon.Camera,
            ) {
                if (calibration.intrinsics.isEmpty()) {
                    Caption("未提供 intrinsics。")
                } else {
                    calibration.intrinsics.values.forEachIndexed { index, entry ->
                        if (index > 0) {
                            Spacer(Modifier.height(Space.m))
                            GlassDivider()
                            Spacer(Modifier.height(Space.m))
                        }
                        IntrinsicsDetail(entry)
                    }
                }
            }
            Spacer(Modifier.height(Space.s))

            CollapsibleCard(
                title = "外方位元素 · 多摄 / IMU-相机",
                subtitle = "相对外参 R / t_m / rms / 可解性",
                icon = LabIcon.Layers,
            ) {
                Text(
                    "多摄相对外参（inter_camera）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Space.s))
                if (calibration.interCamera.isEmpty()) {
                    Caption("未提供多摄相对外参（inter_camera 为空）。")
                } else {
                    calibration.interCamera.forEachIndexed { index, extrinsic ->
                        if (index > 0) {
                            Spacer(Modifier.height(Space.m))
                            GlassDivider()
                            Spacer(Modifier.height(Space.m))
                        }
                        InterCameraDetail(extrinsic)
                    }
                }
                Spacer(Modifier.height(Space.l))
                Text(
                    "IMU-相机外参（imu_to_camera）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(Space.s))
                if (calibration.imuToCamera.isEmpty()) {
                    Caption("未提供 IMU-相机外参（imu_to_camera 为空）。")
                } else {
                    calibration.imuToCamera.forEachIndexed { index, extrinsic ->
                        if (index > 0) {
                            Spacer(Modifier.height(Space.m))
                            GlassDivider()
                            Spacer(Modifier.height(Space.m))
                        }
                        ImuCameraDetail(extrinsic)
                    }
                }
            }
            Spacer(Modifier.height(Space.s))

            CollapsibleCard(
                title = "杆臂（相机 ↔ GNSS）",
                subtitle = "PC 状态 / 手工录入 USER_MEASURED",
                icon = LabIcon.Gauge,
            ) {
                LeverArmDetail(
                    calibration = calibration,
                    manualLeverArm = manualLeverArm,
                    manualLeverNote = manualLeverNote,
                    onSaveLeverArm = onSaveLeverArm,
                    onClearLeverArm = onClearLeverArm,
                )
            }
            Spacer(Modifier.height(Space.s))

            CollapsibleCard(
                title = "图像帧 · PC 检测结果",
                subtitle = "文件 / 相机 / 角点数 / PC rms_px",
                icon = LabIcon.Eye,
            ) {
                DataTable(
                    headers = listOf("#", "文件", "相机", "角点", "PC rms px", "可复算"),
                    rows = calibration.images.mapIndexed { index, frame ->
                        listOf(
                            (index + 1).toString(),
                            frame.file,
                            frame.cameraId,
                            frame.corners2d?.size?.toString() ?: "--",
                            frame.rmsPx?.let { Fmt.number(it, 3) } ?: "--",
                            if (frame.canReproject) "是" else "否",
                        )
                    },
                    weights = listOf(0.4f, 1.8f, 0.6f, 0.7f, 1f, 0.7f),
                    maxRows = 40,
                )
            }

            if (calibration.notes.isNotEmpty()) {
                Spacer(Modifier.height(Space.m))
                InfoLine(
                    text = "calibration.json notes " + calibration.notes.size + " 条",
                    detail = calibration.notes.joinToString("\n\n"),
                    tone = LabTone.Neutral,
                    icon = LabIcon.Info,
                )
            }
        }

        Spacer(Modifier.height(Space.section))
        InfoLine(
            text = "严格校验后再落盘",
            detail = "导入严格校验：schema 必须为 " + CalibJsonCodec.EXPECTED_SCHEMA +
                "；R 必须为行主序 9 元素、t_m 为 3 元素；所有数值必须有限；每个相机/外参必须有 valid 标志。" +
                "校验失败不会保存任何副本；数值为 null 表示 PC 端明确无法计算，App 不填充默认值。",
            tone = LabTone.Info,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 导入详情（全部为扁平内容，放进 CollapsibleCard 内部，避免卡片嵌套）
// ---------------------------------------------------------------------------------------------

@Composable
private fun IntrinsicsDetail(entry: CalibIntrinsics) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "相机 " + entry.cameraId,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(Space.s))
            TagChip(entry.dimensionsText, LabTone.Neutral)
            Spacer(Modifier.weight(1f))
            StatusPill(
                if (entry.valid) "VALID" else "INVALID",
                tone = if (entry.valid) LabTone.Ok else LabTone.Bad,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        if (entry.valid) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat("fx", formatDouble(entry.fx), unit = "px", modifier = Modifier.weight(1f))
                DisplayStat("fy", formatDouble(entry.fy), unit = "px", modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat("cx", formatDouble(entry.cx), unit = "px", modifier = Modifier.weight(1f))
                DisplayStat("cy", formatDouble(entry.cy), unit = "px", modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(Space.s))
            KeyValueRow("skew", formatDouble(entry.skew))
            KeyValueRow("畸变模型", entry.distortionModelText)
            KeyValueRow("畸变系数", entry.distortion?.displayText ?: "不可用（未提供）", valueMaxLines = 2)
            KeyValueRow(
                "RMS 重投影",
                entry.rmsReprojectionPx?.let { Fmt.number(it, 3) + " px" } ?: "不可用",
                tone = if (entry.rmsReprojectionPx != null) LabTone.Ok else LabTone.Warn,
            )
            KeyValueRow(
                "样本数",
                (entry.numImages?.toString() ?: "--") + " 张 / " + (entry.numPoints?.toString() ?: "--") + " 点",
            )
            KeyValueRow("valid", "true", tone = LabTone.Ok)
        } else {
            InfoLine(
                text = "该相机内参被 PC 标记为 INVALID",
                detail = "数值不可用" + (if (entry.notes.isEmpty()) "（notes 未写明原因）" else "：") + entry.notes.joinToString("；"),
                tone = LabTone.Bad,
                icon = LabIcon.Warning,
            )
        }
        entry.notes.forEach { note -> Caption("· " + note) }
    }
}

@Composable
private fun InterCameraDetail(extrinsic: com.sensorlab.android.calibration.CalibExtrinsicInterCamera) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "相机 " + extrinsic.from + " → " + extrinsic.to,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            StatusPill(
                if (extrinsic.valid) "VALID" else "INVALID",
                tone = if (extrinsic.valid) LabTone.Ok else LabTone.Bad,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        MatrixRowsView("R（行主序 3×3）", extrinsic.r)
        KeyValueRow(
            "t_m",
            extrinsic.tMeters?.let { formatVector(it, " m") } ?: "未提供（INVALID 外参允许 null）",
            tone = if (extrinsic.tMeters == null) LabTone.Warn else LabTone.Neutral,
        )
        KeyValueRow(
            "rms_px",
            extrinsic.rmsPx?.let { Fmt.number(it, 3) + " px" } ?: "--",
            tone = if (extrinsic.rmsPx != null) LabTone.Ok else LabTone.Warn,
        )
        KeyValueRow("method", extrinsic.method ?: "未提供")
        if (!extrinsic.valid) {
            InfoLine("该多摄外参被标记为 INVALID，不可用于任何几何换算。", tone = LabTone.Bad)
        }
        if (!CalibMath.isRotationRowMajor(extrinsic.r)) {
            InfoLine("R 不是正交旋转矩阵（RᵀR≠I 或 det≠1）：请检查是否把行列主序写反。", tone = LabTone.Warn)
        }
        extrinsic.notes.forEach { note -> Caption("· " + note) }
    }
}

@Composable
private fun ImuCameraDetail(extrinsic: com.sensorlab.android.calibration.CalibExtrinsicImuCamera) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "IMU → 相机 " + extrinsic.cameraId,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            StatusPill(
                if (extrinsic.valid) "VALID" else "INVALID",
                tone = if (extrinsic.valid) LabTone.Ok else LabTone.Bad,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        MatrixRowsView("R（行主序 3×3）", extrinsic.r)
        KeyValueRow(
            "t_m",
            extrinsic.tMeters?.let { formatVector(it, " m") }
                ?: if (extrinsic.translationValid) "未提供" else "平移不可解（translation_valid=false）",
            tone = if (extrinsic.translationValid && extrinsic.tMeters != null) LabTone.Neutral else LabTone.Warn,
        )
        KeyValueRow(
            "平移可解性",
            if (extrinsic.translationValid) "translation_valid=true" else "translation_valid=false（IMU 无绝对位移参考，平移不可解）",
            tone = if (extrinsic.translationValid) LabTone.Ok else LabTone.Warn,
        )
        KeyValueRow("rms_deg", extrinsic.rmsDeg?.let { Fmt.number(it, 3) + "°" } ?: "--")
        KeyValueRow("method", extrinsic.method ?: "未提供")
        if (!extrinsic.valid) {
            InfoLine("该 IMU-相机外参被标记为 INVALID。", tone = LabTone.Bad)
        }
        extrinsic.notes.forEach { note -> Caption("· " + note) }
    }
}

@Composable
private fun LeverArmDetail(
    calibration: CalibrationImport,
    manualLeverArm: List<Double>?,
    manualLeverNote: String?,
    onSaveLeverArm: (List<Double>) -> Unit,
    onClearLeverArm: () -> Unit,
) {
    var xText by rememberSaveable { mutableStateOf("") }
    var yText by rememberSaveable { mutableStateOf("") }
    var zText by rememberSaveable { mutableStateOf("") }
    var inputError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(manualLeverArm) {
        if (manualLeverArm != null) {
            xText = Fmt.number(manualLeverArm[0], 4)
            yText = Fmt.number(manualLeverArm[1], 4)
            zText = Fmt.number(manualLeverArm[2], 4)
        }
    }
    val leverArm = calibration.leverArm
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "相机 ↔ GNSS 杆臂",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            StatusPill(
                when {
                    leverArm == null -> "未提供"
                    leverArm.isUnavailable -> "UNAVAILABLE"
                    leverArm.hasPhysicalValue -> "PC 写入"
                    else -> leverArm.status
                },
                tone = if (leverArm?.isUnavailable == true) LabTone.Warn else LabTone.Neutral,
                compact = true,
            )
        }
        Spacer(Modifier.height(Space.s))
        when {
            leverArm == null -> InfoLine("calibration.json 未提供 lever_arm 字段：杆臂状态未知。", tone = LabTone.Warn)
            leverArm.isUnavailable -> {
                InfoLine(
                    text = "status=unavailable：需物理测量后手工录入",
                    detail = "Camera2/GNSS 公共 API 不暴露相机光心与 GNSS 天线相位中心之间的杆臂，需物理测量（钢尺/全站仪等）后手工录入。",
                    tone = LabTone.Warn,
                    icon = LabIcon.Warning,
                )
                leverArm.reason?.let { Caption("PC 给出的原因：" + it) }
            }
            leverArm.hasPhysicalValue -> {
                KeyValueRow("value_m", formatVector(leverArm.valueMeters ?: emptyList(), " m"))
                InfoLine(
                    text = "数值来自 calibration.json（PC 标记 " + leverArm.status + "）",
                    detail = "该数值不是 App 测量值；App 不会用任何默认值填补缺失杆臂。",
                    tone = LabTone.Info,
                )
            }
            else -> InfoLine(
                "杆臂数值不可用（status=" + leverArm.status + "，value_m=" + (leverArm.valueMeters ?: "null") + "）。",
                tone = LabTone.Warn,
            )
        }
        Spacer(Modifier.height(Space.m))
        GlassDivider()
        Spacer(Modifier.height(Space.m))
        Text(
            "手工录入（USER_MEASURED）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.xs))
        Caption("手工录入仅保存在本机（<external-files>/calibration/user_lever_arm.json），不属于 calibration.json，不参与任何自动化计算。")
        Spacer(Modifier.height(Space.s))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            NumberField(xText, { xText = it }, "x (m)", Modifier.width(100.dp))
            NumberField(yText, { yText = it }, "y (m)", Modifier.width(100.dp))
            NumberField(zText, { zText = it }, "z (m)", Modifier.width(100.dp))
        }
        if (inputError != null) {
            Spacer(Modifier.height(Space.xs))
            Caption(inputError!!)
        }
        Spacer(Modifier.height(Space.s))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            LabButton(
                text = "保存手工杆臂",
                onClick = {
                    val x = xText.trim().toDoubleOrNull()
                    val y = yText.trim().toDoubleOrNull()
                    val z = zText.trim().toDoubleOrNull()
                    if (x == null || y == null || z == null || !x.isFinite() || !y.isFinite() || !z.isFinite()) {
                        inputError = "杆臂必须是 3 个有限数值（单位：米）。"
                    } else {
                        inputError = null
                        onSaveLeverArm(listOf(x, y, z))
                    }
                },
                variant = LabButtonVariant.Secondary,
                icon = LabIcon.Check,
            )
            if (manualLeverArm != null) {
                LabButton("删除手工杆臂", onClearLeverArm, variant = LabButtonVariant.Danger, icon = LabIcon.Trash)
            }
        }
        if (manualLeverArm != null) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "USER_MEASURED：x=" + Fmt.number(manualLeverArm[0], 4) + " m，y=" +
                    Fmt.number(manualLeverArm[1], 4) + " m，z=" + Fmt.number(manualLeverArm[2], 4) + " m",
                detail = "手工录入，不参与自动计算；仅作为人工作业参考值保存在本机。",
                tone = LabTone.Info,
                icon = LabIcon.Shield,
            )
        }
        manualLeverNote?.let {
            Spacer(Modifier.height(Space.xs))
            Caption(it)
        }
    }
}

@Composable
private fun MatrixRowsView(label: String, values: List<Double>) {
    val rows = CalibMath.formatMatrixRows3(values)
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        if (rows == null) {
            Text("不可用（矩阵长度/数值非法）", style = LabType.monoSmall, color = toneColor(LabTone.Bad))
        } else {
            rows.forEach { row ->
                Text(row, style = LabType.monoSmall, color = LocalLabColors.current.monoText)
            }
        }
    }
}

@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        textStyle = LabType.mono,
        modifier = modifier,
    )
}

// =============================================================================================
// AR 投影验证页
// =============================================================================================

@Composable
private fun ArTab(
    loaded: LoadedCalibration?,
    selectedFrameIndex: Int,
    onSelectFrame: (Int) -> Unit,
    overrideBitmap: Bitmap?,
    overrideName: String?,
    overrideError: String?,
    onPickImage: () -> Unit,
    onClearOverride: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val importStore = remember { CalibImportStore(appContext) }
    var datasetDir by remember { mutableStateOf<File?>(null) }
    var datasetChecked by remember { mutableStateOf(false) }
    var dotRefresh by remember { mutableIntStateOf(0) }
    var autoBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var imageError by remember { mutableStateOf<String?>(null) }
    var imageLoading by remember { mutableStateOf(false) }
    var showGrid by rememberSaveable { mutableStateOf(true) }
    var showAxes by rememberSaveable { mutableStateOf(true) }
    var showDetected by rememberSaveable { mutableStateOf(true) }
    var showReprojected by rememberSaveable { mutableStateOf(true) }
    var overlayOpen by rememberSaveable { mutableStateOf(false) }

    if (loaded == null) {
        GlassPanel {
            EmptyState(
                title = "尚未导入 calibration.json",
                message = "AR 投影验证需要导入 PC 侧标定结果（内参 + 每帧棋盘位姿 + corners_2d）。请先到「导入展示」页导入文件。",
                icon = LabIcon.Database,
            )
        }
        return
    }
    val calibration = loaded.calibration
    val frames = calibration.framesWithPose
    if (frames.isEmpty()) {
        GlassPanel {
            EmptyState(
                title = "没有可复算的帧",
                message = "calibration.json 中没有任何同时具备 corners_2d 与 board_R/board_t_m 的图像帧，无法复算投影。" +
                    "请让 PC 侧输出完整字段或检查数据集。",
                icon = LabIcon.Warning,
            )
        }
        return
    }

    val safeIndex = selectedFrameIndex.coerceIn(0, frames.size - 1)
    val frame = frames[safeIndex]
    val intrinsics = calibration.intrinsicsOf(frame.cameraId)
    val cameraModel = intrinsics?.toPinholeCamera()
    val board = calibration.board
    val boardR = frame.boardR
    val boardT = frame.boardTMeters
    val corners = frame.corners2d

    val reprojection: FrameReprojection? = remember(frame.file, calibration) {
        if (cameraModel == null || boardR == null || boardT == null || corners == null) {
            null
        } else {
            CalibMath.reprojectFrame(cameraModel, boardR, boardT, board.cols, board.rows, board.squareSizeM, corners)
        }
    }
    val gridSegments = remember(frame.file, calibration) {
        if (cameraModel == null || boardR == null || boardT == null) {
            emptyList()
        } else {
            CalibMath.projectSegments(
                cameraModel,
                boardR,
                boardT,
                CalibMath.boardGridSegmentsMeters(board.cols, board.rows, board.squareSizeM),
            )
        }
    }
    val axesSegments = remember(frame.file, calibration) {
        if (cameraModel == null || boardR == null || boardT == null) {
            emptyList()
        } else {
            CalibMath.projectSegments(
                cameraModel,
                boardR,
                boardT,
                CalibMath.boardAxisSegmentsMeters(board.squareSizeM * 3.0),
            )
        }
    }
    val allFrameResults: List<Pair<com.sensorlab.android.calibration.CalibImageFrame, FrameReprojection?>> = remember(calibration) {
        calibration.framesWithPose.map { candidate ->
            val model = calibration.intrinsicsOf(candidate.cameraId)?.toPinholeCamera()
            val result = if (model == null || candidate.boardR == null || candidate.boardTMeters == null || candidate.corners2d == null) {
                null
            } else {
                CalibMath.reprojectFrame(
                    model,
                    candidate.boardR,
                    candidate.boardTMeters,
                    board.cols,
                    board.rows,
                    board.squareSizeM,
                    candidate.corners2d,
                )
            }
            candidate to result
        }
    }
    val aggregate = CalibMath.aggregateRms(allFrameResults.mapNotNull { it.second })

    LaunchedEffect(calibration.sourceDataset, dotRefresh) {
        datasetChecked = false
        datasetDir = withContext(Dispatchers.IO) { importStore.datasetDirFor(calibration) }
        datasetChecked = true
    }
    LaunchedEffect(frame.file, datasetDir, overrideBitmap) {
        if (overrideBitmap != null) {
            autoBitmap = null
            imageError = null
            return@LaunchedEffect
        }
        val dir = datasetDir
        if (dir == null) return@LaunchedEffect
        imageLoading = true
        imageError = null
        val file = withContext(Dispatchers.IO) { importStore.resolveImage(dir, frame.file) }
        if (file == null) {
            autoBitmap = null
            imageError = "数据集目录中找不到图像：" + frame.file
        } else {
            val bitmap = withContext(Dispatchers.IO) { importStore.decodeImageFile(file) }
            if (bitmap == null) {
                autoBitmap = null
                imageError = "图像解码失败：" + file.absolutePath
            } else {
                autoBitmap = bitmap
                imageError = null
            }
        }
        imageLoading = false
    }

    val displayBitmap = overrideBitmap ?: autoBitmap
    val imageBitmap = remember(displayBitmap) { displayBitmap?.asImageBitmap() }
    val coordinateWidth = (intrinsics?.width ?: displayBitmap?.width ?: 1).toFloat()
    val coordinateHeight = (intrinsics?.height ?: displayBitmap?.height ?: 1).toFloat()
    val imageSourceText = when {
        overrideBitmap != null -> "图像来源：手动选择（" + (overrideName ?: "未知") + "）"
        datasetDir != null -> "图像来源：数据集目录 " + datasetDir!!.name
        else -> "图像来源：未找到数据集"
    }

    Column(Modifier.fillMaxWidth()) {
        // ---------- 卡 1：AR 复算结果 + 帧选择 + 打开叠加图 ----------
        GlassPanel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "AR 复算结果",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                StatusPill(
                    "App RMS " + (aggregate?.let { Fmt.number(it, 3) + " px" } ?: "--"),
                    tone = if (aggregate != null) LabTone.Ok else LabTone.Warn,
                    compact = true,
                )
            }
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "App RMS",
                    value = reprojection?.rmsPx?.let { Fmt.number(it, 4) } ?: "--",
                    unit = "px",
                    tone = if (reprojection?.rmsPx != null) LabTone.Ok else LabTone.Neutral,
                    hint = "本帧独立复算",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "最差角点",
                    value = reprojection?.maxErrorPx?.let { Fmt.number(it, 3) } ?: "--",
                    unit = "px",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.m))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "参与点数",
                    value = if (reprojection != null) reprojection.usedCount.toString() + "/" + reprojection.totalCount else "--",
                    modifier = Modifier.weight(1f),
                )
                val pcRms = frame.rmsPx
                DisplayStat(
                    label = "App-PC 差值",
                    value = if (pcRms != null && reprojection?.rmsPx != null) formatSigned(reprojection.rmsPx - pcRms) + " px" else "--",
                    tone = if (pcRms != null && reprojection?.rmsPx != null) LabTone.Info else LabTone.Neutral,
                    modifier = Modifier.weight(1f),
                )
            }
            if (reprojection?.note != null) {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "复算说明",
                    detail = reprojection.note,
                    tone = LabTone.Warn,
                    icon = LabIcon.Info,
                )
            }
            Spacer(Modifier.height(Space.m))
            Text(
                "选择帧 · " + frames.size + " 帧可复算",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                frames.forEachIndexed { index, candidate ->
                    PillChip(
                        text = "IMG " + (index + 1).toString().padStart(2, '0') + " · cam" + candidate.cameraId,
                        selected = index == safeIndex,
                        onClick = { onSelectFrame(index) },
                    )
                }
            }
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "帧信息 · " + frame.file.substringAfterLast('/'),
                detail = "帧文件 = " + frame.file +
                    "\n相机 = " + frame.cameraId +
                    "\n棋盘 = " + board.displayText +
                    "\n内参分辨率 = " + ((intrinsics?.width ?: "--").toString() + "×" + (intrinsics?.height ?: "--")) +
                    "\nPC 帧 rms_px = " + (frame.rmsPx?.let { Fmt.number(it, 3) + " px" } ?: "--") +
                    "\nPC 内参 rms = " + (intrinsics?.rmsReprojectionPx?.let { Fmt.number(it, 3) + " px" } ?: "--"),
                tone = LabTone.Info,
            )
            if (cameraModel == null) {
                Spacer(Modifier.height(Space.s))
                ErrorState(
                    "相机 " + frame.cameraId + " 的内参不可用于复算：valid=" + (intrinsics?.valid?.toString() ?: "缺失") +
                        "，或 fx/fy/cx/cy/畸变系数不完整。App 不会用任何默认值代替缺失参数。",
                    onRetry = null,
                )
            }
            Spacer(Modifier.height(Space.m))
            LabButton(
                text = if (overlayOpen) "收起叠加图" else "打开叠加图",
                onClick = { overlayOpen = !overlayOpen },
                icon = LabIcon.Eye,
                fill = true,
            )
            Spacer(Modifier.height(Space.xs))
            Caption("App 侧复算：用导入内参 + board_R/board_t_m 独立投影棋盘内角点，再与 PC 检测的 corners_2d 逐点比较；不直接信任 PC 报告的 rms_px。")
        }

        // ---------- 卡 2：数据集图像叠加 ----------
        if (overlayOpen) {
            Spacer(Modifier.height(Space.section))
            GlassPanel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "数据集图像叠加",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    if (overrideBitmap != null) {
                        LabButton("清除手动图像", onClearOverride, variant = LabButtonVariant.Secondary)
                    }
                }
                Spacer(Modifier.height(Space.xs))
                Caption(imageSourceText)
                Spacer(Modifier.height(Space.s))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    LabSwitchRowInline("网格", showGrid) { showGrid = it }
                    LabSwitchRowInline("坐标轴", showAxes) { showAxes = it }
                    LabSwitchRowInline("PC 角点", showDetected) { showDetected = it }
                    LabSwitchRowInline("复算点", showReprojected) { showReprojected = it }
                }
                Spacer(Modifier.height(Space.s))
                when {
                    imageLoading -> LoadingState("读取数据集图像…")
                    imageBitmap != null && reprojection != null && cameraModel != null && boardR != null && boardT != null -> {
                        val imageAspect = if (coordinateWidth > 0f && coordinateHeight > 0f) coordinateWidth / coordinateHeight else 1f
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(imageAspect.coerceIn(0.2f, 5f))
                                .clip(RoundedCornerShape(Radius.s))
                                .background(Color.Black),
                        ) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = "标定数据集图像与重投影叠加",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Canvas(Modifier.fillMaxSize()) {
                                val coordinateAspect = coordinateWidth / coordinateHeight
                                var displayWidth = size.width
                                var displayHeight = displayWidth / coordinateAspect
                                if (displayHeight > size.height) {
                                    displayHeight = size.height
                                    displayWidth = displayHeight * coordinateAspect
                                }
                                val originX = (size.width - displayWidth) / 2.0f
                                val originY = (size.height - displayHeight) / 2.0f
                                val scale = displayWidth / coordinateWidth
                                fun toOffset(u: Double, v: Double): Offset =
                                    Offset(originX + (u * scale).toFloat(), originY + (v * scale).toFloat())
                                if (showGrid) {
                                    gridSegments.forEach { segment ->
                                        drawLine(
                                            color = Color(0xFF35E0A1).copy(alpha = 0.75f),
                                            start = toOffset(segment.from.u, segment.from.v),
                                            end = toOffset(segment.to.u, segment.to.v),
                                            strokeWidth = 1.6f,
                                        )
                                    }
                                }
                                if (showAxes) {
                                    val axisColors = listOf(Color(0xFFFF6B6B), Color(0xFF35E0A1), Color(0xFF5AC8FA))
                                    axesSegments.forEachIndexed { index, segment ->
                                        drawLine(
                                            color = axisColors.getOrElse(index) { Color.White },
                                            start = toOffset(segment.from.u, segment.from.v),
                                            end = toOffset(segment.to.u, segment.to.v),
                                            strokeWidth = 3.0f,
                                        )
                                    }
                                }
                                if (showDetected && corners != null) {
                                    corners.forEach { point ->
                                        drawCircle(
                                            color = Color(0xFFFBBF24),
                                            radius = 3.5f,
                                            center = toOffset(point.u, point.v),
                                        )
                                    }
                                }
                                if (showReprojected) {
                                    reprojection.predicted.forEach { point ->
                                        if (point != null) {
                                            drawCircle(
                                                color = Color(0xFF5AC8FA),
                                                radius = 2.5f,
                                                center = toOffset(point.u, point.v),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(Space.s))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            LegendDot(Color(0xFF35E0A1), "重投影网格")
                            LegendDot(Color(0xFFFF6B6B), "棋盘 X 轴")
                            LegendDot(Color(0xFF35E0A1), "棋盘 Y 轴")
                            LegendDot(Color(0xFF5AC8FA), "棋盘 Z 轴 / App 复算点")
                            LegendDot(Color(0xFFFBBF24), "PC 检测角点")
                        }
                        Spacer(Modifier.height(Space.xs))
                        Caption("叠加坐标系使用内参标定分辨率；显示图像可被降采样，但网格按原图像素坐标绘制。")
                    }
                    imageError != null -> {
                        ErrorState(imageError!!, onRetry = {
                            dotRefresh += 1
                            autoBitmap = null
                            imageError = null
                        })
                        Spacer(Modifier.height(Space.xs))
                        Caption("降级路径：可手动选择该帧图像继续做像素级叠加；App 复算的 RMS 不依赖图像，仍见上方结果。")
                        Spacer(Modifier.height(Space.s))
                        LabButton("手动选择该帧图像", onPickImage, variant = LabButtonVariant.Secondary, icon = LabIcon.Export, fill = true)
                    }
                    reprojection == null || cameraModel == null -> {
                        InfoLine("内参/位姿不完整，无法在图像上叠加重投影。", tone = LabTone.Warn)
                    }
                    else -> {
                        InfoLine(
                            "当前帧没有可用图像",
                            detail = "若数据集目录已不存在，可手动选择该帧对应的图像。App 复位算 RMS 仍可查看。",
                            tone = LabTone.Warn,
                        )
                        Spacer(Modifier.height(Space.s))
                        LabButton("手动选择该帧图像", onPickImage, variant = LabButtonVariant.Secondary, icon = LabIcon.Export, fill = true)
                    }
                }
                if (datasetChecked && datasetDir == null) {
                    Spacer(Modifier.height(Space.s))
                    InfoLine(
                        text = "未找到数据集目录「" + (calibration.sourceDataset ?: "未提供 source_dataset") + "」",
                        detail = "calibration.json 的 images[].file 是相对数据集根目录的路径；RMS 复算不依赖图像，但叠加需要原数据集图像。" +
                            "可在 PC 把数据集拷贝回 <external-files>/calibration/ 后点击重新检测，或手动选择图像。",
                        tone = LabTone.Warn,
                        icon = LabIcon.Warning,
                    )
                    Spacer(Modifier.height(Space.s))
                    LabButton("重新检测数据集", { dotRefresh += 1 }, variant = LabButtonVariant.Secondary, icon = LabIcon.Refresh, fill = true)
                }
                overrideError?.let {
                    Spacer(Modifier.height(Space.s))
                    ErrorState(it)
                }
            }
        }

        // ---------- 卡 3：全部可复算帧对比（折叠） ----------
        Spacer(Modifier.height(Space.section))
        CollapsibleCard(
            title = "全部可复算帧对比",
            subtitle = "App RMS / PC rms / 点数 / 说明",
            icon = LabIcon.TrendUp,
        ) {
            DataTable(
                headers = listOf("帧", "相机", "App RMS px", "PC rms px", "点数", "说明"),
                rows = allFrameResults.map { (candidate, result) ->
                    listOf(
                        candidate.file.substringAfterLast('/'),
                        candidate.cameraId,
                        result?.rmsPx?.let { Fmt.number(it, 3) } ?: "--",
                        candidate.rmsPx?.let { Fmt.number(it, 3) } ?: "--",
                        result?.usedCount?.toString() ?: "--",
                        result?.note ?: if (result == null) "内参/位姿缺失" else "",
                    )
                },
                weights = listOf(1.4f, 0.6f, 1f, 1f, 0.6f, 2f),
                maxRows = 30,
            )
        }

        Spacer(Modifier.height(Space.m))
        InfoLine(
            text = "AR 数值来自 App 独立复算",
            detail = "AR 投影验证的数值来自 App 侧独立复算：intrinsics + board_R/board_t_m + 棋盘规格 → 重投影 corners_2d。" +
                "App 不信任也不复制 PC 的 rms_px；两者不一致说明内参/位姿/坐标系约定或角点顺序存在问题。" +
                "合成数据集上 App/PC 复算一致只证明链路正确；真实标定精度必须用真机 + 真实棋盘数据集复核。",
            tone = LabTone.Info,
        )
        Spacer(Modifier.height(Space.l))
    }
}

@Composable
private fun LabSwitchRowInline(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    PillChip(
        text = label,
        selected = checked,
        onClick = { onCheckedChange(!checked) },
    )
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(Radius.xs)).background(color))
        Spacer(Modifier.width(4.dp))
        Caption(label)
    }
}

// =============================================================================================
// 纯函数 / 格式化
// =============================================================================================

private fun frameRow(frame: CapturedFrameSummary): List<String> = listOf(
    frame.index.toString(),
    frame.file,
    frame.width.toString() + "×" + frame.height,
    frame.exposureNs?.toString() ?: "--",
    frame.iso?.toString() ?: "--",
    frame.focusMode,
    frame.imuSampleIndex?.toString() ?: "--",
)

private fun validateBoardInputs(colsText: String, rowsText: String, squareText: String): Pair<CaptureBoardSpec?, String?> {
    val cols = colsText.trim().toIntOrNull()
    val rows = rowsText.trim().toIntOrNull()
    val square = squareText.trim().toDoubleOrNull()
    if (cols == null || cols < 2 || cols > 40) return null to "内角点列数必须是 2..40 的整数。"
    if (rows == null || rows < 2 || rows > 40) return null to "内角点行数必须是 2..40 的整数。"
    if (square == null || !square.isFinite() || square <= 0.0 || square > 1000.0) {
        return null to "方格边长必须是 0..1000 毫米的有限数值。"
    }
    val note = "内角点 " + cols + "x" + rows + "（棋盘格列/行内角点数）"
    return CaptureBoardSpec(cols = cols, rows = rows, squareSizeMm = square, note = note) to null
}

private fun formatRange(first: Long?, last: Long?, unit: String): String =
    if (first == null || last == null) "未上报" else first.toString() + " .. " + last.toString() + unit

private fun formatIntRange(range: IntRange?): String =
    if (range == null) "未上报" else range.first.toString() + " .. " + range.last.toString()

private fun formatDouble(value: Double?, decimals: Int = 4): String =
    if (value == null || !value.isFinite()) "--" else Fmt.number(value, decimals)

private fun formatVector(values: List<Double>, unit: String): String {
    if (values.size != 3 || values.any { !it.isFinite() }) return "不可用"
    return "[" + Fmt.number(values[0], 4) + ", " + Fmt.number(values[1], 4) + ", " + Fmt.number(values[2], 4) + "]" + unit
}

private fun formatSigned(value: Double): String {
    if (!value.isFinite()) return "--"
    val text = Fmt.number(kotlin.math.abs(value), 3)
    return if (value >= 0) "+" + text else "-" + text
}
