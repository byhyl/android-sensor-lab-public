package com.sensorlab.android.ui.recording

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.recorder.RecordingEngine
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.imu.Attitude3DView
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Space
import java.util.Locale

/**
 * 录制中的「实时监看」区（Aurora）：
 *  - 相机：只显示录制相机源写出的 JPEG（1–2 fps 节流降采样），不另开相机；
 *  - 姿态：复用 [Attitude3DView]，数据为 rotation_vector 四元数（integral/reference 同一来源）；
 *  - 定位：GnssLocationRecord 的经纬度/高度/速度/卫星/精度，无数据时如实显示等待。
 *
 * 性能：状态由 [RecordingEngine.live]（10 Hz 合并发布）驱动，本区独立收集，不让整页按 IMU 速率重组；
 * 相机 Bitmap 只在解码线程更新、发布时替换引用，Compose 只做一次绘制。
 */
@Composable
fun LiveMonitorSection(engine: RecordingEngine) {
    val live by engine.live.collectAsState()
    Column {
        CameraPreviewCard(
            preview = live.cameraPreview,
            active = live.previewActive,
            cameraEnabled = live.cameraEnabled,
            videoMode = live.videoMode,
            frameCount = live.cameraFrameCount,
        )
        Spacer(Modifier.height(Space.s))
        AttitudeCard(
            quaternion = live.quaternion,
            rollDeg = live.rollDeg,
            pitchDeg = live.pitchDeg,
            yawDeg = live.yawDeg,
            accel = live.accel,
            gyro = live.gyro,
        )
        Spacer(Modifier.height(Space.s))
        GnssCard(live.gnss, live.gnssUpdatedAtMillis, live.gnssEnabled)
    }
}

@Composable
private fun CameraPreviewCard(
    preview: android.graphics.Bitmap?,
    active: Boolean,
    cameraEnabled: Boolean,
    videoMode: Boolean,
    frameCount: Long,
) {
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "相机实时画面",
                style = LabType.eyebrow,
                color = LocalLabColors.current.textTertiary,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (active) "录制相机源 · 2 fps 预览" else "已停止",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(Space.s))
        if (preview != null) {
            Image(
                bitmap = preview.asImageBitmap(),
                contentDescription = "录制相机实时预览",
                modifier = Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(RoundedCornerShape(Radius.s)),
                contentScale = ContentScale.Fit,
            )
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(LocalLabColors.current.surfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LabIcon(LabIcon.Camera, tint = LocalLabColors.current.textTertiary, size = 22.dp)
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        when {
                            !cameraEnabled -> "本次采集未启用相机"
                            videoMode -> "视频模式不显示实时预览，请在会话文件中查看 MP4"
                            active -> "等待相机帧…（预览 1–2 fps 节流，不影响写盘）"
                            else -> "会话未运行：预览已清空"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.xs))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            DisplayStat(
                label = "预览帧",
                value = frameCount.toString(),
                unit = "帧",
                hint = "仅统计解码成功的预览",
                modifier = Modifier.weight(1f),
            )
            DisplayStat(
                label = "来源",
                value = "录制源",
                hint = "不另开相机",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.xs))
        Caption("预览解码自录制相机写出的 JPEG（降采样、2 fps 节流），失败静默忽略，不影响原始帧写入与时间戳。")
    }
}

@Composable
private fun AttitudeCard(
    quaternion: com.sensorlab.android.sensor.imu.Quaternion?,
    rollDeg: Double?,
    pitchDeg: Double?,
    yawDeg: Double?,
    accel: com.sensorlab.android.recorder.LiveVector3?,
    gyro: com.sensorlab.android.recorder.LiveVector3?,
) {
    GlassPanel {
        Text(
            "姿态 / IMU",
            style = LabType.eyebrow,
            color = LocalLabColors.current.textTertiary,
        )
        Spacer(Modifier.height(Space.s))
        if (quaternion != null) {
            Attitude3DView(
                integral = quaternion,
                reference = quaternion,
                height = 210.dp,
                sourceText = "rotation_vector（integral = reference）",
            )
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                DisplayStat("Roll", rollDeg?.let { Fmt.number(it, 1) } ?: "--", unit = "°", modifier = Modifier.weight(1f))
                DisplayStat("Pitch", pitchDeg?.let { Fmt.number(it, 1) } ?: "--", unit = "°", modifier = Modifier.weight(1f))
                DisplayStat("Yaw", yawDeg?.let { Fmt.number(it, 1) } ?: "--", unit = "°", modifier = Modifier.weight(1f))
            }
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(LocalLabColors.current.surfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "等待 rotation_vector 姿态数据（本次未启用 IMU 时不会显示）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        GlassDivider()
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            DisplayStat(
                label = "加速度 x/y/z",
                value = accel?.let { Fmt.number(it.x, 2) + " / " + Fmt.number(it.y, 2) + " / " + Fmt.number(it.z, 2) } ?: "--",
                unit = "m/s²",
                hint = "最新一帧原始值",
                modifier = Modifier.weight(1.3f),
            )
            DisplayStat(
                label = "角速度 x/y/z",
                value = gyro?.let { Fmt.number(it.x, 3) + " / " + Fmt.number(it.y, 3) + " / " + Fmt.number(it.z, 3) } ?: "--",
                unit = "rad/s",
                hint = "最新一帧原始值",
                modifier = Modifier.weight(1.3f),
            )
        }
    }
}

@Composable
private fun GnssCard(
    gnss: com.sensorlab.android.recorder.LiveGnssFix?,
    updatedAtMillis: Long,
    gnssEnabled: Boolean,
) {
    GlassPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "定位 / GNSS",
                style = LabType.eyebrow,
                color = LocalLabColors.current.textTertiary,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (gnss != null) "已收到定位" else "等待定位",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(Space.s))
        if (gnss != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                DisplayStat(
                    label = "纬度",
                    value = String.format(Locale.ROOT, "%.6f", gnss.latitudeDeg),
                    unit = "°",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "经度",
                    value = String.format(Locale.ROOT, "%.6f", gnss.longitudeDeg),
                    unit = "°",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                DisplayStat(
                    label = "高度",
                    value = if (gnss.hasAltitude) Fmt.number(gnss.altitudeM, 1) else "--",
                    unit = "m",
                    hint = if (gnss.hasAltitude) "椭球高" else "设备未提供",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "速度",
                    value = if (gnss.hasSpeed) Fmt.number(gnss.speedMps, 2) else "--",
                    unit = "m/s",
                    hint = if (gnss.hasSpeed) null else "设备未提供",
                    modifier = Modifier.weight(1f),
                )
                DisplayStat(
                    label = "水平精度",
                    value = if (gnss.hasAccuracy) Fmt.number(gnss.horizontalAccuracyM, 1) else "--",
                    unit = "m",
                    hint = "68% 置信",
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(Space.xs))
            Caption(
                "卫星 " + gnss.satellites + " 颗 / 参与定位 " + gnss.satellitesUsedInFix + " 颗 · " +
                    (if (updatedAtMillis > 0L) "更新于 " + Fmt.localTime(updatedAtMillis) else "更新时间未知") +
                    " · 系统定位结果仅供实验参考，不是高精度真值。"
            )
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(96.dp)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(LocalLabColors.current.surfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (gnssEnabled) "等待定位（尚未收到卫星定位）" else "本次采集未启用 GNSS",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (gnssEnabled) "已开启 GNSS，等待首次定位；不伪造坐标。" else "未开启 GNSS 时该卡片不显示数据，避免伪造坐标。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
