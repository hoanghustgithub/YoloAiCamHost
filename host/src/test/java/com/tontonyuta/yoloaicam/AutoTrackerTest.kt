package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoTrackerTest {

    private fun personAt(cx: Float, cy: Float, w: Float = 0.15f, h: Float = 0.30f): Detection {
        return Detection(
            x1 = (cx - w / 2f).coerceIn(0f, 1f),
            y1 = (cy - h / 2f).coerceIn(0f, 1f),
            x2 = (cx + w / 2f).coerceIn(0f, 1f),
            y2 = (cy + h / 2f).coerceIn(0f, 1f),
            confidence = 0.85f,
            classId = 0,
            label = "person"
        )
    }

    @Test
    fun staysIdleInsideDeadzoneAndStopsWhenCentered() {
        val tracker = AutoTracker()
        assertEquals(
            TrackingCommand.None,
            tracker.evaluate(listOf(personAt(0.55f, 0.48f)), flipH = false, flipV = false, nowMs = 1000L)
        )

        val start = tracker.evaluate(listOf(personAt(0.88f, 0.50f)), flipH = false, flipV = false, nowMs = 1200L)
        assertTrue(start is TrackingCommand.Start)
        val cmd = start as TrackingCommand.Start
        assertEquals(PtzDirection.RIGHT, cmd.direction)
        assertEquals(4, cmd.speed)

        var stopCmd: TrackingCommand = TrackingCommand.None
        for (t in 1400L..2600L step 200L) {
            stopCmd = tracker.evaluate(listOf(personAt(0.50f, 0.50f)), flipH = false, flipV = false, nowMs = t)
            if (stopCmd == TrackingCommand.Stop) break
        }
        assertEquals(TrackingCommand.Stop, stopCmd)
    }

    @Test
    fun respectsFlipHorizontalLostTargetStopAndAutoHome() {
        val tracker = AutoTracker(lostStopDelayMs = 500L, autoHomeDelayMs = 5000L)
        val start = tracker.evaluate(listOf(personAt(0.85f, 0.50f)), flipH = true, flipV = false, nowMs = 2000L)
        assertTrue(start is TrackingCommand.Start)
        assertEquals(PtzDirection.LEFT, (start as TrackingCommand.Start).direction)

        assertEquals(TrackingCommand.None, tracker.evaluate(emptyList(), flipH = true, flipV = false, nowMs = 2300L))
        assertEquals(TrackingCommand.Stop, tracker.evaluate(emptyList(), flipH = true, flipV = false, nowMs = 2600L))
        assertEquals(TrackingCommand.ReturnHome, tracker.evaluate(emptyList(), flipH = true, flipV = false, nowMs = 7500L))
    }

    @Test
    fun manualPtzPausesTracking() {
        val tracker = AutoTracker(manualPauseMs = 5000L)
        tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 2000L)
        assertTrue(tracker.notifyManualPtz(nowMs = 3000L))
        assertEquals(
            TrackingCommand.None,
            tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 6000L)
        )
        val resumed = tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 8500L)
        assertTrue(resumed is TrackingCommand.Start)
    }
}
