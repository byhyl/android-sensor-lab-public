package com.sensorlab.android.core.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * RecordingProfile（sensorlab.profile/v1）纯 JVM 单测：正常解析、可选字段默认值、缺字段、未知 source、
 * 非法 JSON / schema，以及随 APK 分发的 assets/profiles 示例是否真的能被解析。
 *
 * 不依赖 Android runtime（与解析器实现保持一致），因此可以覆盖真实 asset 文件内容。
 */
class RecordingProfileTest {

    private val fullProfileJson = """
        {
          "schema": "sensorlab.profile/v1",
          "id": "gnss_ins_quick",
          "name": "GNSS/INS 快速采集",
          "description": "测试用完整 profile",
          "duration_s": 60,
          "sources": [
            {"type": "imu", "sensors": ["accel", "gyro", "rotation_vector"], "rate_hz": 100},
            {"type": "gnss", "raw": true, "nmea": true},
            {"type": "camera", "role": "back", "fps": 30},
            {"type": "environment", "channels": ["light", "pressure"], "rate_hz": 10}
          ],
          "post": [{"type": "quality", "report": true}]
        }
    """.trimIndent()

    private fun parseFailure(json: String?): ProfileError = when (val result = RecordingProfile.parse(json)) {
        is ProfileParseResult.Success -> error("expected a parse failure but the profile parsed: " + result.profile.id)
        is ProfileParseResult.Failure -> result.error
    }

    private fun parseSuccess(json: String): RecordingProfile = when (val result = RecordingProfile.parse(json)) {
        is ProfileParseResult.Success -> result.profile
        is ProfileParseResult.Failure -> error("expected success but got " + result.error.code + ": " + result.error.message)
    }

    // ------------------------------------------------------------------------------------------
    // 正常路径
    // ------------------------------------------------------------------------------------------

    @Test
    fun fullProfileParsesEverySourceType() {
        val profile = parseSuccess(fullProfileJson)
        assertEquals("sensorlab.profile/v1", profile.schema)
        assertEquals("gnss_ins_quick", profile.id)
        assertEquals("GNSS/INS 快速采集", profile.name)
        assertEquals("测试用完整 profile", profile.description)
        assertNotNull(profile.durationSeconds)
        assertEquals(60.0, profile.durationSeconds!!, 0.0)

        assertEquals(4, profile.sources.size)

        val imu = profile.sources[0] as ProfileSource.Imu
        assertEquals("imu", imu.type)
        assertEquals(listOf("accel", "gyro", "rotation_vector"), imu.sensors)
        assertEquals(100.0, imu.rateHz!!, 0.0)

        val gnss = profile.sources[1] as ProfileSource.Gnss
        assertEquals("gnss", gnss.type)
        assertTrue(gnss.raw)
        assertTrue(gnss.nmea)

        val camera = profile.sources[2] as ProfileSource.Camera
        assertEquals("camera", camera.type)
        assertEquals(ProfileSource.Camera.ROLE_BACK, camera.role)
        assertEquals(30.0, camera.fps!!, 0.0)

        val environment = profile.sources[3] as ProfileSource.Environment
        assertEquals("environment", environment.type)
        assertEquals(listOf("light", "pressure"), environment.channels)
        assertEquals(10.0, environment.rateHz!!, 0.0)

        assertEquals(1, profile.post.size)
        assertEquals(ProfilePostStep.TYPE_QUALITY, profile.post[0].type)
        assertTrue(profile.post[0].report)
    }

    @Test
    fun toJsonRoundTripPreservesProfile() {
        val profile = parseSuccess(fullProfileJson)
        val reparsed = parseSuccess(profile.toJson().toJsonString())
        assertEquals(profile, reparsed)
    }

    @Test
    fun optionalFieldsFallBackToDocumentedDefaults() {
        val json = """
            {
              "schema": "sensorlab.profile/v1",
              "id": "quick_imu",
              "name": "最小 profile",
              "sources": [{"type": "imu", "sensors": ["accel"]}]
            }
        """.trimIndent()
        val profile = parseSuccess(json)
        assertEquals("", profile.description)
        assertNull(profile.durationSeconds)
        assertEquals(0, profile.post.size)
        val imu = profile.sources[0] as ProfileSource.Imu
        assertNull(imu.rateHz)
    }

    // ------------------------------------------------------------------------------------------
    // 缺字段 / 非法值
    // ------------------------------------------------------------------------------------------

    @Test
    fun missingIdIsRejectedWithExplicitError() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "name": "no id",
             "sources": [{"type": "imu", "sensors": ["accel"]}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.ID_MISSING, error.code)
        assertEquals("id", error.field)
    }

    @Test
    fun invalidIdCharactersAreRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "../evil", "name": "bad id",
             "sources": [{"type": "imu", "sensors": ["accel"]}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.ID_INVALID, error.code)
    }

    @Test
    fun missingNameIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "no_name",
             "sources": [{"type": "imu", "sensors": ["accel"]}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.NAME_MISSING, error.code)
    }

    @Test
    fun missingSourcesIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "no_sources", "name": "no sources"}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.SOURCES_MISSING, error.code)
    }

    @Test
    fun emptySourcesIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "empty_sources", "name": "empty", "sources": []}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.SOURCES_EMPTY, error.code)
    }

    @Test
    fun unknownSourceTypeIsRejectedAndNamed() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "unknown_source", "name": "unknown source",
             "sources": [{"type": "lidar", "rate_hz": 10}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.UNKNOWN_SOURCE_TYPE, error.code)
        assertTrue("message should name the unknown type: " + error.message, error.message.contains("lidar"))
        assertEquals("sources[0].type", error.field)
    }

    @Test
    fun sourceThatIsNotAnObjectIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "bad_source", "name": "bad source", "sources": [42]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.SOURCE_NOT_OBJECT, error.code)
    }

    @Test
    fun imuWithoutSensorsIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "no_sensors", "name": "no sensors",
             "sources": [{"type": "imu", "rate_hz": 100}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.IMU_SENSORS_INVALID, error.code)
    }

    @Test
    fun invalidRateIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "bad_rate", "name": "bad rate",
             "sources": [{"type": "imu", "sensors": ["accel"], "rate_hz": 0}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.IMU_RATE_INVALID, error.code)
    }

    @Test
    fun invalidDurationIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "bad_duration", "name": "bad duration",
             "duration_s": -5, "sources": [{"type": "imu", "sensors": ["accel"]}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.DURATION_INVALID, error.code)
    }

    @Test
    fun invalidGnssBooleanIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "bad_gnss", "name": "bad gnss",
             "sources": [{"type": "gnss", "raw": "yes"}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.GNSS_OPTION_INVALID, error.code)
    }

    @Test
    fun unknownCameraRoleIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v1", "id": "bad_camera", "name": "bad camera",
             "sources": [{"type": "camera", "role": "top"}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.CAMERA_ROLE_INVALID, error.code)
    }

    // ------------------------------------------------------------------------------------------
    // schema / JSON
    // ------------------------------------------------------------------------------------------

    @Test
    fun missingSchemaIsRejected() {
        val error = parseFailure(
            """
            {"id": "no_schema", "name": "no schema",
             "sources": [{"type": "imu", "sensors": ["accel"]}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.SCHEMA_MISSING, error.code)
    }

    @Test
    fun unsupportedSchemaVersionIsRejected() {
        val error = parseFailure(
            """
            {"schema": "sensorlab.profile/v2", "id": "future", "name": "future",
             "sources": [{"type": "imu", "sensors": ["accel"]}]}
            """.trimIndent()
        )
        assertEquals(ProfileErrorCode.SCHEMA_UNSUPPORTED, error.code)
    }

    @Test
    fun malformedJsonIsRejectedWithoutThrowing() {
        val error = parseFailure("{ this is not json ")
        assertEquals(ProfileErrorCode.INVALID_JSON, error.code)
    }

    @Test
    fun blankInputIsRejected() {
        val error = parseFailure("   ")
        assertEquals(ProfileErrorCode.EMPTY_INPUT, error.code)
    }

    @Test
    fun nonObjectRootIsRejected() {
        val error = parseFailure("[1, 2, 3]")
        assertEquals(ProfileErrorCode.ROOT_NOT_OBJECT, error.code)
    }

    // ------------------------------------------------------------------------------------------
    // 随 APK 分发的示例 profile（保证 asset 不是“写了但解析不了”的假配置）
    // ------------------------------------------------------------------------------------------

    @Test
    fun shippedAssetProfilesParse() {
        // Android Gradle local unit tests run from the module directory (app/).
        val dir = File("src/main/assets/profiles")
        assertTrue("built-in profile directory missing: " + dir.absolutePath, dir.isDirectory)
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?: emptyList()
        assertTrue("expected at least 2 built-in profiles, got " + files.size, files.size >= 2)

        val profiles = files.map { file ->
            when (val result = RecordingProfile.parse(file.readText(Charsets.UTF_8))) {
                is ProfileParseResult.Success -> result.profile
                is ProfileParseResult.Failure ->
                    throw AssertionError("profile " + file.name + " failed: " + result.error.code + " " + result.error.message)
            }
        }
        val ids = profiles.map { it.id }
        assertTrue("quick_imu missing from " + ids, ids.contains("quick_imu"))
        assertTrue("gnss_ins_quick missing from " + ids, ids.contains("gnss_ins_quick"))
        for (profile in profiles) {
            assertTrue("profile " + profile.id + " has blank name", profile.name.isNotBlank())
            assertTrue("profile " + profile.id + " has no sources", profile.sources.isNotEmpty())
        }
    }
}
