package com.sensorlab.android.account

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local persistence for the account session.
 *
 * MVP uses ordinary SharedPreferences (the tokens are short lived access + rotating refresh
 * tokens); the class is the single place that touches storage so a later migration to
 * Android Keystore / EncryptedSharedPreferences only changes this file.
 *
 * Nothing here ever performs network IO.
 */
class AccountStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------------------------------
    // session
    // ---------------------------------------------------------------------------------------

    fun tokens(): TokenPair? = prefs.getString(KEY_TOKENS, null)?.let { raw ->
        runCatching { AccountJson.tokens(JSONObject(raw)) }.getOrNull()
    }

    fun saveSession(tokens: TokenPair, user: AccountUser, deviceId: Long?) {
        prefs.edit()
            .putString(KEY_TOKENS, AccountJson.tokensToJson(tokens).toString())
            .putString(KEY_USER, AccountJson.userToJson(user).toString())
            .putLong(KEY_DEVICE_ID, deviceId ?: NO_DEVICE_ID)
            .putLong(KEY_SAVED_AT_MILLIS, System.currentTimeMillis())
            .apply()
    }

    fun user(): AccountUser? = prefs.getString(KEY_USER, null)?.let { raw ->
        runCatching { AccountJson.user(JSONObject(raw)) }.getOrNull()
    }

    fun saveUser(user: AccountUser) {
        prefs.edit().putString(KEY_USER, AccountJson.userToJson(user).toString()).apply()
    }

    fun deviceId(): Long? = prefs.getLong(KEY_DEVICE_ID, NO_DEVICE_ID).takeIf { it > 0L }

    fun lastSavedAtMillis(): Long = prefs.getLong(KEY_SAVED_AT_MILLIS, 0L)

    // ---------------------------------------------------------------------------------------
    // entitlement (signed token + raw payload, only used after signature verification)
    // ---------------------------------------------------------------------------------------

    fun entitlement(): StoredEntitlement? {
        val token = prefs.getString(KEY_ENTITLEMENT_TOKEN, null) ?: return null
        val payload = prefs.getString(KEY_ENTITLEMENT_PAYLOAD, null) ?: return null
        return StoredEntitlement(
            token = token,
            payload = payload,
            verifiedAtMillis = prefs.getLong(KEY_ENTITLEMENT_VERIFIED_AT, 0L),
        )
    }

    fun saveEntitlement(token: String, payload: String, verifiedAtMillis: Long) {
        prefs.edit()
            .putString(KEY_ENTITLEMENT_TOKEN, token)
            .putString(KEY_ENTITLEMENT_PAYLOAD, payload)
            .putLong(KEY_ENTITLEMENT_VERIFIED_AT, verifiedAtMillis)
            .apply()
    }

    fun clearEntitlement() {
        prefs.edit()
            .remove(KEY_ENTITLEMENT_TOKEN)
            .remove(KEY_ENTITLEMENT_PAYLOAD)
            .remove(KEY_ENTITLEMENT_VERIFIED_AT)
            .remove(KEY_ENTITLEMENT_SUMMARY)
            .apply()
    }

    fun entitlementSummary(): EntitlementSummary? = prefs.getString(KEY_ENTITLEMENT_SUMMARY, null)?.let { raw ->
        runCatching { AccountJson.entitlementSummary(JSONObject(raw)) }.getOrNull()
    }

    fun saveEntitlementSummary(summary: EntitlementSummary) {
        prefs.edit().putString(KEY_ENTITLEMENT_SUMMARY, AccountJson.entitlementSummaryToJson(summary).toString()).apply()
    }

    // ---------------------------------------------------------------------------------------
    // devices cache (personal center can be browsed offline)
    // ---------------------------------------------------------------------------------------

    fun devices(): List<AccountDevice> = prefs.getString(KEY_DEVICES, null)?.let { raw ->
        runCatching { AccountJson.devices(JSONArray(raw)) }.getOrNull()
    } ?: emptyList()

    fun saveDevices(devices: List<AccountDevice>) {
        prefs.edit().putString(KEY_DEVICES, AccountJson.devicesToJson(devices).toString()).apply()
    }

    // ---------------------------------------------------------------------------------------
    // optional API base override (debug / beta ring; empty = BuildConfig.ACCOUNT_API_BASE)
    // ---------------------------------------------------------------------------------------

    fun apiBaseOverride(): String? = prefs.getString(KEY_API_BASE, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setApiBaseOverride(value: String?) {
        val editor = prefs.edit()
        if (value.isNullOrBlank()) editor.remove(KEY_API_BASE) else editor.putString(KEY_API_BASE, value.trim())
        editor.apply()
    }

    // ---------------------------------------------------------------------------------------
    // lifecycle
    // ---------------------------------------------------------------------------------------

    /** Clears tokens + cached account data, keeps the optional API base override. */
    fun clearSession() {
        prefs.edit()
            .remove(KEY_TOKENS)
            .remove(KEY_USER)
            .remove(KEY_DEVICE_ID)
            .remove(KEY_SAVED_AT_MILLIS)
            .remove(KEY_DEVICES)
            .remove(KEY_ENTITLEMENT_TOKEN)
            .remove(KEY_ENTITLEMENT_PAYLOAD)
            .remove(KEY_ENTITLEMENT_VERIFIED_AT)
            .remove(KEY_ENTITLEMENT_SUMMARY)
            .apply()
    }

    private companion object {
        const val PREF_NAME = "sensorlab_account"
        const val KEY_TOKENS = "tokens_json"
        const val KEY_USER = "user_json"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_SAVED_AT_MILLIS = "saved_at_millis"
        const val KEY_ENTITLEMENT_TOKEN = "entitlement_token"
        const val KEY_ENTITLEMENT_PAYLOAD = "entitlement_payload"
        const val KEY_ENTITLEMENT_VERIFIED_AT = "entitlement_verified_at"
        const val KEY_ENTITLEMENT_SUMMARY = "entitlement_summary_json"
        const val KEY_DEVICES = "devices_json"
        const val KEY_API_BASE = "api_base_override"
        const val NO_DEVICE_ID = -1L
    }
}
