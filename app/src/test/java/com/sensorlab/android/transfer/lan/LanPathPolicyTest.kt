package com.sensorlab.android.transfer.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LanPathPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun acceptsAppGeneratedDatasetIdsOnly() {
        assertTrue(LanPathPolicy.isValidSessionId("S_20261204_101500_123"))
        assertFalse(LanPathPolicy.isValidSessionId("S_2026_1015_123"))
        assertFalse(LanPathPolicy.isValidSessionId("S_20261204_101500_12"))
        assertFalse(LanPathPolicy.isValidSessionId("session_20261204_101500_123"))

        assertTrue(LanPathPolicy.isValidCalibrationId("DS_20200101_120001"))
        assertTrue(LanPathPolicy.isValidCalibrationId("DS_20200101_120001_2"))
        assertFalse(LanPathPolicy.isValidCalibrationId("DS_2026"))
        assertFalse(LanPathPolicy.isValidCalibrationId("DS_20200101_120001_"))
    }

    @Test
    fun rejectsTraversalAndAbsoluteIds() {
        val badIds = listOf(
            "../etc", "..\\etc", "/data", "S_20261204_101500_123/../x",
            "S_20261204_101500_123%2f..", "C:\\x", "", " ", "imports",
            "S_20261204_101500_123 ", " S_20261204_101500_123",
        )
        for (id in badIds) {
            assertFalse("should reject: " + id, LanPathPolicy.isValidDatasetId(id))
            assertFalse("should reject: " + id, LanPathPolicy.isValidSessionId(id))
        }
    }

    @Test
    fun zipEntryNameAddsDatasetPrefixAndRejectsTraversal() {
        assertEquals(
            "S_20261204_101500_123/imu/accel.csv",
            LanPathPolicy.zipEntryName("S_20261204_101500_123", "imu/accel.csv"),
        )
        assertEquals(
            "S_20261204_101500_123/imu/accel.csv",
            LanPathPolicy.zipEntryName("S_20261204_101500_123", "imu\\accel.csv"),
        )
        val badRelative = listOf("../x", "/abs", "a/../../b", "a//b", "a/./b", "C:/x", "a\\..\\b", "", ".", "..")
        for (rel in badRelative) {
            assertNull("should reject: " + rel, LanPathPolicy.zipEntryName("S_20261204_101500_123", rel))
        }
        assertNull(LanPathPolicy.zipEntryName("not-a-dataset", "a.csv"))
    }

    @Test
    fun resolveDatasetDirStaysInsideRoot() {
        val root = tempFolder.newFolder("sessions")
        val valid = File(root, "S_20261204_101500_123")
        assertTrue(valid.mkdirs())
        val resolved = LanPathPolicy.resolveDatasetDir(root, "S_20261204_101500_123")
        assertNotNull(resolved)
        assertEquals(valid.canonicalPath, resolved!!.canonicalPath)

        assertNull(LanPathPolicy.resolveDatasetDir(root, "S_20261204_101500_124"))
        assertNull(LanPathPolicy.resolveDatasetDir(root, "../etc"))
        assertNull(LanPathPolicy.resolveDatasetDir(null, "S_20261204_101500_123"))
    }

    @Test
    fun missingDirectoryIsNotResolved() {
        val root = tempFolder.newFolder("missing-root")
        assertNull(LanPathPolicy.resolveDatasetDir(root, "S_20261204_101500_123"))
    }
}
