package com.sensorlab.android.account

import org.json.JSONArray
import org.json.JSONObject

/**
 * Account / licensing data model for the SensorLab platform (see sensorlab_platform/docs/API.md).
 *
 * Everything here is plain Kotlin + org.json: the Android client intentionally keeps zero
 * third-party networking / serialisation dependencies (only HttpURLConnection + org.json).
 */

/** Platform account returned by the /v1/auth endpoints and /v1/me. */
data class AccountUser(
    val id: Long,
    val email: String,
    val displayName: String,
    val role: String,
    val emailVerified: Boolean,
    val createdAt: String?,
)

/** Access + refresh token pair. The refresh token is rotated by the server on every refresh. */
data class TokenPair(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String,
    val expiresInSec: Long,
)

/** Server side entitlement summary (what the admin granted), before a signed token is issued. */
data class EntitlementSummary(
    val licensed: Boolean,
    val plan: String?,
    val features: List<String>,
    val expiresAt: String?,
)

/** A device bound to the account (GET /v1/me, GET /v1/devices). */
data class AccountDevice(
    val id: Long,
    val name: String,
    val platform: String,
    val fingerprintHash: String,
    val lastSeenAt: String?,
    val createdAt: String?,
    val revoked: Boolean,
)

data class LoginResult(
    val user: AccountUser,
    val tokens: TokenPair,
    val deviceId: Long?,
    val entitlement: EntitlementSummary?,
)

data class RefreshResult(
    val user: AccountUser,
    val tokens: TokenPair,
    val deviceId: Long?,
)

data class MeResult(
    val user: AccountUser,
    val entitlement: EntitlementSummary,
    val devices: List<AccountDevice>,
)

/** POST /v1/license/validate response (the entitlement token is signed, see EntitlementVerifier). */
data class LicenseValidation(
    val token: String,
    val plan: String?,
    val features: List<String>,
    val expiresAt: String?,
    val offlineGraceDays: Int?,
)

/** Entitlement token cached on disk. The payload is only trusted after signature verification. */
data class StoredEntitlement(
    val token: String,
    val payload: String,
    val verifiedAtMillis: Long,
)

/** Coarse error classes so callers can phrase network vs auth vs server problems. */
enum class ApiErrorKind {
    Network,
    Timeout,
    Unauthorized,
    Forbidden,
    NotFound,
    Conflict,
    BadRequest,
    RateLimited,
    Server,
    Parse,
    Unsupported,
}

/** Single exception type for every account API failure; [message] is always user facing Chinese. */
class ApiException(
    val kind: ApiErrorKind,
    override val message: String,
    val httpStatus: Int = 0,
    val serverDetail: String? = null,
) : Exception(message)

// ---------------------------------------------------------------------------------------------
// JSON helpers (shared with the persisted store)
// ---------------------------------------------------------------------------------------------

internal fun JSONObject.stringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val value = optString(key)
    return value.takeIf { it.isNotEmpty() && it != "null" }
}

internal fun JSONObject.longOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return runCatching { getLong(key) }.getOrNull()
}

internal fun JSONObject.boolOr(key: String, fallback: Boolean): Boolean {
    if (!has(key) || isNull(key)) return fallback
    return runCatching { getBoolean(key) }.getOrDefault(fallback)
}

internal fun JSONObject.stringList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    val out = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
        val value = array.optString(i)
        if (value.isNotEmpty()) out.add(value)
    }
    return out
}

internal object AccountJson {

    fun user(obj: JSONObject): AccountUser = AccountUser(
        id = obj.longOrNull("id") ?: 0L,
        email = obj.stringOrNull("email").orEmpty(),
        displayName = obj.stringOrNull("display_name").orEmpty(),
        role = obj.stringOrNull("role").orEmpty(),
        emailVerified = obj.boolOr("email_verified", false),
        createdAt = obj.stringOrNull("created_at"),
    )

    fun userToJson(user: AccountUser): JSONObject = JSONObject()
        .put("id", user.id)
        .put("email", user.email)
        .put("display_name", user.displayName)
        .put("role", user.role)
        .put("email_verified", user.emailVerified)
        .put("created_at", user.createdAt ?: JSONObject.NULL)

    fun tokens(obj: JSONObject): TokenPair = TokenPair(
        accessToken = obj.stringOrNull("access_token").orEmpty(),
        refreshToken = obj.stringOrNull("refresh_token").orEmpty(),
        tokenType = obj.stringOrNull("token_type").orEmpty(),
        expiresInSec = obj.longOrNull("expires_in") ?: 0L,
    )

    fun tokensToJson(tokens: TokenPair): JSONObject = JSONObject()
        .put("access_token", tokens.accessToken)
        .put("refresh_token", tokens.refreshToken)
        .put("token_type", tokens.tokenType)
        .put("expires_in", tokens.expiresInSec)

    fun entitlementSummary(obj: JSONObject?): EntitlementSummary {
        if (obj == null) return EntitlementSummary(false, null, emptyList(), null)
        return EntitlementSummary(
            licensed = obj.boolOr("licensed", false),
            plan = obj.stringOrNull("plan"),
            features = obj.stringList("features"),
            expiresAt = obj.stringOrNull("expires_at"),
        )
    }

    fun entitlementSummaryToJson(summary: EntitlementSummary): JSONObject = JSONObject()
        .put("licensed", summary.licensed)
        .put("plan", summary.plan ?: JSONObject.NULL)
        .put("features", JSONArray(summary.features))
        .put("expires_at", summary.expiresAt ?: JSONObject.NULL)

    fun device(obj: JSONObject): AccountDevice = AccountDevice(
        id = obj.longOrNull("id") ?: 0L,
        name = obj.stringOrNull("name").orEmpty(),
        platform = obj.stringOrNull("platform").orEmpty(),
        fingerprintHash = obj.stringOrNull("fingerprint_hash").orEmpty(),
        lastSeenAt = obj.stringOrNull("last_seen_at"),
        createdAt = obj.stringOrNull("created_at"),
        revoked = obj.boolOr("revoked", false),
    )

    fun deviceToJson(device: AccountDevice): JSONObject = JSONObject()
        .put("id", device.id)
        .put("name", device.name)
        .put("platform", device.platform)
        .put("fingerprint_hash", device.fingerprintHash)
        .put("last_seen_at", device.lastSeenAt ?: JSONObject.NULL)
        .put("created_at", device.createdAt ?: JSONObject.NULL)
        .put("revoked", device.revoked)

    fun devices(array: JSONArray?): List<AccountDevice> {
        if (array == null) return emptyList()
        val out = ArrayList<AccountDevice>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            out.add(device(item))
        }
        return out
    }

    fun devicesToJson(devices: List<AccountDevice>): JSONArray {
        val array = JSONArray()
        devices.forEach { array.put(deviceToJson(it)) }
        return array
    }
}
