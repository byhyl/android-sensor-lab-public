package com.sensorlab.android.ui.trajectory

import android.Manifest
import com.sensorlab.android.sensor.imu.AttitudeProjection
import com.sensorlab.android.sensor.imu.Vec3
import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.snapshotFlow
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.core.model.RecordingConfig
import com.sensorlab.android.core.model.RecordingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as Panel
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sensorlab.android.sensor.camera.CameraCatalog
import com.sensorlab.android.sensor.camera.CameraController
import com.sensorlab.android.sensor.trajectory.PedestrianTrack
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.gnss.EnuMapView
import kotlinx.coroutines.delay
import kotlin.math.ceil

@Composable
internal fun VisualNavigationScreen(
    snapshot: PedestrianTrack.Snapshot?,
    running: Boolean,
    cameraForward: Boolean,
    notice: String?,
    canToggleTrack: Boolean,
    onToggleTrack: () -> Unit,
    onClose: () -> Unit,
) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        var showMap by remember { mutableStateOf(false) }
        var features by remember { mutableStateOf(true) }
        var showStats by remember { mutableStateOf(false) }
        var record by remember { mutableStateOf(false) }
        var ready by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        var guide by remember { mutableStateOf(Guidance()) }
        var model by remember { mutableStateOf(WalkMap()) }
        var panel by remember { mutableStateOf(false) }
        var goal by remember { mutableStateOf(0) }
        var back by remember { mutableStateOf(false) }
        val app = LocalContext.current.applicationContext as SensorLabApplication
        val status by app.recordingEngine.status.collectAsState()
        val saving = status.state == RecordingState.STOPPING
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (panel) ScenePanel(model,{panel=false},{
                model=it; back=false; panel=false; showStats=false
            },{ goal=it; back=true; panel=false; showStats=false })
            NavigationCamera(features, model, goal, back, record, { ready = it }, { guide = it }) {
                message = it
                record = false
            }
            Column(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(0f to Color(0xB8000000), 0.26f to Color.Transparent,
                        0.62f to Color.Transparent, 1f to Color(0xE6000000)),
                ).safeDrawingPadding().padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(onClick = onClose) { Text("返回") }
                    Text(
                        when {
                            saving -> "正在保存"
                            record && status.state == RecordingState.RECORDING -> "● REC  ${status.elapsedSeconds.toInt()} s"
                            record -> "正在启动"
                            else -> "实景探索"
                        },
                        color = if (record) Color(0xFFFF827C) else Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Button(onClick = { showStats = !showStats; showMap = false }) { Text("图层") }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (showStats) {
                        Panel(shape = MaterialTheme.shapes.large, color = Color(0xDB13202D)) {
                            Column(Modifier.padding(12.dp)) {
                                Button(onClick={ panel=true }) { Text("三维地图 · 保存 / 加载 / 导航") }
                                Text(guide.diagnostics, color = Color.White, style = MaterialTheme.typography.bodySmall)
                                Text("稀疏点云 ${guide.size} · 已写入 ${status.totalWritten} 条", color = Color.White)
                                androidx.compose.material3.FilterChip(
                                    selected = features,
                                    onClick = { features = !features },
                                    label = { Text("角点与三维点云", color = Color.White) },
                                )
                                Text("平地实验 · 镜头离地约 1.4 m · 障碍提示不可用于避险", color = Color.White,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (showMap) {
                        val points = snapshot?.continuous.orEmpty()
                        Panel(shape = MaterialTheme.shapes.large) {
                            if (points.isEmpty()) {
                                Text("开始轨迹采集后显示路线", modifier = Modifier.padding(16.dp))
                            } else {
                                EnuMapView(
                                    track = points,
                                    current = points.lastOrNull(),
                                    accuracyRadiusM = null,
                                    origin = snapshot?.origin,
                                    modifier = Modifier.fillMaxWidth().height(if (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 500) 92.dp else 190.dp),
                                    localHeadingAxes = snapshot?.origin == null,
                                )
                            }
                        }
                    }
                    if (message.isNotBlank()) Text(message, color = Color.White)
                    if (guide.warning) Text("前方疑似障碍 · 约 %.1f m · 请自行确认".format(guide.depth), color = Color.Yellow)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(guide.label, Modifier.weight(1f), color = Color.White)
                        if (guide.canReturn || back) Button(onClick = { goal = 0; back = !back }) {
                            Text(if (back) "结束引导" else "原路返回")
                        }
                    }
                    Text(
                        if (running) snapshot?.phase ?: "正在启动轨迹" else "轨迹未开始",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        notice ?: when {
                            !running -> "步行推算 · 请让后置镜头朝行进方向"
                            cameraForward -> "后置镜头朝前 · 有效步数 ${snapshot?.steps ?: 0}"
                            else -> "本次按底边推算 · 请平拿手机或重开轨迹"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Button(onClick = { showMap = !showMap; showStats = false }) {
                            Text(if (showMap) "收起" else "地图")
                        }
                        Button(
                            enabled = record || (ready && !saving && !app.recordingEngine.isRecording()),
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFD73745), contentColor = Color.White),
                            onClick = {
                                message = ""
                                record = !record
                            },
                        ) { Text(if (record) "停止" else "录像") }
                        Button(onClick = onToggleTrack, enabled = canToggleTrack) {
                            Text(if (running) "停轨迹" else "轨迹")
                        }
                    }
                }
            }
        }
    }
}

private data class NavigationLens(val id: String, val size: Size, val orientation: Int, val focal: Double, val realtime: Boolean, val intrinsic: Intrinsics?)

@Composable
private fun NavigationCamera(
    features: Boolean,
    model: WalkMap,
    goal: Int,
    back: Boolean,
    record: Boolean,
    onReady: (Boolean) -> Unit,
    onGuide: (Guidance) -> Unit,
    onFinished: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val permission = rememberPermissionRequester(Manifest.permission.CAMERA)
    val controller = remember(context) { CameraController(context) }
    var active by remember(lifecycle) {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            active = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val lens = remember(context, permission.granted) {
        if (!permission.granted) null else {
            CameraCatalog.cameraIds(context).firstOrNull { CameraCatalog.isBackFacing(context, it) }?.let { id ->
                val size = CameraCatalog.nearestPreviewSize(context, id, 1280, 720)
                val info = CameraCatalog.characteristics(context, id) ?: return@let null
                val orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION)
                val mm = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val sensor = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val focal = if (mm != null && sensor != null && sensor.width > 0 && sensor.height > 0 && size != null)
                    mm * maxOf(288.0 / sensor.width, 288.0 * size.height / size.width / sensor.height)
                else 220.0
                val realtime = info.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                if (size != null && orientation != null) {
                    val rect = info.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
                    val k = calibration(info.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION),
                        rect?.width() ?: 0, rect?.height() ?: 0, orientation, 288*size.height/size.width)
                    NavigationLens(id, size, orientation, focal, realtime, k)
                } else null
            }
        }
    }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var cameraStatus by remember { mutableStateOf("正在打开后置相机") }
    val engine = (context.applicationContext as SensorLabApplication).recordingEngine
    var viewport by remember { mutableStateOf<CameraViewport?>(null) }
    val sessionStatus by engine.status.collectAsState()
    LaunchedEffect(sessionStatus.state, sessionStatus.errorMessage) {
        if (record && sessionStatus.errorMessage != null) {
            onFinished(sessionStatus.errorMessage ?: "录制中断")
        }
    }
    val wantsRecording by androidx.compose.runtime.rememberUpdatedState(record)
    LaunchedEffect(active) {
        if (!active && record) onFinished("已离开前台，录像结束")
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (lens != null && active) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                update = { it.visiblePoints = features; it.returnHome = back; it.destination = goal },
                factory = {
                    CameraViewport(it, lens, onTexture = { texture = it }, onDestroyed = {
                        controller.close()
                        texture = null
                    }).also { viewport = it }
                },
            )
            LaunchedEffect(viewport, texture, model) {
                val view = viewport ?: return@LaunchedEffect
                view.clearFeatures()
                onGuide(Guidance())
                if (texture != null) view.trackFeatures(model,onGuide)
            }
            LaunchedEffect(texture, controller, lens) {
                val buffer = texture ?: return@LaunchedEffect
                buffer.setDefaultBufferSize(lens.size.width, lens.size.height)
                val surface = Surface(buffer)
                var session: String? = null
                suspend fun finish() {
                    val id = session ?: return
                    val outcome = withContext(NonCancellable + Dispatchers.IO) { engine.stop(id) }
                    session = null
                    onFinished(when {
                        !outcome.stopped -> outcome.message ?: "会话已结束"
                        outcome.summary?.completedCleanly == true -> "已保存到空间"
                        else -> "会话不完整，请在空间检查"
                    })
                }
                try {
                    snapshotFlow { wantsRecording }.collect { capture ->
                        onReady(false)
                        if (capture) {
                            controller.close()
                            cameraStatus = "正在启动视频与 IMU"
                            val config = RecordingConfig(
                                label = "实景探索",
                                imuChannels = listOf("accel", "gyro"),
                                enableCamera = true,
                                cameraId = lens.id,
                                cameraFormat = RecordingConfig.CAMERA_VIDEO_FORMAT,
                            )
                            val result = withContext(NonCancellable + Dispatchers.IO) {
                                engine.start(config, videoPreview = surface)
                            }
                            if (result.started) session = result.sessionId
                            if (!result.videoStarted || !result.activeChannels.containsAll(config.imuChannels)) {
                                finish()
                                onFinished(result.message ?: result.warnings.firstOrNull() ?: "视频或 IMU 启动失败")
                            } else {
                                cameraStatus = ""
                            }
                        } else {
                            finish()
                            cameraStatus = controller.openForPreview(lens.id, surface, lens.size.width, lens.size.height)
                                ?: "正在打开后置相机"
                            if (cameraStatus != "正在打开后置相机") return@collect
                            while (!wantsRecording) {
                                delay(150)
                                val state = controller.snapshot()
                                if (state.errorMessage != null) {
                                    onReady(false)
                                    cameraStatus = state.errorMessage
                                    break
                                }
                                if (state.framesDelivered > 0) {
                                    cameraStatus = ""
                                    onReady(true)
                                }
                            }
                        }
                    }
                } finally {
                    onReady(false)
                    controller.close()
                    try {
                        finish()
                    } finally {
                        surface.release()
                    }
                }
            }
        }
        when {
            !permission.granted -> Button(onClick = permission.request) { Text("授权相机") }
            lens == null -> Text("没有可用的后置相机", color = Color.White)
            active && cameraStatus.isNotEmpty() -> Text(cameraStatus, color = Color.White)
        }
    }
}

/** Displays the rear-camera buffer at its original aspect ratio, rotating and cropping at center. */
private class CameraViewport(
    context: Context,
    private val lens: NavigationLens,
    onTexture: (SurfaceTexture) -> Unit,
    onDestroyed: () -> Unit,
) : FrameLayout(context) {
    private val textureView = TextureView(context)
    private var points = emptyList<Corner>()
    var visiblePoints = true
    var returnHome = false
    var destination = 0
    private var guide = Guidance()
    private val shortSide = (288 * lens.size.height / lens.size.width).coerceAtLeast(16)
    private val sampleWidth = if (lens.orientation % 180 == 0) 288 else shortSide
    private val sampleHeight = if (lens.orientation % 180 == 0) shortSide else 288
    private val overlay = object : View(context) {
        val brush = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff48ffca.toInt()
            strokeWidth = resources.displayMetrics.density
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            val sx = width.toFloat() / sampleWidth
            val sy = height.toFloat() / sampleHeight
            brush.color = 0xff35cfff.toInt()
            val radius = resources.displayMetrics.density
            brush.strokeWidth = 5 * radius
            guide.route.zipWithNext { a, b ->
                canvas.drawLine(a.x.toFloat()*sx, a.y.toFloat()*sy, b.x.toFloat()*sx, b.y.toFloat()*sy, brush)
            }
            for (p in guide.route) canvas.drawCircle(p.x.toFloat()*sx, p.y.toFloat()*sy, 5*radius, brush)
            guide.route.zipWithNext { a,b ->
                val dx = (b.x-a.x).toFloat()*sx
                val dy = (b.y-a.y).toFloat()*sy
                val length = kotlin.math.hypot(dx,dy)
                if (length > 18*radius) {
                    val x = b.x.toFloat()*sx
                    val y = b.y.toFloat()*sy
                    for (sign in listOf(-1,1)) canvas.drawLine(x,y,x-(dx*12+sign*dy*7)*radius/length,
                        y-(dy*12-sign*dx*7)*radius/length,brush)
                }
            }
            brush.color = 0xffff5944.toInt()
            for (p in guide.hazards) canvas.drawCircle(p.x.toFloat()*sx,p.y.toFloat()*sy,5*radius,brush)
            if (!visiblePoints) return
            brush.color = 0xffffc44d.toInt()
            for (p in guide.cloud) canvas.drawCircle(p.x.toFloat()*sx, p.y.toFloat()*sy, 2*radius, brush)
            brush.color = 0xff48ffca.toInt()
            brush.strokeWidth = radius
            for (point in points) {
                val x = point.x * sx
                val y = point.y * sy
                canvas.drawLine(point.fromX * sx, point.fromY * sy, x, y, brush)
                canvas.drawCircle(x, y, brush.strokeWidth * 1.7f, brush)
            }
        }
    }

    fun clearFeatures() {
        points = emptyList()
        guide = Guidance()
        overlay.invalidate()
    }

    suspend fun trackFeatures(map: WalkMap, onGuide: (Guidance) -> Unit) {
        val bitmap = Bitmap.createBitmap(sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888)
        val tracker = PreviewTracker(sampleWidth, sampleHeight)
        val motion = MotionBuffer(context)
        map.restart()
        var prior: Optics? = null
        var lastNs = 0L
        var timestamp = 0L
        // The tracker keeps the previous frame by reference. Alternate two buffers.
        val buffers = Array(2) { IntArray(sampleWidth * sampleHeight) }
        var slot = 0
        var lastFresh = android.os.SystemClock.elapsedRealtime()
        var waiting = false
        val power = context.getSystemService(android.os.PowerManager::class.java)
        motion.start()
        try {
            while (true) {
                val warm = android.os.Build.VERSION.SDK_INT >= 29 &&
                    power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE
                delay(if (warm || power.isPowerSaveMode) 100L else 50L)
                val frameTime = textureView.surfaceTexture?.timestamp ?: 0L
                if (frameTime == 0L || timestamp == frameTime || !textureView.isAvailable) {
                    if (!waiting && android.os.SystemClock.elapsedRealtime()-lastFresh >= 300) {
                        waiting = true
                        clearFeatures()
                        onGuide(Guidance("等待画面"))
                    }
                    continue
                }
                try {
                    textureView.getBitmap(bitmap)
                } catch (_: IllegalStateException) {
                    clearFeatures()
                    continue
                }
                lastFresh = android.os.SystemClock.elapsedRealtime()
                waiting = false
                timestamp = frameTime
                val ns = if (lens.realtime) frameTime else android.os.SystemClock.elapsedRealtimeNanos()
                val k = lens.intrinsic
                val optics = motion.attitude(ns)?.let { q ->
                    Optics(sampleWidth, sampleHeight, k?.fx ?: lens.focal,
                        AttitudeProjection.rotate(q,Vec3.EAST), AttitudeProjection.rotate(q,Vec3.NORTH),
                        k?.fy ?: lens.focal, k?.cx ?: sampleWidth*.5, k?.cy ?: sampleHeight*.5)
                }
                val step = if (lens.realtime && lastNs > 0L) motion.step(lastNs,ns) else null
                val fps = if (lastNs > 0L && ns > lastNs) 1e9/(ns-lastNs) else 0.0
                lastNs = ns
                val back = returnHome
                val goal = destination
                val result = withContext(Dispatchers.Default) {
                    val pixels = buffers[slot]
                    slot = 1-slot
                    bitmap.getPixels(pixels, 0, sampleWidth, 0, 0, sampleWidth, sampleHeight)
                    for (i in pixels.indices) {
                        val rgb = pixels[i]
                        pixels[i] = (77 * (rgb shr 16 and 255) + 150 * (rgb shr 8 and 255) +
                            29 * (rgb and 255)) shr 8
                    }
                    val old = prior
                    val corners = tracker.update(pixels) {
                        if (old != null && optics != null) optics.predict(old, it) else it
                    }
                    corners to map.frame(ns, optics, corners, pixels, back, step, goal)
                }
                prior = optics
                points = result.first
                val timing = if (lens.realtime && optics != null) "姿态差 ${motion.skew(ns)/1000000} ms"
                    else "时间未同步"
                val imu = if (step != null) "预积分" else motion.status
                val camera = (if (k == null) "估算内参" else "出厂内参") + if (warm) " · 温控降频" else ""
                guide = result.second.copy(diagnostics = result.second.diagnostics +
                    "\n%.1f Hz · %d 匹配 · %s\n%s · %s".format(fps,points.count { it.matched },timing,imu,camera))
                overlay.invalidate()
                onGuide(guide)
            }
        } finally {
            motion.stop()
            bitmap.recycle()
            clearFeatures()
        }
    }
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (display?.displayId == displayId) requestLayout()
        }
    }

    init {
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(overlay)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) =
                onTexture(surface)

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                onDestroyed()
                return true
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        displayManager?.registerDisplayListener(displayListener, handler)
    }

    override fun onDetachedFromWindow() {
        displayManager?.unregisterDisplayListener(displayListener)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        val displayDegrees = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        // Camera2 supplies the sensor orientation in the SurfaceTexture transform.
        // The view only compensates for display rotation and sizes that oriented image.
        textureView.rotation = -displayDegrees.toFloat()
        val sensorSwapsAxes = lens.orientation % 180 != 0
        val imageWidth = if (sensorSwapsAxes) lens.size.height else lens.size.width
        val imageHeight = if (sensorSwapsAxes) lens.size.width else lens.size.height
        val displaySwapsAxes = displayDegrees % 180 != 0
        val targetWidth = if (displaySwapsAxes) height else width
        val targetHeight = if (displaySwapsAxes) width else height
        val scale = maxOf(targetWidth.toDouble() / imageWidth, targetHeight.toDouble() / imageHeight)
        for (layer in listOf(textureView, overlay)) layer.measure(
            MeasureSpec.makeMeasureSpec(ceil(imageWidth * scale).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(ceil(imageHeight * scale).toInt(), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val x = (width - textureView.measuredWidth) / 2
        val y = (height - textureView.measuredHeight) / 2
        textureView.layout(x, y, x + textureView.measuredWidth, y + textureView.measuredHeight)
        overlay.rotation = textureView.rotation
        overlay.layout(x, y, x + textureView.measuredWidth, y + textureView.measuredHeight)
    }
}
