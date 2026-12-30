package com.sensorlab.android.core.time

import com.sensorlab.android.core.model.ClockDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimebaseMathTest {

    @Test
    fun gnssTimeSinceEpochSubtractsFullBiasAndBias() {
        val v = TimebaseMath.gnssTimeSinceEpochNanos(
            timeNanos = 1_000_000_000L,
            fullBiasNanos = 500_000_000L,
            hasBiasNanos = true,
            biasNanos = 10.0,
        )
        assertEquals(499_999_990.0, v, 1e-6)
    }

    @Test
    fun gnssUtcMillisUsesGpsEpochOffsetAndLeapSeconds() {
        // timeNanos == fullBiasNanos -> GNSS time 0 == GPS epoch (1980-01-06)
        val utc = TimebaseMath.gnssUtcMillis(
            timeNanos = 1_000L,
            fullBiasNanos = 1_000L,
            hasBiasNanos = false,
            biasNanos = 0.0,
            hasLeapSecond = true,
            leapSecond = 18,
        )
        assertEquals(TimebaseMath.GPS_EPOCH_TO_UNIX_MILLIS - 18_000.0, utc ?: 0.0, 1e-6)
    }

    @Test
    fun gnssUtcMillisReturnsNullWithoutFullBias() {
        assertNull(
            TimebaseMath.gnssUtcMillis(1_000L, 0L, false, 0.0, true, 18)
        )
    }

    @Test
    fun gnssToBoottimeOffsetIsInvalidWhenClockNotUsable() {
        val record = TimebaseMath.gnssToBoottimeOffsetNanos(
            receiveElapsedRealtimeNanos = 1_000_000_000L,
            timeNanos = 5L,
            fullBiasNanos = 0L,
            hasBiasNanos = false,
            biasNanos = 0.0,
            hasLeapSecond = false,
            leapSecond = 0,
        )
        assertFalse(record.valid)
        assertEquals(ClockDomain.GNSS, record.fromDomain)
        assertEquals(ClockDomain.BOOTTIME, record.toDomain)
    }

    @Test
    fun cameraTimestampDiagnosticRefusesUnknownSource() {
        val (okUnknown, noteUnknown) = TimebaseMath.cameraTimestampDiagnostic(
            imageTimestampNanos = 1_000L,
            receiveElapsedRealtimeNanos = 2_000_000L,
            timestampSourceRealtime = false,
            timestampSourceKnown = false,
        )
        assertFalse(okUnknown)
        assertTrue(noteUnknown.contains("不得假设"))

        val (okRealtime, noteRealtime) = TimebaseMath.cameraTimestampDiagnostic(
            imageTimestampNanos = 1_000_000_000L,
            receiveElapsedRealtimeNanos = 1_010_000_000L,
            timestampSourceRealtime = true,
            timestampSourceKnown = true,
        )
        assertTrue(okRealtime)
        assertTrue(noteRealtime.contains("REALTIME"))
    }

    @Test
    fun timebaseSnapshotMapsElapsedAndUtc() {
        val snapshot = TimebaseSnapshot(
            schemaVersion = 1,
            sessionId = "S_test",
            startUtcMillis = 1_700_000_000_000L,
            startElapsedRealtimeNanos = 10_000_000_000L,
            startNanoTime = 5_000_000_000L,
            utcReadElapsedRealtimeNanos = 10_000_000_000L,
            utcReadUncertaintyNanos = 1_000L,
            bootClockResolutionNanos = 1L,
            timeZoneId = "Asia/Shanghai",
            timeZoneOffsetMillis = 28_800_000,
            clockOffsets = emptyList(),
            notes = emptyList(),
        )
        assertEquals(500_000_000L, snapshot.sessionElapsedNanos(10_500_000_000L))
        assertEquals(1_700_000_000_500.0, snapshot.boottimeToUtcMillis(10_500_000_000L), 1e-3)
    }
}
