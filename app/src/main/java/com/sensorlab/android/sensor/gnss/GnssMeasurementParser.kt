package com.sensorlab.android.sensor.gnss

import android.location.GnssClock
import android.location.GnssMeasurement
import android.location.GnssStatus
import android.os.Build
import com.sensorlab.android.core.model.GnssClockRecord
import com.sensorlab.android.core.model.GnssMeasurementRecord
import java.util.Locale

/**
 * 把 framework 的 [GnssClock] / [GnssMeasurement] 转成不可变记录（owner: GNSS 模块）。
 *
 * 有效性规则（绝不把不可用字段当成 0 或当成有效观测）：
 *  - 伪距只有在 STATE_* 位满足"TOW/TOD 已知 + 已解码 + 比特同步 + 子帧同步"（星座相关的等效位）
 *    且 GnssClock.fullBiasNanos 可用时才计算；否则 pseudorangeMeters = NaN、pseudorangeValid = false，
 *    并在 pseudorangeNote 中写明具体原因。
 *  - 伪距实现为 ((t_rx − t_tx) mod 回绕周期) × c：t_rx = timeNanos + timeOffsetNanos − (fullBiasNanos + biasNanos)，
 *    t_tx = receivedSvTimeNanos。GPS/Galileo/BDS/QZSS/IRNSS/SBAS 的回绕周期为 1 周，
 *    GLONASS 为 1 天（TOD）。GLONASS 的 HAL 存在 "ns" 与 "1 ms 单位" 两种实现，
 *    因此按物理合理性（30..300 ms 传播时间窗口）判定单位，绝不假设。
 *  - ADR 只有同时含 ADR_STATE_VALID 且不含 RESET / CYCLE_SLIP 时才算有效。
 *  - 未施加卫星钟差 / 电离层 / 对流层 / 地球自转（Sagnac）改正：输出是原始几何伪距候选，
 *    不是最终精密定位观测量。
 *
 * 所有 framework getter 调用都包在 [safe] 中，单个字段异常不会导致整条记录丢失。
 */
object GnssMeasurementParser {

    /** 真空光速（SI 定义值），单位 m/s。 */
    const val SPEED_OF_LIGHT_MPS: Double = 299_792_458.0

    /** GPS/Galileo/BDS/QZSS/IRNSS/SBAS 的系统周回绕周期（ns）。 */
    private const val WEEK_NANOS: Long = 604_800_000_000_000L

    /** GLONASS 的系统日回绕周期（ns）。 */
    private const val DAY_NANOS: Long = 86_400_000_000_000L

    /** 物理上可接受的单程传播时间窗口：30 ms … 300 ms（ns）。 */
    private const val TRAVEL_MIN_NANOS: Long = 30_000_000L
    private const val TRAVEL_MAX_NANOS: Long = 300_000_000L

    private inline fun <T> safe(default: T, block: () -> T): T =
        try {
            block()
        } catch (t: Throwable) {
            default
        }

    /** 一个星座的伪距换算结果。note 会原样写入 CSV 的 pseudorange_note 列。 */
    private data class PseudorangeResult(
        val valid: Boolean,
        val meters: Double,
        val note: String,
    )

    /** 把 GnssClock 转成 [GnssClockRecord]。fullBiasNanos 不可用时写 0（模型无 has 标志，0 = 未知）。 */
    fun parseClock(
        clock: GnssClock,
        seq: Long,
        receiveNanos: Long,
        sessionElapsedNanos: Long,
    ): GnssClockRecord {
        val hasLeapSecond = safe(false) { clock.hasLeapSecond() }
        val hasTimeUncertainty = safe(false) { clock.hasTimeUncertaintyNanos() }
        val hasFullBias = safe(false) { clock.hasFullBiasNanos() }
        val hasBias = safe(false) { clock.hasBiasNanos() }
        val hasBiasUncertainty = safe(false) { clock.hasBiasUncertaintyNanos() }
        val hasDrift = safe(false) { clock.hasDriftNanosPerSecond() }
        val hasDriftUncertainty = safe(false) { clock.hasDriftUncertaintyNanosPerSecond() }
        // GnssClock.getReferenceCarrierFrequencyHzForIsb() 自 API 30 (R) 起存在：
        // SDK 守卫、has* 判断与 getter 调用写在同一分支内，lint NewApi 才能静态确认。
        var hasRefCarrier = false
        var refCarrier = Float.NaN
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            hasRefCarrier = safe(false) { clock.hasReferenceCarrierFrequencyHzForIsb() }
            if (hasRefCarrier) {
                refCarrier = safe(Float.NaN) { clock.referenceCarrierFrequencyHzForIsb.toFloat() }
            }
        }
        return GnssClockRecord(
            seq = seq,
            receiveNanos = receiveNanos,
            sessionElapsedNanos = sessionElapsedNanos,
            hardwareClockDiscontinuityCount = safe(0) { clock.hardwareClockDiscontinuityCount },
            hasLeapSecond = hasLeapSecond,
            leapSecond = if (hasLeapSecond) safe(0) { clock.leapSecond } else 0,
            timeNanos = safe(0L) { clock.timeNanos },
            hasTimeUncertaintyNanos = hasTimeUncertainty,
            timeUncertaintyNanos = if (hasTimeUncertainty) safe(Double.NaN) { clock.timeUncertaintyNanos } else Double.NaN,
            fullBiasNanos = if (hasFullBias) safe(0L) { clock.fullBiasNanos } else 0L,
            hasBiasNanos = hasBias,
            biasNanos = if (hasBias) safe(Double.NaN) { clock.biasNanos } else Double.NaN,
            hasBiasUncertaintyNanos = hasBiasUncertainty,
            biasUncertaintyNanos = if (hasBiasUncertainty) safe(Double.NaN) { clock.biasUncertaintyNanos } else Double.NaN,
            hasDriftNanosPerSecond = hasDrift,
            driftNanosPerSecond = if (hasDrift) safe(Double.NaN) { clock.driftNanosPerSecond } else Double.NaN,
            hasDriftUncertaintyNanosPerSecond = hasDriftUncertainty,
            driftUncertaintyNanosPerSecond = if (hasDriftUncertainty) {
                safe(Double.NaN) { clock.driftUncertaintyNanosPerSecond }
            } else {
                Double.NaN
            },
            referenceCarrierFrequencyHz = refCarrier,
            hasReferenceCarrierFrequencyHz = hasRefCarrier,
        )
    }

    /** 把一条 GnssMeasurement 转成 [GnssMeasurementRecord]，并计算伪距/ADR 有效性。 */
    @Suppress("DEPRECATION")
    fun parseMeasurement(
        measurement: GnssMeasurement,
        clock: GnssClock,
        seq: Long,
        receiveNanos: Long,
        sessionElapsedNanos: Long,
        measurementSeq: Long,
    ): GnssMeasurementRecord {
        val constellationType = safe(GnssStatus.CONSTELLATION_UNKNOWN) { measurement.constellationType }
        val state = safe(0) { measurement.state }
        val adrState = safe(0) { measurement.accumulatedDeltaRangeState }
        val isGlonass = constellationType == GnssStatus.CONSTELLATION_GLONASS

        val towKnown = if (isGlonass) {
            (state and GnssMeasurement.STATE_GLO_TOD_KNOWN) != 0
        } else {
            (state and GnssMeasurement.STATE_TOW_KNOWN) != 0
        }
        val towDecoded = if (isGlonass) {
            (state and GnssMeasurement.STATE_GLO_TOD_DECODED) != 0
        } else {
            (state and GnssMeasurement.STATE_TOW_DECODED) != 0
        }
        val codeLock = (state and GnssMeasurement.STATE_CODE_LOCK) != 0 ||
            (state and GnssMeasurement.STATE_GAL_E1BC_CODE_LOCK) != 0
        val bitSync = (state and GnssMeasurement.STATE_BIT_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_SYMBOL_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GLO_STRING_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_BDS_D2_BIT_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GAL_E1B_PAGE_SYNC) != 0
        val subFrameSync = (state and GnssMeasurement.STATE_SUBFRAME_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_BDS_D2_SUBFRAME_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GLO_STRING_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GAL_E1B_PAGE_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_SBAS_SYNC) != 0

        val adrStateValid = (adrState and GnssMeasurement.ADR_STATE_VALID) != 0
        val adrStateReset = (adrState and GnssMeasurement.ADR_STATE_RESET) != 0
        val adrStateCycleSlip = (adrState and GnssMeasurement.ADR_STATE_CYCLE_SLIP) != 0
        // AOSP GnssMeasurement 的 ADR 状态位只有 VALID / RESET / CYCLE_SLIP / HALF_CYCLE_*，
        // 没有 ADR 级 MULTIPATH 位；多路径由独立字段 getMultipathIndicator() 报告，
        // 已如实写入本记录的 multipathIndicator 列，这里保持 false，不伪造状态位。
        val adrStateMultipath = false
        // ADR_STATE_HALF_CYCLE_RESOLVED / _REPORTED 自 API 28 (P) 起存在。
        val adrHalfCycle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (adrState and (GnssMeasurement.ADR_STATE_HALF_CYCLE_RESOLVED or GnssMeasurement.ADR_STATE_HALF_CYCLE_REPORTED)) != 0
        } else {
            false
        }
        // ADR 数值只有在 VALID 且无 RESET / CYCLE_SLIP 时才可用（半周模糊不改变测距连续性，单独记录）。
        val adrUsable = adrStateValid && !adrStateReset && !adrStateCycleSlip

        val pseudorange = computePseudorange(clock, measurement)

        val hasCarrierFrequency = safe(false) { measurement.hasCarrierFrequencyHz() }
        val hasCarrierPhase = safe(false) { measurement.hasCarrierPhase() }
        val hasCarrierPhaseUncertainty = safe(false) { measurement.hasCarrierPhaseUncertainty() }
        val hasSnr = safe(false) { measurement.hasSnrInDb() }
        // hasAutomaticGainControlLevelDb() 自 API 26 起存在，API 33 起标记 deprecated 但仍可用。
        @Suppress("DEPRECATION")
        val hasAgc = safe(false) { measurement.hasAutomaticGainControlLevelDb() }
        // API 29 (Q) 起：code type；API 30 (R) 起：baseband C/N0 与 inter-signal bias。
        // SDK 守卫、has* 判断与 getter 调用写在同一分支内（lint NewApi 可见），低版本一律不可用。
        var hasCodeType = false
        var codeType = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hasCodeType = safe(false) { measurement.hasCodeType() }
            if (hasCodeType) {
                codeType = safe("") { measurement.codeType ?: "" }
            }
        }
        var hasBasebandCn0 = false
        var basebandCn0 = Double.NaN
        var hasFullIsb = false
        var fullIsb = Double.NaN
        var hasFullIsbUncertainty = false
        var fullIsbUncertainty = Double.NaN
        var hasSatIsb = false
        var satIsb = Double.NaN
        var hasSatIsbUncertainty = false
        var satIsbUncertainty = Double.NaN
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            hasBasebandCn0 = safe(false) { measurement.hasBasebandCn0DbHz() }
            if (hasBasebandCn0) {
                basebandCn0 = safe(Double.NaN) { measurement.basebandCn0DbHz }
            }
            hasFullIsb = safe(false) { measurement.hasFullInterSignalBiasNanos() }
            if (hasFullIsb) {
                fullIsb = safe(Double.NaN) { measurement.fullInterSignalBiasNanos }
            }
            hasFullIsbUncertainty = safe(false) { measurement.hasFullInterSignalBiasUncertaintyNanos() }
            if (hasFullIsbUncertainty) {
                fullIsbUncertainty = safe(Double.NaN) { measurement.fullInterSignalBiasUncertaintyNanos }
            }
            hasSatIsb = safe(false) { measurement.hasSatelliteInterSignalBiasNanos() }
            if (hasSatIsb) {
                satIsb = safe(Double.NaN) { measurement.satelliteInterSignalBiasNanos }
            }
            hasSatIsbUncertainty = safe(false) { measurement.hasSatelliteInterSignalBiasUncertaintyNanos() }
            if (hasSatIsbUncertainty) {
                satIsbUncertainty = safe(Double.NaN) { measurement.satelliteInterSignalBiasUncertaintyNanos }
            }
        }
        val constellationKnown = constellationType != GnssStatus.CONSTELLATION_UNKNOWN

        return GnssMeasurementRecord(
            seq = seq,
            receiveNanos = receiveNanos,
            sessionElapsedNanos = sessionElapsedNanos,
            measurementSeq = measurementSeq,
            svid = safe(0) { measurement.svid },
            constellationType = constellationType,
            constellationName = constellationName(constellationType),
            timeOffsetNanos = safe(Double.NaN) { measurement.timeOffsetNanos },
            state = state,
            receivedSvTimeNanos = safe(0L) { measurement.receivedSvTimeNanos },
            receivedSvTimeUncertaintyNanos = safe(0L) { measurement.receivedSvTimeUncertaintyNanos },
            cn0DbHz = safe(Double.NaN) { measurement.cn0DbHz },
            pseudorangeRateMetersPerSecond = safe(Double.NaN) { measurement.pseudorangeRateMetersPerSecond },
            pseudorangeRateUncertaintyMetersPerSecond = safe(Double.NaN) { measurement.pseudorangeRateUncertaintyMetersPerSecond },
            accumulatedDeltaRangeState = adrState,
            hasAccumulatedDeltaRangeMeters = adrUsable,
            accumulatedDeltaRangeMeters = if (adrUsable) safe(Double.NaN) { measurement.accumulatedDeltaRangeMeters } else Double.NaN,
            hasAccumulatedDeltaRangeUncertaintyMeters = adrUsable,
            accumulatedDeltaRangeUncertaintyMeters = if (adrUsable) {
                safe(Double.NaN) { measurement.accumulatedDeltaRangeUncertaintyMeters }
            } else {
                Double.NaN
            },
            hasCarrierFrequencyHz = hasCarrierFrequency,
            carrierFrequencyHz = if (hasCarrierFrequency) safe(Float.NaN) { measurement.carrierFrequencyHz } else Float.NaN,
            hasCarrierPhase = hasCarrierPhase,
            carrierPhase = if (hasCarrierPhase) safe(Double.NaN) { measurement.carrierPhase } else Double.NaN,
            hasCarrierPhaseUncertainty = hasCarrierPhaseUncertainty,
            carrierPhaseUncertainty = if (hasCarrierPhaseUncertainty) {
                safe(Double.NaN) { measurement.carrierPhaseUncertainty }
            } else {
                Double.NaN
            },
            multipathIndicator = safe(GnssMeasurement.MULTIPATH_INDICATOR_UNKNOWN) { measurement.multipathIndicator },
            hasSnrInDb = hasSnr,
            snrInDb = if (hasSnr) safe(Double.NaN) { measurement.snrInDb } else Double.NaN,
            hasAutomaticGainControlLevelDb = hasAgc,
            automaticGainControlLevelDb = if (hasAgc) safe(Double.NaN) { measurement.automaticGainControlLevelDb } else Double.NaN,
            hasBasebandCn0DbHz = hasBasebandCn0,
            basebandCn0DbHz = basebandCn0,
            hasFullInterSignalBiasNanos = hasFullIsb,
            fullInterSignalBiasNanos = fullIsb,
            hasFullInterSignalBiasUncertaintyNanos = hasFullIsbUncertainty,
            fullInterSignalBiasUncertaintyNanos = fullIsbUncertainty,
            hasSatelliteInterSignalBiasNanos = hasSatIsb,
            satelliteInterSignalBiasNanos = satIsb,
            hasSatelliteInterSignalBiasUncertaintyNanos = hasSatIsbUncertainty,
            satelliteInterSignalBiasUncertaintyNanos = satIsbUncertainty,
            hasCodeType = hasCodeType,
            codeType = codeType,
            // AOSP GnssMeasurement 不提供 "constellation for measurement" 字段：这里如实表示
            // "星座类型是否已知"，未知时 has=false，绝不编造一个星座名。
            hasConstellationForMeasurement = constellationKnown,
            constellationForMeasurementName = if (constellationKnown) constellationName(constellationType) else "",
            stateBitsValid = state != GnssMeasurement.STATE_UNKNOWN,
            stateBitsTowKnown = towKnown,
            stateBitsTowDecoded = towDecoded,
            // 无公开 "TOW known from full bias" 状态位：TOW 已知但未解调出 TOW 时才可能是由
            // fullBiasNanos / 辅助数据推出的，这里如实按此推断并保持 false 默认。
            stateBitsTowKnownFromFullBias = towKnown && !towDecoded,
            stateBitsMsbUnknown = (state and GnssMeasurement.STATE_MSEC_AMBIGUOUS) != 0,
            stateBitsSubFrameKnown = subFrameSync,
            // AOSP GnssMeasurement 的 state 位里没有每测量的星历/历书标志（只有 GnssStatus 有），
            // 因此这两列如实为 false，不伪造。
            stateBitsEphemerisKnown = false,
            stateBitsAlmanacKnown = false,
            stateBitsCodeLock = codeLock,
            stateBitsBitSync = bitSync,
            stateBitsSubFrameSync = subFrameSync,
            // 无独立 "TOW sync" 状态位：TOW 完整解出即等价于 TOW 同步。
            stateBitsTowSync = towDecoded,
            adrStateValid = adrStateValid,
            adrStateReset = adrStateReset,
            adrStateCycleSlip = adrStateCycleSlip,
            adrStateHalfCycleAmbiguity = adrHalfCycle,
            adrStateMultipath = adrStateMultipath,
            pseudorangeMeters = pseudorange.meters,
            pseudorangeValid = pseudorange.valid,
            pseudorangeNote = pseudorange.note,
        )
    }

    /**
     * 伪距计算（含 GLONASS 单位判定），返回结果与可读说明。
     * 说明保持较短，因为它会逐行写入 CSV。
     */
    private fun computePseudorange(clock: GnssClock, measurement: GnssMeasurement): PseudorangeResult {
        val constellation = safe(GnssStatus.CONSTELLATION_UNKNOWN) { measurement.constellationType }
        val state = safe(0) { measurement.state }
        val isGlonass = constellation == GnssStatus.CONSTELLATION_GLONASS
        val stateText = String.format(Locale.ROOT, "0x%08X", state)

        if (!safe(false) { clock.hasFullBiasNanos() } || safe(0L) { clock.fullBiasNanos } == 0L) {
            return PseudorangeResult(false, Double.NaN, "无效: fullBiasNanos 缺失或为 0，接收机时间未建立")
        }
        val towKnown = if (isGlonass) {
            (state and GnssMeasurement.STATE_GLO_TOD_KNOWN) != 0
        } else {
            (state and GnssMeasurement.STATE_TOW_KNOWN) != 0
        }
        val towDecoded = if (isGlonass) {
            (state and GnssMeasurement.STATE_GLO_TOD_DECODED) != 0
        } else {
            (state and GnssMeasurement.STATE_TOW_DECODED) != 0
        }
        if (!towKnown || !towDecoded) {
            return PseudorangeResult(false, Double.NaN, "无效: TOW/TOD 未同时已知且解码 state=$stateText")
        }
        val bitSync = (state and GnssMeasurement.STATE_BIT_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_SYMBOL_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GLO_STRING_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_BDS_D2_BIT_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GAL_E1B_PAGE_SYNC) != 0
        val subFrameSync = (state and GnssMeasurement.STATE_SUBFRAME_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_BDS_D2_SUBFRAME_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GLO_STRING_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_GAL_E1B_PAGE_SYNC) != 0 ||
            (state and GnssMeasurement.STATE_SBAS_SYNC) != 0
        if (!bitSync || !subFrameSync) {
            return PseudorangeResult(false, Double.NaN, "无效: 比特/子帧同步未建立 state=$stateText")
        }
        val receivedSvTimeNanos = safe(0L) { measurement.receivedSvTimeNanos }
        if (receivedSvTimeNanos <= 0L) {
            return PseudorangeResult(false, Double.NaN, "无效: receivedSvTimeNanos=0，无发射时刻")
        }

        // t_rx 用 Long 计算，避免 double 在 1e18 ns 量级只有约 256 ns 的分辨率损失。
        val timeNanos = safe(0L) { clock.timeNanos }
        val fullBiasNanos = safe(0L) { clock.fullBiasNanos }
        val biasNanos = if (safe(false) { clock.hasBiasNanos() }) safe(0.0) { clock.biasNanos } else 0.0
        val timeOffsetNanos = safe(0.0) { measurement.timeOffsetNanos }
        val tRxNanos = timeNanos + Math.round(timeOffsetNanos) - fullBiasNanos - Math.round(biasNanos)

        val periodNanos = if (isGlonass) DAY_NANOS else WEEK_NANOS
        val tRxInPeriod = Math.floorMod(tRxNanos, periodNanos)

        // GLONASS 的 HAL 存在把 TOD 报成 ns 或报成 1 ms 单位的两种实现：两种候选都算一遍，
        // 只有落在物理传播时间窗口内的候选才被采用。
        val candidates: List<Pair<Long, String>>
        if (isGlonass) {
            val msCandidate = if (receivedSvTimeNanos <= Long.MAX_VALUE / 1_000_000L) {
                receivedSvTimeNanos * 1_000_000L
            } else {
                Long.MAX_VALUE
            }
            candidates = listOf(
                msCandidate to "ms*1e6",
                receivedSvTimeNanos to "ns",
            )
        } else {
            candidates = listOf(receivedSvTimeNanos to "ns")
        }
        var chosenTravelNanos = -1L
        var chosenUnit = ""
        val details = StringBuilder()
        for ((tTxNanos, unit) in candidates) {
            val travelNanos = Math.floorMod(tRxInPeriod - tTxNanos, periodNanos)
            if (details.isNotEmpty()) details.append("; ")
            details.append(unit).append(" Δ=").append(String.format(Locale.ROOT, "%.3f", travelNanos / 1_000_000.0)).append("ms")
            if (chosenTravelNanos < 0L && travelNanos in TRAVEL_MIN_NANOS..TRAVEL_MAX_NANOS) {
                chosenTravelNanos = travelNanos
                chosenUnit = unit
            }
        }
        if (chosenTravelNanos < 0L) {
            return PseudorangeResult(
                false,
                Double.NaN,
                "无效: 候选伪距超出 30..300ms 传播窗口 [$details]",
            )
        }
        val meters = chosenTravelNanos.toDouble() * 1e-9 * SPEED_OF_LIGHT_MPS
        val periodText = if (isGlonass) "1d" else "1w"
        val note = String.format(
            Locale.ROOT,
            "有效: (t_rx-t_tx) mod %s, 发射时刻=%s, Δ=%.3fms, 未做钟差/电离层改正",
            periodText,
            chosenUnit,
            chosenTravelNanos / 1_000_000.0,
        )
        return PseudorangeResult(true, meters, note)
    }

    fun constellationName(type: Int): String = when (type) {
        android.location.GnssStatus.CONSTELLATION_GPS -> "GPS"
        android.location.GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        android.location.GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        android.location.GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        android.location.GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
        android.location.GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
        android.location.GnssStatus.CONSTELLATION_IRNSS -> "IRNSS"
        else -> "UNKNOWN($type)"
    }
}
