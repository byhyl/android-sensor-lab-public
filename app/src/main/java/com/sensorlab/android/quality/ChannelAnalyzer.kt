package com.sensorlab.android.quality

import com.sensorlab.android.core.model.CameraQuality
import com.sensorlab.android.core.model.ChannelQuality
import com.sensorlab.android.core.model.Cn0Stats
import com.sensorlab.android.core.model.GnssQuality
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.util.StatsUtil
import java.io.File
import kotlin.math.sqrt

/** Aggregated integrity event counters read from system/events.csv. */
internal data class EventSummary(
    val total: Int,
    val byCode: LinkedHashMap<String, Int>,
    val warnCount: Int,
    val errorCount: Int,
    val fatalCount: Int,
) {
    companion object {
        val EMPTY = EventSummary(0, LinkedHashMap(), 0, 0, 0)
    }
}

/**
 * Per file analysis that only depends on data on disk.
 *
 * Every function is defensive: a corrupted or missing file must degrade into a note, never into an
 * invented number and never into an exception that would abort the whole report.
 */
internal object ChannelAnalyzer {

    /**
     * Every channel carries this disclaimer. It is duplicated intentionally here (same text as
     * QualityAnalyzer.NO_HARDWARE_SEQUENCE_NOTE) so this file has no cross object compile
     * dependency and can never produce a false "verified" claim about packet loss.
     */
    private const val NO_HARDWARE_SEQUENCE_NOTE =
        "无硬件序列号，无法区分应用队列丢包与底层采样间隙，仅报告疑似采样间隙(suspected gap)。"

    private val ACCEL_CHANNELS = setOf("accel", "accel_uncal", "linear_accel", "gravity")
    private val GYRO_CHANNELS = setOf("gyro", "gyro_uncal")

    private const val ACCEL_STATIC_STD_THRESHOLD = 0.15
    private const val GYRO_STATIC_STD_THRESHOLD = 0.02
    private const val MIN_STATIC_SAMPLES = 50
    private const val STANDARD_GRAVITY = 9.80665

    private const val MAX_FIX_TIMESTAMPS = 500_000
    private const val MAX_CN0_SAMPLES = 500_000
    private const val MAX_FRAME_TIMESTAMPS = 500_000

    private val TIMESTAMP_COLUMNS = listOf(
        "timestamp_ns",
        "image_timestamp_ns",
        "receive_nanos",
        "session_elapsed_nanos",
    )

    private val GNSS_VALUE_COLUMNS: Map<String, List<String>> = mapOf(
        "gnss/locations.csv" to listOf(
            "latitude_deg",
            "longitude_deg",
            "altitude_ellipsoid_m",
            "speed_mps",
            "bearing_deg",
            "accuracy_horizontal_m",
        ),
        "gnss/satellites.csv" to listOf("cn0_dbhz", "elevation_deg", "azimuth_deg"),
        "gnss/measurements.csv" to listOf(
            "cn0_dbhz",
            "pseudorange_rate_mps",
            "pseudorange_meters",
            "snr_db",
            "baseband_cn0_dbhz",
        ),
        "gnss/clock.csv" to listOf(
            "time_uncertainty_nanos",
            "bias_nanos",
            "bias_uncertainty_nanos",
            "drift_nanos_per_second",
        ),
        "gnss/nmea.csv" to emptyList(),
    )

    private val CAMERA_VALUE_COLUMNS = listOf(
        "file_bytes",
        "exposure_time_ns",
        "frame_duration_ns",
        "rolling_shutter_skew_ns",
        "sensitivity_iso",
    )

    // ------------------------------------------------------------------------------------------
    // Generic sensor / CSV channel
    // ------------------------------------------------------------------------------------------

    fun analyzeChannel(
        sessionDir: File,
        file: File,
        modality: Modality,
        manifest: ManifestInfo,
        catalogue: SensorCatalogueInfo,
        maxTimestampSamples: Int,
        maxValueSamples: Int,
    ): ChannelQuality {
        val relPath = relativePath(sessionDir, file, modality)
        val channelKey = ChannelKeys.fromFile(modality.dir, file.nameWithoutExtension)
        val sensor = catalogue.sensors[channelKey]
        val isOnChange = sensor?.isOnChange ?: ChannelKeys.isOnChangeInferred(modality.dir, channelKey)
        val notes = ArrayList<String>()

        val counter = manifest.counters[channelKey]
        val dropped = counter?.droppedQueueFull ?: 0L
        val writeErrors = counter?.writeErrors ?: 0L

        if (!manifest.present) {
            notes.add("session_manifest.json 缺失：该通道的队列丢弃/写错误计数不可知，按 0 记录。")
        } else if (counter == null && manifest.counters.isNotEmpty()) {
            notes.add("manifest counters 中没有通道 " + channelKey + " 的记录：队列丢弃/写错误按 0 记录。")
        }

        if (modality == Modality.IMU || modality == Modality.ENVIRONMENT) {
            if (sensor == null) {
                val inferred = if (isOnChange) "是" else "否"
                notes.add(
                    "quality/sensor_catalogue.json 中未找到通道 " + channelKey +
                        "：传感器名称/单位不可知，on-change 属性按 modality/channel 推断为 " + inferred + "。"
                )
            } else {
                notes.add(
                    "传感器: " + (sensor.sensorName ?: "未知") +
                        "；单位: " + (sensor.unit ?: "未知") +
                        "；reporting_mode: " + (sensor.reportingMode ?: "未知") + "。"
                )
            }
        }

        val header = readCsvHeader(file)
        if (header == null) {
            notes.add(if (!file.isFile) "CSV 文件不存在或不可读。" else "CSV 文件为空或表头不可解析。")
            notes.add(NO_HARDWARE_SEQUENCE_NOTE)
            return ChannelQuality(
                relPath = relPath,
                modality = modality,
                channelKey = channelKey,
                sensorName = sensor?.sensorName,
                units = sensor?.unit,
                isOnChangeSensor = isOnChange,
                sampleCount = 0,
                interval = StatsUtil.intervalStats(LongArray(0)),
                observedRateHz = null,
                nonFiniteValues = 0,
                duplicateTimestamps = 0,
                outOfOrderTimestamps = 0,
                longGaps = 0,
                queueDropped = dropped,
                writeErrors = writeErrors,
                valueStats = emptyList(),
                valueColumns = emptyList(),
                staticBiasEstimate = null,
                staticBiasNote = null,
                notes = notes,
            )
        }

        val timestampColumn = TIMESTAMP_COLUMNS.firstOrNull { header.has(it) }
        if (timestampColumn == null) {
            notes.add("CSV 中未找到时间戳列（timestamp_ns / image_timestamp_ns / receive_nanos / session_elapsed_nanos），无法计算采样间隔。")
        } else {
            notes.add("时间戳列: " + timestampColumn + "（未改写原始时间戳，仅用于间隔统计）。")
        }

        val valueColumns = selectValueColumns(modality.dir, relPath, header)
        if (valueColumns.isEmpty()) {
            notes.add("CSV 中未找到可统计的数值列（IMU/环境为 v*/b*，GNSS/相机按已知列名映射），仅统计时间戳。")
        }
        val valueIndices = IntArray(valueColumns.size) { header.indexOf(valueColumns[it]) }
        val timestampIndex = if (timestampColumn == null) -1 else header.indexOf(timestampColumn)
        val accelIndices = resolveAccelIndices(modality, channelKey, header)

        val timestampBuffer = LongBuffer()
        val valueBuffers = ArrayList<DoubleBuffer>(valueColumns.size)
        for (i in valueColumns.indices) valueBuffers.add(DoubleBuffer())
        val magnitudeBuffer: DoubleBuffer? = if (accelIndices == null) null else DoubleBuffer()

        var invalidTimestampRows = 0
        var emptyValueFields = 0
        var unparsableValueFields = 0
        var timestampsTruncated = false
        var valuesTruncated = false
        var magnitudeTruncated = false

        val rowResult = streamCsvRows(file, header) { fields ->
            if (timestampIndex >= 0) {
                val stamp = longAt(fields, timestampIndex)
                if (stamp == null) {
                    invalidTimestampRows++
                } else if (!timestampsTruncated) {
                    if (timestampBuffer.size < maxTimestampSamples) timestampBuffer.add(stamp) else timestampsTruncated = true
                }
            }
            if (valueColumns.isNotEmpty() && !valuesTruncated) {
                for (i in valueIndices.indices) {
                    val raw = fields.getOrNull(valueIndices[i])?.trim()
                    if (raw == null || raw.isEmpty()) {
                        emptyValueFields++
                        continue
                    }
                    val parsed = raw.toDoubleOrNull()
                    if (parsed == null) {
                        unparsableValueFields++
                        continue
                    }
                    valueBuffers[i].add(parsed)
                }
                for (buf in valueBuffers) {
                    if (buf.size >= maxValueSamples) {
                        valuesTruncated = true
                        break
                    }
                }
            }
            if (accelIndices != null && !magnitudeTruncated && magnitudeBuffer != null) {
                val x = doubleAt(fields, accelIndices[0])
                val y = doubleAt(fields, accelIndices[1])
                val z = doubleAt(fields, accelIndices[2])
                if (x != null && y != null && z != null) {
                    if (magnitudeBuffer.size < maxValueSamples) {
                        magnitudeBuffer.add(sqrt(x * x + y * y + z * z))
                    } else {
                        magnitudeTruncated = true
                    }
                }
            }
        }

        if (rowResult.error != null) notes.add("读取 CSV 时中断：" + rowResult.error + "（已处理的行仍计入统计）。")
        if (rowResult.malformedRows > 0) notes.add(rowResult.malformedRows.toString() + " 行列数少于表头，可能被截断或损坏。")
        if (invalidTimestampRows > 0) notes.add(invalidTimestampRows.toString() + " 行时间戳缺失或非法，未参与间隔统计。")
        if (timestampsTruncated) notes.add("时间戳数量超过分析上限 " + maxTimestampSamples + "，间隔统计仅使用前 " + maxTimestampSamples + " 个样本。")
        if (valuesTruncated) notes.add("数值样本数量超过分析上限 " + maxValueSamples + "，值统计仅使用前 " + maxValueSamples + " 个样本（超长会话截断）。")
        if (emptyValueFields > 0) notes.add("值列中有 " + emptyValueFields + " 个空字段，未作为数值参与统计。")
        if (unparsableValueFields > 0) notes.add("值列中有 " + unparsableValueFields + " 个无法解析为数值的字段。")
        if (rowResult.dataRows == 0) notes.add("CSV 只有表头，没有数据行。")

        val interval = StatsUtil.intervalStats(timestampBuffer.toArray())
        val valueStats = valueBuffers.map { scalarStatsOf(it.toArray()) }
        var nonFiniteValues = 0
        for (stats in valueStats) nonFiniteValues += stats.nonFinite
        val magnitudeStats = magnitudeBuffer?.let { buffer ->
            val arr = buffer.toArray()
            if (arr.isEmpty()) null else scalarStatsOf(arr)
        }

        if (interval.duplicates > 0) notes.add("存在 " + interval.duplicates + " 个重复时间戳（相邻时间戳相同），疑似重复样本。")
        if (interval.outOfOrder > 0) notes.add("存在 " + interval.outOfOrder + " 个逆序时间戳（相邻时间戳回退），可能为回调/缓冲乱序。")
        if (interval.longGaps > 0) {
            notes.add("检测到 " + interval.longGaps + " 个疑似采样间隙(suspected gap)（阈值 = max(5 x 中位间隔, 1 s)）。")
        }
        if (nonFiniteValues > 0) notes.add("值列中存在 " + nonFiniteValues + " 个非有限值（NaN/Infinity），已从统计中排除。")
        if (dropped > 0) notes.add("应用队列满导致丢弃 " + dropped + " 条记录（来自 manifest counters）。")
        if (writeErrors > 0) notes.add("写入错误 " + writeErrors + " 条（来自 manifest counters）。")

        val category = classifyImuChannel(channelKey)
        val staticAnalysis = analyzeStaticBias(modality, category, channelKey, valueStats, notes)
        val staticBiasEstimate = staticAnalysis.first
        val staticBiasNote = staticAnalysis.second

        if (magnitudeStats != null && magnitudeStats.count > 0) {
            notes.add(
                "加速度模长 |a| = sqrt(v0^2+v1^2+v2^2)：mean=" + fmtNumber(magnitudeStats.mean) +
                    " m/s^2, std=" + fmtNumber(magnitudeStats.stdDev) +
                    " m/s^2, p95|x|=" + fmtNumber(magnitudeStats.p95Abs) +
                    ", min=" + fmtNumber(magnitudeStats.min) +
                    ", max=" + fmtNumber(magnitudeStats.max) +
                    " (n=" + magnitudeStats.count + ")。静止时理论上应接近 " + fmtNumber(STANDARD_GRAVITY, 4) +
                    " m/s^2（linear_accel/gravity 通道除外）。"
            )
        }
        if (valueColumns.any { it.startsWith("b") && isDigitName(it) }) {
            notes.add("b0..bN 为传感器框架上报的零偏估计（未校准传感器），已作为独立数值列统计。")
        }
        if (isOnChange) {
            notes.add("on-change 传感器不适用连续采样丢帧判据，未计算虚假采样率（observedRateHz 记为 null）。")
            if (interval.count >= 2) {
                notes.add(
                    "事件间隔（不是采样周期）：mean=" + fmtNanosAsMillis(interval.meanNanos) +
                        ", median=" + fmtNanosAsMillis(interval.medianNanos) +
                        ", p95=" + fmtNanosAsMillis(interval.p95Nanos) +
                        "；longGaps 仅作为事件间隔提示。"
                )
            } else {
                notes.add("事件数不足 2，无法给出事件间隔统计。")
            }
        }
        when (modality) {
            Modality.GNSS -> notes.add("该文件为 GNSS 观测/事件行：observedRateHz 表示行输出速率，不是固定采样周期。")
            Modality.CAMERA -> notes.add("相机帧文件：帧率与时间戳来源的结论见相机质量段。")
            Modality.SYSTEM -> notes.add("系统事件为事件驱动，无采样率概念（observedRateHz 记为 null）。")
            else -> Unit
        }

        val eventDriven = modality == Modality.SYSTEM
        val observedRateHz = if (isOnChange || eventDriven) null else interval.impliedRateHz

        notes.add(NO_HARDWARE_SEQUENCE_NOTE)

        return ChannelQuality(
            relPath = relPath,
            modality = modality,
            channelKey = channelKey,
            sensorName = sensor?.sensorName,
            units = sensor?.unit,
            isOnChangeSensor = isOnChange,
            sampleCount = rowResult.dataRows,
            interval = interval,
            observedRateHz = observedRateHz,
            nonFiniteValues = nonFiniteValues,
            duplicateTimestamps = interval.duplicates,
            outOfOrderTimestamps = interval.outOfOrder,
            longGaps = interval.longGaps,
            queueDropped = dropped,
            writeErrors = writeErrors,
            valueStats = valueStats,
            valueColumns = valueColumns,
            staticBiasEstimate = staticBiasEstimate,
            staticBiasNote = staticBiasNote,
            notes = notes,
        )
    }

    private fun relativePath(sessionDir: File, file: File, modality: Modality): String {
        return try {
            file.relativeTo(sessionDir).invariantSeparatorsPath
        } catch (t: Throwable) {
            modality.dir + "/" + file.name
        }
    }

    private fun resolveAccelIndices(modality: Modality, channelKey: String, header: CsvHeader): IntArray? {
        if (modality != Modality.IMU) return null
        if (!ACCEL_CHANNELS.contains(channelKey)) return null
        val i0 = header.indexOf("v0")
        val i1 = header.indexOf("v1")
        val i2 = header.indexOf("v2")
        if (i0 < 0 || i1 < 0 || i2 < 0) return null
        return intArrayOf(i0, i1, i2)
    }

    private fun classifyImuChannel(channelKey: String): String? {
        if (ACCEL_CHANNELS.contains(channelKey)) return "ACCEL"
        if (GYRO_CHANNELS.contains(channelKey)) return "GYRO"
        return null
    }

    /**
     * Preliminary static bias estimate for accel/gyro like IMU channels.
     * Returns (estimate, note). Never claims a calibration has been performed.
     */
    private fun analyzeStaticBias(
        modality: Modality,
        category: String?,
        channelKey: String,
        valueStats: List<com.sensorlab.android.core.util.ScalarStats>,
        notes: MutableList<String>,
    ): Pair<List<Double>?, String?> {
        if (modality != Modality.IMU || category == null) return Pair(null, null)
        if (valueStats.size < 3) {
            return Pair(null, "值列不足三轴，无法做静态零偏估计。")
        }
        val s0 = valueStats[0]
        val s1 = valueStats[1]
        val s2 = valueStats[2]
        val comparable = minOf(s0.count, minOf(s1.count, s2.count))
        if (comparable < MIN_STATIC_SAMPLES) {
            return Pair(null, "样本不足（三轴可比较样本 n=" + comparable + " < " + MIN_STATIC_SAMPLES + "），无法做静态零偏估计。")
        }
        val threshold = if (category == "ACCEL") ACCEL_STATIC_STD_THRESHOLD else GYRO_STATIC_STD_THRESHOLD
        val unit = if (category == "ACCEL") "m/s^2" else "rad/s"
        val stds = doubleArrayOf(s0.stdDev, s1.stdDev, s2.stdDev)
        var allStatic = true
        for (std in stds) {
            if (!std.isFinite() || std >= threshold) {
                allStatic = false
                break
            }
        }
        if (!allStatic) {
            val note = "未检测到静态段：三轴实际标准差 " + stds.joinToString { fmtNumber(it) } +
                " 未同时低于 " + threshold + " " + unit + "。"
            return Pair(null, note)
        }
        val estimate = listOf(s0.mean, s1.mean, s2.mean)
        val note = if (category == "ACCEL") {
            "检测到静态段（n=" + comparable + "，三轴标准差 " + stds.joinToString { fmtNumber(it) } +
                " 均 < " + threshold + " m/s^2）：staticBiasEstimate 为加速计静态均值，含重力，六位置标定后可分离；" +
                "当前未做任何标定。"
        } else {
            "检测到静态段（n=" + comparable + "，三轴标准差 " + stds.joinToString { fmtNumber(it) } +
                " 均 < " + threshold + " rad/s）：staticBiasEstimate 即角速率零偏的初步估计（未做温度补偿，未做 Allan 方差标定）。"
        }
        notes.add("静态段判定（" + channelKey + "）：三轴标准差均低于 " + threshold + " " + unit + "。")
        return Pair(estimate, note)
    }

    private fun selectValueColumns(modalityDir: String, relPath: String, header: CsvHeader): List<String> {
        return when (modalityDir) {
            "imu", "environment" -> header.columns.filter { isDigitName(it) }
            "gnss" -> gnssValueColumns(relPath, header)
            "camera" -> CAMERA_VALUE_COLUMNS.filter { header.has(it) }
            else -> emptyList()
        }
    }

    private fun gnssValueColumns(relPath: String, header: CsvHeader): List<String> {
        val known = GNSS_VALUE_COLUMNS[relPath] ?: return emptyList()
        return known.filter { header.has(it) }
    }

    // ------------------------------------------------------------------------------------------
    // GNSS
    // ------------------------------------------------------------------------------------------

    fun analyzeGnss(sessionDir: File, manifest: ManifestInfo): GnssQuality {
        val dir = File(sessionDir, "gnss")
        val notes = ArrayList<String>()

        var locationFixes = 0
        val fixTimestamps = LongBuffer()
        var locationRows = 0
        val locationsFile = File(dir, "locations.csv")
        val locationsHeader = readCsvHeader(locationsFile)
        if (locationsHeader != null) {
            val stampColumn = when {
                locationsHeader.has("session_elapsed_nanos") -> "session_elapsed_nanos"
                locationsHeader.has("receive_nanos") -> "receive_nanos"
                else -> "timestamp_ns"
            }
            val stampIndex = locationsHeader.indexOf(stampColumn)
            streamCsvRows(locationsFile, locationsHeader) { fields ->
                locationRows++
                val stamp = longAt(fields, stampIndex)
                if (stamp != null) {
                    locationFixes++
                    if (fixTimestamps.size < MAX_FIX_TIMESTAMPS) fixTimestamps.add(stamp)
                }
            }
        }
        val fixInterval = StatsUtil.intervalStats(fixTimestamps.toArray())
        val meanFixIntervalMs = fixInterval.meanNanos?.div(1_000_000.0)
        val p95FixIntervalMs = fixInterval.p95Nanos?.div(1_000_000.0)

        var satelliteObservations = 0
        var usedInFixObservations = 0
        val constellationCounts = LinkedHashMap<String, Int>()
        val cn0All = DoubleBuffer()
        val cn0ByConstellationBuffers = LinkedHashMap<String, DoubleBuffer>()
        val satellitesFile = File(dir, "satellites.csv")
        val satellitesHeader = readCsvHeader(satellitesFile)
        if (satellitesHeader != null) {
            streamCsvRows(satellitesFile, satellitesHeader) { fields ->
                satelliteObservations++
                val constellationRaw = stringField(fields, satellitesHeader, "constellation_name")
                val constellation = if (constellationRaw.isNullOrEmpty()) "UNKNOWN" else constellationRaw
                constellationCounts[constellation] = (constellationCounts[constellation] ?: 0) + 1
                if (boolField(fields, satellitesHeader, "used_in_fix") == true) usedInFixObservations++
                val cn0 = doubleField(fields, satellitesHeader, "cn0_dbhz")
                if (cn0 != null && cn0.isFinite() && cn0 > 0.0) {
                    if (cn0All.size < MAX_CN0_SAMPLES) cn0All.add(cn0)
                    val buffer = cn0ByConstellationBuffers.getOrPut(constellation) { DoubleBuffer() }
                    if (buffer.size < MAX_CN0_SAMPLES) buffer.add(cn0)
                }
            }
        }
        val cn0 = cn0StatsOf(cn0All.toArray())
        val cn0ByConstellation = LinkedHashMap<String, Cn0Stats>()
        for ((constellation, buffer) in cn0ByConstellationBuffers) {
            val stats = cn0StatsOf(buffer.toArray())
            if (stats != null) cn0ByConstellation[constellation] = stats
        }

        var measurementRows = 0
        var adrValidRows = 0
        var pseudorangeValidRows = 0
        val measurementsFile = File(dir, "measurements.csv")
        val measurementsHeader = readCsvHeader(measurementsFile)
        if (measurementsHeader != null) {
            streamCsvRows(measurementsFile, measurementsHeader) { fields ->
                measurementRows++
                val hasAdr = boolField(fields, measurementsHeader, "has_adr")
                val adrValid = boolField(fields, measurementsHeader, "adr_valid")
                val adrReset = boolField(fields, measurementsHeader, "adr_reset")
                val adrCycleSlip = boolField(fields, measurementsHeader, "adr_cycle_slip")
                if (hasAdr == true && adrValid == true && adrReset == false && adrCycleSlip == false) {
                    adrValidRows++
                }
                if (boolField(fields, measurementsHeader, "pseudorange_valid") == true) {
                    pseudorangeValidRows++
                }
            }
        }

        var clockRows = 0
        var clockDiscontinuities = 0
        val clockFile = File(dir, "clock.csv")
        val clockHeader = readCsvHeader(clockFile)
        if (clockHeader != null) {
            var previousDiscontinuity: Long? = null
            streamCsvRows(clockFile, clockHeader) { fields ->
                clockRows++
                val current = longField(fields, clockHeader, "hardware_clock_discontinuity_count")
                if (current != null) {
                    val previous = previousDiscontinuity
                    if (previous != null && current != previous) clockDiscontinuities++
                    previousDiscontinuity = current
                }
            }
        }

        var nmeaRows = 0
        val nmeaFile = File(dir, "nmea.csv")
        val nmeaHeader = readCsvHeader(nmeaFile)
        if (nmeaHeader != null) {
            streamCsvRows(nmeaFile, nmeaHeader) { _ -> nmeaRows++ }
        }

        val anyGnssData = locationRows > 0 || satelliteObservations > 0 || measurementRows > 0 ||
            clockRows > 0 || nmeaRows > 0
        if (!dir.isDirectory) {
            notes.add("会话未包含 GNSS 目录（未启用 GNSS 或权限未授予）。")
        }
        if (!anyGnssData) {
            notes.add("未获得有效 GNSS 观测（可能为室内），需室外复测。")
        } else {
            if (locationFixes == 0) notes.add("有 GNSS 数据但没有成功定位行（可能未收敛、权限被拒或信号不足）。")
            if (locationFixes >= 2) {
                notes.add(
                    "定位间隔（session_elapsed_nanos 差分）：mean=" + fmtNanosAsMillis(meanFixIntervalMs) +
                        ", p95=" + fmtNanosAsMillis(p95FixIntervalMs) + "。"
                )
            }
            if (satelliteObservations == 0) {
                notes.add("无卫星状态行（GnssStatus 未回调）。")
            } else if (usedInFixObservations == 0) {
                notes.add("有卫星观测但 used_in_fix 全部为 false：卫星未参与定位解算。")
            }
            if (cn0 == null) {
                notes.add("无有效 C/N0（cn0_dbhz > 0 的行数为 0）。")
            } else if (cn0.medianDbHz < 20.0) {
                notes.add("C/N0 中位数 " + fmtNumber(cn0.medianDbHz, 1) + " dBHz 偏低（< 20 dBHz），信号质量差。")
            } else if (cn0.medianDbHz >= 35.0) {
                notes.add("C/N0 中位数 " + fmtNumber(cn0.medianDbHz, 1) + " dBHz，信号质量良好。")
            }
            if (measurementRows == 0) {
                notes.add("无 GNSS 原始测量行（GnssMeasurement 未启用或设备不支持）。")
            } else if (adrValidRows == 0) {
                notes.add("存在测量行但没有有效 ADR 载波相位观测，V1.0 数据不足以做 RTK/PPP 分析。")
            }
            if (clockDiscontinuities > 0) {
                notes.add("GNSS 硬件时钟跳变 " + clockDiscontinuities + " 次，跨跳变的伪距/载波差分需分段处理。")
            }
        }
        if (manifest.enableGnss && !anyGnssData) {
            notes.add("采集配置启用了 GNSS，但没有写入任何 GNSS 数据：可能未定位、权限受限或设备无 GNSS。")
        }

        return GnssQuality(
            locationFixes = locationFixes,
            meanFixIntervalMs = meanFixIntervalMs,
            p95FixIntervalMs = p95FixIntervalMs,
            satelliteObservations = satelliteObservations,
            usedInFixObservations = usedInFixObservations,
            constellations = constellationCounts,
            cn0 = cn0,
            cn0ByConstellation = cn0ByConstellation,
            measurementRows = measurementRows,
            adrValidRows = adrValidRows,
            pseudorangeValidRows = pseudorangeValidRows,
            clockRows = clockRows,
            clockDiscontinuities = clockDiscontinuities,
            nmeaRows = nmeaRows,
            notes = notes,
        )
    }

    fun emptyGnss(notes: List<String>): GnssQuality = GnssQuality(
        locationFixes = 0,
        meanFixIntervalMs = null,
        p95FixIntervalMs = null,
        satelliteObservations = 0,
        usedInFixObservations = 0,
        constellations = emptyMap(),
        cn0 = null,
        cn0ByConstellation = emptyMap(),
        measurementRows = 0,
        adrValidRows = 0,
        pseudorangeValidRows = 0,
        clockRows = 0,
        clockDiscontinuities = 0,
        nmeaRows = 0,
        notes = notes,
    )

    // ------------------------------------------------------------------------------------------
    // Camera
    // ------------------------------------------------------------------------------------------

    fun analyzeCamera(sessionDir: File, manifest: ManifestInfo): CameraQuality {
        val file = File(sessionDir, "camera/frames.csv")
        val notes = ArrayList<String>()
        val header = readCsvHeader(file)
        if (header == null) {
            notes.add(
                if (manifest.enableCamera) {
                    "采集配置启用了相机，但 camera/frames.csv 不存在或为空：相机可能启动失败。"
                } else {
                    "会话未采集相机帧（未启用相机或相机不可用）。"
                }
            )
            return emptyCamera(notes)
        }

        val timestampIndex = header.indexOf("image_timestamp_ns")
        val timestamps = LongBuffer()
        var frames = 0
        var invalidTimestampRows = 0
        var timestampSourceKnown = 0
        var captureResultMatched = 0
        var exposureMetadata = 0
        var totalBytes = 0L
        val timestampSources = LinkedHashMap<String, Int>()

        val rowResult = streamCsvRows(file, header) { fields ->
            frames++
            val stamp = longAt(fields, timestampIndex)
            if (stamp == null) {
                invalidTimestampRows++
            } else if (timestamps.size < MAX_FRAME_TIMESTAMPS) {
                timestamps.add(stamp)
            }
            if (boolField(fields, header, "timestamp_source_known") == true) timestampSourceKnown++
            if (boolField(fields, header, "capture_result_matched") == true) captureResultMatched++
            if (boolField(fields, header, "exposure_time_available") == true) exposureMetadata++
            val bytes = longField(fields, header, "file_bytes")
            if (bytes != null && bytes > 0L) totalBytes += bytes
            val source = stringField(fields, header, "timestamp_source")
            if (!source.isNullOrEmpty()) timestampSources[source] = (timestampSources[source] ?: 0) + 1
        }

        val interval = StatsUtil.intervalStats(timestamps.toArray())
        val meanIntervalMs = interval.meanNanos?.div(1_000_000.0)
        val medianIntervalMs = interval.medianNanos?.div(1_000_000.0)
        val p95IntervalMs = interval.p95Nanos?.div(1_000_000.0)
        val observedFps = interval.impliedRateHz

        if (rowResult.error != null) notes.add("读取 camera/frames.csv 时中断：" + rowResult.error + "。")
        if (frames == 0) notes.add("camera/frames.csv 只有表头，没有帧行。")
        if (invalidTimestampRows > 0) notes.add(invalidTimestampRows.toString() + " 帧缺少 image_timestamp_ns，未参与帧间隔统计。")
        if (frames > 0) {
            if (timestampSourceKnown == 0) {
                notes.add("相机时间戳来源未知，不得假设与 IMU 对齐。")
            } else if (timestampSourceKnown < frames) {
                notes.add(
                    "时间戳来源已知的帧仅有 " + timestampSourceKnown + "/" + frames +
                        "：来源未知的帧不得假设与 IMU 对齐。"
                )
            }
            if (captureResultMatched < frames) {
                notes.add("有 " + (frames - captureResultMatched) + " 帧未匹配到 capture result，曝光/灵敏度元数据可能缺失。")
            }
            if (exposureMetadata == 0) notes.add("没有曝光/灵敏度元数据（CAPTURE_RESULT 未返回曝光或 ISO）。")
            if (totalBytes <= 0L) notes.add("file_bytes 合计为 0：JPEG 可能未落盘（只有元数据行）。")
            if (timestampSources.isNotEmpty()) {
                notes.add("时间戳来源分布：" + timestampSources.entries.joinToString("，") { it.key + "=" + it.value } + "。")
            }
            val periodMs = manifest.cameraJpegPeriodMs
            if (periodMs != null && periodMs > 0L && observedFps != null && observedFps.isFinite()) {
                val expectedFps = 1000.0 / periodMs
                val ratio = observedFps / expectedFps
                if (ratio < 0.8 || ratio > 1.25) {
                    notes.add(
                        "观测帧率 " + fmtRateHz(observedFps) + " 与配置间隔 " + periodMs + " ms（期望 " +
                            fmtNumber(expectedFps, 2) + " fps）偏差较大，可能为丢帧或处理耗时。"
                    )
                }
            }
            if (interval.duplicates > 0) notes.add("存在 " + interval.duplicates + " 个重复帧时间戳。")
            if (interval.outOfOrder > 0) notes.add("存在 " + interval.outOfOrder + " 个逆序帧时间戳。")
            if (interval.longGaps > 0) notes.add("检测到 " + interval.longGaps + " 个疑似帧间隔间隙(suspected gap)。")
        }

        return CameraQuality(
            frames = frames,
            meanIntervalMs = meanIntervalMs,
            medianIntervalMs = medianIntervalMs,
            p95IntervalMs = p95IntervalMs,
            observedFps = observedFps,
            duplicateTimestamps = interval.duplicates,
            outOfOrderTimestamps = interval.outOfOrder,
            longGaps = interval.longGaps,
            timestampSourceKnownFrames = timestampSourceKnown,
            captureResultMatchedFrames = captureResultMatched,
            exposureMetadataFrames = exposureMetadata,
            totalBytes = totalBytes,
            notes = notes,
        )
    }

    fun emptyCamera(notes: List<String>): CameraQuality = CameraQuality(
        frames = 0,
        meanIntervalMs = null,
        medianIntervalMs = null,
        p95IntervalMs = null,
        observedFps = null,
        duplicateTimestamps = 0,
        outOfOrderTimestamps = 0,
        longGaps = 0,
        timestampSourceKnownFrames = 0,
        captureResultMatchedFrames = 0,
        exposureMetadataFrames = 0,
        totalBytes = 0L,
        notes = notes,
    )

    // ------------------------------------------------------------------------------------------
    // Integrity events
    // ------------------------------------------------------------------------------------------

    fun analyzeEvents(sessionDir: File): EventSummary {
        val file = File(sessionDir, "system/events.csv")
        val header = readCsvHeader(file) ?: return EventSummary.EMPTY
        val byCode = LinkedHashMap<String, Int>()
        var total = 0
        var warn = 0
        var error = 0
        var fatal = 0
        streamCsvRows(file, header) { fields ->
            total++
            val codeRaw = stringField(fields, header, "code")
            val code = if (codeRaw.isNullOrEmpty()) "UNKNOWN" else codeRaw
            byCode[code] = (byCode[code] ?: 0) + 1
            when (stringField(fields, header, "severity")?.uppercase()) {
                "WARN" -> warn++
                "ERROR" -> error++
                "FATAL" -> fatal++
                else -> Unit
            }
        }
        return EventSummary(total, byCode, warn, error, fatal)
    }
}
