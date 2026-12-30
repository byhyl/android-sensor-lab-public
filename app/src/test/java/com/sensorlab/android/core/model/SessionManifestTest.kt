package com.sensorlab.android.core.model

import com.sensorlab.android.core.util.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * session_manifest.json 的 schema/version/设备信息单测。
 *
 * SessionManifest 是纯 Kotlin 数据模型（不 import android.*），所以 JSON 输出可直接在 JVM 上断言，
 * 不需要 Android 框架或 instrumented test。
 */
class SessionManifestTest {

    private fun manifest(
        appVersionName: String? = "1.3.0-offline",
        device: JsonValue? = JsonValue.obj(
            "manufacturer" to JsonValue.of("TestCorp"),
            "model" to JsonValue.of("T-01"),
        ),
        profile: SessionProfileRef? = null,
    ): SessionManifest = SessionManifest(
        schemaVersion = SessionContract.MANIFEST_SCHEMA_VERSION,
        appVersion = "1.0",
        sessionId = "S_TEST_001",
        label = "manifest 单测",
        startUtcMillis = 1_700_000_000_000L,
        stopUtcMillis = 1_700_000_001_000L,
        startElapsedRealtimeNanos = 100L,
        stopElapsedRealtimeNanos = 1_000_000_100L,
        durationSeconds = 1.0,
        config = RecordingConfig(label = "manifest 单测"),
        counters = emptyList(),
        rowsPerFile = mapOf("imu/accel.csv" to 10L),
        bytesPerFile = mapOf("imu/accel.csv" to 123L),
        fileSha256 = mapOf("imu/accel.csv" to "a".repeat(64)),
        clockDomains = listOf("CLOCK_BOOTTIME"),
        gnssTimebaseSummary = null,
        cameraTimestampSources = emptyList(),
        integrityEvents = 0,
        completedCleanly = true,
        notes = emptyList(),
        schema = SessionContract.MANIFEST_SCHEMA,
        appVersionName = appVersionName,
        device = device,
        profileId = profile?.id,
        profileName = profile?.name,
        profileSchema = profile?.schema,
    )

    @Test
    fun manifestCarriesSchemaAndVersion() {
        val json = manifest().toJson()
        assertEquals("sensorlab.session/v2", json["schema"]?.asStringOrNull())
        assertEquals(2L, json["schema_version"]?.asLongOrNull() ?: -1L)
        assertTrue(SessionContract.isSupportedManifestSchema(json["schema"]?.asStringOrNull()))
    }

    @Test
    fun manifestCarriesAppVersionNameAndDevice() {
        val json = manifest().toJson()
        assertEquals("1.0", json["app_version"]?.asStringOrNull())
        assertEquals("1.3.0-offline", json["app_version_name"]?.asStringOrNull())
        assertEquals("TestCorp", json["device"]?.get("manufacturer")?.asStringOrNull())
        assertEquals("T-01", json["device"]?.get("model")?.asStringOrNull())
    }

    @Test
    fun nullDeviceAndVersionNameStayExplicitJsonNull() {
        val json = manifest(appVersionName = null, device = null).toJson()
        assertTrue(json["app_version_name"] is JsonValue.Null)
        assertTrue(json["device"] is JsonValue.Null)
    }

    @Test
    fun existingManifestFieldsAreUnchangedAfterRoundTrip() {
        val text = manifest().toJson().toJsonString()
        val parsed = JsonValue.parse(text)
        assertEquals("S_TEST_001", parsed["session_id"]?.asStringOrNull())
        assertEquals("manifest 单测", parsed["label"]?.asStringOrNull())
        assertEquals(10L, parsed["rows_per_file"]?.get("imu/accel.csv")?.asLongOrNull() ?: -1L)
        assertEquals(64, parsed["file_sha256"]?.get("imu/accel.csv")?.asStringOrNull()?.length ?: -1)
        assertTrue(parsed["completed_cleanly"]?.asBooleanOrNull() ?: false)
        assertEquals("CLOCK_BOOTTIME", parsed["clock_domains"]?.asArrayOrNull()?.firstOrNull()?.asStringOrNull())
    }

    @Test
    fun contractConstantsAreStable() {
        assertEquals("session_manifest.json", SessionContract.MANIFEST_FILE)
        assertEquals("sensorlab.session/v2", SessionContract.MANIFEST_SCHEMA)
        assertEquals(2, SessionContract.MANIFEST_SCHEMA_VERSION)
        assertEquals("sensorlab.session/v2", SessionContract.manifestSchemaRef(2))
        assertEquals(2, SessionContract.schemaMajorVersion(SessionContract.MANIFEST_SCHEMA))
        assertEquals(null, SessionContract.schemaMajorVersion(null))
        assertEquals(null, SessionContract.schemaMajorVersion("sensorlab.session/vx"))
        assertEquals(null, SessionContract.schemaMajorVersion("sensorlab.other/v1"))
        assertEquals(1, SessionContract.SIDECAR_SCHEMA_VERSION)
    }

    @Test
    fun manifestSchemaCompatibilityAcceptsLegacyAndCurrentOnly() {
        // v1 时代的旧会话没有 schema 字段，读取方必须按 v1 兼容。
        assertTrue(SessionContract.isSupportedManifestSchema(null))
        assertTrue(SessionContract.isSupportedManifestSchema("sensorlab.session/v1"))
        assertTrue(SessionContract.isSupportedManifestSchema("sensorlab.session/v2"))
        assertFalse(SessionContract.isSupportedManifestSchema("sensorlab.session/v3"))
        assertFalse(SessionContract.isSupportedManifestSchema("not-a-schema"))
    }

    @Test
    fun profileReferenceIsWrittenOnlyWhenProfileSelected() {
        val profileRef = SessionProfileRef(
            id = "quick_imu",
            name = "IMU 快速采集",
            schema = SessionContract.PROFILE_SCHEMA,
        )
        val withProfile = manifest(profile = profileRef).toJson()
        assertEquals("quick_imu", withProfile["profile_id"]?.asStringOrNull())
        assertEquals("IMU 快速采集", withProfile["profile_name"]?.asStringOrNull())
        assertEquals("sensorlab.profile/v1", withProfile["profile_schema"]?.asStringOrNull())

        // 自定义配置：这些字段必须完全缺省，而不是写 null，保持 v2 的“只增字段 + 可选”语义。
        val custom = manifest(profile = null).toJson().asObjectOrNull()
            ?: error("manifest root must be a JSON object")
        assertFalse(custom.containsKey("profile_id"))
        assertFalse(custom.containsKey("profile_name"))
        assertFalse(custom.containsKey("profile_schema"))
    }

    @Test
    fun profileSchemaIsSingleSourceOfTruth() {
        assertEquals("sensorlab.profile/v1", SessionContract.PROFILE_SCHEMA)
        assertEquals("sensorlab.profile/v1", SessionProfileRef(id = "x", name = "y").schema)
        assertEquals(
            "sensorlab.profile/v1",
            com.sensorlab.android.core.recording.RecordingProfile.SCHEMA,
        )
    }

    @Test
    fun manifestWithProfileStillSupportsCurrentSchemaVersion() {
        val json = manifest(
            profile = SessionProfileRef(id = "gnss_ins_quick", name = "GNSS/INS 快速采集"),
        ).toJson()
        assertEquals(SessionContract.MANIFEST_SCHEMA, json["schema"]?.asStringOrNull())
        assertEquals(
            SessionContract.MANIFEST_SCHEMA_VERSION.toLong(),
            json["schema_version"]?.asLongOrNull() ?: -1L,
        )
        assertTrue(SessionContract.isSupportedManifestSchema(json["schema"]?.asStringOrNull()))
    }
}
