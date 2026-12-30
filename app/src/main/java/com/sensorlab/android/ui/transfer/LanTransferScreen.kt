package com.sensorlab.android.ui.transfer

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sensorlab.android.BuildConfig
import com.sensorlab.android.calibration.CalibStorage
import com.sensorlab.android.core.storage.SessionStorage
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.transfer.lan.LanDatasetInfo
import com.sensorlab.android.transfer.lan.LanDatasetKind
import com.sensorlab.android.transfer.lan.LanDatasetScanner
import com.sensorlab.android.transfer.lan.LanProtocol
import com.sensorlab.android.transfer.lan.LanServerStatus
import com.sensorlab.android.transfer.lan.LanTransferService
import com.sensorlab.android.ui.components.Caption
import com.sensorlab.android.ui.components.DataTable
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.toneColor
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * B 通道「局域网传输」页面（UI V2 Aurora）。
 *
 * - Online 版：展示服务状态（IP / 端口 / 6 位访问码）、启停、可下载数据集列表、PC 使用说明；
 * - Offline 版：显示“离线版不可用”的如实说明，不提供任何启动入口（不声明网络/前台服务权限）。
 * - 服务状态来自单例 [LanServerStatus]（StateFlow），服务本身是前台服务，离开页面仍继续运行，
 *   可从本页或通知栏停止；App 任务被移除 / 进程退出时自动停止。
 */
@Composable
fun LanTransferScreen(modifier: Modifier = Modifier) {
    if (!BuildConfig.LAN_ENABLED) {
        OfflineLanTransferContent(modifier)
        return
    }
    OnlineLanTransferContent(modifier)
}

// ---------------------------------------------------------------------------------------------
// Offline：如实说明不可用，并给出替代的 SAF/ZIP 导出路径
// ---------------------------------------------------------------------------------------------

@Composable
private fun OfflineLanTransferContent(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = Sizes.contentMaxWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter, vertical = Space.s),
        ) {
            HeroPanel(
                eyebrow = "B 通道 · 局域网传输",
                title = "离线版不提供局域网传输",
                subtitle = "离线发行版不声明任何网络权限",
                status = { StatusPill(text = "离线不可用", tone = LabTone.Neutral, compact = true) },
                content = {
                    Text(
                        "局域网传输需要手机开启本地 HTTP 服务并声明网络权限，离线版为隐私/离网场景保持零网络权限，因此该功能在离线版完全关闭（服务也不会被启动）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            Spacer(Modifier.height(Space.section))
            InfoLine(
                text = "为什么离线版不可用",
                detail = "离线版 APK 不包含 INTERNET / ACCESS_NETWORK_STATE 权限，也没有前台服务声明；" +
                    "这是离线发行的硬性约束（隐私敏感、无网络环境）。Online 版才提供局域网传输。",
                tone = LabTone.Info,
                icon = LabIcon.Info,
            )
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "替代方案：SAF / ZIP 导出",
                detail = "在「历史数据」页选择会话，使用「导出 ZIP」通过系统文件选择器保存到手机或 U 盘，" +
                    "再用 PC 客户端「传输中心 → ZIP 导入」入库（与局域网下载共用同一 ZIP 契约）。",
                tone = LabTone.Ok,
                icon = LabIcon.Export,
            )
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "当前发行版",
                detail = "版本 " + BuildConfig.VERSION_NAME + "（离线版）",
                tone = LabTone.Neutral,
                icon = LabIcon.Shield,
            )
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Online：服务控制 + 数据集 + PC 说明
// ---------------------------------------------------------------------------------------------

@Composable
private fun OnlineLanTransferContent(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val serverState by LanServerStatus.state.collectAsState()

    var datasets by remember { mutableStateOf<List<LanDatasetInfo>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }

    // Android 13+ 前台服务通知权限：拒绝不影响服务运行，只影响通知栏可见性。
    val notificationPermissionApplies = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    var notificationGranted by remember {
        mutableStateOf(!notificationPermissionApplies || hasPostNotificationPermission(context))
    }
    var pendingServiceStart by remember { mutableStateOf(false) }

    fun startLanService() {
        message = null
        if (!LanTransferService.start(context)) {
            message = "服务启动失败，请查看错误信息"
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationGranted = granted || hasPostNotificationPermission(context)
        if (pendingServiceStart) {
            pendingServiceStart = false
            if (!notificationGranted) {
                message = "通知权限被拒绝：局域网服务仍会启动运行，但通知栏可能看不到状态；可在系统设置中允许通知。"
            }
            startLanService()
        }
    }

    /** 启动前按需请求通知权限；无论允许/拒绝，最终都会启动服务（FGS 不依赖该权限运行）。 */
    fun requestStartLanService() {
        if (!notificationPermissionApplies || notificationGranted) {
            startLanService()
            return
        }
        pendingServiceStart = true
        try {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (t: Throwable) {
            // 极少数 ROM 可能无法拉起权限请求：不能让启动流程崩溃，直接启动并提示。
            pendingServiceStart = false
            message = "无法请求通知权限：" + (t.message ?: t.javaClass.simpleName) + "；服务仍会启动，通知栏可能不可见。"
            startLanService()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(notificationPermissionApplies, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationGranted = !notificationPermissionApplies || hasPostNotificationPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun rescan() {
        refreshKey += 1
    }

    LaunchedEffect(refreshKey) {
        scanning = true
        datasets = withContext(Dispatchers.IO) {
            runCatching {
                LanDatasetScanner.scan(
                    sessionRoot = SessionStorage.rootDir(context),
                    calibrationRoot = CalibStorage.rootDir(context),
                )
            }.getOrDefault(emptyList())
        }
        scanning = false
    }

    val accessUrl = serverState.accessUrl
    val accessCode = serverState.accessCode
    val running = serverState.running
    val starting = serverState.starting

    fun copyToClipboard(label: String, text: String) {
        try {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            manager?.setPrimaryClip(ClipData.newPlainText(label, text))
            message = "已复制：" + text
        } catch (t: Throwable) {
            message = "复制失败：" + (t.message ?: t.javaClass.simpleName)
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
            HeroPanel(
                eyebrow = "B 通道 · 局域网传输",
                title = when {
                    starting -> "传输服务正在启动"
                    running -> "传输服务运行中"
                    else -> "局域网传输未启动"
                },
                subtitle = "手机与 PC 连接同一 Wi-Fi，直接下载会话 ZIP（Online 版）",
                status = {
                    StatusPill(
                        text = when {
                            starting -> "启动中"
                            running -> "运行中"
                            else -> "未启动"
                        },
                        tone = when {
                            starting -> LabTone.Warn
                            running -> LabTone.Ok
                            else -> LabTone.Neutral
                        },
                        pulsing = starting,
                        compact = true,
                    )
                },
                content = {
                    Text(
                        if (accessUrl != null) accessUrl else "启动后此处显示手机局域网地址",
                        style = MaterialTheme.typography.headlineSmall,
                        color = if (running) toneColor(LabTone.Ok) else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        "访问码 " + (accessCode ?: "------") + " · 端口 " + serverState.port,
                        style = LabType.monoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                actions = {
                    if (running || starting) {
                        PillAction(
                            text = "停止服务",
                            onClick = { LanTransferService.stop(context) },
                            modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
                            icon = LabIcon.Stop,
                        )
                    } else {
                        PillAction(
                            text = "启动服务",
                            onClick = { requestStartLanService() },
                            modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
                            icon = LabIcon.Play,
                        )
                    }
                    PillAction(
                        text = "复制地址",
                        onClick = { accessUrl?.let { copyToClipboard("局域网传输地址", it) } },
                        primary = false,
                        icon = LabIcon.Export,
                        enabled = accessUrl != null,
                        modifier = Modifier.heightIn(min = Sizes.touch),
                    )
                },
            )

            message?.let { text ->
                Spacer(Modifier.height(Space.s))
                val isWarning = text.contains("被拒绝") || text.contains("失败") || text.contains("无法") ||
                    text.contains("不可见")
                InfoLine(
                    text = if (isWarning) "提示" else "操作完成",
                    detail = text,
                    tone = if (isWarning) LabTone.Warn else LabTone.Ok,
                    icon = if (isWarning) LabIcon.Warning else LabIcon.Check,
                )
            }
            if (notificationPermissionApplies && !notificationGranted) {
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "通知权限未授予 · 通知栏可能不可见",
                    detail = "Android 13+ 需要 POST_NOTIFICATIONS 权限才能显示前台服务通知。未授权时局域网传输仍可运行，" +
                        "但通知栏不会显示服务状态，也不能从通知栏点「停止」；可到 系统设置 → 应用 → 通知 中允许通知，" +
                        "或直接在本页停止服务。",
                    tone = LabTone.Warn,
                    icon = LabIcon.Warning,
                )
            }
            serverState.error?.let { error ->
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "局域网服务不可用",
                    detail = error,
                    tone = LabTone.Bad,
                    icon = LabIcon.Warning,
                )
            }

            // ---- 服务状态 ----------------------------------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "服务状态",
                subtitle = if (running) "同一 Wi-Fi 的设备可访问" else "启动后监听 " + LanProtocol.DEFAULT_PORT + "（冲突时自动换端口）",
                icon = LabIcon.Settings,
            )
            Spacer(Modifier.height(Space.s))
            GlassPanel {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    DisplayStat(
                        label = "局域网 IP",
                        value = serverState.ipAddress ?: "--",
                        modifier = Modifier.weight(1.2f),
                        hint = if (running && serverState.ipAddress == null) "未获取到 Wi-Fi IP" else null,
                    )
                    DisplayStat(
                        label = "端口",
                        value = if (running) serverState.port.toString() else "--",
                        modifier = Modifier.weight(0.7f),
                    )
                    DisplayStat(
                        label = "访问码",
                        value = accessCode ?: "------",
                        modifier = Modifier.weight(1f),
                        hint = if (running) "6 位一次性" else null,
                    )
                }
                Spacer(Modifier.height(Space.m))
                GlassDivider()
                Spacer(Modifier.height(Space.s))
                InfoLine(
                    text = "可下载数据集 " + serverState.datasetCount + " 个 · " +
                        if (running) "服务通知已显示" else "服务未运行",
                    detail = "访问码仅在服务运行期间有效：停止服务、关闭 App 或从任务列表移除 App 后立即失效。" +
                        "服务只暴露会话/标定数据集，不提供任意文件访问。",
                    tone = if (running) LabTone.Ok else LabTone.Neutral,
                    icon = LabIcon.Shield,
                )
                if (running && serverState.ipAddress == null) {
                    Spacer(Modifier.height(Space.xs))
                    Caption("未获取到 Wi-Fi/热点 IPv4 地址：请确认已连接 Wi-Fi；仍可通过 USB/SAF 导出。")
                }
            }

            // ---- 数据集 ------------------------------------------------------------------------
            Spacer(Modifier.height(Space.section))
            SectionHeader(
                title = "可下载数据集",
                subtitle = "sessions/ 与 calibration/ 下带 manifest 的数据集",
                icon = LabIcon.Database,
                actionLabel = if (scanning) "扫描中…" else "刷新",
                onAction = { if (!scanning) rescan() },
            )
            Spacer(Modifier.height(Space.s))
            GlassPanel {
                if (datasets.isEmpty()) {
                    Caption(if (scanning) "正在扫描本机会话与标定数据集…" else "本机暂无可下载数据集（完成一次会话或标定采集后刷新）。")
                } else {
                    DataTable(
                        headers = listOf("数据集", "类型", "大小", "文件"),
                        rows = datasets.map { dataset ->
                            listOf(
                                dataset.id,
                                if (dataset.kind == LanDatasetKind.SESSION) "会话" else "标定",
                                Fmt.bytes(dataset.bytes),
                                dataset.files.toString(),
                            )
                        },
                        weights = listOf(2.1f, 0.8f, 1f, 0.7f),
                        maxRows = 12,
                    )
                    Spacer(Modifier.height(Space.xs))
                    Caption("共 " + datasets.size + " 个；PC 通过 /api/datasets/{id}.zip 下载，ZIP 条目带 {id}/ 前缀。")
                }
            }

            // ---- PC 使用说明 -------------------------------------------------------------------
            Spacer(Modifier.height(Space.section))
            InfoLine(
                text = "PC 使用说明",
                detail = buildPcInstructions(accessUrl, accessCode),
                tone = LabTone.Info,
                icon = LabIcon.Info,
                detailTitle = "PC 端如何通过局域网下载",
            )
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "安全提示：仅限可信 Wi-Fi",
                detail = "MVP 为明文 HTTP、无 TLS、无断点续传；访问码仅 6 位数字，同一局域网内可见。" +
                    "请只在可信 Wi-Fi（如实验室路由器/手机热点）下开启，不要在公共网络使用。",
                tone = LabTone.Warn,
                icon = LabIcon.Warning,
            )
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "离开页面 / 退出 App 会怎样？",
                detail = "服务是前台服务：离开本页或切到后台仍会继续运行（通知栏常驻，可随时停止）；" +
                    "从最近任务移除 App 或进程退出时会自动停止并关闭监听。" +
                    "若系统因省电策略停止后台服务，重新进入本页会显示“未启动”，点击启动即可。",
                tone = LabTone.Neutral,
                icon = LabIcon.Clock,
            )
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

/** Android 13+ 通知权限是否已授予；低版本无需该权限，视为已授予。 */
private fun hasPostNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

/** PC 端调用示例；有运行中的地址/访问码时填入真实值，否则保留占位符。 */
private fun buildPcInstructions(accessUrl: String?, accessCode: String?): String {
    val base = accessUrl ?: "http://<手机IP>:<端口>"
    val token = accessCode ?: "<访问码>"
    return buildString {
        appendLine("1) 手机与 PC 连接同一 Wi-Fi（或手机热点）。")
        appendLine("2) 校验服务：GET " + base + LanProtocol.INFO_PATH + "（无需访问码，返回 schema=" + LanProtocol.SCHEMA + "）。")
        appendLine("3) 列出数据集：GET " + base + LanProtocol.DATASETS_PATH + "，请求头 " + LanProtocol.TOKEN_HEADER + ": " + token + "。")
        appendLine("4) 下载：GET " + base + LanProtocol.DATASET_PATH_PREFIX + "<数据集ID>" + LanProtocol.ZIP_SUFFIX + "（同样带 token 请求头）。")
        appendLine("5) 将下载的 ZIP 交给 PC 客户端「传输中心 → ZIP 导入」，复用现有 import_zip 入库（识别 session/calibration 并写 import_receipt）。")
        appendLine()
        appendLine("curl 示例：")
        appendLine("curl -s " + base + LanProtocol.INFO_PATH)
        appendLine("curl -s -H \"" + LanProtocol.TOKEN_HEADER + ": " + token + "\" " + base + LanProtocol.DATASETS_PATH)
        appendLine("curl -OJ -H \"" + LanProtocol.TOKEN_HEADER + ": " + token + "\" " + base + LanProtocol.DATASET_PATH_PREFIX + "<id>" + LanProtocol.ZIP_SUFFIX)
        appendLine()
        append("限制：MVP 明文 HTTP、无 TLS、无断点续传；PC 侧 B 通道客户端待平台实现。")
    }
}
