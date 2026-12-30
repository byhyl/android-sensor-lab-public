package com.sensorlab.android.ui.trajectory

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sensorlab.android.BuildConfig
import com.sensorlab.android.account.AccountManager
import com.sensorlab.android.sensor.imu.AttitudeProjection
import com.sensorlab.android.sensor.trajectory.PedestrianTrack
import com.sensorlab.android.ui.LabDest
import com.sensorlab.android.ui.LocalLabNavigation
import com.sensorlab.android.ui.common.rememberPermissionRequester
import com.sensorlab.android.ui.gnss.EnuMapView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TrajectoryScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activityPermission = rememberPermissionRequester(Manifest.permission.ACTIVITY_RECOGNITION)
    val locationPermission = rememberPermissionRequester(
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
    )
    val navigation = LocalLabNavigation.current
    val canUseGnss = AccountManager.hasFeature("gnss_ppk")
    val canExport = AccountManager.hasFeature("reports")
    var mode by remember {
        mutableStateOf(if (canUseGnss) PedestrianTrack.Mode.GNSS_CORRECTED else PedestrianTrack.Mode.INDOOR)
    }
    var showGnssReference by remember { mutableStateOf(true) }
    var showOnlineMap by remember { mutableStateOf(true) }
    var stepLength by remember { mutableStateOf("0.70") }
    var engine by remember { mutableStateOf<PedestrianTrack?>(null) }
    var showUnanchored by remember(engine) { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf<PedestrianTrack.Snapshot?>(null) }
    var cameraForward by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val data = snapshot
        val trackMode = engine?.mode?.name
        if (uri != null && data != null && trackMode != null && AccountManager.hasFeature("reports")) {
            scope.launch {
                exporting = true
                try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri) ?: error("目标无法写入")
                        output.bufferedWriter().use { writer ->
                            writer.appendLine("mode,frame,origin_lat_deg,origin_lon_deg,series,source,utc_ms,x_m,y_m,gnss_accuracy_m")
                            for ((series, points) in listOf(
                                "estimated" to (if (data.origin != null) data.continuous else data.track), "gnss" to data.gnss, "before_anchor" to data.unanchored,
                            )) {
                                val origin = data.origin.takeUnless { series == "before_anchor" }
                                val frame = if (origin == null) "initial_heading" else "enu"
                                for (point in points) {
                                    check(AccountManager.hasFeature("reports")) { "导出授权已失效" }
                                    writer.appendLine(
                                        listOf(trackMode, frame, origin?.latDeg ?: "", origin?.lonDeg ?: "",
                                            series, point.source, point.utcMillis, point.eastM, point.northM,
                                            point.accuracyM ?: "").joinToString(","),
                                    )
                                }
                            }
                        }
                    }
                    notice = "轨迹 CSV 已导出"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notice = "导出失败：${e.message}。目标文件可能不完整。"
                } finally {
                    exporting = false
                }
            }
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && running) {
                snapshot = engine?.snapshot(SystemClock.elapsedRealtimeNanos())
                running = false
                notice = "已离开前台，轨迹停止记录"
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    DisposableEffect(running, engine) {
        val active = engine
        val subscription = if (running && active != null) {
            try {
                TrackSubscription(context, active, cameraForward).also { it.start() }
            } catch (e: Exception) {
                notice = "无法启动：${e.message}"
                running = false
                null
            }
        } else null
        onDispose { subscription?.stop() }
    }
    LaunchedEffect(running, engine) {
        while (running) {
            val active = engine ?: break
            snapshot = active.snapshot(SystemClock.elapsedRealtimeNanos())
            if (!AccountManager.hasFeature("ins_fusion") ||
                active.mode == PedestrianTrack.Mode.GNSS_CORRECTED && !AccountManager.hasFeature("gnss_ppk")
            ) {
                running = false
                notice = "授权已失效，轨迹停止记录"
            }
            delay(200)
        }
    }

    var fullScreen by remember { mutableStateOf(false) }
    fun toggleTrack() {
        if (running) {
            snapshot = engine?.snapshot(SystemClock.elapsedRealtimeNanos())
            running = false
            notice = "轨迹已停止"
        } else {
            val length = stepLength.toDoubleOrNull()
            when {
                length == null || length !in 0.3..1.3 -> notice = "步长请输入 0.30–1.30 米"
                Build.VERSION.SDK_INT >= 29 && !activityPermission.granted -> {
                    notice = "请授予身体活动权限后重新开始"
                    activityPermission.request()
                }
                mode == PedestrianTrack.Mode.GNSS_CORRECTED && !locationPermission.granted -> {
                    notice = "请授予精确定位权限后重新开始"
                    locationPermission.request()
                }
                else -> {
                    val next = PedestrianTrack(mode, length)
                    cameraForward = fullScreen
                    engine = next
                    snapshot = next.snapshot(SystemClock.elapsedRealtimeNanos())
                    notice = null
                    running = true
                }
            }
        }
    }

    if (fullScreen) {
        VisualNavigationScreen(
            snapshot = snapshot,
            running = running,
            cameraForward = cameraForward,
            notice = notice,
            canToggleTrack = !exporting,
            onToggleTrack = ::toggleTrack,
            onClose = { fullScreen = false },
        )
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val app = context.applicationContext as com.sensorlab.android.SensorLabApplication
        androidx.compose.material3.FilledTonalButton(
            modifier = Modifier.fillMaxWidth().height(84.dp),
            shape = MaterialTheme.shapes.extraLarge,
            onClick = {
                if (app.recordingEngine.isRecording()) notice = "请先在采集页结束当前会话"
                else fullScreen = true
            },
        ) {
            com.sensorlab.android.ui.icons.LabIcon(com.sensorlab.android.ui.icons.LabIcon.Camera, size = 28.dp)
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text("全屏视觉导航", style = MaterialTheme.typography.titleMedium)
                Text("三维建图 · 实景引导 · 视频与 IMU 采集", style = MaterialTheme.typography.bodySmall)
            }
            com.sensorlab.android.ui.icons.LabIcon(com.sensorlab.android.ui.icons.LabIcon.ChevronRight)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == PedestrianTrack.Mode.INDOOR,
                enabled = !running,
                onClick = { mode = PedestrianTrack.Mode.INDOOR },
                label = { Text("室内轨迹") },
            )
            FilterChip(
                selected = mode == PedestrianTrack.Mode.GNSS_CORRECTED,
                enabled = !running && canUseGnss,
                onClick = { mode = PedestrianTrack.Mode.GNSS_CORRECTED },
                label = { Text("室内外自动 · IMU + GNSS") },
            )
        }
        if (!canUseGnss) Text("GNSS 校正需要定位模块授权", style = MaterialTheme.typography.bodySmall)
        Text(if (running && cameraForward) "竖持手机，后置镜头朝行进方向。" else "普通轨迹请平拿手机，底边朝前。全屏内开始轨迹时请竖持手机，后置镜头朝前。", style = MaterialTheme.typography.bodyMedium)
        if ((engine?.mode ?: mode) == PedestrianTrack.Mode.GNSS_CORRECTED) {
            Text("虚线为步行推算，紫色为 GNSS 对照。首次定位会对齐室内轨迹，信号恢复后逐步校正。", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(
            value = stepLength,
            onValueChange = { stepLength = it },
            enabled = !running,
            singleLine = true,
            label = { Text("估计步长（米）") },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
            ),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !exporting, onClick = ::toggleTrack) { Text(if (running) "停止" else "开始轨迹") }
            if (canExport && !running && snapshot?.let { it.track.isNotEmpty() || it.unanchored.isNotEmpty() } == true) {
                Button(enabled = !exporting, onClick = { export.launch("sensorlab-trajectory.csv") }) {
                    Text(if (exporting) "正在导出" else "导出 CSV")
                }
            }
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        val data = snapshot
        Text(if (running) data?.phase ?: "正在启动" else "未在记录", style = MaterialTheme.typography.titleMedium)
        if (data == null || (data.track.isEmpty() && data.unanchored.isEmpty())) {
            Text("收到有效步态或定位后显示轨迹")
        } else {
            Text("有效步数 ${data.steps} · 跳过步数 ${data.skippedSteps} · 拒绝定位 ${data.rejectedFixes}")
            if (data.unanchored.isNotEmpty() && data.origin != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !showUnanchored, onClick = { showUnanchored = false },
                        label = { Text("连续轨迹") })
                    FilterChip(selected = showUnanchored, onClick = { showUnanchored = true },
                        label = { Text("定位前原始轨迹") })
                }
            }
            if (data.gnss.isNotEmpty() && !showUnanchored) {
                FilterChip(
                    selected = showGnssReference,
                    onClick = { showGnssReference = !showGnssReference },
                    label = { Text("GNSS 对照线") },
                )
            }
            val local = data.track.isEmpty() || showUnanchored
            val points = if (local) data.unanchored else data.continuous
            val reference = if (local || !showGnssReference) emptyList() else data.gnss
            val onlineOrigin = data.origin.takeIf { !local && canUseGnss && BuildConfig.ACCOUNT_ENABLED }
            if (onlineOrigin != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !showOnlineMap, onClick = { showOnlineMap = false }, label = { Text("本地") })
                    FilterChip(selected = showOnlineMap, onClick = { showOnlineMap = true }, label = { Text("在线地图") })
                }
            }
            val localMap: @Composable () -> Unit = {
                EnuMapView(
                    track = points,
                    current = points.lastOrNull(),
                    accuracyRadiusM = null,
                    origin = if (local) null else data.origin,
                    modifier = Modifier.fillMaxWidth().height(340.dp),
                    referenceTrack = reference,
                    localHeadingAxes = local || data.origin == null,
                )
            }
            if (onlineOrigin != null && showOnlineMap) {
                OnlineTrajectoryMap(onlineOrigin, points, reference, localMap)
            } else {
                localMap()
            }
            Text("保留最近 ${PedestrianTrack.CAPACITY} 个轨迹点。离开页面或开始新轨迹前，请先导出要保留的结果。", style = MaterialTheme.typography.bodySmall)
        }
        if (!running && !exporting) {
            Text("传感器诊断", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.TextButton(onClick = { navigation.go(LabDest.IMU) }) {
                    Text("惯性读数")
                }
                androidx.compose.material3.TextButton(onClick = { navigation.go(LabDest.GNSS) }) {
                    Text("GNSS 数据")
                }
            }
        }
    }
}

private class TrackSubscription(context: Context, private val track: PedestrianTrack, private val cameraForward: Boolean) :
    SensorEventListener, LocationListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val locations = context.getSystemService(LocationManager::class.java)
    private val matrix = FloatArray(9)
    private val usesGnss = track.mode == PedestrianTrack.Mode.GNSS_CORRECTED

    @SuppressLint("MissingPermission")
    fun start() {
        check(AccountManager.hasFeature("ins_fusion")) { "未获得融合授权" }
        check(!usesGnss || AccountManager.hasFeature("gnss_ppk")) { "未获得定位授权" }
        val step = sensors.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) ?: error("本机没有步伐检测传感器")
        val rotation = sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: error("本机没有旋转矢量传感器")
        try {
            check(sensors.registerListener(this, step, SensorManager.SENSOR_DELAY_NORMAL)) { "无法启用步伐检测" }
            check(sensors.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME)) { "无法启用航向" }
            if (usesGnss) {
                if (LocationManager.GPS_PROVIDER in locations.allProviders) locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    fun stop() {
        sensors.unregisterListener(this)
        if (usesGnss) locations.removeUpdates(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!AccountManager.hasFeature("ins_fusion") ||
            usesGnss && !AccountManager.hasFeature("gnss_ppk")) return
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                if (event.accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
                    track.invalidateHeading(event.timestamp)
                    return
                }
                SensorManager.getRotationMatrixFromVector(matrix, event.values)
                val direction = if (cameraForward) AttitudeProjection.cameraHeading(matrix)
                    else AttitudeProjection.bodyForwardHeading(matrix)
                if (direction != null) {
                    track.heading(event.timestamp, direction)
                } else track.invalidateHeading(event.timestamp)
            }
            Sensor.TYPE_STEP_DETECTOR -> if (event.values.firstOrNull() == 1f) {
                val ageMs = (SystemClock.elapsedRealtimeNanos() - event.timestamp).coerceAtLeast(0L) / 1_000_000
                track.step(event.timestamp, System.currentTimeMillis() - ageMs)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit
    @Deprecated("Required by LocationListener on older Android versions")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit

    override fun onLocationChanged(location: Location) {
        if (!AccountManager.hasFeature("ins_fusion") || !AccountManager.hasFeature("gnss_ppk")) return
        val age = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        if (age !in 0L..5_000_000_000L) return
        val accuracy = if (location.hasAccuracy()) location.accuracy.toDouble() else Double.NaN
        val declination = if (
            accuracy in 0.1..PedestrianTrack.MAX_FIX_ACCURACY_M &&
            location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0
        ) {
            val field = GeomagneticField(location.latitude.toFloat(), location.longitude.toFloat(),
                if (location.hasAltitude()) location.altitude.toFloat() else 0f, location.time)
            Math.toRadians(field.declination.toDouble())
        } else null
        track.fix(PedestrianTrack.Fix(location.elapsedRealtimeNanos, location.time, location.latitude,
            location.longitude, accuracy, declination))
    }
}
