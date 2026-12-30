@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.sensorlab.android.ui.vision

import android.Manifest
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.sensorlab.android.core.model.CameraDeviceAudit
import com.sensorlab.android.core.model.CameraFrameRecord
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.camera.CameraCatalog
import com.sensorlab.android.sensor.camera.CameraController
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.LiveDot
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.PillChip
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import com.sensorlab.android.ui.theme.labPrimaryBrush
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicReference

private const val MAX_RECENT_FRAMES = 8
private const val FPS_SAMPLE_LIMIT = 60
private const val PREVIEW_ASPECT = 16.0 / 9.0
private const val PREVIEW_ASPECT_TOLERANCE = 0.06

/** Snapshot of the runtime camera inventory loaded off the main thread. */
private data class LoadedCatalog(
    val ids: List<String>,
    val audits: Map<String, CameraDeviceAudit>,
    val details: Map<String, CameraCatalog.CameraRuntimeDetails>,
    val previewSizes: Map<String, List<android.util.Size>>,
)

/**
 * Vision Lab (Camera2) — UI V2.
 *
 * 一屏两个胶囊页签：预览（Hero + 全宽预览卡 + 采集缩略图 + 相机能力摘要）与专业采集
 * （ProCapturePanel 自带 Hero）。运行时相机清单 / 能力 / 预览尺寸 / 时间戳域全部来自
 * CameraManager / CameraCharacteristics；内参与畸变不可由公共 API 获得，界面如实标注“需离线标定”。
 */
@Composable
fun VisionScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val permission = rememberPermissionRequester(Manifest.permission.CAMERA)
    val controller = remember { CameraController(appContext) }
    val surfaceViewRef = remember { AtomicReference<SurfaceView?>(null) }
    val photosRoot = remember(appContext) {
        File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "photos")
    }

    var cameraIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var audits by remember { mutableStateOf<Map<String, CameraDeviceAudit>>(emptyMap()) }
    var details by remember {
        mutableStateOf<Map<String, CameraCatalog.CameraRuntimeDetails>>(emptyMap())
    }
    var previewSizes by remember { mutableStateOf<Map<String, List<android.util.Size>>>(emptyMap()) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }

    val previewPreferences = remember(appContext) {
        appContext.getSharedPreferences("camera_preview_orientation", android.content.Context.MODE_PRIVATE)
    }
    var previewRotation by remember(selectedId) {
        mutableIntStateOf(previewPreferences.getInt(selectedId.orEmpty(), 0))
    }
    var previewRequested by rememberSaveable { mutableStateOf(false) }
    var retryTick by remember { mutableIntStateOf(0) }
    var surfaceReady by remember { mutableStateOf(false) }
    var surfaceHolder by remember { mutableStateOf<SurfaceHolder?>(null) }
    var previewState by remember { mutableStateOf<CameraController.PreviewState?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var fpsSamples by remember { mutableStateOf<List<Pair<Long, Double>>>(emptyList()) }

    var recentFrames by remember { mutableStateOf<List<CameraFrameRecord>>(emptyList()) }
    var captureError by remember { mutableStateOf<String?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var detailFrame by remember { mutableStateOf<CameraFrameRecord?>(null) }
    var detailFrameIndex by remember { mutableIntStateOf(0) }

    // Camera inventory + capability audit: always read at runtime, never cached across devices.
    LaunchedEffect(permission.granted, refreshKey) {
        loading = true
        loadError = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                val ids = CameraCatalog.cameraIds(context)
                val auditMap = LinkedHashMap<String, CameraDeviceAudit>()
                val detailMap = LinkedHashMap<String, CameraCatalog.CameraRuntimeDetails>()
                val sizeMap = LinkedHashMap<String, List<android.util.Size>>()
                for (id in ids) {
                    CameraCatalog.describe(context, id)?.let { audit -> auditMap[id] = audit }
                    CameraCatalog.runtimeDetails(context, id)?.let { detail -> detailMap[id] = detail }
                    sizeMap[id] = CameraCatalog.supportedPreviewSizes(context, id)
                }
                LoadedCatalog(ids, auditMap, detailMap, sizeMap)
            }
            cameraIds = loaded.ids
            audits = loaded.audits
            details = loaded.details
            previewSizes = loaded.previewSizes
            if (selectedId == null || selectedId !in cameraIds) {
                selectedId = cameraIds.firstOrNull()
            }
        } catch (t: Throwable) {
            loadError = "读取相机列表失败：${t.javaClass.simpleName}: ${t.message}"
        } finally {
            loading = false
        }
    }

    // Open / close the preview session for the selected lens. Blocking Camera2 work runs on IO;
    // the SurfaceHolder callbacks stay on the main thread. A 16:9 supported preview size is
    // preferred so the fixed 16:9 frame is never stretched.
    LaunchedEffect(previewRequested, surfaceReady, selectedId, permission.granted, retryTick, refreshKey) {
        if (!previewRequested || !permission.granted) {
            controller.close()
            previewState = controller.snapshot()
            if (!previewRequested) previewError = null
            if (!permission.granted) fpsSamples = emptyList()
            return@LaunchedEffect
        }
        if (!surfaceReady) return@LaunchedEffect
        val id = selectedId ?: return@LaunchedEffect
        val holder = surfaceHolder ?: return@LaunchedEffect
        previewError = null
        try {
            val view = surfaceViewRef.get()
            val targetWidth = view?.width?.takeIf { it > 0 } ?: 1280
            val targetHeight = view?.height?.takeIf { it > 0 } ?: 720
            val candidates = previewSizes[id].orEmpty()
            val wide = candidates.filter { size ->
                val ratio = size.width.toDouble() / size.height.toDouble().coerceAtLeast(1.0)
                kotlin.math.abs(ratio - PREVIEW_ASPECT) <= PREVIEW_ASPECT_TOLERANCE
            }
            val chosen = CameraCatalog.nearestSize(wide.ifEmpty { candidates }, targetWidth, targetHeight)
            if (chosen != null) {
                try {
                    holder.setFixedSize(chosen.width, chosen.height)
                } catch (t: Throwable) {
                    // Keep the view size; session configuration reports unsupported buffers.
                }
                delay(80L)
            }
            val width = chosen?.width ?: targetWidth
            val height = chosen?.height ?: targetHeight
            val error = withContext(Dispatchers.IO) {
                controller.openForPreview(id, holder.surface, width, height)
            }
            previewError = error ?: controller.warning()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            previewError = "打开预览失败：${t.javaClass.simpleName}: ${t.message}"
        }
        previewState = controller.snapshot()
    }

    // The SurfaceView only exists inside the preview tab; leaving it destroys the surface, so the
    // session is closed instead of pretending a live preview still exists.
    LaunchedEffect(tab) {
        if (tab != 0 && previewRequested) {
            previewRequested = false
            previewError = null
            fpsSamples = emptyList()
        }
    }

    // Poll the real runtime state and keep a short FPS history for the hero sparkline.
    LaunchedEffect(previewRequested) {
        while (previewRequested) {
            val snapshot = controller.snapshot()
            previewState = snapshot
            val fps = snapshot.fps
            if (fps != null && fps.isFinite() && fps > 0.0) {
                val now = SystemClock.elapsedRealtimeNanos()
                fpsSamples = (fpsSamples + (now to fps)).takeLast(FPS_SAMPLE_LIMIT)
            }
            delay(500L)
        }
        previewState = controller.snapshot()
    }

    DisposableEffect(Unit) {
        onDispose { controller.close() }
    }

    fun openPreview() {
        if (!permission.granted) return
        previewError = null
        tab = 0
        previewRequested = true
    }

    fun closePreview() {
        previewRequested = false
        previewError = null
        fpsSamples = emptyList()
    }

    fun togglePreview() {
        if (previewRequested) closePreview() else openPreview()
    }

    /**
     * 专业采集需要独占 CameraDevice：在打开专业会话前同步释放预览会话，
     * 避免 CAMERA_IN_USE；预览状态立即反映关闭后的真实快照。
     */
    fun releaseCameraForProCapture() {
        previewRequested = false
        previewError = null
        fpsSamples = emptyList()
        controller.close()
        previewState = controller.snapshot()
    }

    fun captureOneFrame() {
        captureError = null
        if (!permission.granted) {
            captureError = "缺少 CAMERA 权限，无法采集图像。"
            return
        }
        if (!controller.isOpen()) {
            captureError = "相机会话未打开：请先在「预览」页打开预览，再采集单帧 JPEG。"
            tab = 0
            return
        }
        capturing = true
        val accepted = controller.captureJpegTo(
            imagesDir = photosRoot,
            relPrefix = "photos",
            onFrame = { frame ->
                recentFrames = (listOf(frame) + recentFrames).take(MAX_RECENT_FRAMES)
                capturing = false
            },
            onError = { message ->
                captureError = message
                capturing = false
            },
        )
        if (!accepted) capturing = false
    }

    val opened = previewState?.opened == true
    val activeId = selectedId ?: previewState?.cameraId
    val activeAudit = activeId?.let { audits[it] }
    val activeDetails = activeId?.let { details[it] }

    val timestampSource = previewState?.timestampSource
        ?: activeAudit?.timestampSource
        ?: if (audits.isEmpty()) "读取中" else "UNKNOWN"
    val timestampKnown = previewState?.timestampSourceKnown ?: (activeAudit?.timestampSourceKnown ?: false)
    val fpsText = previewState?.fps?.let { Fmt.number(it, 1) } ?: "--"
    val savedFrames = previewState?.stillsSaved ?: 0L
    val previewWidth = previewState?.previewWidth ?: 0
    val previewHeight = previewState?.previewHeight ?: 0
    val resolutionText = if (previewWidth > 0 && previewHeight > 0) "${previewWidth}×${previewHeight}" else "—"
    val statusTone = when {
        !permission.granted -> LabTone.Warn
        previewError != null -> LabTone.Bad
        opened -> LabTone.Ok
        previewRequested -> LabTone.Warn
        else -> LabTone.Neutral
    }
    val statusText = when {
        !permission.granted -> "缺少权限"
        opened -> "已打开"
        previewRequested -> "正在打开"
        else -> "未打开"
    }
    val heroTitle = when {
        !permission.granted -> "相机权限未授予"
        loading && cameraIds.isEmpty() -> "正在枚举相机"
        cameraIds.isEmpty() -> "未检测到可用相机"
        previewError != null -> "相机打开失败"
        opened -> "相机预览已就绪"
        previewRequested -> "正在打开相机"
        else -> "相机待开启"
    }

    val activeTab = tab.coerceIn(0, 1)

    Column(modifier.fillMaxSize()) {
        if (activeTab == 1) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = Space.gutter)
                        .padding(top = Space.m, bottom = Space.xxxl),
                ) {
                    ProCapturePanel(
                        cameraIds = cameraIds,
                        audits = audits,
                        selectedId = selectedId,
                        onSelectCamera = { id ->
                            if (id != selectedId) {
                                selectedId = id
                                retryTick++
                            }
                        },
                        permissionGranted = permission.granted,
                        onReleaseCamera = { releaseCameraForProCapture() },
                        tabs = { VisionTabBar(activeTab) { tab = it } },
                    )
                }
            } else {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = Space.gutter)
                        .padding(top = Space.m, bottom = Space.xxxl),
                ) {
                    // ---------- Hero：一个结论 + 帧率大数字 + 预览主操作 ----------
                    HeroPanel(
                        eyebrow = "VISION LAB · CAMERA2",
                        title = heroTitle,
                        subtitle = when {
                            !permission.granted -> "授予 CAMERA 权限后开始取景"
                            cameraIds.isEmpty() -> "运行时不返回可用相机"
                            previewError != null -> "查看下方错误并重试"
                            opened -> "实时取景中 · 时间戳 " + timestampSource
                            previewRequested -> "正在建立 Camera2 会话"
                            else -> "点按「打开预览」开始取景"
                        },
                        status = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                LiveDot(tone = statusTone, pulsing = previewRequested || opened)
                                Spacer(Modifier.width(5.dp))
                                StatusPill(statusText, tone = statusTone, compact = true)
                            }
                        },
                        content = {
                            Row(verticalAlignment = Alignment.Bottom) {
                                DisplayStat(
                                    label = "实测帧率",
                                    value = fpsText,
                                    unit = "fps",
                                    tone = if (opened) LabTone.Ok else LabTone.Neutral,
                                    spark = if (fpsSamples.size >= 2) fpsSamples.takeLast(40).map { it.second.toFloat() } else null,
                                    modifier = Modifier.weight(1f),
                                )
                                Column(
                                    Modifier.weight(1.2f),
                                    horizontalAlignment = Alignment.End,
                                ) {
                                    Text(
                                        "预览分辨率",
                                        style = LabType.eyebrow,
                                        color = LocalLabColors.current.textTertiary,
                                    )
                                    Text(
                                        resolutionText,
                                        style = LabType.monoLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                    )
                                    Text(
                                        if (opened) (previewState?.previewFormat ?: "16:9").substringBefore("(") else "固定 16:9 取景",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                        },
                        actions = {
                            PillAction(
                                text = when {
                                    !permission.granted -> "授予相机权限"
                                    previewRequested -> "关闭预览"
                                    else -> "打开预览"
                                },
                                onClick = {
                                    if (!permission.granted) permission.request() else togglePreview()
                                },
                                primary = true,
                                icon = when {
                                    !permission.granted -> LabIcon.Shield
                                    previewRequested -> LabIcon.Close
                                    else -> LabIcon.Eye
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PillAction(
                                text = if (capturing) "采集中…" else "单帧采集",
                                onClick = { captureOneFrame() },
                                primary = false,
                                icon = LabIcon.Camera,
                                enabled = opened && !capturing && permission.granted,
                                modifier = Modifier.weight(1f),
                            )
                        },
                    )

                    // ---------- 页签紧贴 Hero 下方：Hero → 页签 → 内容 ----------
                    Spacer(Modifier.height(Space.section))
                    VisionTabBar(activeTab) { tab = it }
                    Spacer(Modifier.height(Space.l))

                    // ---------- 单一错误面：最可操作的那条优先 ----------
                    val runtimeCameraError = previewState?.errorMessage
                        ?.takeIf { previewRequested && it != previewError }
                    val primaryError = previewError ?: runtimeCameraError ?: captureError ?: loadError
                    val onErrorRetry: (() -> Unit)? = when {
                        previewError != null -> ({ retryTick++ })
                        runtimeCameraError != null -> ({ retryTick++ })
                        captureError != null -> null
                        loadError != null -> ({ refreshKey++ })
                        else -> null
                    }
                    if (!permission.granted) {
                        Spacer(Modifier.height(Space.m))
                        InfoLine(
                            text = "缺少 CAMERA 权限：只能审计能力，不能预览或采集",
                            detail = "授予 CAMERA 权限后才能打开 Camera2 预览会话并采集单帧 JPEG。" +
                                "权限被拒绝时，相机能力清单仍可正常读取（CameraCharacteristics 不需要权限）。",
                            tone = LabTone.Warn,
                            icon = LabIcon.Shield,
                        )
                    }
                    if (primaryError != null) {
                        Spacer(Modifier.height(Space.m))
                        ErrorState(primaryError, onRetry = onErrorRetry)
                    }

                    if (loading && cameraIds.isEmpty()) {
                        Spacer(Modifier.height(Space.l))
                        LoadingState("正在枚举相机并读取 CameraCharacteristics…")
                    }

                    if (cameraIds.isEmpty() && !loading) {
                        Spacer(Modifier.height(Space.section))
                        GlassPanel {
                            EmptyState(
                                title = "未检测到可用相机",
                                message = if (loadError != null) {
                                    "相机清单读取失败：请检查相机服务后重试。"
                                } else {
                                    "CameraManager.cameraIdList 返回空列表：设备可能没有相机，或相机服务暂不可用。"
                                },
                                icon = LabIcon.Camera,
                                actionLabel = "重新检测",
                                onAction = { refreshKey++ },
                            )
                        }
                    } else if (cameraIds.isNotEmpty()) {
                        // ---------- 镜头选择（相机状态只在这里表达，Hero 只讲预览结论） ----------
                        SectionHeader(
                            title = "镜头",
                            subtitle = "切换预览镜头",
                            icon = LabIcon.Camera,
                            actionLabel = "重新检测",
                            onAction = { refreshKey++ },
                        )
                        Spacer(Modifier.height(Space.s))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            for (id in cameraIds) {
                                val audit = audits[id]
                                PillChip(
                                    text = "${facingZh(audit?.lensFacing)} · Cam $id",
                                    selected = id == activeId,
                                    onClick = {
                                        if (id != selectedId) {
                                            selectedId = id
                                            retryTick++
                                        }
                                    },
                                    trailingText = audit?.hardwareLevel,
                                )
                            }
                        }

                        // ---------- 全宽预览卡（快门内嵌） ----------
                        Spacer(Modifier.height(Space.section))
                        PreviewCard(
                            previewRequested = previewRequested,
                            previewRotation = previewRotation,
                            onRotatePreview = {
                                previewRotation = (previewRotation + 90) % 360
                                selectedId?.let { previewPreferences.edit().putInt(it, previewRotation).apply() }
                            },
                            permissionGranted = permission.granted,
                            previewState = previewState,
                            fpsText = fpsText,
                            capturing = capturing,
                            timestampSource = timestampSource,
                            timestampKnown = timestampKnown,
                            savedFrames = savedFrames,
                            onOpenPreview = {
                                if (permission.granted) openPreview() else permission.request()
                            },
                            onCapture = { captureOneFrame() },
                            onSurfaceView = { view -> surfaceViewRef.set(view) },
                            onSurfaceHolder = { holder -> surfaceHolder = holder },
                            onSurfaceReady = { ready -> surfaceReady = ready },
                            onSurfaceDestroyed = { controller.close() },
                        )
                        Spacer(Modifier.height(Space.s))
                        InfoLine(
                            text = "时间戳来源 $timestampSource · ${if (timestampKnown) "已上报" else "未上报"}",
                            detail = "相机时间戳仅在 SENSOR_INFO_TIMESTAMP_SOURCE=REALTIME 时可与 CLOCK_BOOTTIME 比较；" +
                                "UNKNOWN 域禁止假设与 IMU 已对齐。采集的 JPEG 使用 Image.getTimestamp()（SENSOR_TIMESTAMP），" +
                                "并非文件保存时间。",
                            tone = when {
                                !timestampKnown -> LabTone.Warn
                                timestampSource == "REALTIME" -> LabTone.Ok
                                else -> LabTone.Bad
                            },
                            icon = LabIcon.Clock,
                        )
                        Spacer(Modifier.height(Space.s))
                        InfoLine(
                            text = "单帧 JPEG 与预览共用同一会话",
                            detail = "JPEG 输出通道与预览共用同一 Camera2 会话：未打开预览时不能采集单帧；" +
                                "RAW / 全分辨率 YUV 采集请使用上方「专业采集」页签。",
                            tone = LabTone.Info,
                            icon = LabIcon.Camera,
                        )

                        // ---------- 最近采集缩略图 ----------
                        Spacer(Modifier.height(Space.section))
                        SectionHeader(
                            title = "最近采集",
                            subtitle = if (recentFrames.isEmpty()) "单帧 JPEG · 保存于 photos/" else "最近 ${recentFrames.size} 帧",
                            icon = LabIcon.Database,
                            actionLabel = if (recentFrames.isNotEmpty()) "清空" else null,
                            onAction = if (recentFrames.isNotEmpty()) {
                                { recentFrames = emptyList() }
                            } else {
                                null
                            },
                        )
                        Spacer(Modifier.height(Space.s))
                        GlassPanel {
                            if (recentFrames.isEmpty()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(Radius.s))
                                            .background(LocalLabColors.current.surfaceAlt),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LabIcon(LabIcon.Camera, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 20.dp)
                                    }
                                    Spacer(Modifier.width(Space.m))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "还没有采集帧",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            "打开预览后点按预览卡右下角快门",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                                ) {
                                    recentFrames.forEachIndexed { index, frame ->
                                        CaptureThumb(
                                            frame = frame,
                                            index = index,
                                            photosRoot = photosRoot,
                                            onClick = {
                                                detailFrame = frame
                                                detailFrameIndex = index
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(Space.s))
                        InfoLine(
                            text = "保存目录 photos/",
                            detail = "JPEG 保存在 ${photosRoot.absolutePath}/ 下，并带有真实传感器时间戳与匹配的 CaptureResult 元数据。" +
                                "采样率与格式由 Camera2 输出通道决定，界面不伪造任何一项。",
                            tone = LabTone.Neutral,
                            icon = LabIcon.Storage,
                        )

                        // ---------- 相机能力摘要（≤2 标签）+ 技术细节折叠 ----------
                        Spacer(Modifier.height(Space.section))
                        SectionHeader(
                            title = "相机能力",
                            subtitle = if (activeAudit != null) "Cam ${activeId ?: "?"} · CameraCharacteristics" else "能力读取中",
                            icon = LabIcon.Chip,
                        )
                        Spacer(Modifier.height(Space.s))
                        if (activeAudit != null) {
                            CameraCapabilitySummary(activeId ?: "?", activeAudit, activeDetails)
                        } else {
                            GlassPanel { Caption("暂无可展示的相机能力数据。") }
                        }
                        Spacer(Modifier.height(Space.m))
                        for (id in cameraIds) {
                            val audit = audits[id]
                            if (audit == null) {
                                CollapsibleCard(
                                    title = "Cam $id 能力读取失败",
                                    subtitle = "CameraCharacteristics 不可用",
                                    icon = LabIcon.Warning,
                                ) {
                                    Caption("该镜头的 CameraCharacteristics 读取失败，请重新检测。")
                                }
                            } else {
                                CollapsibleCard(
                                    title = "Cam $id 技术细节",
                                    subtitle = "尺寸表 / 吞吐 / AE-AF 模式 / 标定状态",
                                    icon = LabIcon.Chip,
                                ) {
                                    CameraCapabilityDetails(id, audit, details[id])
                                }
                            }
                            Spacer(Modifier.height(Space.s))
                        }
                        InfoLine(
                            text = "内参 / 畸变 / 外参不可用",
                            detail = "Camera2 公共 API 不提供标定结果，需离线标定（棋盘格 + 张正友法等）。" +
                                "本页不填充任何估计值；标定入口见「更多 → 相机标定」。",
                            tone = LabTone.Info,
                            icon = LabIcon.Info,
                        )

                        // ---------- 技术细节折叠 ----------
                        Spacer(Modifier.height(Space.m))
                        TechnicalDetailsCard(
                            controller = controller,
                            activeId = activeId,
                            opened = opened,
                            savedFrames = savedFrames,
                            previewState = previewState,
                            photosRoot = photosRoot,
                            anyLogicalMultiCamera = audits.values.any { it.supportsLogicalMultiCamera },
                        )

                        // ---------- 数据完整性说明（折叠） ----------
                        Spacer(Modifier.height(Space.m))
                        InfoLine(
                            text = "RAW 仅审计 · 本页签支持 JPEG 单帧",
                            detail = "视觉页签只实现 JPEG 单帧采集；RAW 能力仅做审计。全分辨率 YUV→PNG 与 RAW→DNG 采集在「专业采集」页签。" +
                                "所有文件均在 App 私有外部目录，不上传、不需要存储权限。",
                            tone = LabTone.Neutral,
                            icon = LabIcon.Info,
                        )
                    }

                    val sheetFrame = detailFrame
                    if (sheetFrame != null) {
                        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                        ModalBottomSheet(
                            onDismissRequest = { detailFrame = null },
                            sheetState = sheetState,
                            containerColor = LocalLabColors.current.surfaceHigh,
                            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
                        ) {
                            FrameDetailContent(
                                index = detailFrameIndex,
                                frame = sheetFrame,
                                photosRoot = photosRoot,
                            )
                        }
                    }
                }
            }
    }
}

/** Vision 页签胶囊：预览 / 专业采集。Hero 之下的唯一导航控件。 */
@Composable
private fun VisionTabBar(selectedIndex: Int, onSelect: (Int) -> Unit) {
    SegmentedControl(
        options = listOf("预览", "专业采集"),
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        modifier = Modifier.fillMaxWidth(),
    )
}

// -------------------------------------------------------------------------------------------------
// 预览卡
// -------------------------------------------------------------------------------------------------

@Composable
private fun PreviewCard(
    previewRequested: Boolean,
    previewRotation: Int,
    onRotatePreview: () -> Unit,
    permissionGranted: Boolean,
    previewState: CameraController.PreviewState?,
    fpsText: String,
    capturing: Boolean,
    timestampSource: String,
    timestampKnown: Boolean,
    savedFrames: Long,
    onOpenPreview: () -> Unit,
    onCapture: () -> Unit,
    onSurfaceView: (SurfaceView) -> Unit,
    onSurfaceHolder: (SurfaceHolder?) -> Unit,
    onSurfaceReady: (Boolean) -> Unit,
    onSurfaceDestroyed: () -> Unit,
) {
    val lab = LocalLabColors.current
    val opened = previewState?.opened == true
    GlassPanel(padding = Space.m) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "实时预览",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    capturing -> "采集中…"
                    opened -> "LIVE · $fpsText fps"
                    previewRequested -> "正在打开"
                    else -> "PRIVATE · 16:9"
                },
                style = LabType.monoMicro,
                color = if (opened) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (previewRequested && permissionGranted) {
            androidx.compose.material3.TextButton(onClick = onRotatePreview) {
                Text("旋转取景 · ${previewRotation}°")
            }
        }
        Spacer(Modifier.height(Space.s))
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(Radius.m))
                .background(lab.surfaceHigh)
                .border(Sizes.hairline, lab.hairline, RoundedCornerShape(Radius.m)),
        ) {
            if (previewRequested && permissionGranted) {
                PreviewSurface(
                    modifier = Modifier.fillMaxSize(),
                    rotation = previewRotation,
                    onSurfaceView = onSurfaceView,
                    onSurfaceHolder = onSurfaceHolder,
                    onSurfaceReady = onSurfaceReady,
                    onSurfaceDestroyed = onSurfaceDestroyed,
                )
                if (!opened) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(lab.scrim.copy(alpha = 0.62f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        LoadingState("正在打开相机…")
                    }
                } else {
                    Row(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(Space.s)
                            .clip(RoundedCornerShape(Radius.xs))
                            .background(lab.scrim)
                            .padding(horizontal = Space.s, vertical = Space.xxs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LiveDot(tone = LabTone.Ok, pulsing = true, size = 6.dp)
                        Spacer(Modifier.width(Space.xs))
                        Text("LIVE", style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurface)
                    }
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(Space.m)
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(labPrimaryBrush())
                            .clickable(
                                enabled = !capturing,
                                role = Role.Button,
                                onClick = onCapture,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        LabIcon(
                            LabIcon.Camera,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            size = 24.dp,
                            strokeWidth = 2.0.dp,
                        )
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(lab.surfaceAlt),
                        contentAlignment = Alignment.Center,
                    ) {
                        LabIcon(
                            if (permissionGranted) LabIcon.Camera else LabIcon.Shield,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            size = 22.dp,
                        )
                    }
                    Spacer(Modifier.height(Space.m))
                    Text(
                        if (permissionGranted) "预览未开启" else "缺少相机权限",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(Space.s))
                    LabButton(
                        text = if (permissionGranted) "打开预览" else "去授权",
                        onClick = onOpenPreview,
                        variant = LabButtonVariant.Secondary,
                        icon = if (permissionGranted) LabIcon.Eye else LabIcon.Shield,
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TagChip(
                text = timestampSource,
                tone = when {
                    !timestampKnown -> LabTone.Warn
                    timestampSource == "REALTIME" -> LabTone.Ok
                    else -> LabTone.Bad
                },
            )
            Spacer(Modifier.width(Space.s))
            TagChip(text = "已保存 $savedFrames 帧", tone = if (savedFrames > 0) LabTone.Ok else LabTone.Neutral)
            Spacer(Modifier.weight(1f))
            if (capturing) {
                StatusPill("采集中…", tone = LabTone.Warn, pulsing = true, compact = true)
            }
        }
    }
}

// -------------------------------------------------------------------------------------------------
// 采集缩略图
// -------------------------------------------------------------------------------------------------

@Composable
private fun CaptureThumb(
    frame: CameraFrameRecord,
    index: Int,
    photosRoot: File,
    onClick: () -> Unit,
) {
    val file = remember(frame.fileRelPath) {
        val name = frame.fileRelPath.substringAfterLast('/')
        if (name.isBlank()) null else File(photosRoot, name)
    }
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = file?.absolutePath) {
        value = withContext(Dispatchers.IO) { file?.let { decodeThumbnail(it) } }
    }
    Column(
        Modifier
            .width(96.dp)
            .clip(RoundedCornerShape(Radius.s))
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(Radius.s))
                .background(LocalLabColors.current.surfaceAlt)
                .border(Sizes.hairline, LocalLabColors.current.hairline, RoundedCornerShape(Radius.s)),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "采集帧 ${index + 1}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LabIcon(LabIcon.Camera, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 22.dp)
            }
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "#${index + 1} · ${Fmt.bytes(frame.fileBytes)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun decodeThumbnail(file: File, maxPx: Int = 320): Bitmap? = try {
    com.sensorlab.android.sensor.camera.decodeCameraJpegPreview(file, maxPx)
} catch (t: Throwable) {
    null
}

// -------------------------------------------------------------------------------------------------
// 采集帧详情（BottomSheet 内容）
// -------------------------------------------------------------------------------------------------

@Composable
private fun FrameDetailContent(index: Int, frame: CameraFrameRecord, photosRoot: File) {
    val filePath = File(photosRoot, frame.fileRelPath.substringAfterLast('/')).absolutePath
    val matched = frame.captureResultMatched
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.xl)
            .padding(bottom = Space.xxxl),
    ) {
        Text(
            "帧 #${index + 1} 元数据",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            TagChip(if (matched) "CaptureResult 已匹配" else "未匹配", tone = if (matched) LabTone.Ok else LabTone.Warn)
            TagChip(frame.format, LabTone.Neutral)
        }
        Spacer(Modifier.height(Space.m))
        KeyValueRow("图像时间戳", "${frame.imageTimestampNanos} ns", valueMaxLines = 1)
        KeyValueRow("文件大小", Fmt.bytes(frame.fileBytes))
        KeyValueRow("图像文件", filePath, valueMaxLines = 2)
        KeyValueRow("尺寸 / 格式", "${frame.width}×${frame.height} · ${frame.format}")
        KeyValueRow("曝光 / ISO", "${exposureText(frame)} · ${isoText(frame)}")
        KeyValueRow("帧时长 / 滚动快门", "${durationText(frame)} / ${rollingShutterText(frame)}")
        KeyValueRow("AE / AF", "${stateText(frame.aeState)} / ${stateText(frame.afState)}")
        KeyValueRow(
            "CaptureResult 时间戳",
            if (frame.captureResultTimestampAvailable) "${frame.captureResultTimestampNanos} ns" else "未上报",
            valueMaxLines = 1,
        )
        KeyValueRow("时间戳来源", "${frame.timestampSource} · known=${frame.timestampSourceKnown}")
        KeyValueRow("镜头朝向", "${facingZh(frame.lensFacing)} · ${frame.hardwareLevel}")
        KeyValueRow("request id", frame.requestId.toString())
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "元数据来自真实 CaptureResult",
            detail = "JPEG 与 CaptureResult 通过 request.setTag 串行匹配；未匹配时元数据标记为不可用，不猜测曝光/ISO 数值。",
            tone = LabTone.Info,
        )
    }
}

// -------------------------------------------------------------------------------------------------
// 相机能力摘要 / 技术细节
// -------------------------------------------------------------------------------------------------

@Composable
private fun CameraCapabilitySummary(
    cameraId: String,
    audit: CameraDeviceAudit,
    details: CameraCatalog.CameraRuntimeDetails?,
) {
    val effectivePixels = audit.activeArrayWidth.toLong() * audit.activeArrayHeight.toLong()
    val mpText = if (effectivePixels > 0) Fmt.number(effectivePixels / 1_000_000.0, 1) else "--"
    val maxFpsValue = details?.maxAeFps?.toString()
        ?: details?.maxStreamFps?.let { Fmt.number(it, 0) }
        ?: "--"
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LabIcon(LabIcon.Camera, tint = MaterialTheme.colorScheme.primary, size = 18.dp)
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                Text(
                    "Cam $cameraId · ${facingZh(audit.lensFacing)}",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "${audit.hardwareLevel} · 方向 ${audit.sensorOrientationDeg}° · 时间戳 ${audit.timestampSource}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            TagChip(if (audit.supportsRaw) "RAW" else "无 RAW", tone = if (audit.supportsRaw) LabTone.Ok else LabTone.Neutral)
            TagChip(
                if (audit.supportsManualSensor) "手动曝光/ISO" else "仅自动",
                tone = if (audit.supportsManualSensor) LabTone.Ok else LabTone.Warn,
            )
        }
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            DisplayStat(label = "有效像素", value = mpText, unit = "MP", modifier = Modifier.weight(1f))
            DisplayStat(label = "输出格式", value = audit.outputFormats.size.toString(), unit = "种", modifier = Modifier.weight(1f))
            DisplayStat(
                label = "最高帧率",
                value = maxFpsValue,
                unit = if (maxFpsValue == "--") null else "fps",
                tone = if (maxFpsValue == "--") LabTone.Neutral else LabTone.Ok,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CameraCapabilityDetails(
    cameraId: String,
    audit: CameraDeviceAudit,
    details: CameraCatalog.CameraRuntimeDetails?,
) {
    Column(Modifier.fillMaxWidth()) {
        KeyValueRow("焦距", focalText(audit))
        KeyValueRow("光圈", apertureText(audit))
        KeyValueRow(
            "ISO 范围",
            if (audit.isoRangeAvailable) "${audit.isoRangeMin} .. ${audit.isoRangeMax}" else "未上报",
        )
        KeyValueRow(
            "曝光时间",
            if (audit.exposureTimeRangeAvailable) {
                "${Fmt.millisNanos(audit.exposureTimeRangeMinNs)} .. ${Fmt.millisNanos(audit.exposureTimeRangeMaxNs)}"
            } else {
                "未上报"
            },
        )
        KeyValueRow(
            "AE / AF 支持",
            (if (details?.aeAvailable == true) "AE 可用" else "无 AE") + " · " +
                (if (details?.afAvailable == true) "AF 可用" else "无 AF"),
        )
        KeyValueRow(
            "深度输出",
            if (audit.supportsDepthOutput) "支持 DEPTH" else "未声明",
        )
        KeyValueRow("闪光灯", if (audit.flashAvailable) "可用" else "无")
        KeyValueRow(
            "手动后处理",
            if (audit.supportsManualPostProcessing) "支持 MANUAL_POST_PROCESSING" else "未声明",
        )
        KeyValueRow(
            "物理相机 ID",
            when {
                !audit.supportsLogicalMultiCamera -> "非 LOGICAL_MULTI_CAMERA"
                audit.physicalCameraIds.isEmpty() -> "声明多相机但未上报 ID"
                else -> audit.physicalCameraIds.joinToString(", ")
            },
            valueMaxLines = 1,
        )
        if (audit.supportsLogicalMultiCamera) {
            Spacer(Modifier.height(Space.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TagChip("未验证同步", LabTone.Warn)
                Spacer(Modifier.width(Space.s))
                Caption("物理相机 ID 仅为能力声明，未验证同步采集")
            }
        }
        if (audit.supportsRaw) {
            Spacer(Modifier.height(Space.xs))
            Caption("RAW 能力仅做审计：本页签未实现 DNG 单帧采集，RAW→DNG 在专业采集页。")
        }
        Spacer(Modifier.height(Space.m))
        DataTable(
            headers = listOf("输出格式", "尺寸数", "最高 FPS"),
            rows = listOf(
                listOf("JPEG", audit.jpegSizes.size.toString(), fpsLabel(details?.maxJpegFps)),
                listOf("YUV_420_888", audit.yuvSizes.size.toString(), fpsLabel(details?.maxYuvFps)),
                listOf("RAW_SENSOR", audit.rawSizes.size.toString(), fpsLabel(details?.maxRawFps)),
            ),
            weights = listOf(1.4f, 1f, 1.2f),
            maxRows = 3,
        )
        Spacer(Modifier.height(Space.s))
        KeyValueRow("JPEG 尺寸", sizeListText(audit.jpegSizes, 4), valueMaxLines = 2)
        KeyValueRow("YUV 尺寸", sizeListText(audit.yuvSizes, 3), valueMaxLines = 2)
        KeyValueRow("RAW 尺寸", sizeListText(audit.rawSizes, 3), valueMaxLines = 2)
        KeyValueRow("输出格式", if (audit.outputFormats.isEmpty()) "未上报" else audit.outputFormats.joinToString(", "), valueMaxLines = 2)
        KeyValueRow("AE 可用模式", modeListText(details?.aeModes), valueMaxLines = 2)
        KeyValueRow("AF 可用模式", modeListText(details?.afModes), valueMaxLines = 2)
        KeyValueRow("AE 目标帧率上限", details?.maxAeFps?.let { "$it fps" } ?: "未上报")
        KeyValueRow("对焦距离标定", details?.focusDistanceCalibration ?: "未上报")
        KeyValueRow(
            "最小对焦距离",
            audit.focusDistanceDiopters?.let { "${Fmt.number(it.toDouble(), 3)} diopter(1/m)" } ?: "未上报",
        )
        KeyValueRow(
            "传感器物理尺寸",
            if (audit.sensorPhysicalWidthMm > 0f && audit.sensorPhysicalHeightMm > 0f) {
                "${Fmt.number(audit.sensorPhysicalWidthMm, 3)} × ${Fmt.number(audit.sensorPhysicalHeightMm, 3)} mm"
            } else {
                "未上报"
            },
        )
        KeyValueRow(
            "像素阵列 / 有效阵列",
            "${audit.sensorPixelArrayWidth}×${audit.sensorPixelArrayHeight} / ${audit.activeArrayWidth}×${audit.activeArrayHeight}",
        )
        KeyValueRow("最大数码变焦", "${Fmt.number(audit.maxDigitalZoom.toDouble(), 2)}×")
        KeyValueRow("最大模拟增益", if (audit.maxAnalogSensitivity > 0) "ISO ${audit.maxAnalogSensitivity}" else "未上报")
        val capabilities = details?.capabilities.orEmpty()
        if (capabilities.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            Caption("CAPABILITIES")
            Spacer(Modifier.height(Space.xs))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                for (capability in capabilities) {
                    TagChip(capability, LabTone.Neutral)
                }
            }
        }
        if (audit.fpsRanges.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            Caption("FPS RANGES")
            Spacer(Modifier.height(Space.xs))
            for (line in audit.fpsRanges.take(8)) {
                Text(
                    line,
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (audit.fpsRanges.size > 8) {
                Caption("… 其余 ${audit.fpsRanges.size - 8} 条见 HardwareReport JSON")
            }
        }
        Spacer(Modifier.height(Space.s))
        Caption("内参 / 畸变 / 外参：Camera2 未提供可靠标定结果（unavailable），需离线标定。")
    }
}

// -------------------------------------------------------------------------------------------------
// 技术细节折叠
// -------------------------------------------------------------------------------------------------

@Composable
private fun TechnicalDetailsCard(
    controller: CameraController,
    activeId: String?,
    opened: Boolean,
    savedFrames: Long,
    previewState: CameraController.PreviewState?,
    photosRoot: File,
    anyLogicalMultiCamera: Boolean,
) {
    CollapsibleCard(
        title = "技术细节与数据完整性",
        subtitle = "时间戳域 / 会话管线 / 文件布局",
        icon = LabIcon.Chip,
    ) {
        KeyValueRow("相机会话", if (opened) "已打开（CaptureSession 配置完成）" else "未打开")
        KeyValueRow("当前相机", activeId ?: "未选择")
        KeyValueRow(
            "预览输出",
            if ((previewState?.previewWidth ?: 0) > 0) {
                "PRIVATE(SurfaceView) · ${previewState?.previewWidth}×${previewState?.previewHeight}"
            } else {
                "未建立"
            },
        )
        KeyValueRow(
            "JPEG 输出通道",
            controller.stillCaptureSize()?.let { "${it.width}×${it.height}" } ?: "未建立（相机无 JPEG 输出）",
        )
        KeyValueRow("已保存静态帧", savedFrames.toString())
        KeyValueRow("图像时间戳", "Image.getTimestamp() · SENSOR_TIMESTAMP（非文件保存时间）")
        KeyValueRow("CaptureResult", "request.setTag 串行匹配；未匹配时元数据标记为不可用")
        KeyValueRow("照片目录", photosRoot.absolutePath, valueMaxLines = 2)
        KeyValueRow("会话内图像路径", "camera/images/frame_<imageTimestamp>.jpg", valueMaxLines = 2)
        KeyValueRow(
            "多相机同步",
            if (anyLogicalMultiCamera) "声明 LOGICAL_MULTI_CAMERA · 未验证同步" else "本机未声明 LOGICAL_MULTI_CAMERA",
        )
        controller.warning()?.let { warning ->
            Spacer(Modifier.height(Space.xs))
            Caption("管线提示：$warning")
        }
        Spacer(Modifier.height(Space.xs))
        Caption("本页签仅 JPEG 采集；RAW / DNG 见专业采集；内参 / 畸变 / 外参需离线标定。")
    }
}

// -------------------------------------------------------------------------------------------------
// SurfaceView host
// -------------------------------------------------------------------------------------------------

@Composable
private fun PreviewSurface(
    modifier: Modifier = Modifier,
    rotation: Int,
    onSurfaceView: (SurfaceView) -> Unit,
    onSurfaceHolder: (SurfaceHolder?) -> Unit,
    onSurfaceReady: (Boolean) -> Unit,
    onSurfaceDestroyed: () -> Unit,
) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            val view = SurfaceView(context)
            onSurfaceView(view)
            view.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    onSurfaceHolder(holder)
                    onSurfaceReady(true)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    onSurfaceHolder(null)
                    onSurfaceReady(false)
                    onSurfaceDestroyed()
                }
            })
            PreviewViewport(context, view)
        },
        update = { it.setPreviewRotation(rotation) },
    )
}

/** Rotate only the display surface; recording coordinates and JPEG metadata are unchanged. */
private class PreviewViewport(
    context: android.content.Context,
    private val preview: SurfaceView,
) : android.widget.FrameLayout(context) {
    private var degrees = 0

    init { addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }

    fun setPreviewRotation(value: Int) {
        if (degrees == value) return
        degrees = value
        preview.rotation = value.toFloat()
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val swapped = degrees % 180 != 0
        preview.measure(
            MeasureSpec.makeMeasureSpec(if (swapped) measuredHeight else measuredWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(if (swapped) measuredWidth else measuredHeight, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val x = (width - preview.measuredWidth) / 2
        val y = (height - preview.measuredHeight) / 2
        preview.layout(x, y, x + preview.measuredWidth, y + preview.measuredHeight)
    }
}

// -------------------------------------------------------------------------------------------------
// Formatting helpers
// -------------------------------------------------------------------------------------------------

private fun facingZh(raw: String?): String = when (raw) {
    "back" -> "后置"
    "front" -> "前置"
    "external" -> "外接"
    null -> "未知"
    else -> raw
}

private fun fpsLabel(fps: Double?): String =
    if (fps == null || !fps.isFinite()) "--" else Fmt.number(fps, 1)

private fun focalText(audit: CameraDeviceAudit): String =
    if (audit.focalLengthsMm.isEmpty()) "未上报"
    else audit.focalLengthsMm.joinToString(" / ") { "${Fmt.number(it, 2)} mm" }

private fun apertureText(audit: CameraDeviceAudit): String =
    if (audit.apertureValues.isEmpty()) "未上报"
    else audit.apertureValues.joinToString(" / ") { "f/${Fmt.number(it, 2)}" }

private fun sizeListText(sizes: List<String>, limit: Int): String {
    if (sizes.isEmpty()) return "不支持"
    val head = sizes.take(limit).joinToString(", ")
    return if (sizes.size > limit) "$head …（共 ${sizes.size} 个）" else "$head（共 ${sizes.size} 个）"
}

private fun modeListText(modes: List<String>?): String {
    if (modes == null) return "未上报"
    if (modes.isEmpty()) return "未上报"
    return modes.joinToString(", ")
}

private fun exposureText(frame: CameraFrameRecord): String =
    if (frame.exposureTimeAvailable) Fmt.millisNanos(frame.exposureTimeNanos) else "不可用"

private fun isoText(frame: CameraFrameRecord): String =
    if (frame.sensitivityAvailable) "ISO ${frame.sensitivityIso}" else "不可用"

private fun durationText(frame: CameraFrameRecord): String =
    if (frame.frameDurationAvailable) Fmt.millisNanos(frame.frameDurationNanos) else "不可用"

private fun rollingShutterText(frame: CameraFrameRecord): String =
    if (frame.rollingShutterSkewAvailable) Fmt.millisNanos(frame.rollingShutterSkewNanos) else "不可用"

private fun stateText(value: Int): String = if (value < 0) "—" else value.toString()
