package com.sensorlab.android.transfer.lan

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LanServerStatusTest {

    @Before
    fun setUp() {
        LanServerStatus.resetForTest()
    }

    @After
    fun tearDown() {
        LanServerStatus.resetForTest()
    }

    @Test
    fun startsIdleAndStoppedClearsToken() {
        val idle = LanServerStatus.snapshot()
        assertFalse(idle.running)
        assertFalse(idle.starting)
        assertNull(idle.token)

        LanServerStatus.markStarting()
        assertTrue(LanServerStatus.snapshot().starting)
        assertFalse(LanServerStatus.snapshot().running)

        LanServerStatus.markRunning("192.168.1.7", 8787, "123456", 4)
        val running = LanServerStatus.snapshot()
        assertTrue(running.running)
        assertFalse(running.starting)
        assertEquals("192.168.1.7", running.ipAddress)
        assertEquals(8787, running.port)
        assertEquals("123456", running.accessCode)
        assertEquals("http://192.168.1.7:8787", running.accessUrl)
        assertEquals(4, running.datasetCount)

        LanServerStatus.markStopped()
        val stopped = LanServerStatus.snapshot()
        assertFalse(stopped.running)
        assertNull(stopped.accessCode)
        assertNull(stopped.accessUrl)
    }

    @Test
    fun datasetCountUpdateAndErrorKeepDefinitionsConsistent() {
        LanServerStatus.markRunning(null, 8788, "000042", 0)
        LanServerStatus.updateDatasetCount(9)
        assertEquals(9, LanServerStatus.snapshot().datasetCount)
        assertNull(LanServerStatus.snapshot().accessUrl)
        assertEquals("000042", LanServerStatus.snapshot().accessCode)

        LanServerStatus.markError("端口全部被占用")
        val error = LanServerStatus.snapshot()
        assertFalse(error.running)
        assertEquals("端口全部被占用", error.error)
        assertNull(error.accessCode)
    }

    @Test
    fun negativeDatasetCountIsClamped() {
        LanServerStatus.markRunning("10.0.0.2", 8787, "111111", 3)
        LanServerStatus.updateDatasetCount(-5)
        assertEquals(0, LanServerStatus.snapshot().datasetCount)
    }
}
