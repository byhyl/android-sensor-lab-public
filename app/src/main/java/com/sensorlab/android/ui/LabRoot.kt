package com.sensorlab.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.sensorlab.android.BuildConfig
import com.sensorlab.android.SensorLabApplication
import com.sensorlab.android.account.AccountManager
import com.sensorlab.android.core.model.RecordingState
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.ui.components.IconButtonLab
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.calibration.CalibrationScreen
import com.sensorlab.android.ui.account.AccountScreen
import com.sensorlab.android.ui.environment.EnvironmentScreen
import com.sensorlab.android.ui.fusion.FusionScreen
import com.sensorlab.android.ui.gnss.GnssScreen
import com.sensorlab.android.ui.home.HomeScreen
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.imu.ImuLabScreen
import com.sensorlab.android.ui.inspector.HardwareScreen
import com.sensorlab.android.ui.quality.QualityScreen
import com.sensorlab.android.ui.recording.RecordingScreen
import com.sensorlab.android.ui.transfer.LanTransferScreen
import com.sensorlab.android.transfer.lan.LanTransferService
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Space
import com.sensorlab.android.ui.vision.VisionScreen

/** Screen routes retained for shortcuts and existing deep links. */
enum class LabDest(val title: String, val subtitle: String, val icon: LabIcon) {
    OVERVIEW("总览", "设备状态与快速录制", LabIcon.Overview),
    IMU("惯性", "三轴波形与姿态", LabIcon.Waveform),
    GNSS("定位", "轨迹、卫星与定位精度", LabIcon.Satellite),
    VISION("相机", "取景、拍摄与相机参数", LabIcon.Camera),
    FUSION("融合", "融合视图 · 相机 / IMU / GNSS / 环境", LabIcon.Layers),
    RECORD("录制", "多传感器同步记录", LabIcon.Record),
}

enum class LabPage(val title: String, val subtitle: String, val icon: LabIcon) {
    TRAJECTORY("组合导航", "IMU 步行推算与 GNSS 校正", LabIcon.Waveform),
    ENVIRONMENT("环境传感器", "光 / 接近 / 气压 / 温度 / 湿度", LabIcon.Sun),
    HARDWARE("设备信息", "全量能力盘点与证据分级", LabIcon.Chip),
    SESSIONS("记录", "会话浏览 / 导出 / 删除", LabIcon.Database),
    QUALITY("质量分析", "采样率 / 间隔 / 零偏 / 完整性", LabIcon.Gauge),
    CALIBRATION("相机标定", "棋盘格采集 / 内外参 / AR 投影验证", LabIcon.Target),
    LAN_TRANSFER("局域网传输", "同一 Wi-Fi 下载会话 ZIP（Online）", LabIcon.Export),
    ACCOUNT("账号", "登录 / 设备授权 / 云服务", LabIcon.Shield),
}

/** Navigation hooks injected into every screen; avoids threading callbacks through signatures. */
class LabNavigationHooks(
    val go: (LabDest) -> Unit,
    val open: (LabPage) -> Unit,
)

val LocalLabNavigation = staticCompositionLocalOf { LabNavigationHooks({}, {}) }

@Composable
fun LabRoot(initialScreen: String? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as SensorLabApplication
    val status by app.recordingEngine.status.collectAsState()
    val view = LocalView.current
    val recording = status.state == RecordingState.RECORDING || status.state == RecordingState.PREPARING
    LaunchedEffect(recording) { view.keepScreenOn = recording }

    var accountReady by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) {
        if (!AccountManager.state.initialized) AccountManager.restore(context.applicationContext)
        if (AccountManager.state.signedIn && AccountManager.state.entitlementSource != "server") {
            AccountManager.validateLicense(context.applicationContext)
        }
        accountReady = true
        var ticks = 0
        while (true) {
            kotlinx.coroutines.delay(1000)
            now = System.currentTimeMillis() / 1000
            if (++ticks % 60 == 0 && AccountManager.state.signedIn) {
                AccountManager.validateLicense(context.applicationContext)
            }
        }
    }
    val authorized = accountReady && AccountManager.hasVerifiedAccess(now)
    LaunchedEffect(authorized, AccountManager.state.claims) {
        if (!AccountManager.hasFeature("reports")) LanTransferService.stop(context)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (app.recordingEngine.isRecording() && !app.recordingEngine.canContinueRecording()) {
                app.recordingEngine.stop()
            }
        }
    }
    if (!accountReady) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("正在验证账号授权…") }
        return
    }
    if (!authorized) {
        Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) { AccountScreen() }
        return
    }

    fun resolveDestination(raw: String?): LabDest? {
        if (raw == null) return null
        val key = raw.trim().lowercase()
        return when (key) {
            "视觉" -> LabDest.VISION
            "采集" -> LabDest.RECORD
            else -> LabDest.entries.firstOrNull { it.name.lowercase() == key || it.title == key }
        }
    }

    fun resolvePage(raw: String?): LabPage? {
        if (raw == null) return null
        val key = raw.trim().lowercase()
        return when (key) {
            "轨迹" -> LabPage.TRAJECTORY
            "历史数据" -> LabPage.SESSIONS
            "硬件审计" -> LabPage.HARDWARE
            else -> LabPage.entries.firstOrNull { it.name.lowercase() == key || it.title == key }
        }
    }

    var dest by rememberSaveable { mutableStateOf(LabDest.OVERVIEW.name) }
    var page by rememberSaveable {
        mutableStateOf(if (initialScreen == null && AccountManager.hasFeature("ins_fusion")) LabPage.TRAJECTORY.name else null)
    }
    LaunchedEffect(initialScreen) {
        val targetPage = resolvePage(initialScreen)
        if (targetPage != null) {
            page = targetPage.name
        } else {
            resolveDestination(initialScreen)?.let { dest = it.name; page = null }
        }
    }
    val current = LabDest.entries.firstOrNull { it.name == dest } ?: LabDest.OVERVIEW
    val currentPage = page?.let { name -> LabPage.entries.firstOrNull { it.name == name } }

    val configuration = LocalConfiguration.current
    val wide = configuration.screenWidthDp >= 720
    val hooks = LabNavigationHooks(
        go = { target -> dest = target.name; page = null },
        open = { target ->
            if (target == LabPage.TRAJECTORY) dest = LabDest.OVERVIEW.name
            page = target.name
        },
    )

    val tab = when {
        currentPage == LabPage.ACCOUNT -> ToolTab.ACCOUNT
        currentPage == LabPage.SESSIONS || currentPage == LabPage.QUALITY ||
            currentPage == LabPage.LAN_TRANSFER -> ToolTab.RECORDS
        currentPage == LabPage.TRAJECTORY -> ToolTab.NAVIGATION
        else -> ToolTab.CAPTURE
    }
    var lastMonitor by rememberSaveable { mutableStateOf(LabPage.TRAJECTORY.name) }

    fun openNavigation() {
        when {
            AccountManager.hasFeature("ins_fusion") -> hooks.open(LabPage.TRAJECTORY)
            AccountManager.hasFeature("core") -> hooks.go(LabDest.IMU)
            AccountManager.hasFeature("gnss_ppk") -> hooks.go(LabDest.GNSS)
            else -> hooks.open(LabPage.TRAJECTORY)
        }
    }
    fun openLastMonitor() {
        when (lastMonitor) {
            LabPage.ENVIRONMENT.name -> hooks.open(LabPage.ENVIRONMENT)
            LabPage.TRAJECTORY.name, LabDest.IMU.name, LabDest.GNSS.name -> openNavigation()
            else -> hooks.go(LabDest.valueOf(lastMonitor))
        }
    }
    fun selectTab(target: ToolTab) {
        when (target) {
            ToolTab.NAVIGATION -> openNavigation()
            ToolTab.CAPTURE -> hooks.go(LabDest.RECORD)
            ToolTab.RECORDS -> hooks.open(LabPage.SESSIONS)
            ToolTab.ACCOUNT -> hooks.open(LabPage.ACCOUNT)
        }
    }
    val motionVisible = currentPage == null && (current == LabDest.IMU || current == LabDest.GNSS)
    val environment = currentPage == LabPage.ENVIRONMENT
    val trajectory = currentPage == LabPage.TRAJECTORY
    val monitorVisible = environment || trajectory || currentPage == null && current != LabDest.OVERVIEW
    LaunchedEffect(current, currentPage) {
        if (environment) lastMonitor = LabPage.ENVIRONMENT.name
        else if (trajectory || motionVisible) lastMonitor = LabPage.TRAJECTORY.name
        else if (monitorVisible && current != LabDest.RECORD) lastMonitor = current.name
    }
    androidx.activity.compose.BackHandler(enabled = page != null || current != LabDest.OVERVIEW) {
        if (page != null) page = null
        else if (motionVisible && AccountManager.hasFeature("ins_fusion")) hooks.open(LabPage.TRAJECTORY)
        else if (current == LabDest.RECORD) {
            openLastMonitor()
        } else hooks.go(LabDest.OVERVIEW)
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalLabNavigation provides hooks) {
        Row(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (wide) {
                androidx.compose.material3.NavigationRail {
                    ToolTab.entries.forEach { item ->
                        NavigationRailItem(
                            selected = item == tab,
                            onClick = { selectTab(item) },
                            icon = { LabIcon(item.icon, size = 22.dp) },
                            label = { Text(item.title) },
                        )
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                LabTopBar(
                    title = if (trajectory) "导航" else currentPage?.title ?: current.title,
                    subtitle = if (motionVisible) "组合导航 · 传感器诊断" else currentPage?.subtitle ?: current.subtitle,
                    recording = recording,
                    elapsedSeconds = status.elapsedSeconds,
                    written = status.totalWritten,
                    hasPage = currentPage != null && !monitorVisible && currentPage != LabPage.SESSIONS,
                    onBack = { page = null },
                    onOpenPage = hooks.open,
                )
                if (monitorVisible && !trajectory) {
                    androidx.compose.foundation.lazy.LazyRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l),
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        item("motion") {
                            androidx.compose.material3.FilterChip(
                                selected = trajectory || motionVisible,
                                onClick = { if (!trajectory) openNavigation() },
                                label = { Text("组合导航") },
                            )
                        }
                        listOf(LabDest.VISION, LabDest.FUSION, LabDest.RECORD).forEach { d ->
                            item(d.name) {
                                androidx.compose.material3.FilterChip(
                                    selected = !environment && !trajectory && current == d,
                                    onClick = { hooks.go(d) },
                                    label = { Text(d.title) },
                                )
                            }
                        }
                        item(LabPage.ENVIRONMENT.name) {
                            androidx.compose.material3.FilterChip(
                                selected = environment,
                                onClick = { hooks.open(LabPage.ENVIRONMENT) },
                                label = { Text("环境") },
                            )
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    if (motionVisible) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = Space.l),
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                        ) {
                            if (AccountManager.hasFeature("ins_fusion")) {
                                androidx.compose.material3.FilterChip(
                                    selected = false,
                                    onClick = { hooks.open(LabPage.TRAJECTORY) },
                                    label = { Text("组合轨迹") },
                                )
                            }
                            listOf(LabDest.IMU, LabDest.GNSS).forEach { destination ->
                                androidx.compose.material3.FilterChip(
                                    selected = current == destination,
                                    onClick = { hooks.go(destination) },
                                    label = { Text(destination.title) },
                                )
                            }
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ContentArea(current, currentPage, app)
                    }
                }
                if (monitorVisible && !trajectory && (environment || current != LabDest.RECORD)) {
                    androidx.compose.material3.Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val stateLabel = when (status.state) {
                                RecordingState.RECORDING -> "正在写入 · ${Fmt.duration(status.elapsedSeconds)}"
                                RecordingState.PREPARING -> "正在准备录制"
                                RecordingState.STOPPING -> "正在保存"
                                else -> "仅预览"
                            }
                            Column(Modifier.weight(1f)) {
                                Text(stateLabel, style = MaterialTheme.typography.labelLarge)
                                if (recording) Text(
                                    status.counters.map { it.modality.labelZh }.distinct()
                                        .joinToString(" · ").let { channels ->
                                            if (channels.isBlank()) "${status.totalWritten} 条已写入"
                                            else "$channels · ${status.totalWritten} 条"
                                        },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            androidx.compose.material3.Button(onClick = { hooks.go(LabDest.RECORD) }) {
                                Text(if (recording) "录制控制" else "开始录制")
                            }
                        }
                    }
                }
                if (!wide) {
                    androidx.compose.material3.NavigationBar {
                        ToolTab.entries.forEach { item ->
                            NavigationBarItem(
                                selected = item == tab,
                                onClick = { selectTab(item) },
                                icon = { LabIcon(item.icon, size = 22.dp) },
                                label = { Text(item.title) },
                            )
                        }
                    }
                }
            }
        }
    }
}

private enum class ToolTab(val title: String, val icon: LabIcon) {
    NAVIGATION("导航", LabIcon.Target),
    CAPTURE("采集", LabIcon.Record),
    RECORDS("空间", LabIcon.Layers),
    ACCOUNT("我的", LabIcon.Shield),
}

@Composable
private fun ContentArea(current: LabDest, page: LabPage?, app: SensorLabApplication) {
    val required = when (page) {
        LabPage.ACCOUNT -> null
        LabPage.QUALITY -> "quality"
        LabPage.TRAJECTORY -> "ins_fusion"
        LabPage.CALIBRATION -> "calibration"
        LabPage.LAN_TRANSFER -> "reports"
        LabPage.SESSIONS -> "core"
        LabPage.ENVIRONMENT, LabPage.HARDWARE -> "core"
        null -> when (current) {
            LabDest.OVERVIEW -> null
            LabDest.GNSS -> "gnss_ppk"
            LabDest.FUSION -> "ins_fusion"
            else -> "core"
        }
    }
    var requestedModule by androidx.compose.runtime.remember(required) {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    if (requestedModule != null) {
        com.sensorlab.android.ui.account.ModulePermissionScreen(requestedModule) { requestedModule = null }
        return
    }
    if (required != null && !AccountManager.hasFeature(required)) {
        Column(Modifier.fillMaxWidth().padding(Space.xl)) {
            Text("该模块尚未授权", style = MaterialTheme.typography.headlineSmall)
            Text("可提交模块申请，审批后刷新权限。")
            androidx.compose.material3.TextButton(onClick = { requestedModule = required }) { Text("申请模块权限") }
        }
        return
    }
    if (page != null) {
        when (page) {
            LabPage.ENVIRONMENT -> EnvironmentScreen()
            LabPage.TRAJECTORY -> com.sensorlab.android.ui.trajectory.TrajectoryScreen()
            LabPage.HARDWARE -> HardwareScreen()
            LabPage.SESSIONS -> SessionBrowserScreen(app)
            LabPage.QUALITY -> QualityScreen()
            LabPage.CALIBRATION -> CalibrationScreen()
            LabPage.LAN_TRANSFER -> LanTransferScreen()
            LabPage.ACCOUNT -> AccountScreen()
        }
    } else {
        when (current) {
            LabDest.OVERVIEW -> if (AccountManager.hasFeature("core")) HomeScreen() else GrantedModules()
            LabDest.IMU -> ImuLabScreen()
            LabDest.GNSS -> GnssScreen()
            LabDest.VISION -> VisionScreen()
            LabDest.FUSION -> FusionScreen()
            LabDest.RECORD -> RecordingScreen()
        }
    }
}

@Composable
private fun GrantedModules() {
    val navigation = LocalLabNavigation.current
    Column(
        Modifier.fillMaxWidth().padding(Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Text("已授权模块", style = MaterialTheme.typography.headlineSmall)
        val actions: List<Pair<String, () -> Unit>> = buildList {
            if (AccountManager.hasFeature("gnss_ppk")) add("定位" to { navigation.go(LabDest.GNSS) })
            if (AccountManager.hasFeature("ins_fusion")) {
                add("融合" to { navigation.go(LabDest.FUSION) })
                add("组合导航" to { navigation.open(LabPage.TRAJECTORY) })
            }
            if (AccountManager.hasFeature("calibration")) add("相机标定" to { navigation.open(LabPage.CALIBRATION) })
            if (AccountManager.hasFeature("quality")) add("质量分析" to { navigation.open(LabPage.QUALITY) })
            if (AccountManager.hasFeature("reports")) add("局域网传输" to { navigation.open(LabPage.LAN_TRANSFER) })
        }
        if (actions.isEmpty()) Text("当前没有可用模块。请联系管理员授权。")
        actions.forEach { (label, action) ->
            androidx.compose.material3.OutlinedButton(onClick = action, modifier = Modifier.fillMaxWidth()) {
                Text(label)
            }
        }
        androidx.compose.material3.TextButton(onClick = { navigation.open(LabPage.ACCOUNT) }) {
            Text("查看账号与授权")
        }
    }
}

/** Brand mark: three ascending bars, matching the launcher icon. */
@Composable
fun BrandMark(size: Int = 34) {
    val accent = MaterialTheme.colorScheme.primary
    Box(
        Modifier
            .size(size.dp)
            .clip(RoundedCornerShape(Radius.s))
            .background(
                Brush.linearGradient(
                    listOf(accent.copy(alpha = 0.22f), accent.copy(alpha = 0.06f))
                )
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Box(Modifier.width(3.dp).height(8.dp).clip(RoundedCornerShape(1.dp)).background(accent))
            Box(Modifier.width(3.dp).height(14.dp).clip(RoundedCornerShape(1.dp)).background(accent))
            Box(Modifier.width(3.dp).height(19.dp).clip(RoundedCornerShape(1.dp)).background(accent))
        }
    }
}

@Composable
private fun LabTopBar(
    title: String,
    subtitle: String,
    recording: Boolean,
    elapsedSeconds: Double,
    written: Long,
    hasPage: Boolean,
    onBack: () -> Unit,
    onOpenPage: (LabPage) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l, vertical = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasPage) {
                IconButtonLab(LabIcon.ArrowLeft, "返回", onBack)
                Spacer(Modifier.width(Space.xs))
            } else {
                BrandMark()
                Spacer(Modifier.width(Space.m))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (recording) {
                StatusPill(
                    text = "REC ${Fmt.duration(elapsedSeconds)} · $written",
                    tone = LabTone.Bad,
                    pulsing = true,
                    compact = true,
                )
                Spacer(Modifier.width(Space.s))
            }
            // Account status shortcut (online edition only): "未登录" / "已登录" / plan name.
            if (BuildConfig.ACCOUNT_ENABLED) {
                val account = AccountManager.state
                val accountTone = when {
                    !account.signedIn -> LabTone.Warn
                    account.licensed -> LabTone.Ok
                    else -> LabTone.Info
                }
                val accountLabel = when {
                    !account.signedIn -> "未登录"
                    account.licensed -> shortPlan(account.plan)
                    else -> "已登录"
                }
                Box(Modifier.clickable(role = Role.Button) { onOpenPage(LabPage.ACCOUNT) }) {
                    StatusPill(text = accountLabel, tone = accountTone, compact = true)
                }
                Spacer(Modifier.width(Space.s))
            }
            Box {
                IconButtonLab(LabIcon.More, "更多", { menuOpen = true })
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    LabPage.entries.forEach { p ->
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    LabIcon(p.icon, size = 16.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(Modifier.width(Space.m))
                                    Column {
                                        Text(p.title, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            p.subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            onClick = { menuOpen = false; onOpenPage(p) },
                        )
                    }
                }
            }
        }
    }
}

/** Short plan label for the top-bar account chip (online edition only). */
private fun shortPlan(plan: String?): String = when (plan) {
    "pro" -> "PRO"
    "standard" -> "标准"
    "offline" -> "离线"
    "trial" -> "试用"
    else -> "已登录"
}
