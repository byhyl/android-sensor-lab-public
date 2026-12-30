package com.sensorlab.android.ui.fusion

import android.Manifest
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.core.model.RecordingState
import com.sensorlab.android.core.model.RecordingStatus
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.sensor.imu.AttitudeIntegrator
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.components.CollapsibleCard
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.InfoNote
import com.sensorlab.android.ui.components.MetricTile
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.gnss.EnuMapView
import com.sensorlab.android.ui.gnss.GnssSkyPlot
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.imu.Attitude3DView
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val PREVIEW_ASPECT = 16.0 / 9.0

private const val PANEL_CAMERA_DETAIL =
    "相机预览只调用 CameraController 的 TEMPLATE_PREVIEW 会话（SurfaceView + Camera2，复用既有控制器，只调用不改）；" +
        "本页不采集图像、不写文件。缺少 CAMERA 权限或本机无相机时只降级本面板，其余面板不受影响。"

private const val PANEL_ATTITUDE_DETAIL =
    "实线亮色 = 纯陀螺积分姿态；虚线紫色 = 系统 rotation_vector 参考姿态；网格 = 世界水平面；g = 重力方向。" +
        "\n\n3D 视图对比「系统参考姿态」与「纯陀螺积分姿态」，积分漂移是实测夹角，不伪造、不插值；" +
        "无陀螺或无参考姿态时只画可得的那一条，并明确标注降级原因。"

private const val PANEL_MAP_DETAIL =
    "地图坐标为相对首次有效定位的 ENU 米制坐标；无离线底图时只显示网格，不发起任何网络请求。" +
        "\n\n经纬度为系统 Location 原值，不做平滑、不补点；室内无星属正常，面板会如实显示「尚未获得定位」。"

private const val PANEL_SKY_DETAIL =
    "卫星位置只在 elevation/azimuth 标记为可用时绘制；缺失字段如实标注 N/A，不猜造。" +
        "\n\n可见卫星与参与解算数来自 GnssStatus 回调；C/N0 为信号强度中位数，定位精度为系统上报值。"

private const val PANEL_ENV_DETAIL =
    "环境读数来自运行时枚举的传感器：连续型通道显示实测事件率，on-change 通道（如接近传感器）标注为事件型，" +
        "事件率不是采样率，上报值多为近/远阈值，不能当测距仪。缺失通道明确降级，绝不合成数值。"

/**
 * Phase 2 融合视图（UI V2 重排）：相机 + IMU 3D + GNSS 本地地图 + 卫星/精度 + 环境 + 采集计数。
 *
 * 关键设计：
 *  - **单一 ticker**：一个 LaunchedEffect 以 FusionController.TICK_INTERVAL_MS≈80 ms 调 tick，
 *    所有面板读取同一个不可变快照；顶部显示滑动窗口实测刷新频率。
 *  - **逐面板降级**：相机权限/无相机、定位权限/无 provider、无陀螺、无环境传感器分别只影响
 *    对应面板，并给出明确中文原因；没有数据时不显示任何模拟值。
 *  - **生命周期**：控制器在页面 remember 里创建，离开页面 DisposableEffect 调 release()，
 *    注销全部传感器回调、关闭相机会话；surface 销毁时立即关闭相机。
 *  - 入口签名冻结为 `@Composable fun FusionScreen(modifier: Modifier = Modifier)`。
 *
 * 无真机环境：本文件只保证编译通过，所有运行时行为待真机验证。
 */
@Composable
fun FusionScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val app = remember(appContext) { appContext as SensorLabApplication }
    val recordingStatus by app.recordingEngine.status.collectAsState()
    val cameraPermission = rememberPermissionRequester(Manifest.permission.CAMERA)
    val locationPermission = rememberPermissionRequester(Manifest.permission.ACCESS_FINE_LOCATION)
    val controller = remember(appContext) { FusionController(appContext) }

    var snapshot by remember { mutableStateOf<FusionController.FusionSnapshot?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var cameraPreviewError by remember { mutableStateOf<String?>(null) }
    var surfaceHolder by remember { mutableStateOf<SurfaceHolder?>(null) }
    var surfaceWidth by remember { mutableIntStateOf(0) }
    var surfaceHeight by remember { mutableIntStateOf(0) }

    // 唯一的 80 ms ticker：所有面板在同一帧拿到同一个不可变快照。
    LaunchedEffect(Unit) {
        while (true) {
            try {
                snapshot = controller.tick()
            } catch (t: Throwable) {
                actionError = "融合快照异常：${t.javaClass.simpleName}: ${t.message}"
            }
            delay(FusionController.TICK_INTERVAL_MS)
        }
    }

    // 页面销毁：注销所有传感器回调、关闭相机会话。
    DisposableEffect(Unit) {
        onDispose { runCatching { controller.release() } }
    }

    val fusionRunning = snapshot?.running == true

    // 相机预览：仅在「运行中 + 权限已授予 + Surface 就绪」时打开会话；任一条件失效立即关闭。
    LaunchedEffect(fusionRunning, surfaceHolder, cameraPermission.granted) {
        val holder = surfaceHolder
        if (!fusionRunning || holder == null || !cameraPermission.granted) {
            if (controller.isCameraOpen()) controller.closeCamera()
            cameraPreviewError = if (!cameraPermission.granted) {
                "缺少 CAMERA 权限：相机预览面板降级，其余面板不受影响。"
            } else {
                null
            }
            return@LaunchedEffect
        }
        cameraPreviewError = null
        try {
            var width = surfaceWidth
            var height = surfaceHeight
            val chosen = withContext(Dispatchers.IO) {
                controller.pickPreviewSize(
                    if (width > 0) width else 1280,
                    if (height > 0) height else 720,
                )
            }
            if (chosen != null) {
                try {
                    holder.setFixedSize(chosen.width, chosen.height)
                } catch (t: Throwable) {
                    // 固定尺寸失败时保留 SurfaceView 原生尺寸，会话配置会给出明确错误。
                }
                width = chosen.width
                height = chosen.height
                delay(80L)
            }
            val error = withContext(Dispatchers.IO) {
                controller.openCameraPreview(
                    surface = holder.surface,
                    targetWidth = if (width > 0) width else 1280,
                    targetHeight = if (height > 0) height else 720,
                )
            }
            cameraPreviewError = error
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            cameraPreviewError = "打开相机预览失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    fun startFusion() {
        actionError = null
        // 权限按面板分别请求：缺失只降级对应面板。
        if (!locationPermission.granted) locationPermission.request()
        if (!cameraPermission.granted) cameraPermission.request()
        try {
            controller.start()
        } catch (t: Throwable) {
            actionError = "启动融合采集失败：${t.javaClass.simpleName}: ${t.message}"
        }
        runCatching { snapshot = controller.tick() }
    }

    fun stopFusion() {
        actionError = null
        runCatching { controller.stop() }
        cameraPreviewError = null
        runCatching { snapshot = controller.tick() }
    }

    val recording = recordingStatus.state == RecordingState.RECORDING ||
        recordingStatus.state == RecordingState.PREPARING

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.gutter, vertical = Space.m),
    ) {
        FusionHero(
            snapshot = snapshot,
            recordingStatus = recordingStatus,
            onStart = { startFusion() },
            onStop = { stopFusion() },
        )

        actionError?.let {
            Spacer(Modifier.height(Space.m))
            ErrorState(it)
        }
        if (!cameraPermission.granted || !locationPermission.granted) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = buildString {
                    append("权限降级：")
                    append(
                        listOfNotNull(
                            if (!cameraPermission.granted) "相机" else null,
                            if (!locationPermission.granted) "定位" else null,
                        ).joinToString(" / ")
                    )
                    append(" 未授予")
                },
                detail = "相机与定位权限按面板分别降级：缺失相机权限只影响相机预览；缺失精确定位只影响 GNSS 地图与卫星面板；" +
                    "IMU、环境与采集计数面板不受影响。启动采集时会分别请求缺失的权限。",
                detailTitle = "逐面板权限降级",
                tone = LabTone.Warn,
            )
        }
        snapshot?.notes?.takeIf { it.isNotEmpty() }?.let { notes ->
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "${notes.size} 项面板降级提示",
                detail = notes.joinToString("\n\n"),
                detailTitle = "启动阶段降级说明",
                tone = LabTone.Warn,
            )
        }

        Spacer(Modifier.height(Space.section))
        SectionHeader(
            title = "实时面板",
            subtitle = if (recording) "采集运行中 · 同帧快照" else "相机 / IMU / GNSS / 环境 · 同帧快照",
            icon = LabIcon.Layers,
        )
        Spacer(Modifier.height(Space.s))

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val twoPane = maxWidth >= 600.dp
            if (twoPane) {
                FusionCameraPanel(
                    snapshot = snapshot,
                    permissionGranted = cameraPermission.granted,
                    previewError = cameraPreviewError,
                    onRequestPermission = { cameraPermission.request() },
                    onSurfaceChanged = { holder, width, height ->
                        surfaceHolder = holder
                        surfaceWidth = width
                        surfaceHeight = height
                    },
                )
                Spacer(Modifier.height(Space.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Box(Modifier.weight(1f)) {
                        FusionAttitudePanel(snapshot = snapshot, compact = true)
                    }
                    Box(Modifier.weight(1f)) {
                        FusionSkyPanel(
                            snapshot = snapshot,
                            permissionGranted = locationPermission.granted,
                            compact = true,
                        )
                    }
                }
                Spacer(Modifier.height(Space.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Box(Modifier.weight(1f)) {
                        FusionGnssMapPanel(
                            snapshot = snapshot,
                            permissionGranted = locationPermission.granted,
                            onRequestPermission = { locationPermission.request() },
                            compact = true,
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        FusionEnvironmentPanel(snapshot = snapshot, compact = true)
                    }
                }
                Spacer(Modifier.height(Space.m))
                FusionCountersPanel(snapshot = snapshot, recordingStatus = recordingStatus)
            } else {
                FusionCameraPanel(
                    snapshot = snapshot,
                    permissionGranted = cameraPermission.granted,
                    previewError = cameraPreviewError,
                    onRequestPermission = { cameraPermission.request() },
                    onSurfaceChanged = { holder, width, height ->
                        surfaceHolder = holder
                        surfaceWidth = width
                        surfaceHeight = height
                    },
                )
                Spacer(Modifier.height(Space.m))
                FusionAttitudePanel(snapshot = snapshot)
                Spacer(Modifier.height(Space.m))
                FusionGnssMapPanel(
                    snapshot = snapshot,
                    permissionGranted = locationPermission.granted,
                    onRequestPermission = { locationPermission.request() },
                )
                Spacer(Modifier.height(Space.m))
                FusionSkyPanel(snapshot = snapshot, permissionGranted = locationPermission.granted)
                Spacer(Modifier.height(Space.m))
                FusionEnvironmentPanel(snapshot = snapshot)
                Spacer(Modifier.height(Space.m))
                FusionCountersPanel(snapshot = snapshot, recordingStatus = recordingStatus)
            }
        }

        Spacer(Modifier.height(Space.section))
        CollapsibleCard(
            title = "刷新、降级与诚实边界",
            subtitle = "单 ticker · 实测刷新率 · 逐面板降级 · 无网络",
            icon = LabIcon.Layers,
        ) {
            Text(
                "唯一刷新节拍 = ${FusionController.TICK_INTERVAL_MS} ms（约 ${(1000.0 / FusionController.TICK_INTERVAL_MS).toInt()} Hz）；" +
                    "顶部「实测刷新」为滑动窗口计数的真实值，设备卡顿时会下降。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "相机预览只调用 CameraController 的 TEMPLATE_PREVIEW 会话；本页不采集图像、不写文件。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "IMU 3D 为系统 rotation_vector 参考姿态与纯陀螺积分姿态的对比；积分漂移是实测夹角，不伪造。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "GNSS 本地地图调用冻结签名 EnuMapView，坐标为本机 ENU 米制；无底图时仅网格，无网络请求。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "权限 / provider / 传感器缺失时逐面板降级并给出中文原因；所有数据来自运行时探测。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                "无真机、无模拟器环境：编译通过不等于功能验证，运行时行为待真机验证。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(Space.xxxl))
    }
}

// ---------------------------------------------------------------------------------------------
// Hero
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionHero(
    snapshot: FusionController.FusionSnapshot?,
    recordingStatus: RecordingStatus,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val running = snapshot?.running == true
    val tone = when {
        snapshot?.notes?.isNotEmpty() == true && !running -> LabTone.Warn
        running -> LabTone.Ok
        else -> LabTone.Neutral
    }
    val elapsedSeconds = if (running && (snapshot?.startedAtNanos ?: 0L) > 0L) {
        (SystemClock.elapsedRealtimeNanos() - (snapshot?.startedAtNanos ?: 0L)) / 1_000_000_000.0
    } else {
        0.0
    }
    val tickHz = snapshot?.tickHz?.takeIf { it > 0.0 }

    HeroPanel(
        eyebrow = "FUSION VIEW",
        status = {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                TagChip(
                    text = if (running) "融合采集运行中" else "待命",
                    tone = if (running) LabTone.Ok else LabTone.Neutral,
                )
                if (recordingStatus.state == RecordingState.RECORDING) {
                    TagChip(
                        text = "REC " + Fmt.duration(recordingStatus.elapsedSeconds),
                        tone = LabTone.Bad,
                    )
                }
            }
        },
        title = if (running) "多传感器同帧观测" else "相机 · IMU · GNSS · 环境",
        subtitle = if (running) {
            "单一 ${FusionController.TICK_INTERVAL_MS} ms ticker · 所有面板同帧快照"
        } else {
            "启动后同步刷新 · 缺失能力逐面板降级"
        },
        content = {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "实测刷新率",
                    value = tickHz?.let { Fmt.number(it, 2) } ?: "--",
                    unit = "Hz",
                    tone = LabTone.Accent,
                    hint = "滑动窗口实测",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "运行时长",
                    value = Fmt.number(elapsedSeconds, 1),
                    unit = "s",
                    hint = "启动以来",
                    modifier = Modifier.weight(1f),
                )
            }
        },
        actions = {
            PillAction(
                text = if (running) "停止融合采集" else "启动融合采集",
                onClick = if (running) onStop else onStart,
                primary = !running,
                icon = if (running) LabIcon.Stop else LabIcon.Play,
            )
        },
    )
}

// ---------------------------------------------------------------------------------------------
// 通用面板容器（一卡一主题：标题 + 可选状态标签 + 内容）
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionPanel(
    title: String,
    modifier: Modifier = Modifier,
    tag: Pair<String, LabTone>? = null,
    detail: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GlassPanel(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (tag != null) {
                TagChip(text = tag.first, tone = tag.second)
            }
        }
        Spacer(Modifier.height(Space.m))
        content()
        if (detail != null) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "面板说明与降级边界",
                detail = detail,
                detailTitle = title,
                tone = LabTone.Info,
            )
        }
    }
}

/** 面板内的占位提示行（等待数据 / 等待首帧），不使用模拟值。 */
@Composable
private fun PanelPlaceholder(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// ---------------------------------------------------------------------------------------------
// 相机预览
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionCameraPanel(
    snapshot: FusionController.FusionSnapshot?,
    permissionGranted: Boolean,
    previewError: String?,
    onRequestPermission: () -> Unit,
    onSurfaceChanged: (SurfaceHolder?, Int, Int) -> Unit,
) {
    val snap = snapshot
    val camera = snap?.camera
    val previewWidth = camera?.previewWidth ?: 0
    val previewHeight = camera?.previewHeight ?: 0
    val mergedError = previewError ?: snap?.cameraError ?: camera?.errorMessage

    FusionPanel(
        title = "相机预览",
        tag = if (!permissionGranted) {
            "缺权限" to LabTone.Warn
        } else if (snap?.running == true) {
            "运行中" to LabTone.Ok
        } else {
            "待命" to LabTone.Neutral
        },
        detail = PANEL_CAMERA_DETAIL + (
            snap?.let {
                "\n\n当前相机：${it.cameraIds.firstOrNull() ?: "unknown"} / 共 ${it.cameraIds.size} 个；" +
                    "仅预览会话，不写图像文件（采集计数见「采集计数」面板）。"
            } ?: ""
            ),
    ) {
        if (!permissionGranted) {
            InfoLine(
                text = "缺少 CAMERA 权限：本面板降级",
                detail = "相机预览面板降级，IMU / GNSS / 环境面板不受影响。授予权限后可重试。",
                tone = LabTone.Warn,
            )
            Spacer(Modifier.height(Space.s))
            PillAction(
                text = "授予相机权限",
                onClick = onRequestPermission,
                primary = false,
                icon = LabIcon.Shield,
            )
            return@FusionPanel
        }
        if (snap == null) {
            PanelPlaceholder("等待首个融合快照…")
            return@FusionPanel
        }
        if (snap.cameraIds.isEmpty()) {
            InfoLine(
                text = "本机未枚举到相机",
                detail = "相机预览面板降级（不伪造预览）；其余面板不受影响。",
                tone = LabTone.Warn,
            )
            return@FusionPanel
        }
        if (snap.running) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(PREVIEW_ASPECT.toFloat())
                    .clip(RoundedCornerShape(Radius.s))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                FusionPreviewSurface(
                    modifier = Modifier.fillMaxSize(),
                    onSurfaceChanged = onSurfaceChanged,
                )
            }
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(PREVIEW_ASPECT.toFloat())
                    .clip(RoundedCornerShape(Radius.s))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "相机预览未启动：点击上方「启动融合采集」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "预览分辨率",
                value = if (previewWidth > 0 && previewHeight > 0) "${previewWidth}×${previewHeight}" else "--",
                hint = "PRIVATE(SurfaceView)",
                emphasized = true,
                modifier = Modifier.weight(1.2f),
            )
            MetricTile(
                label = "预览帧率",
                value = camera?.fps?.let { Fmt.number(it, 1) } ?: "--",
                unit = "fps",
                hint = "相机实测",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "相机帧",
                value = (camera?.framesDelivered ?: 0L).toString(),
                hint = "回调计数",
                modifier = Modifier.weight(1f),
            )
        }
        mergedError?.let {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "相机管线错误",
                detail = it,
                tone = LabTone.Bad,
            )
        }
        snap.cameraWarning?.let {
            Spacer(Modifier.height(Space.xs))
            InfoLine(
                text = "相机管线提示",
                detail = it,
                tone = LabTone.Warn,
            )
        }
    }
}

@Composable
private fun FusionPreviewSurface(
    modifier: Modifier,
    onSurfaceChanged: (SurfaceHolder?, Int, Int) -> Unit,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).also { view ->
                view.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        onSurfaceChanged(holder, view.width, view.height)
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        onSurfaceChanged(holder, width, height)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        onSurfaceChanged(null, 0, 0)
                    }
                })
            }
        },
    )
}

// ---------------------------------------------------------------------------------------------
// IMU 3D 姿态
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionAttitudePanel(
    snapshot: FusionController.FusionSnapshot?,
    compact: Boolean = false,
) {
    val imu = snapshot?.imu
    val attitude = snapshot?.attitude ?: AttitudeIntegrator.idleState()
    val reference = imu?.attitude?.quaternion
    val driftText = when {
        !attitude.seeded -> "积分未投用：等待参考姿态与陀螺样本…"
        attitude.separationDeg == null -> "已积分 ${attitude.integratedSamples} 样本 · 暂无参考姿态"
        else -> {
            val rate = attitude.driftRateDegPerMinute
            val rateText = if (rate != null) "${Fmt.number(rate, 2)}°/min" else "累计不足 1 s"
            "积分漂移 ${Fmt.number(attitude.separationDeg ?: 0.0, 2)}° · $rateText"
        }
    }
    val sourceText = "陀螺 ${snapshot?.gyroChannel ?: "不可用"} · 参考 ${imu?.attitude?.sourceChannel ?: "不可用"}"

    FusionPanel(
        title = "IMU 3D 姿态",
        tag = when {
            imu == null -> "等待快照" to LabTone.Neutral
            imu.channels.none { it.available } -> "降级" to LabTone.Warn
            snapshot?.gyroChannel == null -> "仅参考" to LabTone.Warn
            else -> "参考 + 积分" to LabTone.Ok
        },
        detail = PANEL_ATTITUDE_DETAIL + "\n\n机体系 +X 朝手机底边，+Y 朝右边，+Z 朝屏幕外。积分从采集开始后的首个有效姿态起算。",
    ) {
        if (imu == null) {
            PanelPlaceholder("等待 IMU 快照…")
            return@FusionPanel
        }
        if (imu.channels.none { it.available }) {
            InfoLine(
                text = "本机没有可用 IMU 传感器",
                detail = "IMU 3D 面板降级（不提供模拟姿态）；其余面板不受影响。",
                tone = LabTone.Warn,
            )
            return@FusionPanel
        }
        Attitude3DView(
            integral = if (attitude.seeded) attitude.integral else null,
            reference = reference,
            driftText = driftText,
            sourceText = sourceText,
            height = if (compact) 200.dp else 250.dp,
        )
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "参考-积分夹角",
                value = attitude.separationDeg?.let { Fmt.number(it, 2) } ?: "--",
                unit = "°",
                hint = "实测",
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "漂移速率",
                value = attitude.driftRateDegPerMinute?.let { Fmt.number(it, 2) } ?: "--",
                unit = "°/min",
                hint = "夹角/累计时间",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "积分样本",
                value = attitude.integratedSamples.toString(),
                hint = "跳过 ${attitude.skippedIntervals}",
                modifier = Modifier.weight(1f),
            )
        }
        if (snapshot.gyroChannel == null) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "未枚举到陀螺仪",
                detail = "3D 视图仅显示系统参考姿态，无法做陀螺积分（不提供模拟积分）。",
                tone = LabTone.Warn,
            )
        }
        if (snapshot.gyroDropped > 0L) {
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "UI 轮询丢弃 ${snapshot.gyroDropped} 个陀螺样本",
                detail = "积分数据源因 UI 轮询过慢丢弃样本：对应时段存在缺口（如实计数，不插值补齐）。",
                tone = LabTone.Warn,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// GNSS 本地地图
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionGnssMapPanel(
    snapshot: FusionController.FusionSnapshot?,
    permissionGranted: Boolean,
    onRequestPermission: () -> Unit,
    compact: Boolean = false,
) {
    val snap = snapshot
    val gnss = snap?.gnss
    FusionPanel(
        title = "GNSS 本地地图",
        tag = when {
            !permissionGranted -> "缺权限" to LabTone.Warn
            gnss == null -> "等待快照" to LabTone.Neutral
            !gnss.providerPresent -> "无 Provider" to LabTone.Bad
            else -> "本地 ENU" to LabTone.Ok
        },
        detail = PANEL_MAP_DETAIL,
    ) {
        if (!permissionGranted) {
            InfoLine(
                text = "缺少精确定位权限：本面板降级",
                detail = "缺少 ACCESS_FINE_LOCATION（精确定位）权限：GNSS 本地地图面板降级；卫星面板同样降级。",
                tone = LabTone.Warn,
            )
            Spacer(Modifier.height(Space.s))
            PillAction(
                text = "授予精确定位权限",
                onClick = onRequestPermission,
                primary = false,
                icon = LabIcon.Shield,
            )
            return@FusionPanel
        }
        if (snap == null || gnss == null) {
            PanelPlaceholder("等待 GNSS 快照…")
            return@FusionPanel
        }
        if (!gnss.providerPresent) {
            InfoLine(
                text = "本机没有 GPS Provider",
                detail = "GNSS 本地地图与卫星面板降级（不伪造定位）。",
                tone = LabTone.Warn,
            )
            return@FusionPanel
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (compact) 190.dp else 240.dp)
                .clip(RoundedCornerShape(Radius.s)),
        ) {
            EnuMapView(
                track = snap.gnssTrack,
                current = snap.gnssCurrent,
                accuracyRadiusM = snap.gnssAccuracyM,
                origin = snap.gnssOrigin,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "轨迹点",
                value = snap.gnssTrack.size.toString(),
                hint = "本地 ENU",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "水平精度",
                value = snap.gnssAccuracyM?.let { Fmt.number(it, 1) } ?: "--",
                unit = "m",
                hint = "系统上报",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "定位次数",
                value = gnss.locationCount.toString(),
                hint = "本次订阅",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        val location = gnss.lastLocation
        InfoLine(
            text = if (location == null) "尚未获得定位" else "已获得定位 · ${gnss.statusTextZh}",
            detail = buildString {
                append("GNSS 状态：${gnss.statusTextZh}")
                if (location != null) {
                    append("\n当前经纬度：${Fmt.number(location.latitudeDeg, 6)} / ${Fmt.number(location.longitudeDeg, 6)}")
                    append("\n数据龄期：")
                    append(gnss.fixAgeSeconds?.let { Fmt.number(it, 1) + " s 前" } ?: "未知")
                } else {
                    append("\n尚未获得定位：室内无星属正常，请到室外复测（不伪造坐标）。")
                }
            },
            detailTitle = "GNSS 定位详情",
            tone = if (location == null) LabTone.Neutral else LabTone.Info,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 卫星 / 精度
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionSkyPanel(
    snapshot: FusionController.FusionSnapshot?,
    permissionGranted: Boolean,
    compact: Boolean = false,
) {
    val gnss = snapshot?.gnss
    val sky = gnss?.sky
    FusionPanel(
        title = "卫星 / 精度",
        tag = when {
            !permissionGranted -> "缺权限" to LabTone.Warn
            sky == null -> "等待星空" to LabTone.Neutral
            sky.satellites.isEmpty() -> "暂无卫星" to LabTone.Warn
            else -> "${sky.usedInFixCount}/${sky.satelliteCount} 参与解算" to LabTone.Ok
        },
        detail = PANEL_SKY_DETAIL,
    ) {
        if (!permissionGranted) {
            InfoLine(
                text = "缺少精确定位权限：本面板降级",
                detail = "缺少精确定位权限时没有卫星状态回调：卫星 / 精度面板降级（不生成模拟卫星）。",
                tone = LabTone.Warn,
            )
            return@FusionPanel
        }
        if (snapshot == null || gnss == null) {
            PanelPlaceholder("等待 GNSS 快照…")
            return@FusionPanel
        }
        if (sky != null && sky.satellites.isNotEmpty()) {
            GnssSkyPlot(
                satellites = sky.satellites,
                modifier = Modifier.fillMaxWidth(),
                height = if (compact) 190.dp else 220.dp,
            )
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "可见卫星",
                    value = sky.satelliteCount.toString(),
                    hint = "GnssStatus",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "参与解算",
                    value = sky.usedInFixCount.toString(),
                    hint = "usedInFix",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "最大 C/N0",
                    value = sky.maxCn0DbHz?.let { Fmt.number(it, 1) } ?: "--",
                    unit = "dBHz",
                    hint = "信号强度",
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            InfoLine(
                text = "暂无卫星状态",
                detail = "等待 GnssStatus 回调：室内无星属正常，请到室外复测；本面板不生成模拟卫星。",
                tone = LabTone.Warn,
            )
        }
        Spacer(Modifier.height(Space.s))
        val accuracy = gnss.lastLocation
            ?.takeIf { it.hasHorizontalAccuracy }
            ?.let { Fmt.number(it.horizontalAccuracyM, 1) }
            ?: "未知"
        InfoLine(
            text = "定位状态：${gnss.statusTextZh}",
            detail = "水平精度 / 龄期：$accuracy m / " +
                (gnss.fixAgeSeconds?.let { Fmt.number(it, 1) + " s" } ?: "未知") +
                (if (gnss.startWarnings.isEmpty()) "" else "\n\n注册提示：\n" + gnss.startWarnings.joinToString("\n")),
            detailTitle = "卫星与定位精度",
            tone = LabTone.Info,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 环境光 / 接近
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionEnvironmentPanel(
    snapshot: FusionController.FusionSnapshot?,
    compact: Boolean = false,
) {
    val env = snapshot?.env
    val available = env?.channels?.filter { it.available }.orEmpty()
    FusionPanel(
        title = "环境读数",
        tag = when {
            env == null -> "等待快照" to LabTone.Neutral
            available.isEmpty() -> "降级" to LabTone.Warn
            else -> "${available.size} 通道" to LabTone.Ok
        },
        detail = PANEL_ENV_DETAIL,
    ) {
        if (env == null) {
            PanelPlaceholder("等待环境传感器快照…")
            return@FusionPanel
        }
        if (available.isEmpty()) {
            InfoLine(
                text = "本机没有可用环境传感器",
                detail = "环境光/接近面板降级（缺失通道不使用替代数据）。",
                tone = LabTone.Warn,
            )
            return@FusionPanel
        }
        val shown = available.take(4)
        shown.chunked(2).forEachIndexed { rowIndex, pair ->
            if (rowIndex > 0) Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                pair.forEach { channel ->
                    val hasSample = channel.sampleCount > 0L && channel.lastValue.isFinite()
                    MetricTile(
                        label = channel.labelZh,
                        value = if (hasSample) Fmt.number(channel.lastValue, 2) else "--",
                        unit = if (hasSample) channel.unit else "",
                        hint = if (channel.isOnChange) "on-change 事件型" else "连续型",
                        tone = if (hasSample) LabTone.Ok else LabTone.Neutral,
                        emphasized = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        if (compact) {
            Spacer(Modifier.height(Space.s))
            Text(
                "读数来自运行时枚举；on-change 通道为事件驱动。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "逐通道单位 / 事件率 / 备注",
            detail = buildString {
                shown.forEach { channel ->
                    append("${channel.labelZh}：")
                    append(if (channel.isOnChange) "on-change 事件型，事件率 ${Fmt.hz(channel.observedRateHz)}，不是采样率" else "连续型，实测 ${Fmt.hz(channel.observedRateHz)}")
                    append("，单位 ${channel.unit}")
                    append("\n")
                }
                if (env.notes.isNotEmpty()) {
                    append("\n备注：\n")
                    append(env.notes.joinToString("\n"))
                }
            },
            detailTitle = "环境通道说明",
            tone = LabTone.Info,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 采集计数
// ---------------------------------------------------------------------------------------------

@Composable
private fun FusionCountersPanel(
    snapshot: FusionController.FusionSnapshot?,
    recordingStatus: RecordingStatus,
) {
    val recordingActive = recordingStatus.state == RecordingState.RECORDING ||
        recordingStatus.state == RecordingState.PREPARING
    val imuSamples = snapshot?.imu?.channels?.sumOf { it.sampleCount } ?: 0L
    val envSamples = snapshot?.env?.channels?.sumOf { it.sampleCount } ?: 0L

    FusionPanel(
        title = "采集计数",
        tag = recordingStatus.state.labelZh to when (recordingStatus.state) {
            RecordingState.RECORDING -> LabTone.Bad
            RecordingState.PREPARING -> LabTone.Warn
            RecordingState.ERROR -> LabTone.Bad
            RecordingState.COMPLETED -> LabTone.Ok
            else -> LabTone.Neutral
        },
        detail = "录制计数由 RecordingEngine 维护；实时计数来自本页会话，仅用于观察传感器是否出数。" +
            "\n\n融合视图本身不写文件：本页只做预览与实时观测。",
    ) {
        if (recordingActive) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "写入",
                    value = recordingStatus.totalWritten.toString(),
                    hint = "录制引擎",
                    emphasized = true,
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "提供",
                    value = recordingStatus.totalOffered.toString(),
                    hint = "录制引擎",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricTile(
                    label = "丢弃",
                    value = recordingStatus.totalDropped.toString(),
                    tone = if (recordingStatus.totalDropped > 0L) LabTone.Warn else LabTone.Ok,
                    hint = "队列丢弃",
                    emphasized = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.weight(1f))
            }
            Spacer(Modifier.height(Space.s))
        }
        // 2 列网格：360dp 手机上 3 列会把「10.98 Hz」这类实时值截断成「10.…」。
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "IMU 样本",
                value = imuSamples.toString(),
                hint = "本次订阅",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "GNSS 定位",
                value = (snapshot?.gnss?.locationCount ?: 0L).toString(),
                hint = "fix 次数",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "卫星事件",
                value = (snapshot?.gnss?.satelliteStatusUpdateCount ?: 0L).toString(),
                hint = "状态回调",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "相机帧",
                value = (snapshot?.camera?.framesDelivered ?: 0L).toString(),
                hint = "预览回调",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricTile(
                label = "环境样本",
                value = envSamples.toString(),
                hint = "本次订阅",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "刷新率",
                value = snapshot?.tickHz?.let { Fmt.number(it, 2) } ?: "--",
                unit = "Hz",
                hint = "tick ${snapshot?.tickCount ?: 0L}",
                tone = LabTone.Accent,
                emphasized = true,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = if (recordingActive) "录制引擎运行中 · 会话详情" else "未在记录：${recordingStatus.state.labelZh}",
            detail = if (recordingActive) {
                buildString {
                    append("会话 ID：${recordingStatus.sessionId ?: "—"}")
                    append("\n写入队列：${recordingStatus.queueDepth} / ${recordingStatus.queueCapacity}")
                    append("\n已写字节 / 速率：${Fmt.bytes(recordingStatus.bytesWritten)} · ${Fmt.number(recordingStatus.writeRateBytesPerSec / 1024.0, 1)} KB/s")
                    append("\n会话时长：${Fmt.duration(recordingStatus.elapsedSeconds)}")
                    if (recordingStatus.counters.isNotEmpty()) {
                        append("\n\n逐通道计数（写 / 供 / 丢）：")
                        recordingStatus.counters.take(12).forEach { counter ->
                            append("\n· ${counter.channelKey}：${counter.written} / ${counter.offered} / ${counter.droppedTotal}")
                        }
                        if (recordingStatus.counters.size > 12) {
                            append("\n… 其余 ${recordingStatus.counters.size - 12} 个通道计数已折叠")
                        }
                    }
                }
            } else {
                "录制引擎处于「${recordingStatus.state.labelZh}」：融合视图本身不写文件；到「采集」页开始记录后，" +
                    "这里的写入 / 提供 / 丢弃计数才会增长。"
            },
            detailTitle = "录制引擎计数",
            tone = if (recordingStatus.totalDropped > 0L) LabTone.Warn else LabTone.Info,
        )
    }
}
