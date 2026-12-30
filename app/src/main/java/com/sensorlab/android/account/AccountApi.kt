package com.sensorlab.android.account

import com.sensorlab.android.BuildConfig
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * Minimal SensorLab platform API client.
 *
 * Deliberately dependency free: plain [HttpURLConnection] + org.json, no OkHttp / Retrofit /
 * kotlinx.serialization. Every failure is translated into an [ApiException] with a Chinese
 * message so the UI never has to inspect HTTP status codes.
 *
 * Endpoints (sensorlab_platform/docs/API.md):
 *  POST /v1/auth/register   {email,password,display_name,email_code}
 *  POST /v1/auth/login      {email,password,device{name,platform,fingerprint_hash}}
 *  POST /v1/auth/refresh    {refresh_token}
 *  POST /v1/auth/logout     {refresh_token}
 *  GET  /v1/me              Bearer
 *  GET  /v1/devices         Bearer
 *  POST /v1/license/validate {device_id,platform,app_version}  Bearer
 *  GET  /v1/license/public-key (kept as a fallback; the app verifies with the bundled asset)
 */
class AccountApi(baseUrl: String = BuildConfig.ACCOUNT_API_BASE) {

    val baseUrl: String = normalizeBaseUrl(baseUrl)

    // -----------------------------------------------------------------------------------------
    // auth
    // -----------------------------------------------------------------------------------------

    fun sendRegistrationCode(email: String) {
        request("POST", "/v1/auth/register/email-code", JSONObject().put("email", email), null)
    }

    fun sendPasswordResetCode(email: String) {
        request("POST", "/v1/auth/password-reset/email-code", JSONObject().put("email", email), null)
    }

    fun resetPassword(email: String, password: String, emailCode: String) {
        val body = JSONObject().put("email", email).put("password", password).put("email_code", emailCode)
        request("POST", "/v1/auth/password-reset", body, null)
    }

    fun register(email: String, password: String, displayName: String, emailCode: String): AccountUser {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
            .put("display_name", displayName)
            .put("email_code", emailCode)
        val response = request("POST", "/v1/auth/register", body, accessToken = null)
        return parse { AccountJson.user(response.getJSONObject("user")) }
    }

    fun login(email: String, password: String, device: DeviceIdentityPayload): LoginResult {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
            .put(
                "device",
                JSONObject()
                    .put("name", device.name)
                    .put("platform", device.platform)
                    .put("fingerprint_hash", device.fingerprintHash),
            )
        val response = request("POST", "/v1/auth/login", body, accessToken = null)
        return parse {
            LoginResult(
                user = AccountJson.user(response.getJSONObject("user")),
                tokens = AccountJson.tokens(response.getJSONObject("tokens")),
                deviceId = response.longOrNull("device_id"),
                entitlement = response.optJSONObject("entitlement")?.let { AccountJson.entitlementSummary(it) },
            )
        }
    }

    fun refresh(refreshToken: String): RefreshResult {
        val body = JSONObject().put("refresh_token", refreshToken)
        val response = request("POST", "/v1/auth/refresh", body, accessToken = null)
        return parse {
            RefreshResult(
                user = AccountJson.user(response.getJSONObject("user")),
                tokens = AccountJson.tokens(response.getJSONObject("tokens")),
                deviceId = response.longOrNull("device_id"),
            )
        }
    }

    /** Best effort: the server only needs to revoke the refresh token. */
    fun logout(refreshToken: String) {
        val body = JSONObject().put("refresh_token", refreshToken)
        request("POST", "/v1/auth/logout", body, accessToken = null)
    }

    // -----------------------------------------------------------------------------------------
    // account / devices
    // -----------------------------------------------------------------------------------------

    fun me(accessToken: String): MeResult {
        val response = request("GET", "/v1/me", body = null, accessToken = accessToken)
        return parse {
            MeResult(
                user = AccountJson.user(response.getJSONObject("user")),
                entitlement = AccountJson.entitlementSummary(response.optJSONObject("entitlement")),
                devices = AccountJson.devices(response.optJSONArray("devices")),
            )
        }
    }

    fun devices(accessToken: String): List<AccountDevice> {
        val response = request("GET", "/v1/devices", body = null, accessToken = accessToken)
        return parse { AccountJson.devices(response.optJSONArray("devices")) }
    }

    fun moduleRequests(token: String): List<ModuleRequest> {
        return parse {
            val items = request("GET", "/v1/module-requests", null, token).getJSONArray("requests")
            List(items.length()) { index ->
                val item = items.getJSONObject(index)
                ModuleRequest(
                    id = item.getLong("id"),
                    feature = item.getString("feature"),
                    status = item.getString("status"),
                    purpose = item.getString("purpose"),
                    reason = item.stringOrNull("reason"),
                )
            }
        }
    }

    fun submitModuleRequests(token: String, features: Set<String>, purpose: String) {
        val body = JSONObject().put("features", org.json.JSONArray(features.toList())).put("purpose", purpose)
        request("POST", "/v1/module-requests", body, token)
    }

    fun withdrawModuleRequest(token: String, id: Long) {
        request("POST", "/v1/module-requests/$id/withdraw", null, token)
    }

    // -----------------------------------------------------------------------------------------
    // licence
    // -----------------------------------------------------------------------------------------

    fun validateLicense(accessToken: String, deviceId: Long?, appVersion: String): LicenseValidation {
        val body = JSONObject()
            .put("device_id", deviceId ?: JSONObject.NULL)
            .put("platform", DeviceIdentity.PLATFORM)
            .put("app_version", appVersion)
        val response = request("POST", "/v1/license/validate", body, accessToken = accessToken)
        return parse {
            val token = response.stringOrNull("entitlement")
                ?: throw JSONException("missing entitlement token")
            LicenseValidation(
                token = token,
                plan = response.stringOrNull("plan"),
                features = response.stringList("features"),
                expiresAt = response.stringOrNull("expires_at"),
                offlineGraceDays = response.longOrNull("offline_grace_days")?.toInt(),
            )
        }
    }

    /** Fallback only: the app normally reads assets/entitlement_public.pem. */
    fun publicKey(): String = requestText("GET", "/v1/license/public-key", accessToken = null).trim()

    // -----------------------------------------------------------------------------------------
    // transport
    // -----------------------------------------------------------------------------------------

    private fun request(method: String, path: String, body: JSONObject?, accessToken: String?): JSONObject {
        val text = requestText(method, path, accessToken = accessToken, jsonBody = body)
        if (text.isBlank()) return JSONObject()
        return try {
            JSONObject(text)
        } catch (error: JSONException) {
            throw ApiException(ApiErrorKind.Parse, "服务端响应格式异常", serverDetail = error.message)
        }
    }

    private fun requestText(
        method: String,
        path: String,
        accessToken: String?,
        jsonBody: JSONObject? = null,
    ): String {
        if (baseUrl.isBlank()) {
            throw ApiException(ApiErrorKind.Network, "此安装包尚未配置 HTTPS 账号服务，无法登录或获取授权")
        }
        val url = try {
            URL(baseUrl + path)
        } catch (error: Exception) {
            throw ApiException(ApiErrorKind.Network, "服务器地址不合法：$baseUrl", serverDetail = error.message)
        }
        if (url.protocol != "https" || url.host.isBlank() || url.userInfo != null) {
            throw ApiException(ApiErrorKind.Network, "账号服务需要有效的 HTTPS 地址")
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "identity")
                if (accessToken != null) {
                    setRequestProperty("Authorization", "Bearer $accessToken")
                }
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (jsonBody != null) {
                connection.outputStream.use { stream ->
                    stream.write(jsonBody.toString().toByteArray(Charsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val stream: InputStream? = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let { readAll(it) }.orEmpty()
            if (status !in 200..299) throw httpError(status, text)
            return text
        } catch (error: ApiException) {
            throw error
        } catch (error: SocketTimeoutException) {
            throw ApiException(ApiErrorKind.Timeout, "连接服务器超时，请检查网络后重试", serverDetail = error.message)
        } catch (error: UnknownHostException) {
            throw ApiException(ApiErrorKind.Network, "无法解析服务器地址，请检查网络", serverDetail = error.message)
        } catch (error: IOException) {
            throw ApiException(ApiErrorKind.Network, "网络连接失败，请检查网络后重试", serverDetail = error.message)
        } catch (error: Exception) {
            throw ApiException(ApiErrorKind.Network, "网络请求失败：${error.javaClass.simpleName}", serverDetail = error.message)
        } finally {
            connection?.disconnect()
        }
    }

    private fun readAll(stream: InputStream): String {
        stream.use { input ->
            val buffer = ByteArray(8 * 1024)
            val output = java.io.ByteArrayOutputStream()
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            return output.toString("UTF-8")
        }
    }

    /** Maps HTTP failures to the shared [ApiException] vocabulary + Chinese user messages. */
    private fun httpError(status: Int, bodyText: String): ApiException {
        val detail = runCatching { JSONObject(bodyText).stringOrNull("detail") }.getOrNull()
        val kind = when (status) {
            400, 422 -> ApiErrorKind.BadRequest
            401 -> ApiErrorKind.Unauthorized
            403 -> ApiErrorKind.Forbidden
            404 -> ApiErrorKind.NotFound
            409 -> ApiErrorKind.Conflict
            429 -> ApiErrorKind.RateLimited
            in 500..599 -> ApiErrorKind.Server
            else -> ApiErrorKind.Server
        }
        val message = when (kind) {
            ApiErrorKind.Unauthorized -> "登录已过期，请重新登录"
            ApiErrorKind.Forbidden -> detail ?: "没有权限：账号可能未授权或被禁用"
            ApiErrorKind.NotFound -> "接口不存在（HTTP 404），请确认客户端与服务器版本一致"
            ApiErrorKind.Conflict -> detail ?: "该邮箱已注册，请直接登录"
            ApiErrorKind.BadRequest -> detail ?: "请求参数不合法（HTTP $status）"
            ApiErrorKind.RateLimited -> "请求过于频繁，请稍后再试"
            ApiErrorKind.Server -> "服务器暂时不可用，请稍后重试（HTTP $status）"
            else -> "请求失败（HTTP $status）"
        }
        return ApiException(kind, message, status, detail)
    }

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (error: JSONException) {
        throw ApiException(ApiErrorKind.Parse, "服务端返回数据格式异常", serverDetail = error.message)
    }

    private fun normalizeBaseUrl(raw: String): String {
        val text = raw.trim().trimEnd('/')
        return text.ifEmpty { BuildConfig.ACCOUNT_API_BASE.trim().trimEnd('/') }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 15_000
        fun normalize(baseUrl: String): String = baseUrl.trim().trimEnd('/')
    }
}


data class ModuleRequest(
    val id: Long,
    val feature: String,
    val status: String,
    val purpose: String,
    val reason: String?,
)
