package com.sensorlab.android.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.util.Base64

/**
 * JVM unit tests for the offline entitlement verifier.
 *
 * The tests generate an ephemeral RSA key pair at runtime (no private key is ever committed) and
 * sign payloads with RSA-PSS-SHA256 / MGF1 / salt=32 — exactly the scheme used by the platform
 * server — then exercise the same verification code the APK runs.
 */
class EntitlementVerifierTest {

    private val keyPair: KeyPair = generateKeyPair()
    private val publicPem: String = toPem(keyPair)

    private fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        return generator.generateKeyPair()
    }

    private fun toPem(keyPair: KeyPair): String {
        val body = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        val wrapped = body.chunked(64).joinToString("\n")
        return "-----BEGIN PUBLIC KEY-----\n$wrapped\n-----END PUBLIC KEY-----\n"
    }

    private fun sign(payload: ByteArray): ByteArray {
        val signature = Signature.getInstance("RSASSA-PSS")
        signature.initSign(keyPair.private)
        signature.setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
        signature.update(payload)
        return signature.sign()
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun tokenFor(payload: String, signingKeys: KeyPair = keyPair): String {
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("RSASSA-PSS").apply {
            initSign(signingKeys.private)
            setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            update(payloadBytes)
        }.sign()
        return "sigv1.${b64url(payloadBytes)}.${b64url(signature)}"
    }

    private fun claims(
        version: Int = 1,
        issuer: String? = "sensorlab",
        platform: String? = "android",
        expiresAt: Long = 2_000_000_000L,
    ) = EntitlementVerifier.Claims(
        version = version,
        issuer = issuer,
        subject = 7L,
        email = "fixture@example.invalid",
        plan = "pro",
        features = listOf("core", "calibration", "quality", "reports", "gnss_ppk", "ins_fusion"),
        deviceId = 42L,
        platform = platform,
        appVersion = "1.2.0",
        issuedAt = 1_990_000_000L,
        expiresAt = expiresAt,
    )

    // -----------------------------------------------------------------------------------------
    // token parsing
    // -----------------------------------------------------------------------------------------

    @Test
    fun splitTokenDecodesPayloadAndSignature() {
        val payload = """{"v":1,"plan":"pro"}"""
        val token = tokenFor(payload)
        val parts = EntitlementVerifier.splitToken(token)
        assertNotNull(parts)
        assertEquals("sigv1", parts!!.prefix)
        assertEquals(payload, String(parts.payloadBytes, Charsets.UTF_8))
        assertTrue(parts.signatureBytes.isNotEmpty())
    }

    @Test
    fun splitTokenRejectsMalformedInput() {
        assertEquals(null, EntitlementVerifier.splitToken(""))
        assertEquals(null, EntitlementVerifier.splitToken("sigv1.only-two-parts"))
        assertEquals(null, EntitlementVerifier.splitToken("sigv1.@@@.@@@"))
        assertEquals(null, EntitlementVerifier.splitToken("sigv1.."))
    }

    // -----------------------------------------------------------------------------------------
    // RSA-PSS signature
    // -----------------------------------------------------------------------------------------

    @Test
    fun verifiesValidPssSignatureAndRejectsTampering() {
        val payload = """{"v":1,"exp":2000000000,"platform":"android"}""".toByteArray(Charsets.UTF_8)
        val signature = sign(payload)
        assertTrue(EntitlementVerifier.verifySignature(payload, signature, publicPem))

        val tampered = String(payload, Charsets.UTF_8).replace("android", "pcxx").toByteArray(Charsets.UTF_8)
        assertFalse(EntitlementVerifier.verifySignature(tampered, signature, publicPem))
    }

    @Test
    fun rejectsTokenSignedByAnotherKey() {
        val attackerKeys = generateKeyPair()
        val token = tokenFor("""{"v":1,"exp":2000000000,"platform":"android"}""", attackerKeys)
        val result = EntitlementVerifier.verify(
            token,
            publicPem,
            nowSeconds = 1_900_000_000L,
        )
        assertTrue(result is EntitlementVerifier.Result.Invalid)
        assertTrue((result as EntitlementVerifier.Result.Invalid).reason.contains("签名"))
    }

    @Test
    fun rejectsWrongTokenPrefixBeforeParsing() {
        val token = "sigv2.abc.def"
        val result = EntitlementVerifier.verify(token, publicPem, nowSeconds = 1_900_000_000L)
        assertTrue(result is EntitlementVerifier.Result.Invalid)
        assertTrue((result as EntitlementVerifier.Result.Invalid).reason.contains("版本"))
    }

    @Test
    fun bundledAssetPublicKeyIsParseable() {
        // Unit tests run from the module directory (app/).
        val asset = File("src/main/assets/entitlement_public.pem")
        assertTrue("bundled entitlement_public.pem missing: ${asset.absolutePath}", asset.exists())
        val pem = asset.readText(Charsets.US_ASCII)
        val key = EntitlementVerifier.parsePublicKey(pem)
        assertEquals("RSA", key.algorithm)
        assertTrue(key.encoded.size > 256)
    }

    // -----------------------------------------------------------------------------------------
    // claim rules
    // -----------------------------------------------------------------------------------------

    @Test
    fun acceptsValidClaims() {
        val now = 1_900_000_000L
        assertEquals(null, EntitlementVerifier.validateClaims(claims(expiresAt = now + 3600), now, "android"))
    }

    @Test
    fun acceptsClockSkewWithinFiveMinutes() {
        val now = 1_900_000_000L
        // exp 200 s in the past is still tolerated (allowed skew 300 s).
        assertEquals(null, EntitlementVerifier.validateClaims(claims(expiresAt = now - 200), now, "android"))
    }

    @Test
    fun rejectsExpiredBeyondClockSkew() {
        val now = 1_900_000_000L
        val reason = EntitlementVerifier.validateClaims(claims(expiresAt = now - 301), now, "android")
        assertNotNull(reason)
        assertTrue(reason!!.contains("过期"))
    }

    @Test
    fun rejectsWrongPlatform() {
        val reason = EntitlementVerifier.validateClaims(claims(platform = "pc"), 1_900_000_000L, "android")
        assertNotNull(reason)
        assertTrue(reason!!.contains("平台"))
    }

    @Test
    fun rejectsUnsupportedVersion() {
        val reason = EntitlementVerifier.validateClaims(claims(version = 2), 1_900_000_000L, "android")
        assertNotNull(reason)
        assertTrue(reason!!.contains("版本"))
    }

    @Test
    fun rejectsForeignIssuer() {
        val reason = EntitlementVerifier.validateClaims(claims(issuer = "evil"), 1_900_000_000L, "android")
        assertNotNull(reason)
        assertTrue(reason!!.contains("签发方"))
    }

    @Test
    fun rejectsMissingExpiry() {
        val reason = EntitlementVerifier.validateClaims(claims(expiresAt = 0L), 1_900_000_000L, "android")
        assertNotNull(reason)
        assertTrue(reason!!.contains("有效期"))
    }
}
