package com.sensorlab.android.quality

import com.sensorlab.android.core.model.CameraQuality
import com.sensorlab.android.core.model.ChannelQuality
import com.sensorlab.android.core.model.GnssQuality
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.QualityReport
import com.sensorlab.android.core.model.SessionContract
import com.sensorlab.android.core.util.Csv
import com.sensorlab.android.core.util.Fmt
import java.io.File

/**
 * Offline data quality analysis over a finished session directory (owner: Quality/Analysis module).
 *
 * Everything is computed from the CSV files that actually exist on disk, so the report is fully
 * reproducible outside the app. Pure JVM code (no android imports) so it can be unit tested.
 *
 * Required analyses implemented here: actual sampling rate, adjacent interval mean/median/std/P95,
 * duplicate and out-of-order timestamps, long gap detection, queue overflow counters from the
 * manifest, non-finite values, per column scalar statistics, preliminary static IMU bias,
 * acceleration magnitude, GNSS C/N0 statistics, camera frame intervals, integrity events.
 *
 * On-change sensors are never judged with continuous-sampling frame-drop criteria, and without a
 * hardware sequence number the report always says suspected sampling gap instead of packet loss.
 */
object QualityAnalyzer {

    const val REPORT_SCHEMA_VERSION: Int = 1
    const val QUALITY_JSON_REL: String = "quality/quality_report.json"
    const val QUALITY_TEXT_REL: String = "quality/quality_report.txt"

    /** Mandatory disclaimer for every channel: Android sensor events carry no hardware sequence. */
    const val NO_HARDWARE_SEQUENCE_NOTE: String =
        "无硬件序列号，无法区分应用队列丢包与底层采样间隙，仅报告疑似采样间隙(suspected gap)。"

    /** Hard safety caps so an unexpectedly huge CSV cannot exhaust the phone heap. */
    private const val MAX_TIMESTAMP_SAMPLES = 2_000_000
    private const val MAX_VALUE_SAMPLES = 1_000_000

    /** Algorithms reserved for V1.x. V1.0 ships the interface only and never fakes results. */
    val RESERVED_ANALYSES: List<String> = listOf(
        "Allan 方差 / 噪声分析：RESERVED — V1.0 仅预留接口，未实现",
        "六位置 IMU 标定：RESERVED — V1.0 仅预留接口，未实现",
        "磁力计椭球拟合：RESERVED — V1.0 仅预留接口，未实现",
        "多模态时间偏移估计：RESERVED — V1.0 仅预留接口，未实现",
        "GNSS/INS 松组合：RESERVED — V1.0 仅预留接口，未实现",
        "视觉惯性初始化：RESERVED — V1.0 仅预留接口，未实现",
    )

    /**
     * Analyses one session directory. Never throws for missing or corrupted data: every problem is
     * reported in [QualityReport.overallNotes] or the affected channel notes.
     */
    fun analyze(sessionDir: File): QualityReport {
        val generatedAt = System.currentTimeMillis()
        val manifest = ManifestInfo.load(File(sessionDir, SessionContract.MANIFEST_FILE))
        val catalogue = SensorCatalogueInfo.load(File(sessionDir, SessionContract.SENSOR_CATALOGUE_FILE))
        val sessionId = manifest.sessionId?.takeIf { it.isNotBlank() }
            ?: sessionDir.name.takeIf { it.isNotBlank() }
            ?: "unknown_session"

        val analysisNotes = ArrayList<String>()
        if (!sessionDir.isDirectory) {
            analysisNotes.add("会话目录不存在或不可访问：" + sessionDir.absolutePath)
        }

        val channels = ArrayList<ChannelQuality>()
        for (modality in Modality.entries) {
            val dir = File(sessionDir, modality.dir)
            val files: List<File> = try {
                if (!dir.isDirectory) {
                    emptyList()
                } else {
                    dir.listFiles()
                        ?.filter { it.isFile && it.extension.equals("csv", ignoreCase = true) }
                        ?.sortedBy { it.name }
                        ?: emptyList()
                }
            } catch (t: Throwable) {
                analysisNotes.add("无法列出 " + modality.dir + " 目录：" + t.javaClass.simpleName + ": " + t.message)
                emptyList()
            }
            for (file in files) {
                try {
                    channels.add(
                        ChannelAnalyzer.analyzeChannel(
                            sessionDir = sessionDir,
                            file = file,
                            modality = modality,
                            manifest = manifest,
                            catalogue = catalogue,
                            maxTimestampSamples = MAX_TIMESTAMP_SAMPLES,
                            maxValueSamples = MAX_VALUE_SAMPLES,
                        )
                    )
                } catch (t: Throwable) {
                    analysisNotes.add(
                        "分析 " + modality.dir + "/" + file.name + " 失败：" + t.javaClass.simpleName + ": " + t.message
                    )
                }
            }
        }

        val gnss: GnssQuality = try {
            ChannelAnalyzer.analyzeGnss(sessionDir, manifest)
        } catch (t: Throwable) {
            ChannelAnalyzer.emptyGnss(listOf("GNSS 分析失败：" + t.javaClass.simpleName + ": " + t.message))
        }
        val camera: CameraQuality = try {
            ChannelAnalyzer.analyzeCamera(sessionDir, manifest)
        } catch (t: Throwable) {
            ChannelAnalyzer.emptyCamera(listOf("相机分析失败：" + t.javaClass.simpleName + ": " + t.message))
        }
        val events: EventSummary = try {
            ChannelAnalyzer.analyzeEvents(sessionDir)
        } catch (t: Throwable) {
            EventSummary.EMPTY
        }

        val overallNotes = buildOverallNotes(sessionDir, manifest, channels, gnss, camera, events, analysisNotes)
        val draft = QualityReport(
            schemaVersion = REPORT_SCHEMA_VERSION,
            sessionId = sessionId,
            generatedAtUtcMillis = generatedAt,
            channelQuality = channels,
            gnss = gnss,
            camera = camera,
            integrityEvents = events.total,
            integrityEventCodes = events.byCode,
            overallNotes = overallNotes,
            reservedAnalyses = RESERVED_ANALYSES,
            textReport = "",
        )
        return draft.copy(textReport = QualityTextReport.build(draft))
    }

    /**
     * Writes quality/quality_report.json and quality/quality_report.txt next to the session data.
     * Returns true only when both files were written.
     */
    fun writeReport(sessionDir: File, report: QualityReport): Boolean {
        return try {
            val qualityDir = File(sessionDir, "quality")
            if (!qualityDir.isDirectory && !qualityDir.mkdirs()) return false
            val jsonText = report.toJson().toJsonString(pretty = true)
            val text = report.textReport.ifBlank { QualityTextReport.build(report) }
            val jsonOk = writeTextAtomic(File(qualityDir, "quality_report.json"), jsonText)
            val textOk = writeTextAtomic(File(qualityDir, "quality_report.txt"), text)
            jsonOk && textOk
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * Reads an arbitrary CSV of the session. Returns header + data rows in file order; returns an
     * empty list when the path is unsafe, does not exist or cannot be decoded.
     */
    fun loadCsv(sessionDir: File, relPath: String): List<List<String>> =
        loadCsv(sessionDir, relPath, Int.MAX_VALUE)

    /** Same as [loadCsv] but stops after [maxLines] lines (header included). Used by the UI preview. */
    fun loadCsv(sessionDir: File, relPath: String, maxLines: Int): List<List<String>> {
        val safePath = normalizeRelPath(relPath) ?: return emptyList()
        if (maxLines <= 0) return emptyList()
        val file = File(sessionDir, safePath)
        if (!file.isFile) return emptyList()
        val rows = ArrayList<List<String>>()
        return try {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                while (rows.size < maxLines) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    rows.add(Csv.parseLine(line))
                }
            }
            rows
        } catch (t: Throwable) {
            rows
        }
    }

    private fun buildOverallNotes(
        sessionDir: File,
        manifest: ManifestInfo,
        channels: List<ChannelQuality>,
        gnss: GnssQuality,
        camera: CameraQuality,
        events: EventSummary,
        analysisNotes: List<String>,
    ): List<String> {
        val notes = ArrayList<String>()
        notes.addAll(analysisNotes)

        if (channels.isEmpty()) {
            notes.add("未在会话目录中发现任何可分析的 CSV 文件（imu/ environment/ gnss/ camera/ system/），无法给出数据质量结论。")
        } else {
            val totalSamples = channels.sumOf { it.sampleCount }
            notes.add("共分析 " + channels.size + " 个 CSV 通道，总样本 " + totalSamples + " 条。")
            val distribution = LinkedHashMap<String, Int>()
            for (channel in channels) {
                val label = channel.modality?.labelZh ?: "未知模态"
                distribution[label] = (distribution[label] ?: 0) + 1
            }
            notes.add("通道分布：" + distribution.entries.joinToString("，") { it.key + " " + it.value + " 个文件" } + "。")
            val presentModalities = Modality.entries.filter { File(sessionDir, it.dir).isDirectory }
            val modalityText = if (presentModalities.isEmpty()) {
                "（无任何模态目录）"
            } else {
                "（" + presentModalities.joinToString("、") { it.labelZh } + "）"
            }
            notes.add(
                "数据完整性：磁盘上存在 " + presentModalities.size + "/" + Modality.entries.size +
                    " 个模态目录" + modalityText + "。"
            )
        }

        if (!manifest.present) {
            notes.add("session_manifest.json 缺失：会话可能异常终止；队列丢弃/写错误计数、采集配置与时钟域信息不可用（相关计数按 0 处理）。")
        } else {
            if (manifest.parseError != null) {
                notes.add("session_manifest.json 解析失败：" + manifest.parseError + "；相关元数据不可用。")
            }
            manifest.durationSeconds?.let { notes.add("会话时长：" + fmtNumber(it, 1) + " s（来自 manifest）。") }
            manifest.label?.takeIf { it.isNotBlank() }?.let { notes.add("会话标签：" + it) }
            when (manifest.completedCleanly) {
                true -> notes.add("会话正常结束（manifest completed_cleanly=true）。")
                false -> notes.add("会话未正常结束（manifest completed_cleanly=false）：数据可能被截断。")
                null -> Unit
            }
        }

        if (manifest.present) {
            val presentModalities = channels.mapNotNull { it.modality }.toSet()
            if (manifest.imuChannels.isNotEmpty() && !presentModalities.contains(Modality.IMU)) {
                notes.add("采集配置包含 IMU 通道，但没有 imu/*.csv 数据：IMU 采集可能失败。")
            }
            if (manifest.environmentChannels.isNotEmpty() && !presentModalities.contains(Modality.ENVIRONMENT)) {
                notes.add("采集配置包含环境传感器通道，但没有 environment/*.csv 数据。")
            }
            if (manifest.enableGnss && !presentModalities.contains(Modality.GNSS)) {
                notes.add("采集配置启用了 GNSS，但没有 gnss/*.csv 数据。")
            }
            if (manifest.enableCamera && manifest.cameraFormat != "MP4" && !presentModalities.contains(Modality.CAMERA)) {
                notes.add("采集配置启用了相机，但没有 camera/frames.csv。")
            }
        }

        val dropped = channels.sumOf { it.queueDropped }
        val writeErrors = channels.sumOf { it.writeErrors }
        if (dropped > 0L || writeErrors > 0L) {
            val affected = channels.filter { it.queueDropped > 0L || it.writeErrors > 0L }
                .joinToString("；") { it.relPath + "(丢弃 " + it.queueDropped + " / 写错误 " + it.writeErrors + ")" }
            notes.add("队列丢弃合计 " + dropped + " 条，写入错误合计 " + writeErrors + " 条（来自 manifest counters）；受影响通道：" + affected + "。")
        } else if (manifest.present) {
            notes.add("manifest counters 显示没有队列丢弃与写入错误。")
        }

        val continuousGaps = channels.filterNot { it.isOnChangeSensor || it.modality == Modality.SYSTEM }.sumOf { it.longGaps }
        val eventGapHints = channels.filter { it.isOnChangeSensor }.sumOf { it.longGaps }
        if (continuousGaps > 0) {
            notes.add("连续采样通道共检测到 " + continuousGaps + " 个疑似采样间隙(suspected gap)；无硬件序列号，无法区分应用队列丢包与底层采样间隙。")
        }
        if (eventGapHints > 0) {
            notes.add("on-change 通道有 " + eventGapHints + " 个事件间隔超过判据，仅作为事件间隔提示，不构成丢帧结论。")
        }
        val duplicateTotal = channels.sumOf { it.duplicateTimestamps }
        val outOfOrderTotal = channels.sumOf { it.outOfOrderTimestamps }
        if (duplicateTotal > 0) notes.add("共 " + duplicateTotal + " 个重复时间戳（相同时间戳的重复样本）。")
        if (outOfOrderTotal > 0) notes.add("共 " + outOfOrderTotal + " 个逆序时间戳（相邻时间戳回退）。")
        val nonFiniteTotal = channels.sumOf { it.nonFiniteValues }
        if (nonFiniteTotal > 0) notes.add("共 " + nonFiniteTotal + " 个非有限值（NaN/Infinity），已从数值统计中排除。")

        val onChangedChannels = channels.count { it.isOnChangeSensor }
        if (onChangedChannels > 0) {
            notes.add("其中 " + onChangedChannels + " 个为 on-change 传感器通道：不适用连续采样丢帧判据，其频率不按采样率解读。")
        }
        val staticBiasChannels = channels.filter { it.staticBiasEstimate != null }
        if (staticBiasChannels.isNotEmpty()) {
            notes.add(
                staticBiasChannels.size.toString() + " 个 IMU 通道检测到静态段并给出初步零偏估计（" +
                    staticBiasChannels.joinToString("，") { it.channelKey } +
                    "）；该估计未经六位置标定与 Allan 方差验证，不得用于精密解算。"
            )
        }

        if (manifest.present && manifest.rowsPerFile.isNotEmpty()) {
            var mismatched = 0
            val details = ArrayList<String>()
            for (channel in channels) {
                val declared = manifest.rowsPerFile[channel.relPath] ?: continue
                if (declared != channel.sampleCount.toLong()) {
                    mismatched++
                    if (details.size < 5) details.add(channel.relPath + " manifest=" + declared + " / csv=" + channel.sampleCount)
                }
            }
            if (mismatched > 0) {
                notes.add("有 " + mismatched + " 个文件的 manifest 行数与 CSV 实际数据行不一致（可能截断或被修改）：" + details.joinToString("；") + "。")
            }
        }

        val gnssHasData = gnss.locationFixes > 0 || gnss.satelliteObservations > 0 ||
            gnss.measurementRows > 0 || gnss.clockRows > 0 || gnss.nmeaRows > 0
        if (!gnssHasData) {
            notes.add("GNSS：未获得有效观测（可能为室内），需室外复测。")
        } else {
            val cn0Text = gnss.cn0?.let { "C/N0 中位数 " + fmtNumber(it.medianDbHz, 1) + " dBHz" } ?: "无有效 C/N0"
            notes.add(
                "GNSS：定位 " + gnss.locationFixes + " 次；卫星观测 " + gnss.satelliteObservations +
                    " 行（used_in_fix " + gnss.usedInFixObservations + "）；" + cn0Text +
                    "；原始测量 " + gnss.measurementRows + " 行（ADR 有效 " + gnss.adrValidRows +
                    "）；时钟跳变 " + gnss.clockDiscontinuities + " 次；NMEA " + gnss.nmeaRows + " 行。"
            )
        }

        if (manifest.enableCamera && manifest.cameraFormat == "MP4") {
            val video = File(sessionDir, "camera/video.mp4")
            notes.add(if (video.isFile) {
                "相机视频已封存（${Fmt.bytes(video.length())}）；视频帧数和逐帧同步未校验。"
            } else "相机视频未成功封存。")
        } else if (camera.frames == 0) {
            notes.add(
                if (manifest.enableCamera) {
                    "相机：采集配置启用了相机，但没有帧写入（相机启动失败或未完成初始化）。"
                } else {
                    "相机：未采集相机帧（未启用相机）。"
                }
            )
        } else {
            notes.add(
                "相机：" + camera.frames + " 帧；观测帧率 " + fmtRateHz(camera.observedFps) +
                    "；帧间隔中位数 " + fmtNumber(camera.medianIntervalMs, 2) + " ms；总字节 " +
                    Fmt.bytes(camera.totalBytes) + "。"
            )
            if (camera.timestampSourceKnownFrames < camera.frames) {
                notes.add(
                    "相机时间戳来源未知的帧 " + (camera.frames - camera.timestampSourceKnownFrames) + "/" +
                        camera.frames + "：这些帧不得假设与 IMU 对齐。"
                )
            }
        }

        if (events.total == 0) {
            notes.add("完整性事件：0 条。")
        } else {
            val top = events.byCode.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(8)
                .joinToString("，") { it.key + "=" + it.value }
            notes.add(
                "完整性事件 " + events.total + " 条（" + top + "）；WARN " + events.warnCount +
                    "，ERROR " + events.errorCount + "，FATAL " + events.fatalCount + "。"
            )
            if (events.errorCount + events.fatalCount > 0) {
                notes.add("存在 ERROR/FATAL 完整性事件，需检查 system/events.csv 的 detail 列。")
            }
        }

        val clockDomainText = if (manifest.clockDomains.isEmpty()) {
            ""
        } else {
            "manifest 记录的时钟域：" + manifest.clockDomains.joinToString(", ") + "。"
        }
        notes.add(
            "时间基准域：IMU/环境/系统事件使用 CLOCK_BOOTTIME（SensorEvent.timestamp / elapsedRealtimeNanos）；" +
                "GNSS 定位使用 CLOCK_BOOTTIME，GNSS clock/measurement 为 GNSS_TIME；" +
                "相机为 CAMERA_SENSOR_TIMESTAMP，仅在 timestamp source=REALTIME 时与 IMU 可比；NMEA 为 UTC。" +
                clockDomainText + "本报告未改写任何原始时间戳。"
        )

        notes.add("本报告仅基于磁盘上真实存在的 CSV 与 manifest 计算，未使用任何模拟数据；缺失数据已明确标记为不可用。")
        notes.add(
            "V1.0 仅预留算法接口：Allan 方差、六位置标定、磁椭球拟合、时间偏移估计、GNSS/INS 松组合、" +
                "视觉惯性初始化，均未实现数值算法，本报告不包含任何标定或融合结果。"
        )
        return notes
    }
}
