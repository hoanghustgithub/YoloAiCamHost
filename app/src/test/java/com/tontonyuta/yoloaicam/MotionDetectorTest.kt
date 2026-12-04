package com.tontonyuta.yoloaicam

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionDetectorTest {

    @Test
    fun hasMotion_triggersOnFirstFrameAndSignificantChangeOnly() {
        val detector = MotionDetector(pixelDiffThreshold = 20, changedRatioThreshold = 0.05f)
        val staticFrame = IntArray(100) { 128 }

        // First frame always triggers
        assertTrue(detector.hasMotion(staticFrame))

        // Identical second frame should not trigger
        assertFalse(detector.hasMotion(staticFrame.copyOf()))

        // Frame with >= 5% pixels changed by > 20 should trigger
        val movedFrame = staticFrame.copyOf()
        for (i in 0 until 10) {
            movedFrame[i] = 200
        }
        assertTrue(detector.hasMotion(movedFrame))
    }
}
