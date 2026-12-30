package com.sensorlab.android.quality

import com.sensorlab.android.core.model.ChannelQuality
import com.sensorlab.android.core.model.Cn0Stats
import com.sensorlab.android.core.model.QualityReport
import com.sensorlab.android.core.util.Fmt

/**
 * Builds the human readable Chinese quality report that is written to
 * quality/quality_report.txt and shown in the UI. Purely derived from [QualityReport] so the text
 * and the JSON always describe exactly the same numbers.
 */
internal object QualityTextReport {

    private const val RULE = "============================================================================================"
    private const val THIN = "--------------------------------------------------------------------------------------------"

    fun build(report: QualityReport): String {
        val sb = StringBuilder(16 * 1024)
        sb.appendLine(RULE)
        sb.appendLine("Android Sensor Lab V1.0 - 数据质量分析报告 / Data Quality Report")
        sb.appendLine(RULE)
        sb.appendLine("会话 ID        : " + report.sessionId)
        sb.appendLine("生成时间 (UTC) : " + Fmt.utcIsoTime(report.generatedAtUtcMillis))
        sb.appendLine("报告 schema    : " + report.schemaVersion)
        sb.appendLine("数据来源       : 仅基于会话目录中真实存在的 CSV 与 session_manifest.json 计算；未使用任何模拟数据。")
        sb.appendLine("复现方式       : 本报告所有数字均可由会话目录中的 CSV 独立重算。")
        sb.appendLine()

        sb.appendLine("[1] 会话总体结论")
        if (report.overallNotes.isEmpty()) {
            sb.appendLine("  - 无")
        } else {
            for (note in report.overallNotes) sb.appendLine("  - " + note)
        }
        sb.appendLine()

        sb.appendLine("[2] 通道质量（每个 CSV 文件一段）")
        if (report.channelQuality.isEmpty()) {
            sb.appendLine("  - 会话中没有可分析的 CSV 通道。")
        } else {
            for (channel in report.channelQuality) appendChannel(sb, channel)
        }
        sb.appendLine()

        sb.appendLine("[3] GNSS 质量")
        appendGnss(sb, report)
        sb.appendLine()

        sb.appendLine("[4] 相机质量")
        appendCamera(sb, report)
        sb.appendLine()

        sb.appendLine("[5] 完整性事件（system/events.csv）")
        sb.appendLine("  事件总数: " + report.integrityEvents)
        if (report.integrityEventCodes.isEmpty()) {
            sb.appendLine("  - 未记录任何完整性事件。")
        } else {
            val sorted = report.integrityEventCodes.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            for (entry in sorted) sb.appendLine("  - " + entry.key + ": " + entry.value)
        }
        sb.appendLine()

        sb.appendLine("[6] 预留算法接口（V1.0 仅预留接口，未实现）")
        if (report.reservedAnalyses.isEmpty()) {
            sb.appendLine("  - 无")
        } else {
            for (item in report.reservedAnalyses) sb.appendLine("  - " + item)
        }
        sb.appendLine()

        sb.appendLine("[7] 说明与限制")
        sb.appendLine("  - 所有通道均无硬件序列号：无法区分应用队列丢包与底层采样间隙，只能报告疑似采样间隙(suspected gap)。")
        sb.appendLine("  - on-change 传感器不适用连续采样丢帧判据；其事件间隔不是采样周期。")
        sb.appendLine("  - 静态零偏估计仅用于初步参考，未做六位置标定、温度补偿或 Allan 方差标定，不得用于精密解算。")
        sb.appendLine("  - GNSS 室内无数据时明确报告不可用，不以任何方式伪造定位或卫星观测。")
        sb.appendLine("  - 相机时间戳只有在 SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME 时才与 CLOCK_BOOTTIME 可比。")
        sb.appendLine("  - V1.0 未实现任何标定、噪声分析或融合数值算法。")
        sb.appendLine()
        sb.appendLine(RULE)
        sb.appendLine("报告结束 / End of report")
        sb.appendLine(RULE)
        return sb.toString()
    }

    private fun appendChannel(sb: StringBuilder, channel: ChannelQuality) {
        sb.appendLine(THIN)
        sb.appendLine("文件: " + channel.relPath)
        sb.appendLine("  通道键      : " + channel.channelKey)
        sb.appendLine("  模态        : " + (channel.modality?.labelZh ?: "未知"))
        sb.appendLine("  传感器      : " + (channel.sensorName ?: "未知（未在 sensor_catalogue.json 中登记）"))
        sb.appendLine("  单位        : " + (channel.units ?: "未知"))
        sb.appendLine("  on-change   : " + (if (channel.isOnChangeSensor) "是（不适用连续采样丢帧判据）" else "否"))
        sb.appendLine("  样本数      : " + channel.sampleCount)
        sb.appendLine("  实际频率    : " + rateText(channel))
        sb.appendLine("  间隔(ns)    : " + intervalNanosText(channel))
        sb.appendLine("  间隔(ms)    : " + intervalMillisText(channel))
        sb.appendLine("  重复时间戳  : " + channel.duplicateTimestamps + "    逆序时间戳: " + channel.outOfOrderTimestamps)
        sb.appendLine("  长间隔      : " + channel.longGaps + "    非有限值: " + channel.nonFiniteValues)
        sb.appendLine("  队列丢弃    : " + channel.queueDropped + "    写错误: " + channel.writeErrors)
        if (channel.valueColumns.isNotEmpty()) {
            sb.appendLine("  值统计:")
            for (i in channel.valueColumns.indices) {
                val stats = channel.valueStats.getOrNull(i) ?: continue
                sb.appendLine(
                    "    " + channel.valueColumns[i] +
                        ": count=" + stats.count +
                        " mean=" + fmtNumber(stats.mean, 4) +
                        " std=" + fmtNumber(stats.stdDev, 4) +
                        " median=" + fmtNumber(stats.median, 4) +
                        " p95|x|=" + fmtNumber(stats.p95Abs, 4) +
                        " min=" + fmtNumber(stats.min, 4) +
                        " max=" + fmtNumber(stats.max, 4) +
                        " non_finite=" + stats.nonFinite
                )
            }
        }
        val bias = channel.staticBiasEstimate
        if (bias != null) {
            sb.appendLine("  静态零偏估计: [" + bias.joinToString(", ") { fmtNumber(it, 6) } + "]")
        } else {
            sb.appendLine("  静态零偏估计: 未给出")
        }
        channel.staticBiasNote?.let { sb.appendLine("  静态零偏说明: " + it) }
        if (channel.notes.isNotEmpty()) {
            sb.appendLine("  备注:")
            for (note in channel.notes) sb.appendLine("    - " + note)
        }
    }

    private fun appendGnss(sb: StringBuilder, report: QualityReport) {
        val gnss = report.gnss
        sb.appendLine("  定位次数            : " + gnss.locationFixes)
        sb.appendLine("  定位间隔 mean / p95 : " + fmtNumber(gnss.meanFixIntervalMs, 1) + " / " + fmtNumber(gnss.p95FixIntervalMs, 1) + " ms")
        sb.appendLine("  卫星观测行          : " + gnss.satelliteObservations)
        sb.appendLine("  used_in_fix 行      : " + gnss.usedInFixObservations)
        val constellations = gnss.constellations.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        val constellationText = if (constellations.isEmpty()) {
            "无"
        } else {
            constellations.joinToString("，") { it.key + "=" + it.value }
        }
        sb.appendLine("  星座分布            : " + constellationText)
        sb.appendLine("  C/N0 (全部卫星)     : " + cn0Text(gnss.cn0))
        if (gnss.cn0ByConstellation.isEmpty()) {
            sb.appendLine("  C/N0 (按星座)       : 无")
        } else {
            sb.appendLine("  C/N0 (按星座):")
            val entries = gnss.cn0ByConstellation.entries.sortedBy { it.key }
            for (entry in entries) {
                sb.appendLine("    " + entry.key + ": " + cn0Text(entry.value))
            }
        }
        sb.appendLine("  原始测量行          : " + gnss.measurementRows)
        sb.appendLine("  ADR 有效行          : " + gnss.adrValidRows + "（has_adr=true 且 adr_valid=true 且 adr_reset=false 且 adr_cycle_slip=false）")
        sb.appendLine("  伪距有效行          : " + gnss.pseudorangeValidRows)
        sb.appendLine("  时钟快照行          : " + gnss.clockRows + "    硬件时钟跳变: " + gnss.clockDiscontinuities)
        sb.appendLine("  NMEA 行             : " + gnss.nmeaRows)
        if (gnss.notes.isEmpty()) {
            sb.appendLine("  备注                : 无")
        } else {
            sb.appendLine("  备注:")
            for (note in gnss.notes) sb.appendLine("    - " + note)
        }
    }

    private fun appendCamera(sb: StringBuilder, report: QualityReport) {
        val camera = report.camera
        sb.appendLine("  帧数                : " + camera.frames)
        sb.appendLine("  帧间隔 mean / median / p95 : " +
            fmtNumber(camera.meanIntervalMs, 2) + " / " + fmtNumber(camera.medianIntervalMs, 2) + " / " +
            fmtNumber(camera.p95IntervalMs, 2) + " ms")
        sb.appendLine("  观测帧率            : " + fmtRateHz(camera.observedFps))
        sb.appendLine("  重复 / 逆序 / 长间隔: " + camera.duplicateTimestamps + " / " + camera.outOfOrderTimestamps + " / " + camera.longGaps)
        sb.appendLine("  时间戳来源已知帧    : " + camera.timestampSourceKnownFrames + " / " + camera.frames)
        sb.appendLine("  capture result 匹配 : " + camera.captureResultMatchedFrames + " / " + camera.frames)
        sb.appendLine("  曝光元数据帧        : " + camera.exposureMetadataFrames + " / " + camera.frames)
        sb.appendLine("  总字节              : " + camera.totalBytes + " (" + Fmt.bytes(camera.totalBytes) + ")")
        if (camera.notes.isEmpty()) {
            sb.appendLine("  备注                : 无")
        } else {
            sb.appendLine("  备注:")
            for (note in camera.notes) sb.appendLine("    - " + note)
        }
    }

    private fun rateText(channel: ChannelQuality): String {
        if (channel.isOnChangeSensor) return "不适用（on-change 事件传感器）"
        if (channel.observedRateHz == null) return "未计算（事件驱动或缺少时间戳，见备注）"
        return fmtRateHz(channel.observedRateHz)
    }

    private fun intervalNanosText(channel: ChannelQuality): String {
        val interval = channel.interval
        return "mean=" + fmtNumber(interval.meanNanos, 0) +
            " median=" + fmtNumber(interval.medianNanos, 0) +
            " std=" + fmtNumber(interval.stdNanos, 0) +
            " p95=" + fmtNumber(interval.p95Nanos, 0) +
            " min=" + (interval.minNanos?.toString() ?: "--") +
            " max=" + (interval.maxNanos?.toString() ?: "--")
    }

    private fun intervalMillisText(channel: ChannelQuality): String {
        val interval = channel.interval
        return "mean=" + fmtNanosAsMillis(interval.meanNanos) +
            " median=" + fmtNanosAsMillis(interval.medianNanos) +
            " std=" + fmtNanosAsMillis(interval.stdNanos) +
            " p95=" + fmtNanosAsMillis(interval.p95Nanos)
    }

    private fun cn0Text(cn0: Cn0Stats?): String {
        if (cn0 == null) return "无可用的 cn0_dbhz > 0 观测"
        return "count=" + cn0.count +
            " mean=" + fmtNumber(cn0.meanDbHz, 2) +
            " median=" + fmtNumber(cn0.medianDbHz, 2) +
            " p95=" + fmtNumber(cn0.p95DbHz, 2) +
            " min=" + fmtNumber(cn0.minDbHz, 2) +
            " max=" + fmtNumber(cn0.maxDbHz, 2) +
            " dBHz"
    }
}
