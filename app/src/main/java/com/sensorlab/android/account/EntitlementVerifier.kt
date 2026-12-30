package com.sensorlab.android.account

import android.content.Context
import org.json.JSONObject
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

/**
 * Offline verifier for the signed entitlement token issued by POST /v1/license/validate.
 *
 * Token format (see sensorlab_platform/shared/ENTITLEMENT_FORMAT.md):
 *
 *     sigv1.<base64url(canonical payload JSON)>.<base64url(RSA-PSS-SHA256 signature)>
 *
 * The RSA public key shipped in assets/entitlement_public.pem is the only trust anchor; the
 * private key never leaves the server. Verification checks:
 *  - signature (RSA-PSS / MGF1-SHA256 / salt length 32),
 *  - payload version v == 1 and issuer == "sensorlab",
 *  - platform == "android",
 *  - exp > now - 5 min (5 minute clock skew allowance).
 *
 * Everything except [verifyWithAsset] is pure JVM logic, which keeps the crypto and claim rules
 * unit-testable without an Android device.
 */
object EntitlementVerifier {

    const val PLATFORM_ANDROID: String = "android"

    /** The token is considered expired only after exp + this allowance. */
    const val ALLOWED_CLOCK_SKEW_SECONDS: Long = 300L

    private const val TOKEN_PREFIX = "sigv1"
    private const val TOKEN_PARTS = 3
    private const val ISSUER = "sensorlab"
    internal const val PUBLIC_KEY_ASSET = "entitlement_public.pem"

    /** Claims carried inside a verified token. */
    data class Claims(
        val version: Int,
        val issuer: String?,
        val subject: Long?,
        val email: String?,
        val plan: String?,
        val features: List<String>,
        val deviceId: Long?,
        val platform: String?,
        val appVersion: String?,
        val issuedAt: Long,
        val expiresAt: Long,
    )

    sealed class Result {
        /** Signature and claims are valid; [payload] is the raw canonical JSON. */
        data class Valid(val claims: Claims, val payload: String) : Result()

        /** Verification failed; [reason] is a short Chinese explanation for the UI. */
        data class Invalid(val reason: String) : Result()
    }

    internal data class TokenParts(
        val prefix: String,
        val payloadBytes: ByteArray,
        val signatureBytes: ByteArray,
    )

    private val cachedPublicPem = AtomicReference<String?>(null)

    /** Reads (and caches) the built-in public key. Returns null when the asset is missing. */
    fun publicKeyPem(context: Context): String? {
        cachedPublicPem.get()?.let { return it }
        val text = runCatching {
            val appContext = context.applicationContext ?: context
            appContext.assets.open(PUBLIC_KEY_ASSET).bufferedReader(Charsets.US_ASCII).use { it.readText() }
        }.getOrNull()
        if (!text.isNullOrBlank()) cachedPublicPem.compareAndSet(null, text)
        return text ?: cachedPublicPem.get()
    }

    /** Verifies a token against the public key shipped in the APK assets. */
    fun verifyWithAsset(
        context: Context,
        token: String,
        expectedPlatform: String = PLATFORM_ANDROID,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
    ): Result {
        val pem = publicKeyPem(context)
            ?: return Result.Invalid("内置授权公钥缺失（assets/$PUBLIC_KEY_ASSET）")
        return verify(token, pem, expectedPlatform, nowSeconds)
    }

    /** Full verification: token format -> signature -> payload -> claim rules. */
    fun verify(
        token: String,
        publicPem: String,
        expectedPlatform: String = PLATFORM_ANDROID,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
        allowedClockSkewSeconds: Long = ALLOWED_CLOCK_SKEW_SECONDS,
    ): Result {
        val parts = splitToken(token) ?: return Result.Invalid("授权令牌格式错误（应为 sigv1.<payload>.<signature>）")
        if (parts.prefix != TOKEN_PREFIX) return Result.Invalid("不支持的授权令牌版本：${parts.prefix.take(16)}")

        val signatureOk = runCatching {
            verifySignature(parts.payloadBytes, parts.signatureBytes, publicPem)
        }.getOrElse { error ->
            return Result.Invalid("设备不支持 RSA-PSS 验签（${error.javaClass.simpleName}）")
        }
        if (!signatureOk) return Result.Invalid("授权签名校验失败")

        val payload = runCatching { String(parts.payloadBytes, Charsets.UTF_8) }.getOrNull()
            ?: return Result.Invalid("授权内容编码错误")
        val claims = runCatching { parseClaims(JSONObject(payload)) }.getOrElse { error ->
            return Result.Invalid("授权字段缺失或类型错误：${error.message ?: error.javaClass.simpleName}")
        }
        val claimError = validateClaims(claims, nowSeconds, expectedPlatform, allowedClockSkewSeconds)
        if (claimError != null) return Result.Invalid(claimError)
        return Result.Valid(claims, payload)
    }

    /**
     * Claim rules, independent from crypto so they can be unit-tested directly.
     * Returns null when the claims are acceptable, otherwise a short Chinese reason.
     */
    internal fun validateClaims(
        claims: Claims,
        nowSeconds: Long,
        expectedPlatform: String,
        allowedClockSkewSeconds: Long = ALLOWED_CLOCK_SKEW_SECONDS,
    ): String? {
        if (claims.version != 1) return "授权版本不支持（v=${claims.version}）"
        if (claims.issuer != null && claims.issuer != ISSUER) return "授权签发方不匹配（${claims.issuer}）"
        if (claims.platform != expectedPlatform) {
            return "授权平台不匹配（${claims.platform ?: "未声明"}，需要 $expectedPlatform）"
        }
        if (claims.expiresAt <= 0L) return "授权缺少有效期"
        if (claims.expiresAt + allowedClockSkewSeconds < nowSeconds) {
            return "授权已过期（有效期至 ${formatEpochSeconds(claims.expiresAt)}），请联网重新校验"
        }
        return null
    }

    /** Splits and base64url-decodes a token; null when the token is structurally invalid. */
    internal fun splitToken(token: String): TokenParts? {
        val text = token.trim()
        if (text.isEmpty()) return null
        val pieces = text.split(".")
        if (pieces.size != TOKEN_PARTS) return null
        val payload = decodeB64Url(pieces[1]) ?: return null
        val signature = decodeB64Url(pieces[2]) ?: return null
        if (payload.isEmpty() || signature.isEmpty()) return null
        return TokenParts(prefix = pieces[0], payloadBytes = payload, signatureBytes = signature)
    }

    /**
     * RSA-PSS-SHA256 verification. Some providers require the PSS parameters before initVerify,
     * others after; both orders are attempted for robustness across OEM crypto providers.
     */
    internal fun verifySignature(payload: ByteArray, signature: ByteArray, publicPem: String): Boolean {
        val publicKey = parsePublicKey(publicPem)
        var lastError: Exception? = null
        for (algorithm in listOf("RSASSA-PSS", "SHA256withRSA/PSS")) {
            for (paramsFirst in listOf(true, false)) {
                try {
                    val verifier = Signature.getInstance(algorithm)
                    val parameter = PSSParameterSpec(
                        "SHA-256",
                        "MGF1",
                        MGF1ParameterSpec.SHA256,
                        32,
                        1,
                    )
                    if (paramsFirst) {
                        verifier.setParameter(parameter)
                        verifier.initVerify(publicKey)
                    } else {
                        verifier.initVerify(publicKey)
                        verifier.setParameter(parameter)
                    }
                    verifier.update(payload)
                    return verifier.verify(signature)
                } catch (error: Exception) {
                    lastError = error
                }
            }
        }
        throw lastError ?: IllegalStateException("RSA-PSS 不可用")
    }

    internal fun parsePublicKey(publicPem: String): PublicKey {
        val body = publicPem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
        if (body.isEmpty()) throw IllegalArgumentException("empty public key")
        val der = Base64.getDecoder().decode(body)
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
    }

    // ---------------------------------------------------------------------------------------
    // internals
    // ---------------------------------------------------------------------------------------

    private fun parseClaims(json: JSONObject): Claims {
        if (!json.has("v")) throw IllegalArgumentException("缺少 v")
        if (!json.has("exp")) throw IllegalArgumentException("缺少 exp")
        return Claims(
            version = json.getInt("v"),
            issuer = json.stringOrNull("iss"),
            subject = json.longOrNull("sub"),
            email = json.stringOrNull("email"),
            plan = json.stringOrNull("plan"),
            features = json.stringList("features"),
            deviceId = json.longOrNull("device_id"),
            platform = json.stringOrNull("platform"),
            appVersion = json.stringOrNull("app_version"),
            issuedAt = json.longOrNull("iat") ?: 0L,
            expiresAt = json.getLong("exp"),
        )
    }

    private fun decodeB64Url(text: String): ByteArray? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val padded = when (trimmed.length % 4) {
                2 -> "$trimmed=="
                3 -> "$trimmed="
                else -> trimmed
            }
            Base64.getUrlDecoder().decode(padded)
        }.getOrNull()
    }

    /** 2027-01-01 08:00 style local time used in human readable error messages. */
    internal fun formatEpochSeconds(epochSeconds: Long): String {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.SIMPLIFIED_CHINESE)
        format.timeZone = java.util.TimeZone.getDefault()
        return format.format(java.util.Date(epochSeconds * 1000L))
    }
}
