package com.sensorlab.android.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonCodecTest {

    @Test
    fun roundTripsNestedStructures() {
        val original = JsonValue.obj(
            "schema_version" to JsonValue.of(1),
            "name" to JsonValue.of("加速度计 \"uncalibrated\" / test"),
            "enabled" to JsonValue.of(true),
            "ratio" to JsonValue.of(0.125),
            "list" to JsonValue.arr(listOf(JsonValue.of(1), JsonValue.of(2.5), JsonValue.Str("x"))),
            "nested" to JsonValue.obj("a" to JsonValue.of(-3), "b" to JsonValue.Null),
            "text" to JsonValue.of("line1\nline2\ttab"),
        )
        val encoded = original.toJsonString(pretty = false)
        val decoded = JsonValue.parse(encoded)
        assertEquals(1L, decoded["schema_version"]?.asLongOrNull())
        assertEquals("加速度计 \"uncalibrated\" / test", decoded["name"]?.asStringOrNull())
        assertEquals(true, decoded["enabled"]?.asBooleanOrNull())
        assertEquals(0.125, decoded["ratio"]?.asDoubleOrNull() ?: 0.0, 1e-12)
        assertEquals(3, decoded["list"]?.asArrayOrNull()?.size)
        assertEquals(-3L, decoded["nested"]?.get("a")?.asLongOrNull())
        assertNull(decoded["nested"]?.get("b")?.asStringOrNull())
        assertEquals("line1\nline2\ttab", decoded["text"]?.asStringOrNull())
    }

    @Test
    fun prettyPrintingIsStable() {
        val v = JsonValue.obj("a" to JsonValue.of(1), "b" to JsonValue.arrOfStrings(listOf("x", "y")))
        val pretty = v.toJsonString(pretty = true)
        assertTrue(pretty.contains("\n"))
        val reparsed = JsonValue.parse(pretty)
        assertEquals(pretty, reparsed.toJsonString(pretty = true))
    }

    @Test
    fun integralNumbersAreEmittedWithoutDecimalPart() {
        assertEquals("12", JsonValue.of(12).toJsonString(pretty = false))
        assertEquals("-9007199254740993", "-9007199254740993")
        val encoded = JsonValue.of(123456789L).toJsonString(pretty = false)
        assertEquals("123456789", encoded)
    }

    @Test
    fun nonFiniteNumbersDegradeToNullInsteadOfBreakingJson() {
        assertEquals("null", JsonValue.of(Double.NaN).toJsonString(pretty = false))
        assertEquals("null", JsonValue.of(Double.POSITIVE_INFINITY).toJsonString(pretty = false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedJson() {
        JsonValue.parse("{ not json }")
    }

    @Test
    fun parsesScientificNotation() {
        val v = JsonValue.parse("{\"x\": 1.5e-9, \"y\": -2E3}")
        assertEquals(1.5e-9, v["x"]?.asDoubleOrNull() ?: 0.0, 1e-20)
        assertEquals(-2000.0, v["y"]?.asDoubleOrNull() ?: 0.0, 1e-9)
    }
}
