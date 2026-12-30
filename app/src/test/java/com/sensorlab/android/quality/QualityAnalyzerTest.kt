package com.sensorlab.android.quality

import com.sensorlab.android.core.util.JsonValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Pure JVM tests for the offline quality analyzer.
 *
 * The tests build a complete fake session directory with the real CSV headers from LabRecord and
 * verify the numbers derived from disk. No Android framework is involved, which is exactly why
 * QualityAnalyzer must not import android.*.
 */
class QualityAnalyzerTest {

    private lateinit var sessionDir: File
    private lateinit var emptyDir: File

    @Before
    fun setUp() {
        sessionDir = Files.createTempDirectory("quality_session").toFile()
        emptyDir = Files.createTempDirectory("quality_empty").toFile()
        sessionDir.mkdirs()
        writeMetadata()
        writeImu()
        writeEnvironment()
        writeGnss()
        writeCamera()
        writeEvents()
    }

    @After
    fun tearDown() {
        sessionDir.deleteRecursively()
        emptyDir.deleteRecursively()
    }

    @Test
    fun imuChannelStatisticsAreComputedFromDisk() {
        val report = QualityAnalyzer.analyze(sessionDir)
        assertEquals("S_QUALITY_TEST", report.sessionId)
        assertEquals(1, report.schemaVersion)
        assertTrue(report.textReport.contains("数据质量分析报告"))

        val accel = report.channelQuality.first { it.channelKey == "accel_uncal" }
        assertEquals(100, accel.sampleCount)
        assertEquals(3L, accel.queueDropped)
        assertEquals(1L, accel.writeErrors)
        assertTrue(accel.duplicateTimestamps >= 1)
        assertTrue(accel.outOfOrderTimestamps >= 1)
        assertTrue(accel.nonFiniteValues >= 1)
        assertEquals("imu/accel_uncal.csv", accel.relPath)
        assertEquals(false, accel.isOnChangeSensor)
        assertTrue(accel.notes.contains(QualityAnalyzer.NO_HARDWARE_SEQUENCE_NOTE))
        assertTrue(accel.notes.any { it.contains("加速度模长") })

        val rate = accel.observedRateHz
        assertNotNull(rate)
        assertTrue(rate!! > 50.0 && rate < 150.0)

        assertNotNull(accel.staticBiasEstimate)
        assertEquals(3, (accel.staticBiasEstimate ?: emptyList()).size)
        assertTrue((accel.staticBiasNote ?: "").contains("含重力"))
        assertEquals(6, accel.valueColumns.size)
        assertTrue(accel.valueColumns.contains("v0"))
        assertTrue(accel.valueColumns.contains("b0"))
    }

    @Test
    fun onChangedSensorIsNotJudgedAsContinuousSampling() {
        val report = QualityAnalyzer.analyze(sessionDir)
        val proximity = report.channelQuality.first { it.channelKey == "proximity" }
        assertEquals(true, proximity.isOnChangeSensor)
        assertEquals(true, proximity.observedRateHz == null)
        assertTrue(proximity.notes.any { it.contains("on-change") })
        assertTrue(proximity.notes.any { it.contains("事件间隔") })
        assertTrue(proximity.notes.any { it.contains("不适用连续采样丢帧判据") })
    }

    @Test
    fun gnssCameraAndEventsAreAggregated() {
        val report = QualityAnalyzer.analyze(sessionDir)

        assertEquals(2, report.gnss.locationFixes)
        assertEquals(4, report.gnss.satelliteObservations)
        assertEquals(2, report.gnss.usedInFixObservations)
        assertEquals(3, report.gnss.constellations["GPS"])
        assertEquals(1, report.gnss.constellations["GAL"])
        val cn0 = report.gnss.cn0
        assertNotNull(cn0)
        assertEquals(4, cn0!!.count)
        assertEquals(35.0, cn0.medianDbHz, 0.001)
        assertEquals(2, report.gnss.measurementRows)
        assertEquals(1, report.gnss.adrValidRows)
        assertEquals(1, report.gnss.pseudorangeValidRows)
        assertEquals(3, report.gnss.clockRows)
        assertEquals(1, report.gnss.clockDiscontinuities)
        assertEquals(2, report.gnss.nmeaRows)

        assertEquals(3, report.camera.frames)
        val fps = report.camera.observedFps
        assertNotNull(fps)
        assertEquals(1.0, fps!!, 0.01)
        assertEquals(2, report.camera.timestampSourceKnownFrames)
        assertEquals(2, report.camera.captureResultMatchedFrames)
        assertEquals(0, report.camera.exposureMetadataFrames)
        assertEquals(600L, report.camera.totalBytes)
        assertTrue(report.camera.notes.any { it.contains("不得假设与 IMU 对齐") })

        assertEquals(2, report.integrityEvents)
        assertEquals(1, report.integrityEventCodes["QUEUE_OVERFLOW"])
        assertEquals(1, report.integrityEventCodes["CAMERA_ERROR"])
        assertTrue(report.overallNotes.any { it.contains("时间基准域") })
    }

    @Test
    fun writeReportAndLoadCsvWork() {
        val report = QualityAnalyzer.analyze(sessionDir)
        assertTrue(QualityAnalyzer.writeReport(sessionDir, report))

        val jsonFile = File(sessionDir, QualityAnalyzer.QUALITY_JSON_REL)
        val textFile = File(sessionDir, QualityAnalyzer.QUALITY_TEXT_REL)
        assertTrue(jsonFile.isFile)
        assertTrue(textFile.isFile)
        val jsonText = jsonFile.readText(Charsets.UTF_8)
        assertTrue(jsonText.contains("channel_key"))
        assertTrue(jsonText.contains("accel_uncal"))
        val reportText = textFile.readText(Charsets.UTF_8)
        assertTrue(reportText.contains("数据质量分析报告"))
        assertTrue(reportText.contains("静态零偏"))

        val rows = QualityAnalyzer.loadCsv(sessionDir, "imu/accel_uncal.csv", 5)
        assertEquals(5, rows.size)
        assertEquals("seq", rows[0][0])
        assertEquals("timestamp_ns", rows[0][1])

        assertTrue(QualityAnalyzer.loadCsv(sessionDir, "../session_manifest.json").isEmpty())
        assertTrue(QualityAnalyzer.loadCsv(sessionDir, "imu/missing.csv").isEmpty())
    }

    @Test
    fun emptySessionDegradesIntoHonestNotes() {
        val report = QualityAnalyzer.analyze(emptyDir)
        assertTrue(report.channelQuality.isEmpty())
        assertEquals(0, report.integrityEvents)
        assertTrue(report.overallNotes.any { it.contains("未在会话目录中发现任何可分析的 CSV 文件") || it.contains("无法给出数据质量结论") })
        assertTrue(report.gnss.notes.any { it.contains("室内") })
        assertTrue(QualityAnalyzer.writeReport(emptyDir, report))
        assertTrue(File(emptyDir, QualityAnalyzer.QUALITY_JSON_REL).isFile)
    }

    // ------------------------------------------------------------------------------------------
    // Fixture construction
    // ------------------------------------------------------------------------------------------

    private fun writeMetadata() {
        val manifest = JsonValue.obj(
            "schema_version" to JsonValue.of(1),
            "session_id" to JsonValue.of("S_QUALITY_TEST"),
            "label" to JsonValue.of("质量分析测试会话"),
            "duration_seconds" to JsonValue.of(60.0),
            "completed_cleanly" to JsonValue.of(true),
            "clock_domains" to JsonValue.arrOfStrings(listOf("CLOCK_BOOTTIME", "GNSS_TIME")),
            "config" to JsonValue.obj(
                "enable_gnss" to JsonValue.of(true),
                "enable_camera" to JsonValue.of(true),
                "imu_channels" to JsonValue.arrOfStrings(listOf("accel_uncal")),
                "environment_channels" to JsonValue.arrOfStrings(listOf("proximity")),
                "camera_jpeg_period_ms" to JsonValue.of(1000),
            ),
            "counters" to JsonValue.arr(
                listOf(
                    JsonValue.obj(
                        "channel_key" to JsonValue.of("accel_uncal"),
                        "dropped_queue_full" to JsonValue.of(3),
                        "write_errors" to JsonValue.of(1),
                    )
                )
            ),
            "rows_per_file" to JsonValue.obj("imu/accel_uncal.csv" to JsonValue.of(100)),
        )
        File(sessionDir, "session_manifest.json").writeText(manifest.toJsonString(), Charsets.UTF_8)

        val catalogue = JsonValue.obj(
            "schema_version" to JsonValue.of(1),
            "sensors" to JsonValue.obj(
                "accel_uncal" to JsonValue.obj(
                    "sensor_name" to JsonValue.of("Test Accelerometer"),
                    "unit" to JsonValue.of("m/s^2"),
                    "reporting_mode" to JsonValue.of("continuous"),
                    "is_on_change" to JsonValue.of(false),
                ),
                "proximity" to JsonValue.obj(
                    "sensor_name" to JsonValue.of("Test Proximity"),
                    "unit" to JsonValue.of("cm"),
                    "reporting_mode" to JsonValue.of("on_change"),
                    "is_on_change" to JsonValue.of(true),
                ),
            ),
        )
        File(sessionDir, "quality").mkdirs()
        File(sessionDir, "quality/sensor_catalogue.json").writeText(catalogue.toJsonString(), Charsets.UTF_8)
    }

    private fun writeImu() {
        val sb = StringBuilder()
        sb.appendLine("seq,timestamp_ns,receive_nanos,session_elapsed_nanos,accuracy,v0,v1,v2,b0,b1,b2,flags")
        for (i in 0 until 100) {
            var stamp = 1_000_000_000L + i * 10_000_000L
            if (i == 50) stamp -= 10_000_000L
            if (i == 80) stamp -= 100_000_000L
            val v0 = if (i == 10) "NaN" else (0.01 + (i % 3) * 0.01).toString()
            val v1 = (-0.02 + (i % 2) * 0.001).toString()
            val v2 = (9.81 + (i % 4) * 0.005).toString()
            sb.appendLine(
                listOf(
                    (i + 1).toString(), stamp.toString(), (stamp + 500).toString(),
                    (stamp - 1_000_000_000L).toString(), "3", v0, v1, v2,
                    "0.001", "0.001", "0.001", "0",
                ).joinToString(",")
            )
        }
        writeText("imu/accel_uncal.csv", sb.toString())
    }

    private fun writeEnvironment() {
        val sb = StringBuilder()
        sb.appendLine("seq,timestamp_ns,receive_nanos,session_elapsed_nanos,accuracy,v0,flags")
        for (i in 0 until 3) {
            val stamp = 2_000_000_000L + i * 5_000_000_000L
            sb.appendLine(listOf((i + 1).toString(), stamp.toString(), (stamp + 300).toString(), (stamp - 1_000_000_000L).toString(), "3", "0.0", "0").joinToString(","))
        }
        writeText("environment/proximity.csv", sb.toString())
    }

    private fun writeGnss() {
        writeText(
            "gnss/locations.csv",
            "seq,session_elapsed_nanos,receive_nanos\n" +
                "1,0,1000000000\n" +
                "2,1000000000,2000000000\n",
        )
        writeText(
            "gnss/satellites.csv",
            "seq,constellation_name,cn0_dbhz,used_in_fix\n" +
                "1,GPS,40.0,true\n" +
                "2,GPS,30.0,true\n" +
                "3,GAL,45.0,false\n" +
                "4,GPS,20.0,false\n",
        )
        writeText(
            "gnss/measurements.csv",
            "seq,has_adr,adr_valid,adr_reset,adr_cycle_slip,pseudorange_valid\n" +
                "1,true,true,false,false,true\n" +
                "2,true,true,true,false,false\n",
        )
        writeText(
            "gnss/clock.csv",
            "seq,hardware_clock_discontinuity_count\n" +
                "1,0\n" +
                "2,0\n" +
                "3,1\n",
        )
        writeText(
            "gnss/nmea.csv",
            "seq,sentence\n" +
                "1,test-sentence-1\n" +
                "2,test-sentence-2\n",
        )
    }

    private fun writeCamera() {
        writeText(
            "camera/frames.csv",
            "seq,image_timestamp_ns,timestamp_source_known,timestamp_source,capture_result_matched,exposure_time_available,file_bytes\n" +
                "1,1700000000000000000,true,REALTIME,true,false,100\n" +
                "2,1700000001000000000,false,UNKNOWN,true,false,200\n" +
                "3,1700000002000000000,true,REALTIME,false,false,300\n",
        )
    }

    private fun writeEvents() {
        writeText(
            "system/events.csv",
            "seq,severity,code\n" +
                "1,WARN,QUEUE_OVERFLOW\n" +
                "2,ERROR,CAMERA_ERROR\n",
        )
    }

    private fun writeText(relPath: String, content: String) {
        val file = File(sessionDir, relPath)
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }
}
