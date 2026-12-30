@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.sensorlab.android.ui.account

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sensorlab.android.account.AccountDevice
import com.sensorlab.android.account.AccountManager
import com.sensorlab.android.account.AccountNotice
import com.sensorlab.android.account.AccountNoticeTone
import com.sensorlab.android.account.AccountState
import com.sensorlab.android.core.util.Fmt
import com.sensorlab.android.ui.components.ChipRow
import com.sensorlab.android.ui.components.DisplayStat
import com.sensorlab.android.ui.components.EmptyState
import com.sensorlab.android.ui.components.ErrorState
import com.sensorlab.android.ui.components.GlassDivider
import com.sensorlab.android.ui.components.GlassPanel
import com.sensorlab.android.ui.components.HeroPanel
import com.sensorlab.android.ui.components.InfoLine
import com.sensorlab.android.ui.components.InfoNote
import com.sensorlab.android.ui.components.KeyValueRow
import com.sensorlab.android.ui.components.LabButton
import com.sensorlab.android.ui.components.LabButtonVariant
import com.sensorlab.android.ui.components.LoadingState
import com.sensorlab.android.ui.components.PillAction
import com.sensorlab.android.ui.components.SectionHeader
import com.sensorlab.android.ui.components.SegmentedControl
import com.sensorlab.android.ui.components.StatusPill
import com.sensorlab.android.ui.components.TagChip
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Account / personal center (UI V2 "Aurora").
 *
 * Split by build flavor at runtime through [com.sensorlab.android.BuildConfig.ACCOUNT_ENABLED]:
 *  - offline edition: pure explanation page, no form and no network call at all;
 *  - online edition: sign in / register, hero status with plan + expiry, signed-entitlement
 *    validation, bound device list and logout.
 *
 * The page only consumes [AccountManager.state]; all IO happens in the manager (Dispatchers.IO)
 * and failures are surfaced as notices instead of crashes.
 */
@Composable
fun AccountScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val scope = rememberCoroutineScope()
    val state = AccountManager.state
    var panel by remember(state.user?.id) { mutableStateOf("") }
    androidx.activity.compose.BackHandler(panel.isNotEmpty()) { panel = "" }
    if (panel == "admin") {
        AdminConsole(state.apiBase, modifier) { panel = "" }
        return
    }
    if (panel == "requests" && state.signedIn) {
        ModulePermissionScreen(null, modifier) { panel = "" }
        return
    }
    val appearance = com.sensorlab.android.ui.theme.LocalAppearanceSettings.current


    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = Sizes.contentMaxWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter, vertical = Space.s),
        ) {
            SegmentedControl(
                options = com.sensorlab.android.ui.theme.AppAppearance.entries.map { it.label },
                selectedIndex = appearance.selected.ordinal,
                onSelect = { appearance.select(com.sensorlab.android.ui.theme.AppAppearance.entries[it]) },
            )
            Spacer(Modifier.height(Space.m))
            if (state.accountEnabled) {
                com.sensorlab.android.update.UpdateCard()
                Spacer(Modifier.height(Space.m))
            }
            if (state.signedIn && state.accountServiceConfigured) {
                Spacer(Modifier.height(Space.m))
                LabButton("模块权限", onClick = { panel = "requests" }, fill = true)
            }
            if (state.accountServiceConfigured) {
                Spacer(Modifier.height(Space.s))
                LabButton("管理员入口", onClick = { panel = "admin" }, fill = true)
            }
            Spacer(Modifier.height(Space.s))
            state.notice?.let { notice ->
                NoticeCard(notice)
                Spacer(Modifier.height(Space.s))
            }
            if (!state.accountEnabled) {
                Text("此版本必须登录并取得授权后才能使用。请覆盖安装同签名的在线版后登录。")
            } else if (!state.signedIn) {
                SignInBody(state, appContext, scope)
            } else {
                SignedInBody(state, appContext, scope)
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

// =============================================================================================
// Offline edition
// =============================================================================================


@Composable
private fun SignInBody(state: AccountState, context: android.content.Context, scope: CoroutineScope) {
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }
    var emailCode by remember(email, mode) { mutableStateOf("") }
    var codeMessage by remember(email, mode) { mutableStateOf<String?>(null) }
    var sendingCode by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    var resetComplete by remember { mutableStateOf(false) }
    var resendAt by remember(mode) { mutableStateOf(0L) }
    var remaining by remember { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(resendAt) {
        do {
            remaining = ((resendAt - android.os.SystemClock.elapsedRealtime() + 999) / 1000)
                .toInt().coerceAtLeast(0)
            if (remaining > 0) kotlinx.coroutines.delay(250)
        } while (remaining > 0)
    }

    HeroPanel(
        eyebrow = "账号",
        title = "登录以启用在线授权",
        subtitle = "PC 与 Android 共用同一账号 · 当前设备 " + state.deviceName,
        status = { StatusPill("未登录", LabTone.Warn, compact = true) },
        content = {
            InfoLine(
                text = "登录后自动绑定本机设备",
                detail = "登录只上传设备名称、平台与 SHA-256 设备指纹（不上传硬件序列号 / IMEI）。" +
                    "授权由管理员在平台后台授予，打开应用时需联网验证。",
                tone = LabTone.Info,
                icon = LabIcon.Info,
            )
        },
    )
    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = listOf("登录", "注册", "重置密码")[mode],
        subtitle = "邮箱 + 密码",
        icon = LabIcon.Shield,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        SegmentedControl(
            options = listOf("登录", "注册", "重置密码"),
            selectedIndex = mode,
            onSelect = { index ->
                mode = index
                password = ""
                localError = null
                AccountManager.clearNotice()
            },
            enabled = !state.busy && !resetting && !sendingCode,
        )
        Spacer(Modifier.height(Space.l))
        OutlinedTextField(
            value = email,
            onValueChange = {
                email = it
                localError = null
                AccountManager.clearNotice()
            },
            label = { Text("邮箱") },
            singleLine = true,
            enabled = !state.busy && !resetting && !sendingCode,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Space.s))
        OutlinedTextField(
            value = password,
            onValueChange = {
                password = it
                localError = null
                AccountManager.clearNotice()
            },
            label = { Text("密码") },
            singleLine = true,
            enabled = !state.busy && !resetting,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        if (mode != 0) {
            Spacer(Modifier.height(Space.s))
            OutlinedTextField(
                value = emailCode,
                onValueChange = { emailCode = it.filter { digit -> digit in '0'..'9' }.take(6) },
                label = { Text("邮箱验证码") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !state.busy && !resetting,
                modifier = Modifier.fillMaxWidth(),
            )
            androidx.compose.material3.TextButton(
                enabled = state.accountServiceConfigured && !state.busy && !sendingCode && !resetting && remaining == 0,
                onClick = {
                    val target = email.trim()
                    if (!android.util.Patterns.EMAIL_ADDRESS.matcher(target).matches()) {
                        localError = "邮箱格式不正确"
                        return@TextButton
                    }
                    sendingCode = true
                    localError = null
                    scope.launch {
                        try {
                            if (mode == 1) AccountManager.sendRegistrationCode(target)
                            else AccountManager.sendPasswordResetCode(target)
                            resendAt = android.os.SystemClock.elapsedRealtime() + 60_000
                            codeMessage = "若该邮箱可用于此操作，你将收到验证码。"
                        } catch (error: com.sensorlab.android.account.ApiException) {
                            localError = error.message
                        } finally {
                            sendingCode = false
                        }
                    }
                },
            ) {
                Text(when {
                    sendingCode -> "发送中…"
                    remaining > 0 -> "${remaining} 秒后重发"
                    else -> "发送验证码"
                })
            }
            codeMessage?.let { Text(it) }
        }
        if (mode == 1) {
            Spacer(Modifier.height(Space.s))
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("显示名（可选）") },
                singleLine = true,
                enabled = !state.busy && !resetting,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (mode == 0 && resetComplete) Text("密码已重置，请用新密码登录。")
        localError?.let { error ->
            Spacer(Modifier.height(Space.s))
            ErrorState(error)
        }
        Spacer(Modifier.height(Space.l))
        if (!state.accountServiceConfigured) {
            InfoLine(
                text = "未配置 HTTPS 账号服务，暂无法登录或注册",
                detail = "请使用已配置账号服务的在线安装包。登录并取得授权后才能使用功能。",
                tone = LabTone.Warn,
                icon = LabIcon.Info,
            )
        }
        if (state.busy || resetting) {
            LoadingState(state.busyLabel ?: "处理中…")
        } else {
            LabButton(
                text = listOf("登录", "创建账号并登录", "重置密码")[mode],
                enabled = state.accountServiceConfigured && !sendingCode,
                onClick = {
                    val error = validateForm(mode, email, password)
                        ?: if (mode != 0 && emailCode.length != 6) "请输入 6 位邮箱验证码" else null
                    localError = error
                    if (error == null) {
                        val cleanEmail = email.trim()
                        val cleanPassword = password
                        val cleanDisplayName = displayName.trim()
                        scope.launch {
                            if (mode == 0) {
                                AccountManager.login(context, cleanEmail, cleanPassword)
                            } else if (mode == 1) {
                                AccountManager.register(context, cleanEmail, cleanPassword, cleanDisplayName, emailCode)
                            } else {
                                resetting = true
                                try {
                                    AccountManager.resetPassword(cleanEmail, cleanPassword, emailCode)
                                    password = ""
                                    mode = 0
                                    localError = null
                                    resetComplete = true
                                } catch (error: com.sensorlab.android.account.ApiException) {
                                    localError = error.message
                                } finally {
                                    resetting = false
                                }
                            }
                        }
                    }
                },
                fill = true,
                icon = LabIcon.Shield,
            )
        }
    }
    Spacer(Modifier.height(Space.section))
    GlassPanel {
        SectionHeader(title = "账号与授权", subtitle = "注册 ≠ 自动授权", icon = LabIcon.Info)
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "还没有授权？",
            detail = "邮箱验证后即可注册和登录。进入「模块权限」申请所需模块，审批后刷新权限即可使用。",
            tone = LabTone.Info,
        )
        Spacer(Modifier.height(Space.xs))
        InfoLine(
            text = "账号与采集数据分离",
            detail = "登录只用于授权与设备绑定；传感器、相机与 GNSS 采集数据默认只保存在本机，不会随登录自动上传。" +
                "云存储能力后续单独上线，届时由用户逐次确认。",
            tone = LabTone.Info,
        )
        Spacer(Modifier.height(Space.xs))
        InfoLine(
            text = "忘记密码？",
            detail = "当前 MVP 未开放邮箱找回，请联系管理员通过服务器 CLI 重置密码（后续在个人中心补充修改密码入口）。",
            tone = LabTone.Warn,
            icon = LabIcon.Warning,
        )
    }
}

// =============================================================================================
// Online edition: signed in
// =============================================================================================

@Composable
private fun SignedInBody(state: AccountState, context: android.content.Context, scope: CoroutineScope) {
    val claims = state.claims
    val planText = planLabel(state.plan)
    val statusTone = when {
        !state.licensed -> LabTone.Warn
        claims != null -> LabTone.Ok
        else -> LabTone.Info
    }
    val expiryText = when {
        claims != null -> formatEpoch(claims.expiresAt)
        !state.entitlementSummary?.expiresAt.isNullOrBlank() -> formatServerTime(state.entitlementSummary?.expiresAt)
        else -> "未授权"
    }

    HeroPanel(
        eyebrow = "已登录",
        title = state.user?.displayName?.takeIf { it.isNotBlank() } ?: state.user?.email ?: "账号",
        subtitle = (state.user?.email ?: "-") + " · 设备 " + state.deviceName,
        status = { StatusPill(if (state.licensed) planText else "未授权", statusTone, compact = true) },
        content = {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                DisplayStat(
                    label = "授权套餐",
                    value = planText,
                    modifier = Modifier.weight(1f),
                    tone = statusTone,
                    hint = when {
                        claims != null -> "签名已验签"
                        state.licensed -> "待在线验签"
                        else -> "由管理员授权"
                    },
                )
                DisplayStat(
                    label = "已绑定设备",
                    value = state.devices.size.toString(),
                    unit = "台",
                    modifier = Modifier.weight(1f),
                    hint = "当前设备 ID " + (state.deviceId?.toString() ?: "-"),
                )
            }
        },
        actions = {
            PillAction(
                text = "在线校验授权",
                onClick = { scope.launch { AccountManager.validateLicense(context) } },
                enabled = !state.busy,
                icon = LabIcon.Shield,
                modifier = Modifier.weight(1f).heightIn(min = Sizes.touch),
            )
            PillAction(
                text = "刷新",
                onClick = { scope.launch { AccountManager.refresh(context) } },
                primary = false,
                enabled = !state.busy,
                icon = LabIcon.Refresh,
                modifier = Modifier.heightIn(min = Sizes.touch),
            )
        },
    )
    if (state.busy) {
        Spacer(Modifier.height(Space.s))
        LoadingState(state.busyLabel ?: "处理中…")
    }

    // ---- licensing -------------------------------------------------------------------------
    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "授权状态",
        subtitle = if (claims != null) "RSA-PSS-SHA256 签名验签通过" else "尚未完成在线验签",
        icon = LabIcon.Shield,
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        KeyValueRow(
            label = "验签结果",
            value = when {
                claims != null -> "通过"
                state.entitlementError != null -> "未通过"
                else -> "待校验"
            },
            tone = when {
                claims != null -> LabTone.Ok
                state.entitlementError != null -> LabTone.Bad
                else -> LabTone.Neutral
            },
        )
        KeyValueRow(label = "套餐", value = planText, tone = statusTone)
        KeyValueRow(label = "到期", value = expiryText)
        KeyValueRow(
            label = "授权来源",
            value = when (state.entitlementSource) {
                "server" -> "在线签发"
                "cache" -> "本机缓存（离线）"
                else -> "-"
            },
        )
        KeyValueRow(label = "设备 ID", value = state.deviceId?.toString() ?: "未绑定")
        KeyValueRow(
            label = "最近校验",
            value = if (state.lastVerifiedAtMillis > 0L) Fmt.localTime(state.lastVerifiedAtMillis) else "从未",
        )
        if (state.features.isNotEmpty()) {
            Spacer(Modifier.height(Space.m))
            Text("授权功能", style = LabType.eyebrow, color = LocalLabColors.current.textTertiary)
            Spacer(Modifier.height(Space.xs))
            ChipRow(state.features.map { featureLabel(it) to LabTone.Ok })
        }
        state.entitlementError?.let { reason ->
            Spacer(Modifier.height(Space.s))
            InfoLine(
                text = "授权提示",
                detail = reason,
                tone = LabTone.Warn,
                icon = LabIcon.Warning,
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "离线可用至授权到期",
            detail = "授权令牌由服务器 RSA-PSS-SHA256 签名，客户端使用 APK 内置公钥离线验签；" +
                "签名通过后缓存到本机，断网时仍可继续使用至 exp（默认离线宽限期 7 天）。到期后需联网重新校验。",
            tone = LabTone.Info,
        )
    }

    // ---- devices ---------------------------------------------------------------------------
    Spacer(Modifier.height(Space.section))
    SectionHeader(
        title = "设备绑定",
        subtitle = "同一账号可绑定多台设备",
        icon = LabIcon.Chip,
        actionLabel = "刷新",
        onAction = { if (!state.busy) scope.launch { AccountManager.refresh(context) } },
    )
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        if (state.devices.isEmpty()) {
            EmptyState(
                title = "暂无设备记录",
                message = "登录成功后会自动绑定当前设备；若尚未同步，请点击「刷新」。",
                icon = LabIcon.Chip,
            )
        } else {
            state.devices.forEachIndexed { index, device ->
                if (index > 0) {
                    Spacer(Modifier.height(Space.s))
                    GlassDivider()
                    Spacer(Modifier.height(Space.s))
                }
                DeviceRow(device, device.id == state.deviceId)
            }
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "设备由登录自动绑定",
            detail = "设备指纹为 SHA-256(ANDROID_ID + 厂商 + 型号 + 品牌 + 包名)，不采集 IMEI / 序列号；" +
                "解绑设备需在平台后台或后续个人中心操作，解绑后该设备无法继续在线校验授权。",
            tone = LabTone.Info,
        )
    }

    // ---- account info ----------------------------------------------------------------------
    Spacer(Modifier.height(Space.section))
    SectionHeader(title = "账号信息", icon = LabIcon.Overview)
    Spacer(Modifier.height(Space.s))
    GlassPanel {
        KeyValueRow(label = "邮箱", value = state.user?.email ?: "-", mono = false)
        KeyValueRow(label = "显示名", value = state.user?.displayName?.takeIf { it.isNotBlank() } ?: "未设置", mono = false)
        KeyValueRow(label = "角色", value = roleLabel(state.user?.role), mono = false)
        KeyValueRow(label = "邮箱验证", value = if (state.user?.emailVerified == true) "已验证" else "未验证")
        KeyValueRow(label = "注册时间", value = formatServerTime(state.user?.createdAt))
        KeyValueRow(label = "API 地址", value = state.apiBase, mono = true)
        KeyValueRow(label = "设备指纹", value = state.deviceFingerprint.take(16) + "…", mono = true)
        Spacer(Modifier.height(Space.l))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            LabButton(
                text = "刷新账号",
                onClick = { scope.launch { AccountManager.refreshMe(context) } },
                variant = LabButtonVariant.Secondary,
                enabled = !state.busy,
                icon = LabIcon.Refresh,
                modifier = Modifier.weight(1f),
            )
            LabButton(
                text = "退出登录",
                onClick = { scope.launch { AccountManager.logout(context) } },
                variant = LabButtonVariant.Danger,
                enabled = !state.busy,
                icon = LabIcon.Close,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(Space.s))
        InfoLine(
            text = "退出登录会清除本机令牌",
            detail = "退出登录会调用 /v1/auth/logout 吊销 refresh token，并清除本机 access/refresh token 与签名授权缓存；" +
                "再次登录后重新验证授权。退出登录不会删除任何采集数据。",
            tone = LabTone.Warn,
            icon = LabIcon.Warning,
        )
    }
    Spacer(Modifier.height(Space.section))
    InfoLine(
        text = "账号与采集数据分离",
        detail = "平台账号只用于授权和设备绑定；所有传感器 / 相机 / GNSS 数据保存在 App 私有目录，登录与授权校验不会上传任何采集数据。",
        tone = LabTone.Info,
        icon = LabIcon.Shield,
    )
}

// =============================================================================================
// small pieces
// =============================================================================================

@Composable
private fun NoticeCard(notice: AccountNotice) {
    val tone = toneOf(notice.tone)
    val icon = iconOf(notice.tone)
    if (notice.detail.isNullOrBlank()) {
        InfoNote(text = notice.text, tone = tone, icon = icon)
    } else {
        InfoLine(text = notice.text, detail = notice.detail, detailTitle = "详细信息", tone = tone, icon = icon)
    }
}

@Composable
private fun DeviceRow(device: AccountDevice, current: Boolean) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    device.name.takeIf { it.isNotBlank() } ?: "未命名设备",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    device.platform + " · ID " + device.id + " · " + device.fingerprintHash.take(12) + "…",
                    style = LabType.monoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(Space.s))
            when {
                device.revoked -> TagChip("已解绑", LabTone.Bad)
                current -> TagChip("当前设备", LabTone.Ok)
                else -> TagChip("已绑定", LabTone.Info)
            }
        }
        Spacer(Modifier.height(Space.xxs))
        Text(
            "最近活跃 " + formatServerTime(device.lastSeenAt) + " · 绑定于 " + formatServerTime(device.createdAt),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun toneOf(tone: AccountNoticeTone): LabTone = when (tone) {
    AccountNoticeTone.Ok -> LabTone.Ok
    AccountNoticeTone.Warn -> LabTone.Warn
    AccountNoticeTone.Bad -> LabTone.Bad
    AccountNoticeTone.Info -> LabTone.Info
}

private fun iconOf(tone: AccountNoticeTone): LabIcon = when (tone) {
    AccountNoticeTone.Ok -> LabIcon.Check
    AccountNoticeTone.Warn, AccountNoticeTone.Bad -> LabIcon.Warning
    AccountNoticeTone.Info -> LabIcon.Info
}

private fun validateForm(mode: Int, email: String, password: String): String? {
    val clean = email.trim()
    if (clean.isEmpty()) return "请输入邮箱"
    val at = clean.indexOf('@')
    if (at <= 0 || at == clean.lastIndex || !clean.substring(at + 1).contains('.')) return "邮箱格式不正确"
    if (password.isEmpty()) return "请输入密码"
    if (mode != 0 && password.length !in 12..256) return "密码需为 12 至 256 位"
    return null
}

private fun planLabel(plan: String?): String = when (plan) {
    "offline" -> "离线版"
    "standard" -> "标准版"
    "pro" -> "专业版"
    "trial" -> "试用"
    null, "" -> "无"
    else -> plan
}

internal fun featureLabel(key: String): String = when (key) {
    "core" -> "基础采集"
    "calibration" -> "相机标定"
    "quality" -> "质量分析"
    "reports" -> "报告导出"
    "gnss_ppk" -> "GNSS 定位与融合"
    "ins_fusion" -> "组合导航"
    else -> key
}

private fun roleLabel(role: String?): String = when (role) {
    "admin" -> "管理员"
    "user" -> "普通用户"
    null, "" -> "-"
    else -> role
}

/** epoch seconds -> local "yyyy-MM-dd HH:mm". */
private fun formatEpoch(epochSeconds: Long): String {
    if (epochSeconds <= 0L) return "未知"
    val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.SIMPLIFIED_CHINESE)
    format.timeZone = java.util.TimeZone.getDefault()
    return format.format(java.util.Date(epochSeconds * 1000L))
}

/** Server timestamps are UTC ("YYYY-MM-DD HH:MM:SS" or ISO-8601); render local time. */
private fun formatServerTime(raw: String?): String {
    if (raw.isNullOrBlank()) return "-"
    val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd HH:mm:ss")
    for (pattern in patterns) {
        val parsed = runCatching {
            val parser = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
            parser.timeZone = java.util.TimeZone.getTimeZone("UTC")
            parser.parse(raw)
        }.getOrNull() ?: continue
        val output = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.SIMPLIFIED_CHINESE)
        output.timeZone = java.util.TimeZone.getDefault()
        return output.format(parsed)
    }
    return raw
}
