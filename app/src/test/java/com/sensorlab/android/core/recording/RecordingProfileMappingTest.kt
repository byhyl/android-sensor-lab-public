package com.sensorlab.android.core.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * RecordingProfile → RecordingConfig 映射的纯 JVM 单测。
 *
 * 覆盖：IMU 通道/频率、环境通道、GNSS 开关、相机 role/fps（含 JPEG 周期档位降级）、时长取整，
 * 以及本机传感器缺失 / 相机角色找不到 / 方案字段无法表达（GNSS raw/NMEA 细项、post）时的显式降级提示。
 */
class RecordingProfileMappingTest {

    private fun profile(
        sources: List<ProfileSource>,
        durationSeconds: Double? = null,
        post: List<ProfilePostStep> = emptyList(),
        id: String = "test_profile",
    ): RecordingProfile = RecordingProfile(
        id = id,
        name = "测试方案",
        description = "用于映射单测",
        durationSeconds = durationSeconds,
        sources = sources,
        post = post,
    )

    private fun map(
        sources: List<ProfileSource>,
        availableImu: Set<String> = setOf("accel", "gyro", "rotation_vector", "mag"),
        availableEnv: Set<String> = setOf("light", "pressure"),
        durationSeconds: Double? = null,
        post: List<ProfilePostStep> = emptyList(),
        label: String = "S_MAPPING",
        cameraResolver: (String) -> String? = { null },
    ): RecordingProfileMapping.MappingResult = RecordingProfileMapping.toRecordingConfig(
        profile = profile(sources, durationSeconds, post),
        availableImuChannels = availableImu,
        availableEnvironmentChannels = availableEnv,
        label = label,
        cameraRoleResolver = cameraResolver,
    )

    // ------------------------------------------------------------------------------------------
    // IMU
    // ------------------------------------------------------------------------------------------

    @Test
    fun mapsImuChannelsAndRate() {
        val result = map(listOf(ProfileSource.Imu(listOf("accel", "gyro"), 100.0)))
        val cfg = result.config
        assertEquals("S_MAPPING", cfg.label)
        assertEquals(listOf("accel", "gyro"), cfg.imuChannels)
        assertEquals(100, cfg.imuRequestedRateHz)
        assertTrue(result.applied.any { it.contains("IMU 2 通道") })
        assertTrue("unexpected warnings: " + result.warnings, result.warnings.isEmpty())
    }

    @Test
    fun unavailableImuChannelsAreFilteredAndReported() {
        val result = map(
            sources = listOf(ProfileSource.Imu(listOf("accel", "gyro", "rotation_vector"), 100.0)),
            availableImu = setOf("accel"),
        )
        assertEquals(listOf("accel"), result.config.imuChannels)
        assertTrue(result.warnings.any { it.contains("gyro") && it.contains("不可用") })
    }

    @Test
    fun allImuChannelsUnavailableDisablesImuAndWarns() {
        val result = map(
            sources = listOf(ProfileSource.Imu(listOf("accel"), 100.0)),
            availableImu = emptySet(),
        )
        assertTrue(result.config.imuChannels.isEmpty())
        assertTrue(result.warnings.any { it.contains("全部不可用") })
        assertTrue(result.warnings.any { it.contains("没有任何可用的数据源") })
    }

    @Test
    fun nonIntegerImuRateIsRoundedWithWarning() {
        val result = map(listOf(ProfileSource.Imu(listOf("accel"), 100.4)))
        assertEquals(100, result.config.imuRequestedRateHz)
        assertTrue(result.warnings.any { it.contains("不是整数") })
    }

    @Test
    fun multipleImuSourcesAreMergedAndRateConflictReported() {
        val result = map(
            listOf(
                ProfileSource.Imu(listOf("accel"), 100.0),
                ProfileSource.Imu(listOf("gyro"), 200.0),
            )
        )
        assertEquals(listOf("accel", "gyro"), result.config.imuChannels)
        assertEquals(100, result.config.imuRequestedRateHz)
        assertTrue(result.warnings.any { it.contains("多个 IMU 频率") })
    }

    // ------------------------------------------------------------------------------------------
    // 环境传感器
    // ------------------------------------------------------------------------------------------

    @Test
    fun mapsEnvironmentChannelsAndRate() {
        val result = map(listOf(ProfileSource.Environment(listOf("light", "pressure"), 10.0)))
        assertEquals(listOf("light", "pressure"), result.config.environmentChannels)
        assertEquals(10, result.config.environmentRequestedRateHz)
        assertTrue(result.applied.any { it.contains("环境 2 通道") })
    }

    @Test
    fun unavailableEnvironmentChannelsAreFilteredAndReported() {
        val result = map(
            sources = listOf(ProfileSource.Environment(listOf("light", "proximity"), 5.0)),
            availableEnv = setOf("light"),
        )
        assertEquals(listOf("light"), result.config.environmentChannels)
        assertTrue(result.warnings.any { it.contains("proximity") && it.contains("不可用") })
    }

    // ------------------------------------------------------------------------------------------
    // GNSS
    // ------------------------------------------------------------------------------------------

    @Test
    fun gnssSourceEnablesSwitchAndReportsIgnoredRawNmeaDetails() {
        val result = map(listOf(ProfileSource.Gnss(raw = false, nmea = false)))
        assertTrue(result.config.enableGnss)
        assertTrue(result.warnings.any { it.contains("raw=false") })
        assertTrue(result.warnings.any { it.contains("nmea=false") })
    }

    // ------------------------------------------------------------------------------------------
    // 相机
    // ------------------------------------------------------------------------------------------

    @Test
    fun cameraRoleAndFpsAreMappedToPeriodPreset() {
        var requestedRole: String? = null
        val result = map(
            sources = listOf(ProfileSource.Camera(role = ProfileSource.Camera.ROLE_BACK, fps = 30.0)),
            cameraResolver = { role -> requestedRole = role; "0" },
        )
        assertEquals(ProfileSource.Camera.ROLE_BACK, requestedRole)
        assertTrue(result.config.enableCamera)
        assertEquals("0", result.config.cameraId)
        assertEquals(200L, result.config.cameraJpegPeriodMs)
        assertTrue(result.applied.any { it.contains("camera 0") })
        assertTrue("30 fps 超出 JPEG 单帧能力应有降级提示: " + result.warnings, result.warnings.any { it.contains("fps") })
    }

    @Test
    fun cameraFpsOnSupportedPresetDoesNotWarn() {
        val result = map(
            sources = listOf(ProfileSource.Camera(role = ProfileSource.Camera.ROLE_BACK, fps = 2.0)),
            cameraResolver = { "1" },
        )
        assertEquals(500L, result.config.cameraJpegPeriodMs)
        assertTrue("unexpected warnings: " + result.warnings, result.warnings.isEmpty())
    }

    @Test
    fun unresolvedCameraRoleFallsBackToDefaultAndWarns() {
        val result = map(
            sources = listOf(ProfileSource.Camera(role = ProfileSource.Camera.ROLE_FRONT, fps = null)),
            cameraResolver = { null },
        )
        assertTrue(result.config.enableCamera)
        assertNull(result.config.cameraId)
        assertTrue(result.warnings.any { it.contains("默认相机") })
    }

    @Test
    fun anyCameraRoleIsPassedToResolver() {
        var requestedRole: String? = null
        val result = map(
            sources = listOf(ProfileSource.Camera(role = ProfileSource.Camera.ROLE_ANY, fps = 1.0)),
            cameraResolver = { role -> requestedRole = role; "2" },
        )
        assertEquals(ProfileSource.Camera.ROLE_ANY, requestedRole)
        assertEquals("2", result.config.cameraId)
        assertEquals(1000L, result.config.cameraJpegPeriodMs)
    }

    // ------------------------------------------------------------------------------------------
    // 时长与 unsupported 字段
    // ------------------------------------------------------------------------------------------

    @Test
    fun durationIsCeiledToWholeSeconds() {
        assertEquals(60, map(listOf(ProfileSource.Imu(listOf("accel"), 100.0)), durationSeconds = 60.0).config.maxDurationSec)
        assertEquals(61, map(listOf(ProfileSource.Imu(listOf("accel"), 100.0)), durationSeconds = 60.2).config.maxDurationSec)
    }

    @Test
    fun missingDurationMeansUnlimited() {
        val result = map(listOf(ProfileSource.Imu(listOf("accel"), 100.0)), durationSeconds = null)
        assertNull(result.config.maxDurationSec)
        assertTrue(result.applied.any { it.contains("时长不限") })
    }

    @Test
    fun postStepIsKeptOutOfConfigAndReported() {
        val result = map(
            sources = listOf(ProfileSource.Imu(listOf("accel"), 100.0)),
            post = listOf(ProfilePostStep(ProfilePostStep.TYPE_QUALITY, report = true)),
        )
        assertTrue(result.warnings.any { it.contains("post") })
    }

    @Test
    fun sourcesNotInProfileAreOffByDefault() {
        val result = map(listOf(ProfileSource.Imu(listOf("accel"), 100.0)))
        assertTrue(result.config.environmentChannels.isEmpty())
        assertEquals(false, result.config.enableGnss)
        assertEquals(false, result.config.enableCamera)
    }

    // ------------------------------------------------------------------------------------------
    // 随 APK 分发的示例方案 → 本机配置（保证 assets 与映射链路是真正闭环的）
    // ------------------------------------------------------------------------------------------

    @Test
    fun shippedAssetProfilesMapToUsableConfigs() {
        // 与 RecordingProfileTest 相同：local unit test 的工作目录是模块目录 app/。
        val dir = File("src/main/assets/profiles")
        assertTrue("built-in profile directory missing: " + dir.absolutePath, dir.isDirectory)
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".json") } ?: emptyArray()
        assertTrue(files.isNotEmpty())

        val availableImu = setOf("accel", "gyro", "rotation_vector", "mag")
        val availableEnv = setOf("light", "pressure")
        val profiles = files.map { file ->
            when (val parsed = RecordingProfile.parse(file.readText(Charsets.UTF_8))) {
                is ProfileParseResult.Success -> parsed.profile
                is ProfileParseResult.Failure ->
                    throw AssertionError("profile " + file.name + " failed: " + parsed.error.code + " " + parsed.error.message)
            }
        }

        // 每个内置方案都必须产出可用配置：至少一路数据源 + 有时长。
        for (profile in profiles) {
            val mapped = RecordingProfileMapping.toRecordingConfig(
                profile = profile,
                availableImuChannels = availableImu,
                availableEnvironmentChannels = availableEnv,
                cameraRoleResolver = { "0" },
            )
            assertTrue("profile " + profile.id + " mapped to no IMU channel", mapped.config.imuChannels.isNotEmpty())
            assertNotNull("profile " + profile.id + " has no duration", mapped.config.maxDurationSec)
            assertTrue(mapped.config.maxDurationSec!! > 0)
        }

        val gnssIns = profiles.first { it.id == "gnss_ins_quick" }
        val mapped = RecordingProfileMapping.toRecordingConfig(
            profile = gnssIns,
            availableImuChannels = availableImu,
            availableEnvironmentChannels = availableEnv,
            cameraRoleResolver = { "0" },
        )
        assertTrue(mapped.config.enableGnss)
        assertTrue(mapped.config.enableCamera)
        assertEquals(100, mapped.config.imuRequestedRateHz)
        assertEquals(60, mapped.config.maxDurationSec)
        // 方案写 30 fps，超出 JPEG 单帧采集最细 200 ms/帧 的能力 → 取 200 ms 档位并给出降级提示。
        assertEquals(200L, mapped.config.cameraJpegPeriodMs)
        assertTrue("expected fps degradation warning: " + mapped.warnings, mapped.warnings.any { it.contains("fps") })
    }
}
