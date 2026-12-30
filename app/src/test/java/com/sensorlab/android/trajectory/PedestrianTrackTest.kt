package com.sensorlab.android.trajectory

import com.sensorlab.android.sensor.gnss.EnuOrigin
import com.sensorlab.android.sensor.gnss.EnuProjection
import com.sensorlab.android.sensor.trajectory.PedestrianTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PedestrianTrackTest {
    @Test fun indoorUsesRelativeHeadingAndFreshStepsOnly() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.INDOOR, 0.8)
        engine.step(ns(1), 1000)
        engine.heading(ns(2), Math.PI)
        engine.step(ns(2), 2000)
        engine.step(ns(2), 2000)
        engine.heading(ns(3), -Math.PI / 2)
        engine.step(ns(3), 3000)
        engine.step(ns(4), 4000)
        val state = engine.snapshot(ns(4))
        assertNull(state.origin)
        assertEquals(2, state.steps)
        assertEquals(2, state.skippedSteps)
        assertEquals(0.8, state.track.last().eastM, 1e-9)
        assertEquals(0.8, state.track.last().northM, 1e-9)
        assertTrue(state.gnss.isEmpty())
    }

    @Test fun headingReferenceStartsBeforeFirstStepAndDeclinationAppliesOnlyAfterAnchor() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED, 0.7)
        val origin = EnuOrigin(40.0, 116.0)
        engine.heading(ns(1), 0.0)
        engine.heading(ns(2), Math.PI / 2)
        engine.step(ns(2), 2000)
        assertEquals(0.7, engine.snapshot(ns(2)).unanchored.last().eastM, 1e-9)

        engine.fix(fix(origin, 3, 0.0).copy(magneticDeclinationRad = Math.PI / 2))
        engine.fix(fix(origin, 4, 0.0, accuracy = 30.0).copy(magneticDeclinationRad = -Math.PI / 2))
        engine.heading(ns(5), 0.0)
        engine.step(ns(5), 5000)
        val point = engine.snapshot(ns(5)).track.last()
        assertEquals("pdr_bridge", point.source)
        assertEquals(0.7, point.eastM, 1e-9)
        assertEquals(0.0, point.northM, 1e-9)
    }

    @Test fun gnssCorrectsPredictionAndRejectsInaccurateOrImplausibleFixes() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED, 0.7)
        val origin = EnuOrigin(40.0, 116.0)
        engine.fix(fix(origin, 1, 0.0))
        engine.heading(ns(2), 0.0)
        engine.step(ns(2), 2000)
        engine.fix(fix(origin, 3, 4.0))
        engine.fix(fix(origin, 4, 200.0))
        engine.fix(fix(origin, 5, 2.0, 60.0))
        val state = engine.snapshot(ns(5))
        assertEquals(2, state.gnss.size)
        assertEquals(2, state.rejectedFixes)
        assertEquals("corrected", state.track.last().source)
        assertTrue(state.track.last().eastM in 1.0..3.0)
        assertEquals(4.0, state.gnss.last().eastM, 0.001)
        assertNull(state.track.last().accuracyM)
    }

    @Test fun weakAndMissingGnssContinueUntilHeadingIsLost() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED, 0.7)
        val origin = EnuOrigin(40.0, 116.0)
        engine.fix(fix(origin, 2, 0.0))
        engine.fix(fix(origin, 3, 10.0, accuracy = 25.0))
        engine.heading(ns(4), 0.0)
        engine.step(ns(4), 4000)
        val weak = engine.snapshot(ns(4))
        assertEquals("GNSS 信号弱，步行推算中", weak.phase)
        assertEquals("pdr_bridge", weak.track.last().source)
        assertEquals(1, weak.gnss.size)
        engine.heading(ns(28), 0.0)
        engine.step(ns(28), 28000)
        val bridged = engine.snapshot(ns(28))
        assertEquals(2, bridged.steps)
        assertEquals(1.4, bridged.track.last().northM, 1e-9)
        assertEquals("GNSS 中断，步行推算中", bridged.phase)
        engine.invalidateHeading(ns(29))
        engine.step(ns(29), 29000)
        assertEquals(1, engine.snapshot(ns(29)).skippedSteps)
        assertEquals(bridged.track, engine.snapshot(ns(29)).track)
        engine.fix(fix(origin, 30, 1.0))
        assertEquals("reanchor", engine.snapshot(ns(30)).track.last().source)
    }

    @Test fun localPathBeforeFirstAnchorIsKeptSeparate() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED, 0.7)
        engine.heading(ns(1), Math.PI)
        engine.step(ns(1), 1000)
        val before = engine.snapshot(ns(1))
        assertNull(before.origin)
        assertTrue(before.track.isEmpty())
        assertEquals("pdr_bridge", before.unanchored.last().source)
        assertEquals(0.7, before.unanchored.last().northM, 1e-9)
        engine.fix(fix(EnuOrigin(40.0, 116.0), 2, 0.0))
        assertEquals(before.unanchored, engine.snapshot(ns(2)).unanchored)
        assertEquals(0.0, engine.snapshot(ns(2)).track.single().northM, 1e-9)
    }

    @Test fun delayedFixDoesNotEraseStepsAfterMeasurement() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED, 0.7)
        val origin = EnuOrigin(40.0, 116.0)
        engine.fix(fix(origin, 1, 0.0))
        engine.heading(ns(4), 0.0)
        engine.step(ns(4), 4000)
        engine.fix(fix(origin, 2, 4.0))
        engine.fix(fix(origin, 3, 4.0))
        val state = engine.snapshot(ns(4))
        val gain = 8.0 / 13.0
        assertEquals(3, state.gnss.size)
        assertEquals(0.7, state.track.last().northM, 1e-6)
        assertEquals(4 * gain + (4 - 4 * gain) * gain, state.track.last().eastM, 1e-6)
    }

    private fun fix(origin: EnuOrigin, seconds: Long, east: Double, accuracy: Double = 5.0): PedestrianTrack.Fix {
        val point = EnuProjection.toGeo(origin, east, 0.0, 0.0)
        return PedestrianTrack.Fix(ns(seconds), seconds * 1000, point.latDeg, point.lonDeg, accuracy)
    }

    private fun ns(seconds: Long) = seconds * 1_000_000_000L
    @Test fun firstAnchorRotatesPrefixAndKeepsLateSteps() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED, .7)
        for (i in listOf(1L,3L)) {
            engine.heading(ns(i),Math.PI/2)
            engine.step(ns(i),i*1000)
        }
        engine.fix(fix(EnuOrigin(40.0,116.0),2,0.0))
        val state = engine.snapshot(ns(3))
        assertEquals(3,state.continuous.size)
        assertEquals(-.7,state.continuous.first().eastM,1e-6)
        assertEquals(.7,state.continuous.last().eastM,1e-6)
        assertEquals(1.4,state.unanchored.last().northM,1e-6)
        assertEquals("pdr_aligned",state.continuous.first().source)
    }

    @Test fun gnssReturnLimitsCorrectionAndKeepsRawObservation() {
        val engine = PedestrianTrack(PedestrianTrack.Mode.GNSS_CORRECTED,.7)
        val origin = EnuOrigin(40.0,116.0)
        engine.fix(fix(origin,1,0.0))
        engine.fix(fix(origin,30,18.0))
        engine.fix(fix(origin,31,18.0))
        val s = engine.snapshot(ns(31))
        assertEquals(3.0,s.continuous.last().eastM,1e-6)
        assertEquals(18.0,s.gnss.last().eastM,.001)
        assertTrue(s.phase.contains("渐进"))
        assertEquals("gnss_resume",s.continuous[1].source)
    }
}
