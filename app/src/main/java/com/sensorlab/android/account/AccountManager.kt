package com.sensorlab.android.account

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sensorlab.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Tone of a one-shot notice shown in the personal center. */
enum class AccountNoticeTone { Info, Ok, Warn, Bad }

/** One-shot message (result of the last operation) rendered as an InfoLine / ErrorState. */
data class AccountNotice(
    val text: String,
    val tone: AccountNoticeTone = AccountNoticeTone.Info,
    val detail: String? = null,
)

/**
 * Everything the account UI observes. [state] is a Compose snapshot state: screens read
 * AccountManager.state directly and recompose on change, no ViewModel boiler plate needed.
 */
data class AccountState(
    val initialized: Boolean = false,
    val busy: Boolean = false,
    val busyLabel: String? = null,
    val signedIn: Boolean = false,
    val user: AccountUser? = null,
    val deviceId: Long? = null,
    val deviceName: String = "",
    val deviceFingerprint: String = "",
    val apiBase: String = "",
    val entitlementSummary: EntitlementSummary? = null,
    val claims: EntitlementVerifier.Claims? = null,
    val entitlementToken: String? = null,
    val entitlementSource: String? = null,
    val entitlementError: String? = null,
    val lastVerifiedAtMillis: Long = 0L,
    val devices: List<AccountDevice> = emptyList(),
    val notice: AccountNotice? = null,
) {
    /** False for the offline edition: build-time constant, no runtime toggling. */
    val accountEnabled: Boolean get() = BuildConfig.ACCOUNT_ENABLED
    val accountServiceConfigured: Boolean get() = runCatching {
        val uri = java.net.URI(apiBase)
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null
    }.getOrDefault(false)
    val licensed: Boolean get() = verifiedClaimsAt(System.currentTimeMillis() / 1000) != null
    val plan: String? get() = claims?.plan ?: entitlementSummary?.plan
    val features: List<String> get() = claims?.features ?: entitlementSummary?.features ?: emptyList()
    val displayName: String
        get() = user?.displayName?.takeIf { it.isNotBlank() } ?: user?.email ?: "未登录"
}

internal fun AccountState.verifiedClaimsAt(nowSeconds: Long): EntitlementVerifier.Claims? =
    claims?.takeIf {
        signedIn && entitlementSource == "server" && it.expiresAt > nowSeconds &&
            it.subject != null && it.subject == user?.id &&
            it.deviceId != null && it.deviceId == deviceId
    }

/**
 * Account / entitlement session manager (singleton).
 *
 * - offline edition: [BuildConfig.ACCOUNT_ENABLED] is false, every operation is a no-op notice and
 *   no network object is even created, so the APK can never reach the network;
 * - online edition: login / register / refresh / device binding / signed entitlement validation.
 *
 * All IO runs on [Dispatchers.IO]; state is published through Compose snapshot state. A 401 from
 * any authenticated call triggers a single refresh-token rotation retry.
 */
object AccountManager {

    private const val AUTO_REFRESH_MIN_INTERVAL_MS = 30_000L
    private const val MIN_PASSWORD_LENGTH = 12
    private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    private val lock = Any()
    private val refreshLock = Mutex()

    @Volatile
    private var store: AccountStore? = null

    @Volatile
    private var api: AccountApi? = null

    @Volatile
    private var lastRefreshAtMillis: Long = 0L

    /** Compose observable session state. */
    var state by mutableStateOf(AccountState())
        private set

    fun peek(): AccountState = state

    fun hasVerifiedAccess(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
        BuildConfig.ACCOUNT_ENABLED && state.verifiedClaimsAt(nowSeconds) != null

    fun hasFeature(key: String): Boolean =
        BuildConfig.ACCOUNT_ENABLED &&
            state.verifiedClaimsAt(System.currentTimeMillis() / 1000)?.features?.contains(key) == true

    private fun invalidateAuthorization() {
        state = state.copy(claims = null, entitlementToken = null, entitlementSource = null)
        store?.clearEntitlement()
    }

    /** Drops the last notice (called when the user starts editing the form again). */
    fun clearNotice() {
        if (state.notice != null) state = state.copy(notice = null)
    }

    /** Initialises the module. Safe to call from Application.onCreate and/or a composable. */
    fun start(context: Context) {
        if (state.initialized) return
        synchronized(lock) {
            if (state.initialized) return
            val appContext = context.applicationContext ?: context
            applicationContext = appContext
            val accountStore = AccountStore(appContext)
            store = accountStore
            val baseUrl = BuildConfig.ACCOUNT_API_BASE.ifBlank {
                if (BuildConfig.DEBUG) accountStore.apiBaseOverride().orEmpty() else ""
            }
            if (BuildConfig.ACCOUNT_ENABLED) {
                api = AccountApi(baseUrl)
            }
            state = AccountState(
                initialized = true,
                deviceName = DeviceIdentity.deviceName(),
                deviceFingerprint = DeviceIdentity.fingerprintHash(appContext),
                apiBase = baseUrl,
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // session restore
    // ---------------------------------------------------------------------------------------

    /** Restores the persisted session and re-verifies the cached entitlement (no network). */
    suspend fun restore(context: Context): Unit = withContext(Dispatchers.IO) {
        try {
            start(context)
            val appContext = context.applicationContext ?: context
            val accountStore = store ?: return@withContext
            if (!BuildConfig.ACCOUNT_ENABLED) return@withContext

            val user = accountStore.user()
            val tokens = accountStore.tokens()
            if (user == null || tokens == null) {
                state = state.copy(signedIn = false, user = null, deviceId = accountStore.deviceId())
                return@withContext
            }

            val storedEntitlement = accountStore.entitlement()
            var claims: EntitlementVerifier.Claims? = null
            var entitlementError: String? = null
            if (storedEntitlement != null) {
                when (val verdict = EntitlementVerifier.verifyWithAsset(appContext, storedEntitlement.token)) {
                    is EntitlementVerifier.Result.Valid -> claims = verdict.claims
                    is EntitlementVerifier.Result.Invalid -> entitlementError = verdict.reason
                }
            }
            state = state.copy(
                signedIn = true,
                user = user,
                deviceId = accountStore.deviceId(),
                entitlementSummary = accountStore.entitlementSummary(),
                claims = claims,
                entitlementToken = storedEntitlement?.token,
                entitlementSource = if (storedEntitlement != null) "cache" else null,
                entitlementError = entitlementError,
                lastVerifiedAtMillis = storedEntitlement?.verifiedAtMillis ?: 0L,
                devices = accountStore.devices(),
            )
        } catch (error: Exception) {
            // Restore must never crash the app: keep the session signed out and explain it.
            state = state.copy(
                signedIn = false,
                notice = AccountNotice(
                    "本机账号缓存读取失败",
                    AccountNoticeTone.Warn,
                    "缓存可能已损坏，请重新登录。详情：${error.javaClass.simpleName}: ${error.message}",
                ),
            )
        }
    }

    /** Called when the personal center becomes visible: silently syncs at most every 30 s. */
    suspend fun refreshIfStale(context: Context) {
        if (!BuildConfig.ACCOUNT_ENABLED) return
        start(context)
        if (!state.signedIn || state.busy) return
        if (System.currentTimeMillis() - lastRefreshAtMillis < AUTO_REFRESH_MIN_INTERVAL_MS) return
        refresh(context)
    }

    // ---------------------------------------------------------------------------------------
    // auth actions
    // ---------------------------------------------------------------------------------------

    suspend fun login(context: Context, email: String, password: String) {
        start(context)
        if (!BuildConfig.ACCOUNT_ENABLED) {
            notice("离线版不包含账号功能", AccountNoticeTone.Warn, OFFLINE_DETAIL)
            return
        }
        if (state.busy) return
        val cleanEmail = email.trim()
        localCredentialError(cleanEmail, password, forRegistration = false)?.let {
            notice(it, AccountNoticeTone.Bad)
            return
        }
        withContext(Dispatchers.IO) {
            setBusy("登录中")
            try {
                val detail = loginInternal(context, cleanEmail, password)
                notice("登录成功：$cleanEmail", AccountNoticeTone.Ok, detail)
            } catch (error: ApiException) {
                handleApiFailure(error)
            } catch (error: Exception) {
                notice("登录失败：${error.javaClass.simpleName}", AccountNoticeTone.Bad, error.message)
            } finally {
                setBusy(null)
            }
        }
    }

    suspend fun sendRegistrationCode(email: String) = withContext(Dispatchers.IO) {
        apiOrFail().sendRegistrationCode(email.trim())
    }

    suspend fun sendPasswordResetCode(email: String) = withContext(Dispatchers.IO) {
        apiOrFail().sendPasswordResetCode(email.trim())
    }

    suspend fun resetPassword(email: String, password: String, code: String) = withContext(Dispatchers.IO) {
        apiOrFail().resetPassword(email.trim(), password, code)
    }

    suspend fun moduleRequests(): List<ModuleRequest> = withContext(Dispatchers.IO) {
        withAuth { client, token -> client.moduleRequests(token) }
    }

    suspend fun submitModuleRequests(features: Set<String>, purpose: String) = withContext(Dispatchers.IO) {
        withAuth { client, token -> client.submitModuleRequests(token, features, purpose) }
    }

    suspend fun withdrawModuleRequest(id: Long) = withContext(Dispatchers.IO) {
        withAuth { client, token -> client.withdrawModuleRequest(token, id) }
    }

    suspend fun register(context: Context, email: String, password: String, displayName: String, emailCode: String) {
        start(context)
        if (!BuildConfig.ACCOUNT_ENABLED) {
            notice("离线版不包含账号功能", AccountNoticeTone.Warn, OFFLINE_DETAIL)
            return
        }
        if (state.busy) return
        val cleanEmail = email.trim()
        localCredentialError(cleanEmail, password, forRegistration = true)?.let {
            notice(it, AccountNoticeTone.Bad)
            return
        }
        withContext(Dispatchers.IO) {
            setBusy("注册中")
            try {
                apiOrFail().register(cleanEmail, password, displayName.trim(), emailCode)
                val detail = loginInternal(context, cleanEmail, password)
                notice("注册成功，已自动登录：$cleanEmail", AccountNoticeTone.Ok, detail)
            } catch (error: ApiException) {
                handleApiFailure(error)
            } catch (error: Exception) {
                notice("注册失败：${error.javaClass.simpleName}", AccountNoticeTone.Bad, error.message)
            } finally {
                setBusy(null)
            }
        }
    }

    suspend fun logout(context: Context) {
        start(context)
        if (!BuildConfig.ACCOUNT_ENABLED) return
        withContext(Dispatchers.IO) {
            setBusy("退出登录")
            try {
                val accountStore = store
                val refreshToken = accountStore?.tokens()?.refreshToken
                if (!refreshToken.isNullOrBlank()) {
                    // Best effort: even if the server is unreachable the local session is cleared.
                    runCatching { apiOrFail().logout(refreshToken) }
                }
                accountStore?.clearSession()
                lastRefreshAtMillis = 0L
                state = state.copy(
                    signedIn = false,
                    user = null,
                    deviceId = null,
                    entitlementSummary = null,
                    claims = null,
                    entitlementToken = null,
                    entitlementSource = null,
                    entitlementError = null,
                    lastVerifiedAtMillis = 0L,
                    devices = emptyList(),
                    notice = AccountNotice("已退出登录，本机令牌已清除", AccountNoticeTone.Info),
                )
            } finally {
                setBusy(null)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // account refresh / licence validation
    // ---------------------------------------------------------------------------------------

    /** Reloads profile + device list from GET /v1/me (no licence validation). */
    suspend fun refreshMe(context: Context) {
        start(context)
        if (!BuildConfig.ACCOUNT_ENABLED) {
            notice("离线版不联网", AccountNoticeTone.Warn, OFFLINE_DETAIL)
            return
        }
        if (!state.signedIn) {
            notice("请先登录", AccountNoticeTone.Warn)
            return
        }
        if (state.busy) return
        withContext(Dispatchers.IO) {
            setBusy("刷新账号信息")
            try {
                val me = fetchMe()
                applyMe(me)
                lastRefreshAtMillis = System.currentTimeMillis()
                notice(
                    "账号信息已刷新",
                    AccountNoticeTone.Ok,
                    "账号：${me.user.email} · 设备 ${me.devices.size} 台 · 授权：${entitlementStatusText()}",
                )
            } catch (error: ApiException) {
                invalidateAuthorization()
                handleApiFailure(error)
            } catch (error: Exception) {
                invalidateAuthorization()
                notice("刷新失败：${error.javaClass.simpleName}", AccountNoticeTone.Bad, error.message)
            } finally {
                setBusy(null)
            }
        }
    }

    /** Refreshes the profile and then validates the signed entitlement online. */
    suspend fun refresh(context: Context) {
        start(context)
        if (!BuildConfig.ACCOUNT_ENABLED) {
            notice("离线版不联网", AccountNoticeTone.Warn, OFFLINE_DETAIL)
            return
        }
        if (!state.signedIn) {
            notice("请先登录", AccountNoticeTone.Warn)
            return
        }
        if (state.busy) return
        withContext(Dispatchers.IO) {
            setBusy("刷新账号信息")
            var tone = AccountNoticeTone.Ok
            var detail = ""
            try {
                val me = fetchMe()
                applyMe(me)
                detail = "账号：${me.user.email} · 设备 ${me.devices.size} 台"
                try {
                    val validation = fetchValidation()
                    when (val verdict = applyValidation(validation)) {
                        is EntitlementVerifier.Result.Valid -> {
                            detail += " · 授权校验通过（${planLabel(verdict.claims.plan)}）"
                        }
                        is EntitlementVerifier.Result.Invalid -> {
                            tone = AccountNoticeTone.Warn
                            detail += " · 授权校验未通过：${verdict.reason}"
                        }
                    }
                } catch (error: ApiException) {
                    invalidateAuthorization()
                    tone = if (error.kind == ApiErrorKind.Forbidden) AccountNoticeTone.Warn else AccountNoticeTone.Bad
                    detail += " · 在线授权校验失败：${error.message}"
                }
                lastRefreshAtMillis = System.currentTimeMillis()
                notice("账号信息已刷新", tone, detail)
            } catch (error: ApiException) {
                invalidateAuthorization()
                handleApiFailure(error)
            } catch (error: Exception) {
                invalidateAuthorization()
                notice("刷新失败：${error.javaClass.simpleName}", AccountNoticeTone.Bad, error.message)
            } finally {
                setBusy(null)
            }
        }
    }

    /** Reads GET /v1/devices (kept separate so the device card can refresh independently). */
    suspend fun loadDevices(context: Context) {
        start(context)
        if (!BuildConfig.ACCOUNT_ENABLED) return
        if (!state.signedIn || state.busy) return
        withContext(Dispatchers.IO) {
            setBusy("读取设备列表")
            try {
                val devices = withAuth { client, accessToken -> client.devices(accessToken) }
                store?.saveDevices(devices)
                state = state.copy(devices = devices)
                notice("设备列表已更新", AccountNoticeTone.Ok, "共 ${devices.size} 台设备")
            } catch (error: ApiException) {
                handleApiFailure(error)
            } catch (error: Exception) {
                notice("读取设备失败：${error.javaClass.simpleName}", AccountNoticeTone.Bad, error.message)
            } finally {
                setBusy(null)
            }
        }
    }

    /**
     * POST /v1/license/validate + offline RSA-PSS verification of the returned token.
     * The verified claims (plan / features / exp / device_id) are cached for offline use.
     */
    suspend fun validateLicense(context: Context) {
        start(context)
        val appContext = context.applicationContext ?: context
        if (!BuildConfig.ACCOUNT_ENABLED) {
            notice("离线版不联网，无法在线校验授权", AccountNoticeTone.Warn, OFFLINE_DETAIL)
            return
        }
        if (!state.signedIn) {
            notice("请先登录后再校验授权", AccountNoticeTone.Warn)
            return
        }
        if (state.busy) return
        withContext(Dispatchers.IO) {
            setBusy("在线校验授权")
            try {
                val validation = fetchValidation()
                when (val verdict = applyValidation(validation)) {
                    is EntitlementVerifier.Result.Valid -> {
                        val claims = verdict.claims
                        notice(
                            "授权校验通过：${planLabel(claims.plan)}",
                            AccountNoticeTone.Ok,
                            "签名：RSA-PSS-SHA256 验签通过\n" +
                                "套餐：${planLabel(claims.plan)}\n" +
                                "功能：${claims.features.joinToString("、") { featureLabel(it) }.ifEmpty { "无" }}\n" +
                                "到期：${formatEpoch(claims.expiresAt)}\n" +
                                "绑定设备 ID：${claims.deviceId ?: "未绑定"}\n" +
                                "平台：${claims.platform ?: "未知"} · 客户端版本：${claims.appVersion ?: "-"}",
                        )
                    }
                    is EntitlementVerifier.Result.Invalid -> {
                        notice("授权令牌验签失败", AccountNoticeTone.Bad, verdict.reason)
                    }
                }
            } catch (error: ApiException) {
                invalidateAuthorization()
                if (error.kind == ApiErrorKind.Forbidden) {
                    notice("账号尚未获得授权", AccountNoticeTone.Warn, error.message)
                } else {
                    handleApiFailure(error)
                }
            } catch (error: Exception) {
                invalidateAuthorization()
                notice("授权校验失败：${error.javaClass.simpleName}", AccountNoticeTone.Bad, error.message)
            } finally {
                setBusy(null)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // internals
    // ---------------------------------------------------------------------------------------

    /** Login + session persistence + first sync. Returns a human readable detail text. */
    private suspend fun loginInternal(context: Context, email: String, password: String): String {
        val result = apiOrFail().login(email, password, DeviceIdentity.payload(context))
        val accountStore = requireStore()
        accountStore.saveSession(result.tokens, result.user, result.deviceId)
        accountStore.clearEntitlement()
        result.entitlement?.let { accountStore.saveEntitlementSummary(it) }
        state = state.copy(
            signedIn = true,
            user = result.user,
            deviceId = result.deviceId,
            entitlementSummary = result.entitlement,
            claims = null,
            entitlementToken = null,
            entitlementSource = null,
            entitlementError = null,
            lastVerifiedAtMillis = 0L,
            devices = emptyList(),
            notice = null,
        )
        lastRefreshAtMillis = System.currentTimeMillis()

        val detail = StringBuilder()
        detail.append("账号：${result.user.email}")
        if (result.deviceId != null) detail.append(" · 设备 ID：${result.deviceId}")
        try {
            val me = fetchMe()
            applyMe(me)
            detail.append(" · 已同步 ${me.devices.size} 台设备")
        } catch (error: ApiException) {
            detail.append(" · 设备同步失败：${error.message}")
        }
        try {
            val validation = fetchValidation()
            when (val verdict = applyValidation(validation)) {
                is EntitlementVerifier.Result.Valid -> {
                    detail.append(" · 授权已验证（${planLabel(verdict.claims.plan)}）")
                }
                is EntitlementVerifier.Result.Invalid -> {
                    detail.append(" · 授权令牌未通过：${verdict.reason}")
                }
            }
        } catch (error: ApiException) {
            if (error.kind == ApiErrorKind.Forbidden) {
                detail.append(" · 账号尚未获得授权，可在「模块权限」中申请")
            } else {
                detail.append(" · 在线授权校验失败：${error.message}")
            }
        }
        return detail.toString()
    }

    private suspend fun fetchMe(): MeResult = withAuth { client, accessToken -> client.me(accessToken) }

    private suspend fun fetchValidation(): LicenseValidation = withAuth { client, accessToken ->
        client.validateLicense(accessToken, state.deviceId, BuildConfig.VERSION_NAME)
    }

    private fun applyMe(me: MeResult) {
        val accountStore = store
        accountStore?.saveUser(me.user)
        accountStore?.saveDevices(me.devices)
        accountStore?.saveEntitlementSummary(me.entitlement)
        state = state.copy(
            signedIn = true,
            user = me.user,
            devices = me.devices,
            entitlementSummary = me.entitlement,
        )
    }

    /** Verifies + caches a freshly issued token; keeps the previous cached token on failure. */
    private fun applyValidation(validation: LicenseValidation): EntitlementVerifier.Result {
        val appContext = applicationContext
        if (appContext == null) {
            return EntitlementVerifier.Result.Invalid("账号模块尚未初始化")
        }
        val verdict = EntitlementVerifier.verifyWithAsset(appContext, validation.token)
        if (verdict is EntitlementVerifier.Result.Valid) {
            val localDeviceId = state.deviceId
            val claimsDeviceId = verdict.claims.deviceId
            if (claimsDeviceId == null || claimsDeviceId != localDeviceId ||
                verdict.claims.subject == null || verdict.claims.subject != state.user?.id ||
                verdict.claims.expiresAt <= System.currentTimeMillis() / 1000
            ) {
                val reason = "授权绑定的设备与当前设备不一致（授权 ${claimsDeviceId} / 本机 ${localDeviceId}）"
                invalidateAuthorization()
                state = state.copy(entitlementError = reason)
                return EntitlementVerifier.Result.Invalid(reason)
            }
            store?.saveEntitlement(validation.token, verdict.payload, System.currentTimeMillis())
            state = state.copy(
                claims = verdict.claims,
                entitlementToken = validation.token,
                entitlementSource = "server",
                entitlementError = null,
                entitlementSummary = EntitlementSummary(
                    licensed = true,
                    plan = verdict.claims.plan,
                    features = verdict.claims.features,
                    expiresAt = validation.expiresAt,
                ),
                lastVerifiedAtMillis = System.currentTimeMillis(),
            )
        } else if (verdict is EntitlementVerifier.Result.Invalid) {
            invalidateAuthorization()
            state = state.copy(entitlementError = verdict.reason)
        }
        return verdict
    }

    /** Authenticated call with exactly one refresh-token retry on HTTP 401. */
    private suspend fun <T> withAuth(block: suspend (AccountApi, String) -> T): T {
        val client = apiOrFail()
        val accountStore = requireStore()
        val accessToken = accountStore.tokens()?.accessToken
            ?: throw ApiException(ApiErrorKind.Unauthorized, "登录已过期，请重新登录")
        val userId = state.user?.id
        return try {
            block(client, accessToken)
        } catch (error: ApiException) {
            if (error.kind != ApiErrorKind.Unauthorized) throw error
            val retryToken = refreshLock.withLock {
                val current = accountStore.tokens()
                if (current == null || state.user?.id != userId) throw error
                if (current.accessToken != accessToken) return@withLock current.accessToken
                val rotated = try {
                    client.refresh(current.refreshToken)
                } catch (refreshError: ApiException) {
                    if (refreshError.kind == ApiErrorKind.Unauthorized &&
                        accountStore.tokens()?.refreshToken == current.refreshToken
                    ) {
                        clearSession()
                    }
                    throw refreshError
                }
                if (accountStore.tokens()?.refreshToken != current.refreshToken) throw error
                val deviceId = rotated.deviceId ?: state.deviceId
                accountStore.saveSession(rotated.tokens, rotated.user, deviceId)
                state = state.copy(signedIn = true, user = rotated.user, deviceId = deviceId)
                rotated.tokens.accessToken
            }
            block(client, retryToken)
        }
    }

    private fun clearSession() {
        store?.clearSession()
        lastRefreshAtMillis = 0L
        state = state.copy(
            signedIn = false,
            user = null,
            deviceId = null,
            entitlementSummary = null,
            claims = null,
            entitlementToken = null,
            entitlementSource = null,
            entitlementError = null,
            lastVerifiedAtMillis = 0L,
            devices = emptyList(),
        )
    }

    private fun handleApiFailure(error: ApiException) {
        when (error.kind) {
            ApiErrorKind.Unauthorized -> {
                clearSession()
                notice("登录已过期，请重新登录", AccountNoticeTone.Bad, error.serverDetail)
            }
            ApiErrorKind.Forbidden -> notice(error.message, AccountNoticeTone.Warn, error.serverDetail)
            ApiErrorKind.Network, ApiErrorKind.Timeout -> {
                notice(
                    error.message,
                    AccountNoticeTone.Warn,
                    "API 地址：${state.apiBase}\n请确认设备已联网、服务器可访问；离线版不含网络权限。",
                )
            }
            else -> notice(error.message, AccountNoticeTone.Bad, error.serverDetail)
        }
    }

    private fun localCredentialError(email: String, password: String, forRegistration: Boolean): String? {
        if (email.isEmpty()) return "请输入邮箱"
        if (!EMAIL_REGEX.matches(email)) return "邮箱格式不正确"
        if (password.isEmpty()) return "请输入密码"
        if (forRegistration && password.length < MIN_PASSWORD_LENGTH) return "密码至少 $MIN_PASSWORD_LENGTH 位"
        return null
    }

    private fun requireStore(): AccountStore = store
        ?: throw ApiException(ApiErrorKind.Network, "账号模块尚未初始化")

    private fun apiOrFail(): AccountApi {
        if (!BuildConfig.ACCOUNT_ENABLED) {
            throw ApiException(ApiErrorKind.Unsupported, "离线版不包含账号功能")
        }
        return api ?: throw ApiException(ApiErrorKind.Network, "账号模块尚未初始化")
    }

    private fun setBusy(label: String?) {
        state = state.copy(busy = label != null, busyLabel = label)
    }

    private fun notice(text: String, tone: AccountNoticeTone, detail: String? = null) {
        state = state.copy(notice = AccountNotice(text, tone, detail))
    }

    private fun entitlementStatusText(): String = when {
        state.claims != null -> "${planLabel(state.claims?.plan)}（已验签）"
        state.entitlementSummary?.licensed == true -> "${planLabel(state.plan)}（待验签）"
        else -> "未授权"
    }

    /** Application context captured on [start]; used by the pure verification helper. */
    @Volatile
    private var applicationContext: Context? = null

    private fun planLabel(plan: String?): String = when (plan) {
        "offline" -> "离线版"
        "standard" -> "标准版"
        "pro" -> "专业版"
        "trial" -> "试用"
        null, "" -> "无"
        else -> plan
    }

    private fun featureLabel(key: String): String = when (key) {
        "core" -> "基础采集"
        "calibration" -> "相机标定"
        "quality" -> "质量分析"
        "reports" -> "报告导出"
        "gnss_ppk" -> "GNSS 后处理"
        "ins_fusion" -> "INS 融合"
        else -> key
    }

    private fun formatEpoch(epochSeconds: Long): String {
        if (epochSeconds <= 0L) return "未知"
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.SIMPLIFIED_CHINESE)
        format.timeZone = java.util.TimeZone.getDefault()
        return format.format(java.util.Date(epochSeconds * 1000L)) + "（本地时间）"
    }

    private const val OFFLINE_DETAIL =
        "当前安装包为离线版：AndroidManifest 未声明 INTERNET / ACCESS_NETWORK_STATE 权限，" +
            "账号、设备绑定、在线授权与云存储均不可用；所有采集数据只保存在本机。"
}
