package com.sensorlab.android.transfer.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LanDatasetScannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writeFile(root: File, relative: String, content: String = "x"): File {
        val file = File(root, relative)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        return file
    }

    @Test
    fun scansOnlyValidDatasetsWithManifest() {
        val sessions = tempFolder.newFolder("sessions")
        val calibration = tempFolder.newFolder("calibration")

        val validSession = File(sessions, "S_20261204_101500_123").also { it.mkdirs() }
        writeFile(validSession, "session_manifest.json", "{}")
        writeFile(validSession, "imu/accel.csv", "1,2")

        // 合法 ID 但缺少 manifest：PC 无法识别，不对外提供
        val manifestlessSession = File(sessions, "S_20261204_101500_124").also { it.mkdirs() }
        writeFile(manifestlessSession, "imu/accel.csv", "1")

        // 非法目录名
        val invalidSession = File(sessions, "not_a_session").also { it.mkdirs() }
        writeFile(invalidSession, "session_manifest.json", "{}")

        writeFile(sessions, "stray.txt", "x")

        val validCalibration = File(calibration, "DS_20200101_120001").also { it.mkdirs() }
        writeFile(validCalibration, "capture_manifest.json", "{}")
        writeFile(validCalibration, "images/a.png", "png")

        // calibration/imports 是 SAF 导入副本，不是可下载数据集
        val imports = File(calibration, "imports").also { it.mkdirs() }
        writeFile(imports, "calibration_x.json", "{}")

        // 合法 ID 但缺少 capture_manifest.json
        val manifestlessCalibration = File(calibration, "DS_20200101_120002").also { it.mkdirs() }
        writeFile(manifestlessCalibration, "images/a.png", "png")

        val datasets = LanDatasetScanner.scan(sessions, calibration)
        assertEquals(
            setOf("S_20261204_101500_123", "DS_20200101_120001"),
            datasets.map { it.id }.toSet(),
        )

        val session = datasets.first { it.id == "S_20261204_101500_123" }
        assertEquals(LanDatasetKind.SESSION, session.kind)
        assertEquals(2, session.files)
        assertEquals(5L, session.bytes) // "{}"=2 + "1,2"=3

        val calibrationDataset = datasets.first { it.id == "DS_20200101_120001" }
        assertEquals(LanDatasetKind.CALIBRATION, calibrationDataset.kind)
        assertEquals(2, calibrationDataset.files)
        assertEquals(5L, calibrationDataset.bytes) // "{}"=2 + "png"=3
    }

    @Test
    fun respectsMaxDatasetsAndMissingRoots() {
        val sessions = tempFolder.newFolder("many-sessions")
        for (index in 1..3) {
            val dir = File(sessions, "S_20261204_10150" + index + "_123").also { it.mkdirs() }
            writeFile(dir, "session_manifest.json", "{}")
        }
        assertEquals(3, LanDatasetScanner.scan(sessions, null, maxDatasets = 10).size)
        assertEquals(2, LanDatasetScanner.scan(sessions, null, maxDatasets = 2).size)
        assertTrue(LanDatasetScanner.scan(null, null).isEmpty())
        assertTrue(LanDatasetScanner.scan(File(tempFolder.root, "missing"), null).isEmpty())
    }

    @Test
    fun zeroLengthManifestIsNotListed() {
        val sessions = tempFolder.newFolder("empty-manifest")
        val dir = File(sessions, "S_20261204_101500_123").also { it.mkdirs() }
        writeFile(dir, "session_manifest.json", "")
        assertTrue(LanDatasetScanner.scan(sessions, null).isEmpty())
    }

    @Test
    fun modifiedTimeIsIsoUtc() {
        val info = LanDatasetInfo("S_20261204_101500_123", LanDatasetKind.SESSION, 0L, 0, 0L)
        assertEquals("1970-01-01T00:00:00Z", info.toJson()["modified"]?.asStringOrNull())
        assertEquals("2026-12-04T02:15:00Z", LanDatasetInfo.isoUtc(1796350500000L))
    }
}
