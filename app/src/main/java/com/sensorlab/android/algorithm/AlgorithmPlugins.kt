package com.sensorlab.android.algorithm

import com.sensorlab.android.core.model.QualityReport
import java.io.File

/**
 * Algorithm extension points reserved for V1.x (owner: Analysis module).
 *
 * V1.0 ships the interfaces and a registry only; no numerical algorithm is claimed to be available.
 * Every plugin reports its status honestly (IMPLEMENTED / RESERVED) so the UI and reports never
 * pretend a calibration has been performed.
 */
enum class PluginStatus(val labelZh: String) { IMPLEMENTED("已实现"), RESERVED("预留接口，未实现"), UNAVAILABLE("当前数据不支持") }

data class AlgorithmDescriptor(
    val id: String,
    val displayNameZh: String,
    val descriptionZh: String,
    val status: PluginStatus,
    val requiredInputs: List<String>,
    val outputs: List<String>,
)

/** Offline plugin: reads a session directory and returns a result summary. */
interface OfflineAlgorithm {
    val descriptor: AlgorithmDescriptor
    fun run(sessionDir: File, quality: QualityReport?): AlgorithmResult
}

data class AlgorithmResult(
    val pluginId: String,
    val success: Boolean,
    val message: String,
    val metrics: Map<String, Double> = emptyMap(),
    val notes: List<String> = emptyList(),
)

/**
 * Registry of all algorithm interfaces reserved for future versions:
 * Allan variance, six-position IMU calibration, magnetometer ellipsoid fitting, time offset
 * estimation, GNSS/INS loosely coupled fusion, visual-inertial initialisation.
 *
 * All descriptors returned by [descriptors] use [PluginStatus.RESERVED] in V1.0. The plugins
 * returned by [offlinePlugins] are honest placeholders: run() returns success=false and never
 * produces a fabricated metric.
 */
object AlgorithmRegistry {

    private val RESERVED_DESCRIPTORS: List<AlgorithmDescriptor> = listOf(
        AlgorithmDescriptor(
            id = "allan_variance",
            displayNameZh = "Allan 方差噪声分析 / Allan variance",
            descriptionZh = "对静止状态的 IMU 原始样本做 Allan 方差(Allan deviation)分析，分离量化噪声、角度随机游走、" +
                "零偏不稳定性、速率随机游走等噪声项。V1.0 仅预留接口，不做任何数值估计。",
            status = PluginStatus.RESERVED,
            requiredInputs = listOf(
                "静态静止状态的 IMU 原始样本：imu/accel_uncal.csv 与/或 imu/gyro_uncal.csv（建议 >=10 分钟，采样率 >=100 Hz）",
                "相邻时间戳：timestamp_ns（CLOCK_BOOTTIME），用于真实采样间隔",
                "每个通道的 interval 统计（mean/median/P95，可由 QualityAnalyzer 提供）",
                "可选的静态段判定结果（三轴标准差阈值）与温度记录",
            ),
            outputs = listOf(
                "Allan 偏差曲线 sigma(tau)（双对数）",
                "量化噪声 Q、角度随机游走 N、零偏不稳定性 B、速率随机游走 K 等系数",
                "各噪声项的不确定度与拟合残差；被分析样本的时间范围与采样数",
            ),
        ),
        AlgorithmDescriptor(
            id = "six_position_imu_calibration",
            displayNameZh = "六位置 IMU 标定 / Six-position calibration",
            descriptionZh = "使用六个静态姿态（+X/-X/+Y/-Y/+Z/-Z 朝下）的加速度计与陀螺均值，求解加速度计零偏、" +
                "标度因数与非正交矩阵，以及陀螺零偏与标度因数。V1.0 仅预留接口，未实现求解器。",
            status = PluginStatus.RESERVED,
            requiredInputs = listOf(
                "六个静态位置分别采集的 accel/gyro 原始样本（每个位置建议 >=30 s 静止）",
                "每个位置的姿态标注（哪一轴朝下/朝上），或转台给出的旋转矩阵",
                "每个位置的静态均值与标准差（QualityAnalyzer 的 staticBiasEstimate 只覆盖单个位置）",
                "温度与预热时间记录（可选，用于温度补偿建模）",
            ),
            outputs = listOf(
                "加速度计零偏 b_a (m/s^2, 3x1)",
                "加速度计标度因数/非正交矩阵 M_a (3x3)",
                "陀螺零偏 b_g (rad/s, 3x1)",
                "陀螺标度因数矩阵 M_g (3x3)",
                "标定残差 RMS 与参数不确定度",
            ),
        ),
        AlgorithmDescriptor(
            id = "mag_ellipsoid_fit",
            displayNameZh = "磁力计椭球拟合 / Magnetometer ellipsoid fit",
            descriptionZh = "用多姿态下的三轴磁力计样本拟合椭球，估计硬磁偏置与软磁矩阵，用于后续航向解算。V1.0 仅预留接口。",
            status = PluginStatus.RESERVED,
            requiredInputs = listOf(
                "多姿态磁力计原始样本：imu/mag_uncal.csv 或 imu/mag.csv",
                "覆盖三维空间足够多样性的旋转（仅水平旋转无法约束全参数）",
                "可选的硬磁/软磁先验或参考地磁场强度（外部提供）",
            ),
            outputs = listOf(
                "硬磁偏置 b (uT, 3x1)",
                "软磁矩阵 W (3x3)",
                "拟合残差 RMS (uT) 与样本覆盖度诊断",
            ),
        ),
        AlgorithmDescriptor(
            id = "time_offset_estimation",
            displayNameZh = "多模态时间偏移估计 / Time offset estimation",
            descriptionZh = "估计各传感器数据流相对 CLOCK_BOOTTIME 的时间偏移（如相机 SENSOR_TIMESTAMP 与 IMU 的偏移），" +
                "为后续融合提供时标统一。V1.0 仅预留接口，不做偏移估计。",
            status = PluginStatus.RESERVED,
            requiredInputs = listOf(
                "各模态原始时间戳：IMU timestamp_ns、相机 image_timestamp_ns、GNSS receive_nanos/session_elapsed_nanos",
                "timebase.json 中的时钟域声明与 clock_offsets 记录",
                "可选：timestamp_source=REALTIME 的相机帧（来源未知的帧不得参与估计）",
                "可选：运动激励（转台/手持运动）以增强可观测性",
            ),
            outputs = listOf(
                "各模态相对 CLOCK_BOOTTIME 的偏移估计 dt (ns) 与不确定度",
                "时间偏移的稳定性/漂移曲线",
                "对齐残差诊断与参与估计的样本数",
            ),
        ),
        AlgorithmDescriptor(
            id = "gnss_ins_loose_coupling",
            displayNameZh = "GNSS/INS 松组合 / GNSS-INS loosely coupled fusion",
            descriptionZh = "以 GNSS 位置/速度与 IMU 机械编排做松组合滤波，输出连续轨迹并估计 IMU 零偏。V1.0 仅预留接口，未实现滤波器。",
            status = PluginStatus.RESERVED,
            requiredInputs = listOf(
                "gnss/locations.csv：经纬高、速度、水平/垂直精度与定位时间",
                "IMU 原始样本：accel/gyro（用于机械编排）",
                "timebase.json 与 GNSS→BOOTTIME 诊断偏移（仅用于诊断，不得直接改写时间戳）",
                "可选的 gnss/measurements.csv 多普勒/载波观测（当前仅诊断用）",
            ),
            outputs = listOf(
                "组合导航轨迹（经纬高/速度/姿态）与时间戳",
                "状态协方差与 NIS/新息残差诊断",
                "估计的加速度计零偏、陀螺零偏与安装失准角",
                "组合质量指标（是否收敛、卫星数、精度因子）",
            ),
        ),
        AlgorithmDescriptor(
            id = "visual_inertial_initialization",
            displayNameZh = "视觉惯性初始化 / Visual-inertial initialisation",
            descriptionZh = "联合相机帧与 IMU 序列估计尺度、重力方向、初始姿态与 IMU-相机时间偏移。V1.0 仅预留接口；" +
                "当前采集流程也尚未保存相机内参，因此即使实现也需额外的内外参输入。",
            status = PluginStatus.RESERVED,
            requiredInputs = listOf(
                "camera/frames.csv 与 camera/images/*.jpg，且 image_timestamp_ns 来源为 REALTIME",
                "IMU 原始样本（与相机帧时间重叠）",
                "相机内参矩阵与畸变系数（V1.0 未采集，需外部提供）",
                "相机-IMU 外参初值（可选）",
            ),
            outputs = listOf(
                "尺度因子与重力方向",
                "初始姿态/速度与 IMU-相机时间偏移",
                "初始化协方差与内点率诊断",
            ),
        ),
    )

    fun descriptors(): List<AlgorithmDescriptor> = RESERVED_DESCRIPTORS

    /**
     * Offline plugins for the registry. V1.0 returns honest placeholders: every plugin has
     * status=RESERVED and run() returns success=false with message "V1.0 未实现，预留接口".
     */
    fun offlinePlugins(): List<OfflineAlgorithm> = RESERVED_DESCRIPTORS.map { descriptor ->
        ReservedAlgorithmPlugin(descriptor)
    }

    /** Convenience lookup used by the UI and by future orchestration code. */
    fun descriptorById(id: String): AlgorithmDescriptor? = RESERVED_DESCRIPTORS.firstOrNull { it.id == id }
}

/** Honest V1.0 placeholder: never produces a numeric result, never claims success. */
private class ReservedAlgorithmPlugin(
    override val descriptor: AlgorithmDescriptor,
) : OfflineAlgorithm {

    override fun run(sessionDir: File, quality: QualityReport?): AlgorithmResult = AlgorithmResult(
        pluginId = descriptor.id,
        success = false,
        message = "V1.0 未实现，预留接口",
        metrics = emptyMap(),
        notes = listOf(
            "插件 " + descriptor.id + " 为 V1.x 预留接口，V1.0 不输出任何标定/融合/噪声数值。",
            "会话目录是否存在：" + sessionDir.isDirectory + "；质量报告是否提供：" + (quality != null) + "。",
            "质量报告可用于判断输入数据是否齐备，但质量统计不构成算法结果。",
        ),
    )
}
