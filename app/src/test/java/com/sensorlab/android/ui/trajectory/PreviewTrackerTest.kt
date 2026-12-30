package com.sensorlab.android.ui.trajectory

import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewTrackerTest {
    @Test fun flatFrameAndStraightEdgeDoNotProduceCorners() {
        val tracker = PreviewTracker(64, 64)
        assertTrue(tracker.update(IntArray(4096)).isEmpty())
        assertTrue(tracker.update(IntArray(4096) { if (it % 64 < 32) 255 else 0 }).isEmpty())
    }

    @Test fun tracksTranslatedCornersAndClearsLostFeatures() {
        fun square(offset: Int) = IntArray(4096) {
            if (it % 64 - offset in 16..44 && it / 64 in 16..44) 255 else 0
        }
        val tracker = PreviewTracker(64, 64)
        assertTrue(tracker.update(square(0)).isNotEmpty())
        val matches = tracker.update(square(4))
        assertTrue(matches.any { it.x - it.fromX == 4 && it.y == it.fromY })
        assertTrue(tracker.update(IntArray(4096)).isEmpty())
    }
}
