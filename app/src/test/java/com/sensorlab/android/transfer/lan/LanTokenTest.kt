package com.sensorlab.android.transfer.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class LanTokenTest {

    private fun fixedRandom(value: Int): Random = object : Random() {
        override fun nextInt(bound: Int): Int = value % bound
    }

    @Test
    fun tokenIsAlwaysSixDigits() {
        for (seed in 0 until 200) {
            val token = LanToken.generate(Random(seed.toLong()))
            assertEquals(6, token.length)
            assertTrue("not digits: " + token, token.all { it in '0'..'9' })
        }
    }

    @Test
    fun tokenKeepsLeadingZeros() {
        assertEquals("000042", LanToken.generate(fixedRandom(42)))
        assertEquals("000000", LanToken.generate(fixedRandom(0)))
    }

    @Test
    fun matchesIsTrueOnlyForExactToken() {
        assertTrue(LanToken.matches("000042", "000042"))
        assertFalse(LanToken.matches("000042", "000043"))
        assertFalse(LanToken.matches("000042", "42"))
        assertFalse(LanToken.matches("000042", null))
        assertFalse(LanToken.matches(null, "000042"))
        assertFalse(LanToken.matches("", ""))
    }

    @Test
    fun formatCheckAcceptsOnlySixDigitStrings() {
        assertTrue(LanToken.hasValidFormat("123456"))
        assertTrue(LanToken.hasValidFormat("000000"))
        assertFalse(LanToken.hasValidFormat("12345"))
        assertFalse(LanToken.hasValidFormat("1234567"))
        assertFalse(LanToken.hasValidFormat("12345a"))
        assertFalse(LanToken.hasValidFormat(null))
    }
}
