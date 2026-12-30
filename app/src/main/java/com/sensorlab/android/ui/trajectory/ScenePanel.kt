package com.sensorlab.android.ui.trajectory

import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.sensorlab.android.sensor.imu.Vec3
import java.io.File
import kotlinx.coroutines.*
import kotlin.math.*

@Composable
internal fun ScenePanel(map: WalkMap, onClose: () -> Unit, replace: (WalkMap)->Unit, navigate: (Int)->Unit) {
    val ctx = LocalContext.current
    var scene by remember(map) { mutableStateOf(map.snapshot()) }
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("拖动旋转 · 双指缩放 · 黄色为目的地") }
    var goal by remember { mutableIntStateOf(scene.path.lastIndex.coerceAtLeast(0)) }
    var busy by remember { mutableStateOf(false) }
    val folder = File(ctx.noBackupFilesDir,"routes")
    var slot by remember { mutableIntStateOf(1) }
    val file = File(folder,"route-$slot.bin")
    var occupied by remember(slot) { mutableStateOf(file.exists()) }
    var confirm by remember(slot) { mutableStateOf(false) }
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(map) {
        while (true) {
            delay(500)
            if (!busy && !confirm) {
                val latest = withContext(Dispatchers.Default) { map.snapshot() }
                val end = latest.path.lastIndex.coerceAtLeast(0)
                goal = if (follow) end else min(goal,end)
                scene = latest
            }
        }
    }
    fun runIo(work: () -> WalkMap?) {
        busy = true
        scope.launch {
            try {
                val model = withContext(Dispatchers.IO) { work() }
                if (model!=null) replace(model) else message = "已保存"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "读写失败，请检查地图文件或可用空间" }
            finally { occupied=file.exists(); busy = false }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri!=null) runIo {
            requireNotNull(ctx.contentResolver.openOutputStream(uri)).bufferedWriter().use { scene.ply(it) }
            null
        }
    }
    Dialog(onDismissRequest = { if (!busy) onClose() }) {
        Surface(shape=MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) {
                Text("三维地图 · 实时更新",style=MaterialTheme.typography.titleMedium)
                Text("${scene.points.size} 点 · ${scene.keys.size} 关键帧 · ${scene.loops.size} 回环")
                SceneCanvas(scene,goal)
                Text(message,style=MaterialTheme.typography.bodySmall)
                if (scene.path.size>=4) {
                    Text("目的地  ${goal+1} / ${scene.path.size}")
                    Slider(goal.toFloat(),{ follow=false; goal=it.roundToInt() },valueRange=0f..scene.path.lastIndex.toFloat())
                    Button(onClick={navigate(goal)},enabled=!busy) { Text("导航到选中点") }
                }
                Row {
                    TextButton({slot=slot%3+1},enabled=!busy) { Text("地图 $slot"+if(occupied) " · 已存" else " · 空") }
                    TextButton({
                        if (occupied && !confirm) confirm=true else {
                            val target = AtomicFile(file)
                            runIo {
                                val bytes = scene.encode()
                                folder.mkdirs()
                                val stream = target.startWrite()
                                try { stream.write(bytes); target.finishWrite(stream) }
                                catch(e: Exception) { target.failWrite(stream); throw e }
                                null
                            }
                                            confirm=false
                        }
                    },enabled=!busy && scene.keys.isNotEmpty()) { Text(if(confirm) "确认覆盖" else "保存") }
                    TextButton({ runIo { WalkMap(Scene.decode(AtomicFile(file).readFully())) } },
                        enabled=!busy && occupied) { Text("加载") }
                }
                Text("加载或新建会替换未保存的地图",style=MaterialTheme.typography.bodySmall)
                Row {
                    TextButton({replace(WalkMap())},enabled=!busy) { Text("新建") }
                    TextButton({export.launch("SensorLab-${System.currentTimeMillis()}.ply")},
                        enabled=!busy && scene.points.isNotEmpty()) { Text("导出 PLY") }
                    TextButton(onClose,enabled=!busy) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun SceneCanvas(scene: Scene, goal: Int) {
    var yaw by remember { mutableDoubleStateOf(.3) }
    var tilt by remember { mutableDoubleStateOf(.9) }
    var zoom by remember { mutableFloatStateOf(1f) }
    val centerPoint = remember(scene) { scene.path.fold(Vec3.ZERO,Vec3::plus)*(1.0/scene.path.size.coerceAtLeast(1)) }
    val radius = remember(scene) { max(2.0,scene.path.maxOfOrNull { (it-centerPoint).norm() } ?: 0.0) }
    Canvas(Modifier.fillMaxWidth().height(215.dp).clipToBounds().pointerInput(Unit) {
        detectTransformGestures { _,pan,scale,_ ->
            yaw += pan.x*.01
            tilt = (tilt+pan.y*.01).coerceIn(-1.57,1.57)
            zoom = (zoom*scale).coerceIn(.1f,12f)
        }
    }) {
        drawRect(Color(0xff101c2b))
        fun project(v: Vec3): Offset {
            val p=(v-centerPoint).yaw(yaw)*(size.minDimension*.43*zoom/radius)
            return center + Offset(p.x.toFloat(),-(p.y*sin(tilt)+p.z*cos(tilt)).toFloat())
        }
        for (s in scene.points) drawCircle(Color(0xff93c8d9),1.dp.toPx(),project(s.point))
        scene.path.zipWithNext { a,b -> drawLine(Color.Cyan,project(a),project(b),2.dp.toPx()) }
        for (e in scene.loops) drawLine(Color.Magenta,project(scene.path[e.a]),project(scene.path[e.b]),3.dp.toPx())
        for (k in scene.keys) drawCircle(Color(0xffff8956),2.dp.toPx(),project(k.location))
        scene.path.getOrNull(goal)?.let { drawCircle(Color.Yellow,6.dp.toPx(),project(it)) }
    }
}
