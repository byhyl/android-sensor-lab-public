package com.sensorlab.android.sensor.environment

import android.content.Context
import android.hardware.Sensor
import com.sensorlab.android.core.capability.SensorCatalog
import com.sensorlab.android.core.model.SensorDescriptor
import com.sensorlab.android.core.util.Logx

/**
 * Static description of one environment channel of the V1.0 lab.
 *
 * Channel keys come from [SensorCatalog] (Android standard type based), the sensor object itself is
 * always resolved at runtime. [note] is shown in the UI so a reading is never over interpreted
 * (proximity thresholds are not rangefinders, ambient temperature is not chip junction temperature,
 * relative humidity is not absolute humidity).
 */
data class EnvironmentChannelSpec(
    val channelKey: String,
    val labelZh: String,
    val unit: String,
    val androidType: Int,
    val note: String,
)

/** One environment channel resolved against the sensors that actually exist on this device. */
data class DiscoveredEnvironmentChannel(
    val spec: EnvironmentChannelSpec,
    val sensor: Sensor?,
    val descriptor: SensorDescriptor?,
    val available: Boolean,
    val unavailableReason: String?,
) {
    val sensorName: String? get() = descriptor?.name ?: sensor?.name
    val vendor: String? get() = descriptor?.vendor ?: sensor?.vendor
    val isOnChange: Boolean get() = descriptor?.isOnChange ?: false
    val reportingMode: String get() = descriptor?.reportingMode ?: "unknown"
    val declaredMaxRateHz: Double? get() = descriptor?.declaredMaxRateHz
    val minDelayUs: Int get() = descriptor?.minDelayUs ?: sensor?.minDelay ?: 0
    val maxRange: Float get() = descriptor?.maxRange ?: Float.NaN
    val resolution: Float get() = descriptor?.resolution ?: Float.NaN
}

/**
 * The 5 environment channels of the V1.0 lab, in display order. Missing channels degrade gracefully
 * (reported as unavailable); nothing is synthesised.
 */
object EnvironmentChannels {

    private const val TAG = "EnvironmentChannels"

    val SPECS: List<EnvironmentChannelSpec> = listOf(
        EnvironmentChannelSpec(
            channelKey = "light",
            labelZh = "环境光",
            unit = "lux",
            androidType = Sensor.TYPE_LIGHT,
            note = "连续型传感器；按请求周期上报，部分设备会降频或仅在照度明显变化时上报。",
        ),
        EnvironmentChannelSpec(
            channelKey = "proximity",
            labelZh = "接近/遮挡",
            unit = "cm",
            androidType = Sensor.TYPE_PROXIMITY,
            note = "通常为 on-change 事件传感器；上报的“距离”多为近/远阈值，厂商差异大，不能当作测距仪。",
        ),
        EnvironmentChannelSpec(
            channelKey = "pressure",
            labelZh = "气压",
            unit = "hPa",
            androidType = Sensor.TYPE_PRESSURE,
            note = "连续型；相对高度需另设基准气压，本 App 只记录原始气压，不做高度换算。",
        ),
        EnvironmentChannelSpec(
            channelKey = "ambient_temperature",
            labelZh = "环境温度",
            unit = "degC",
            androidType = Sensor.TYPE_AMBIENT_TEMPERATURE,
            note = "环境温度（若厂商按环境温度校准）；与芯片结温/电池温度不同，许多机型不提供。",
        ),
        EnvironmentChannelSpec(
            channelKey = "relative_humidity",
            labelZh = "相对湿度",
            unit = "%",
            androidType = Sensor.TYPE_RELATIVE_HUMIDITY,
            note = "相对湿度 %RH，不是绝对湿度；缺失时不得用其他通道替代。",
        ),
    )

    fun specFor(channelKey: String): EnvironmentChannelSpec? = SPECS.firstOrNull { it.channelKey == channelKey }

    /**
     * Resolves every environment channel against this device through SensorManager.getDefaultSensor();
     * falls back to SensorCatalog.findSensor() when the default lookup returns null.
     */
    fun discover(context: Context): List<DiscoveredEnvironmentChannel> {
        val manager = SensorCatalog.sensorManager(context)
        val descriptors = runCatching { SensorCatalog.enumerate(context) }.getOrDefault(emptyList())
        return SPECS.map { spec ->
            if (manager == null) {
                DiscoveredEnvironmentChannel(spec, null, null, false, "SensorManager 不可用")
            } else {
                val sensor = runCatching { manager.getDefaultSensor(spec.androidType) }.getOrNull()
                    ?: runCatching { SensorCatalog.findSensor(context, spec.channelKey) }.getOrNull()
                if (sensor == null) {
                    val desc = descriptors.firstOrNull { it.channelKey == spec.channelKey }
                    DiscoveredEnvironmentChannel(spec, null, desc, false, "本机未枚举到该传感器")
                } else {
                    val desc = runCatching { SensorCatalog.describe(sensor) }.getOrNull()
                    if (desc == null) Logx.w(TAG, "describe failed for ${spec.channelKey}")
                    DiscoveredEnvironmentChannel(spec, sensor, desc, true, null)
                }
            }
        }
    }

    fun missingSummary(channels: List<DiscoveredEnvironmentChannel>): String =
        channels.filterNot { it.available }.joinToString("、") { "${it.spec.labelZh}(${it.spec.channelKey})" }

    /** Chinese label for the platform reporting mode; on-change is never called a sampling rate. */
    fun reportingModeLabel(isOnChange: Boolean, mode: String): String = when {
        isOnChange -> "on-change（事件驱动，非采样率）"
        mode == "continuous" -> "continuous（连续采样）"
        mode == "one_shot" -> "one-shot（单次触发）"
        mode == "special_trigger" -> "special-trigger（特殊触发）"
        else -> mode
    }
}
