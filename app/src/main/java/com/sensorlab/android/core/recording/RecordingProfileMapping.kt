package com.sensorlab.android.core.recording

import com.sensorlab.android.core.model.RecordingConfig
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 采集方案（[RecordingProfile]）到运行时 [RecordingConfig] 的纯 Kotlin 映射。
 *
 * 设计原则：
 *  - 只做“方案 → 本机可执行配置”的确定性换算，不访问任何 Android API，可 JVM 单测；
 *  - 本机不存在的传感器通道 / 相机角色必须降级，并在 [MappingResult.warnings] 中如实说明，绝不静默；
 *  - 现有手动配置表达不了的方案字段（GNSS raw/NMEA 细项、post 处理）同样忽略并提示；
 *  - 相机 fps 映射到 JPEG 单帧采集支持的周期档位（[CAMERA_PERIOD_PRESETS_MS]），不是连续视频帧率；
 *  - 方案未声明的数据源一律关闭（不继承旧的手动选择），保证“选择方案 = 一次完整的采集配置”。
 */
object RecordingProfileMapping {

    /** JPEG 单帧采集可表达的周期档位（与采集配置页档位一致；最细 200 ms/帧 ≈ 5 fps）。 */
    val CAMERA_PERIOD_PRESETS_MS: List<Long> = listOf(200L, 500L, 1000L, 2000L, 5000L)

    /** 映射结果：可直接交给采集引擎的配置 + 已应用项 + 降级/忽略说明（用于 UI 展示）。 */
    data class MappingResult(
        val config: RecordingConfig,
        val applied: List<String>,
        val warnings: List<String>,
    )

    /**
     * 把一个采集方案换算成本机 RecordingConfig。
     *
     * @param availableImuChannels 本机实际枚举到的 IMU 通道 key（[com.sensorlab.android.core.capability.SensorCatalog.isImuType]）
     * @param availableEnvironmentChannels 本机实际枚举到的环境传感器通道 key
     * @param label 会话标签（采集页生成）
     * @param cameraRoleResolver 把 profile 的 camera role（front/back/external/any）解析为本机 cameraId；
     *        找不到时返回 null，映射会降级为运行时默认相机并给出提示
     */
    fun toRecordingConfig(
        profile: RecordingProfile,
        availableImuChannels: Set<String>,
        availableEnvironmentChannels: Set<String>,
        label: String = "",
        cameraRoleResolver: (role: String) -> String? = { null },
    ): MappingResult {
        val applied = ArrayList<String>()
        val warnings = ArrayList<String>()
        // 以 RecordingConfig 的当前默认值为基线，避免把默认值抄一份造成两处漂移。
        val base = RecordingConfig(label = label)
        var imuChannels: List<String> = base.imuChannels
        var imuRateHz: Int = base.imuRequestedRateHz
        var environmentChannels: List<String> = base.environmentChannels
        var environmentRateHz: Int = base.environmentRequestedRateHz
        var enableGnss: Boolean = base.enableGnss
        var enableCamera: Boolean = base.enableCamera
        var cameraId: String? = base.cameraId
        var cameraPeriodMs: Long = base.cameraJpegPeriodMs
        var maxDurationSec: Int? = base.maxDurationSec

        // ---- IMU -------------------------------------------------------------------------------
        val imuSources = profile.sources.filterIsInstance<ProfileSource.Imu>()
        if (imuSources.isNotEmpty()) {
            val requested = imuSources.flatMap { it.sensors }.distinct()
            val available = requested.filter { it in availableImuChannels }
            val unavailable = requested.filter { it !in availableImuChannels }
            if (unavailable.isNotEmpty()) {
                warnings.add("方案请求的 IMU 通道本机不可用，已跳过：" + unavailable.joinToString(", "))
            }
            if (available.isEmpty()) {
                warnings.add("方案中的 IMU 通道在本机全部不可用，IMU 采集未启用")
            } else {
                imuChannels = available
                val rates = imuSources.mapNotNull { it.rateHz }.distinct()
                if (rates.size > 1) {
                    warnings.add("方案含多个 IMU 频率（" + rates.joinToString(" / ") + " Hz），仅使用第一个")
                }
                val rate = rates.firstOrNull()
                if (rate != null) {
                    val rounded = rate.roundToInt().coerceAtLeast(1)
                    if (rounded.toDouble() != rate) {
                        warnings.add("IMU 频率 " + formatNumber(rate) + " Hz 不是整数，按 " + rounded + " Hz 请求")
                    }
                    imuRateHz = rounded
                    applied.add("IMU " + available.size + " 通道 @ " + rounded + " Hz")
                } else {
                    applied.add("IMU " + available.size + " 通道（默认 " + imuRateHz + " Hz）")
                }
            }
        }

        // ---- 环境传感器 -------------------------------------------------------------------------
        val environmentSources = profile.sources.filterIsInstance<ProfileSource.Environment>()
        if (environmentSources.isNotEmpty()) {
            val requested = environmentSources.flatMap { it.channels }.distinct()
            val available = requested.filter { it in availableEnvironmentChannels }
            val unavailable = requested.filter { it !in availableEnvironmentChannels }
            if (unavailable.isNotEmpty()) {
                warnings.add("方案请求的环境通道本机不可用，已跳过：" + unavailable.joinToString(", "))
            }
            if (available.isEmpty()) {
                warnings.add("方案中的环境通道在本机全部不可用，环境传感器采集未启用")
            } else {
                environmentChannels = available
                val rates = environmentSources.mapNotNull { it.rateHz }.distinct()
                if (rates.size > 1) {
                    warnings.add("方案含多个环境采样频率，仅使用第一个")
                }
                val rate = rates.firstOrNull()
                if (rate != null) {
                    val rounded = rate.roundToInt().coerceAtLeast(1)
                    environmentRateHz = rounded
                    applied.add("环境 " + available.size + " 通道 @ " + rounded + " Hz")
                } else {
                    applied.add("环境 " + available.size + " 通道（默认 " + environmentRateHz + " Hz）")
                }
            }
        }

        // ---- GNSS ------------------------------------------------------------------------------
        val gnssSources = profile.sources.filterIsInstance<ProfileSource.Gnss>()
        if (gnssSources.isNotEmpty()) {
            enableGnss = true
            if (gnssSources.size > 1) {
                warnings.add("方案含多个 gnss source，已合并为一次 GNSS 采集")
            }
            if (gnssSources.any { !it.raw }) {
                warnings.add("方案请求关闭 GNSS 原始观测（raw=false）；现有采集页固定记录 GnssMeasurement，该细项未生效")
            }
            if (gnssSources.any { !it.nmea }) {
                warnings.add("方案请求关闭 NMEA（nmea=false）；现有采集页固定写入 NMEA，该细项未生效")
            }
            applied.add("GNSS 原始观测 + NMEA（GNSS 开关已启用）")
        }

        // ---- 相机 ------------------------------------------------------------------------------
        val cameraSources = profile.sources.filterIsInstance<ProfileSource.Camera>()
        if (cameraSources.isNotEmpty()) {
            enableCamera = true
            if (cameraSources.size > 1) {
                warnings.add("方案含多个 camera source，仅使用第一个")
            }
            val camera = cameraSources.first()
            val resolved = cameraRoleResolver(camera.role)
            cameraId = resolved
            if (resolved != null) {
                applied.add("相机 role=" + camera.role + " → camera " + resolved)
            } else {
                warnings.add("未找到 role=" + camera.role + " 的可用相机，运行时将回退到系统默认相机")
                applied.add("相机 role=" + camera.role + "（运行时默认相机）")
            }
            val fps = camera.fps
            if (fps != null) {
                val targetMs = (1000.0 / fps).roundToLong().coerceAtLeast(1L)
                val nearest = CAMERA_PERIOD_PRESETS_MS.minByOrNull { abs(it - targetMs) }
                    ?: base.cameraJpegPeriodMs
                cameraPeriodMs = nearest
                val finest = CAMERA_PERIOD_PRESETS_MS.first()
                val coarsest = CAMERA_PERIOD_PRESETS_MS.last()
                if (targetMs < finest) {
                    warnings.add(
                        "方案请求 " + formatNumber(fps) + " fps（约 " + targetMs + " ms/帧）；" +
                            "现有 JPEG 单帧采集最细为 " + finest + " ms/帧（约 5 fps），已取 " + nearest + " ms/帧"
                    )
                } else if (targetMs > coarsest) {
                    warnings.add(
                        "方案请求 " + formatNumber(fps) + " fps（约 " + targetMs + " ms/帧），超出预设档位，已取 " +
                            nearest + " ms/帧"
                    )
                }
                applied.add("相机周期 " + nearest + " ms/帧（由 " + formatNumber(fps) + " fps 换算）")
            }
        }

        // ---- 时长 ------------------------------------------------------------------------------
        val duration = profile.durationSeconds
        if (duration != null) {
            maxDurationSec = ceil(duration).toInt().coerceAtLeast(1)
            applied.add("时长 " + maxDurationSec + " s（到点自动停止）")
        } else {
            applied.add("时长不限（方案未指定 duration_s）")
        }

        // ---- post：前向兼容字段，本阶段不执行 ---------------------------------------------------
        if (profile.post.isNotEmpty()) {
            warnings.add(
                "方案声明的 post 处理（" + profile.post.joinToString(", ") { it.type } + "）尚未在采集流程中执行，已忽略"
            )
        }

        val hasAnySource = imuChannels.isNotEmpty() || environmentChannels.isNotEmpty() || enableGnss || enableCamera
        if (!hasAnySource) {
            warnings.add("方案应用后没有任何可用的数据源，请检查本机传感器/相机与方案配置")
        }

        val config = base.copy(
            imuChannels = imuChannels,
            imuRequestedRateHz = imuRateHz,
            environmentChannels = environmentChannels,
            environmentRequestedRateHz = environmentRateHz,
            enableGnss = enableGnss,
            enableCamera = enableCamera,
            cameraId = cameraId,
            cameraJpegPeriodMs = cameraPeriodMs,
            maxDurationSec = maxDurationSec,
        )
        return MappingResult(config = config, applied = applied, warnings = warnings)
    }

    /** 帧率/时长显示：整数值不带 ".0"，其余保留 Kotlin 默认表示。 */
    private fun formatNumber(value: Double): String =
        if (value == Math.floor(value) && !value.isInfinite()) value.toLong().toString() else value.toString()
}
