package com.sensorlab.android.core.storage

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRepositoryPathTest {
    @Test
    fun rejectsRootAndSamePrefixSiblingButAllowsDescendant() {
        val base = File("/tmp/session-path-test")
        val root = File(base, "sessions").canonicalFile

        assertFalse(SessionRepository.isWithinSessionRoot(root, root))
        assertFalse(SessionRepository.isWithinSessionRoot(root, File(base, "sessions-backup/session1")))
        assertTrue(SessionRepository.isWithinSessionRoot(root, File(root, "session1")))
    }
}
