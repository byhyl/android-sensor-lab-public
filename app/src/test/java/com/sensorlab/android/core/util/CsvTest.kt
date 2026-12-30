package com.sensorlab.android.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

class CsvTest {

    @Test
    fun escapesFieldsThatNeedQuoting() {
        assertEquals("plain", Csv.escape("plain"))
        assertEquals("\"a,b\"", Csv.escape("a,b"))
        assertEquals("\"a\"\"b\"", Csv.escape("a\"b"))
        assertEquals("\"a\nb\"", Csv.escape("a\nb"))
    }

    @Test
    fun parsesQuotedFieldsBack() {
        val line = "1,\"a,b\",\"he said \"\"hi\"\"\",plain"
        val fields = Csv.parseLine(line)
        assertEquals(4, fields.size)
        assertEquals("1", fields[0])
        assertEquals("a,b", fields[1])
        assertEquals("he said \"hi\"", fields[2])
        assertEquals("plain", fields[3])
    }

    @Test
    fun writesNonFiniteValuesVerbatim() {
        assertEquals("NaN", Csv.double(Double.NaN))
        assertEquals("Infinity", Csv.double(Double.POSITIVE_INFINITY))
        assertEquals("-Infinity", Csv.double(Double.NEGATIVE_INFINITY))
        assertEquals("0.1", Csv.double(0.1))
    }

    @Test
    fun emptyOptionalFieldsStayEmpty() {
        assertEquals("", Csv.doubleOrEmpty(null))
        assertEquals("", Csv.long(null))
    }

    @Test
    fun headerAndRowAreConsistent() {
        val row = Csv.row(listOf("seq", "value"))
        assertEquals("seq,value", row)
    }
}
