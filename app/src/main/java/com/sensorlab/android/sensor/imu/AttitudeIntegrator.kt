package com.sensorlab.android.sensor.imu

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 陀螺仪四元数姿态积分器（owner: IMU / 融合模块）。
 *
 * 纯 Kotlin、无 android.* 依赖，可直接 JVM 单测；3D 姿态视图与融合视图共用本类。
 *
 * ### 坐标与旋转约定
 * 与 [AttitudeMath] 完全一致：四元数 q 把设备系（X 右 / Y 上 / Z 屏幕外）映射到 ENU 世界系
 * （X 东 / Y 北 / Z 天顶）。陀螺仪 values 是设备系下的角速度（rad/s，右手定则），因此姿态微分
 * 方程为 `q_dot = 0.5 * q ⊗ ω_body`，离散积分使用指数映射：
 *
 * `q_{n+1} = normalize(q_n ⊗ exp(ω_corrected * dt / 2))`，
 *
 * 其中 `ω_corrected = ω_measured - bias`（去偏）。指数映射比一阶欧拉积分在高速旋转下更稳定，
 * 且 dt 直接取 SensorEvent.timestamp（BOOTTIME 纳秒）差值，不依赖 UI 刷新率。
 *
 * ### 数据诚实性
 *  - **只做纯陀螺积分，不偷偷融合加速度计/磁力计**。参考姿态（系统 rotation_vector）只用于
 *    对比与显示，绝不回灌进积分，因此"积分漂移"是真实可测的。
 *  - 非有限陀螺值、时间戳倒退/重复、dt 超过 [MAX_DT_SECONDS] 的采样间隔都会被跳过并计数，
 *    不做任何外推补偿；界面必须据此提示"积分存在跳变/缺口"。
 *  - 漂移速率 = 当前参考 vs 积分夹角 / 自投用（seed）以来的时间，单位 deg/min；时间不足
 *    [MIN_DRIFT_WINDOW_SECONDS] 时返回 null 而不是编一个 0。
 *
 * 线程模型：本类不是线程安全的；UI 在单一轮询协程中调用（IMU 界面 / 融合界面各持有一个实例）。
 */
class AttitudeIntegrator {

    companion object {
        /** dt 上限：超过即认为数据缺口，跳过该区间（不猜测中间角速度）。 */
        const val MAX_DT_SECONDS: Double = 0.25

        /** 漂移速率至少需要累计这么多秒才给出数值。 */
        const val MIN_DRIFT_WINDOW_SECONDS: Double = 1.0

        /** 静止零偏估计所需的最少样本数。 */
        const val MIN_BIAS_SAMPLES: Int = 20

        /** 静止判定：每轴标准差上限（rad/s），约 1.15 deg/s。 */
        const val STATIC_STD_LIMIT_RAD_PER_SEC: Double = 0.02

        /** 静止判定：每轴均值绝对值上限（rad/s），过大多半是在运动。 */
        const val STATIC_MEAN_LIMIT_RAD_PER_SEC: Double = 0.5

        /** 身份姿态 q = (1,0,0,0)。 */
        fun identityQuaternion(): Quaternion = Quaternion(1.0, 0.0, 0.0, 0.0)

        /**
         * 由旋转矢量（轴角向量，rad）构造四元数：exp([rx,ry,rz])。
         * 小角度用泰勒极限，避免 sin(θ/2)/θ 的除零。
         */
        fun quaternionFromRotationVector(rx: Double, ry: Double, rz: Double): Quaternion {
            if (!rx.isFinite() || !ry.isFinite() || !rz.isFinite()) return identityQuaternion()
            val angle = sqrt(rx * rx + ry * ry + rz * rz)
            if (angle < 1e-12) return identityQuaternion()
            val half = angle * 0.5
            val s = sin(half) / angle
            return Quaternion(cos(half), rx * s, ry * s, rz * s).normalized()
        }

        /**
         * 两个姿态之间的夹角（度）。使用 `2*acos(|dot|)`，因为 q 与 -q 表示同一旋转；
         * 返回 [-1,1] 之外的 dot 会被钳位，非有限输入返回 NaN。
         */
        fun angleBetweenDeg(a: Quaternion, b: Quaternion): Double {
            val an = a.normalized()
            val bn = b.normalized()
            val dot = abs(an.w * bn.w + an.x * bn.x + an.y * bn.y + an.z * bn.z)
            if (!dot.isFinite()) return Double.NaN
            val angle = 2.0 * acos(dot.coerceIn(0.0, 1.0))
            return Math.toDegrees(angle)
        }

        /**
         * 球面线性插值，用于渲染帧循环平滑（数据 10–50 Hz，渲染 60 Hz）。
         * t 会被钳位到 [0,1]；dot < 0 时取反保证走短弧；退化情况退回归一化线性插值。
         */
        fun slerp(a: Quaternion, b: Quaternion, t: Double): Quaternion {
            val an = a.normalized()
            val bn = b.normalized()
            val tt = t.coerceIn(0.0, 1.0)
            var dot = an.w * bn.w + an.x * bn.x + an.y * bn.y + an.z * bn.z
            var target = bn
            if (dot < 0.0) {
                dot = -dot
                target = Quaternion(-bn.w, -bn.x, -bn.y, -bn.z)
            }
            if (dot > 0.9995) {
                return Quaternion(
                    an.w + (target.w - an.w) * tt,
                    an.x + (target.x - an.x) * tt,
                    an.y + (target.y - an.y) * tt,
                    an.z + (target.z - an.z) * tt,
                ).normalized()
            }
            val theta0 = acos(dot.coerceIn(-1.0, 1.0))
            val sinTheta0 = sin(theta0)
            if (abs(sinTheta0) < 1e-9) return an
            val theta = theta0 * tt
            val s0 = sin(theta0 - theta) / sinTheta0
            val s1 = sin(theta) / sinTheta0
            return Quaternion(
                an.w * s0 + target.w * s1,
                an.x * s0 + target.x * s1,
                an.y * s0 + target.y * s1,
                an.z * s0 + target.z * s1,
            ).normalized()
        }

        /** 指数平滑系数：半衰期 [halfLifeSec] 下经过 [dtSec] 的跟踪比例（0..1）。 */
        fun smoothingAlpha(dtSec: Double, halfLifeSec: Double): Double {
            if (!dtSec.isFinite() || dtSec <= 0.0) return 0.0
            if (!halfLifeSec.isFinite() || halfLifeSec <= 0.0) return 1.0
            return (1.0 - exp(-kotlin.math.ln(2.0) * dtSec / halfLifeSec)).coerceIn(0.0, 1.0)
        }

        /**
         * 静止零偏估计：对一批陀螺样本（每样本 3 个分量，rad/s）求均值与标准差。
         * 仅当样本数足够、全部有限、每轴标准差 <= 0.02 rad/s 且 |均值| <= 0.5 rad/s 时返回
         * success；否则给出中文失败原因（多半是设备在动或时间不够），绝不硬套一个零偏。
         */
        fun estimateStaticBias(
            samples: List<DoubleArray>,
            minSamples: Int = MIN_BIAS_SAMPLES,
            stdLimitRadPerSec: Double = STATIC_STD_LIMIT_RAD_PER_SEC,
            meanLimitRadPerSec: Double = STATIC_MEAN_LIMIT_RAD_PER_SEC,
        ): StaticBiasEstimate {
            val valid = samples.filter { it.size >= 3 && it[0].isFinite() && it[1].isFinite() && it[2].isFinite() }
            if (valid.size < minSamples.coerceAtLeast(3)) {
                return StaticBiasEstimate(
                    success = false,
                    biasRadPerSec = DoubleArray(3),
                    stdRadPerSec = DoubleArray(3) { Double.NaN },
                    sampleCount = valid.size,
                    reason = "有效样本不足（${valid.size} < ${minSamples.coerceAtLeast(3)}）：请保持设备静止并延长校准时间。",
                )
            }
            val mean = DoubleArray(3)
            for (sample in valid) for (axis in 0..2) mean[axis] += sample[axis]
            for (axis in 0..2) mean[axis] /= valid.size.toDouble()
            val std = DoubleArray(3)
            for (sample in valid) for (axis in 0..2) {
                val d = sample[axis] - mean[axis]
                std[axis] += d * d
            }
            for (axis in 0..2) std[axis] = sqrt(std[axis] / valid.size.toDouble())
            for (axis in 0..2) {
                if (abs(mean[axis]) > meanLimitRadPerSec) {
                    return StaticBiasEstimate(
                        success = false,
                        biasRadPerSec = DoubleArray(3),
                        stdRadPerSec = std,
                        sampleCount = valid.size,
                        reason = "检测到明显转动（轴 ${"XYZ"[axis]} 均值 ${format(mean[axis])} rad/s），未采用该次校准。",
                    )
                }
                if (std[axis] > stdLimitRadPerSec) {
                    return StaticBiasEstimate(
                        success = false,
                        biasRadPerSec = DoubleArray(3),
                        stdRadPerSec = std,
                        sampleCount = valid.size,
                        reason = "静止判定失败（轴 ${"XYZ"[axis]} 标准差 ${format(std[axis])} rad/s > ${format(stdLimitRadPerSec)}），请把设备放稳后重试。",
                    )
                }
            }
            return StaticBiasEstimate(
                success = true,
                biasRadPerSec = mean,
                stdRadPerSec = std,
                sampleCount = valid.size,
                reason = null,
            )
        }

        private fun format(value: Double): String = String.format(java.util.Locale.ROOT, "%.4f", value)

        /** 未投用（尚未 seed）的空状态，界面可直接显示。 */
        fun idleState(): State = State(
            integral = identityQuaternion(),
            reference = null,
            separationDeg = null,
            driftRateDegPerMinute = null,
            elapsedSeconds = 0.0,
            integratedSamples = 0L,
            skippedIntervals = 0L,
            lastDtSeconds = 0.0,
            seeded = false,
        )
    }

    /** 不可变状态快照（UI 轮询读取）。 */
    data class State(
        /** 积分姿态（设备系 -> ENU）。 */
        val integral: Quaternion,
        /** 系统旋转矢量参考姿态；无参考时为 null。 */
        val reference: Quaternion?,
        /** 参考与积分夹角（度）；无参考或未投用为 null。 */
        val separationDeg: Double?,
        /** 平均积分漂移速率（deg/min）；累计时间不足 [MIN_DRIFT_WINDOW_SECONDS] 为 null。 */
        val driftRateDegPerMinute: Double?,
        /** 自投用以来累计积分时长（秒）。 */
        val elapsedSeconds: Double,
        /** 已参与积分的采样数。 */
        val integratedSamples: Long,
        /** 被跳过的区间数（时间戳异常 / dt 超限 / 非有限值）。 */
        val skippedIntervals: Long,
        /** 最近一次用于积分的 dt（秒），诊断用。 */
        val lastDtSeconds: Double,
        /** 是否已投用（seed 后才会积分）。 */
        val seeded: Boolean,
    )

    /** 静止零偏估计结果。 */
    data class StaticBiasEstimate(
        val success: Boolean,
        val biasRadPerSec: DoubleArray,
        val stdRadPerSec: DoubleArray,
        val sampleCount: Int,
        /** 失败原因（中文，可直接显示）；成功时为 null。 */
        val reason: String?,
    )

    private var gyroBias = DoubleArray(3)
    private var integral: Quaternion = identityQuaternion()
    private var reference: Quaternion? = null
    private var seeded = false
    private var seedTimestampNanos = 0L
    private var lastTimestampNanos = 0L
    private var integratedSamples = 0L
    private var skippedIntervals = 0L
    private var lastDtSeconds = 0.0

    /** 当前零偏（rad/s），返回副本。 */
    fun gyroBias(): DoubleArray = gyroBias.copyOf()

    /** 设置固定零偏（rad/s）；非有限值按 0 处理。 */
    fun setGyroBias(biasRadPerSec: DoubleArray) {
        gyroBias = DoubleArray(3) { axis ->
            val v = biasRadPerSec.getOrElse(axis) { 0.0 }
            if (v.isFinite()) v else 0.0
        }
    }

    fun isSeeded(): Boolean = seeded

    /**
     * 投用积分器：把积分姿态置为 [initial]（通常取系统 rotation_vector 的当前姿态），
     * 之后从下一个陀螺样本开始积分。传 null 表示从单位四元数开始（仅用于测试/无参考场景）。
     */
    fun seed(initial: Quaternion? = null, timestampNanos: Long = 0L) {
        integral = (initial ?: identityQuaternion()).normalized()
        reference = null
        seeded = true
        seedTimestampNanos = if (timestampNanos > 0L) timestampNanos else 0L
        lastTimestampNanos = 0L
        integratedSamples = 0L
        skippedIntervals = 0L
        lastDtSeconds = 0.0
    }

    /** 清空投用状态与统计（保留已设置的零偏）。 */
    fun reset() {
        integral = identityQuaternion()
        reference = null
        seeded = false
        seedTimestampNanos = 0L
        lastTimestampNanos = 0L
        integratedSamples = 0L
        skippedIntervals = 0L
        lastDtSeconds = 0.0
    }

    /** 更新参考姿态（系统 rotation_vector）；只用于对比/显示，从不写回积分姿态。 */
    fun setReference(reference: Quaternion?) {
        this.reference = if (reference != null && reference.isFinite()) reference.normalized() else null
    }

    /**
     * 用一条陀螺样本推进积分。
     *
     * @param gyroRadPerSec 已由调用方按需减去框架偏差估计后的角速度（rad/s，设备系）；
     *        本方法再减去 [gyroBias]（静止零偏标定），即最终"去偏"。
     * @param timestampNanos SensorEvent.timestamp（BOOTTIME 纳秒）。
     * @param reference 最新的系统参考姿态（可为 null；只是更新对比基准）。
     * @return 推进后的不可变状态。
     */
    fun update(
        gyroRadPerSec: DoubleArray,
        timestampNanos: Long,
        reference: Quaternion? = null,
    ): State {
        if (reference != null && reference.isFinite()) this.reference = reference.normalized()
        if (!seeded) return state()
        if (gyroRadPerSec.size < 3 || timestampNanos <= 0L) {
            skippedIntervals++
            return state()
        }
        val gx = gyroRadPerSec[0]
        val gy = gyroRadPerSec[1]
        val gz = gyroRadPerSec[2]
        if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) {
            skippedIntervals++
            return state()
        }
        if (lastTimestampNanos == 0L) {
            // 第一条样本只建立时间基准，不积分（dt 未知）。
            lastTimestampNanos = timestampNanos
            if (seedTimestampNanos == 0L) seedTimestampNanos = timestampNanos
            return state()
        }
        val dt = (timestampNanos - lastTimestampNanos) / 1_000_000_000.0
        lastTimestampNanos = timestampNanos
        lastDtSeconds = dt
        if (!dt.isFinite() || dt <= 0.0 || dt > MAX_DT_SECONDS) {
            skippedIntervals++
            return state()
        }
        val wx = gx - gyroBias[0]
        val wy = gy - gyroBias[1]
        val wz = gz - gyroBias[2]
        if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) {
            skippedIntervals++
            return state()
        }
        val delta = quaternionFromRotationVector(wx * dt, wy * dt, wz * dt)
        var next = integral.times(delta).normalized()
        // 规范符号（w >= 0）让显示/数值稳定；q 与 -q 是同一旋转。
        if (next.w < 0.0) next = Quaternion(-next.w, -next.x, -next.y, -next.z)
        integral = next
        integratedSamples++
        return state()
    }

    /** 当前不可变状态快照。 */
    fun state(): State {
        val ref = reference
        val separation = if (seeded && ref != null) angleBetweenDeg(integral, ref) else null
        val elapsed = if (seeded && seedTimestampNanos > 0L && lastTimestampNanos > seedTimestampNanos) {
            (lastTimestampNanos - seedTimestampNanos) / 1_000_000_000.0
        } else {
            0.0
        }
        val driftRate = if (separation != null && elapsed >= MIN_DRIFT_WINDOW_SECONDS) {
            separation / (elapsed / 60.0)
        } else {
            null
        }
        return State(
            integral = integral,
            reference = ref,
            separationDeg = separation,
            driftRateDegPerMinute = driftRate,
            elapsedSeconds = elapsed,
            integratedSamples = integratedSamples,
            skippedIntervals = skippedIntervals,
            lastDtSeconds = lastDtSeconds,
            seeded = seeded,
        )
    }
}
