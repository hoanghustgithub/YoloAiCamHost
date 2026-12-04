package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun staysIdleInsideDeadzone() {
        val tracker = AutoTracker()
        assertNull(tracker.evaluate(listOf(personAt(0.55f, 0.48f)), flipH = false, flipV = false, nowMs = 2000L))
    }

    @Test
    fun pansTowardPersonAndRespectsFlipHorizontal() {
        val tracker = AutoTracker()
        val moveNormal = tracker.evaluate(listOf(personAt(0.85f, 0.50f)), flipH = false, flipV = false, nowMs = 2000L)
        assertNotNull(moveNormal)
        assertEquals(PtzDirection.RIGHT, moveNormal!!.direction)

        val moveFlipped = tracker.evaluate(listOf(personAt(0.85f, 0.50f)), flipH = true, flipV = false, nowMs = 4000L)
        assertNotNull(moveFlipped)
        assertEquals(PtzDirection.LEFT, moveFlipped!!.direction)
    }

    @Test
    fun respectsCooldownAndManualPtzPause() {
        val tracker = AutoTracker(cooldownMs = 1000L, manualPauseMs = 5000L)
        assertNotNull(tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 2000L))
        // Too soon (cooldown)
        assertNull(tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 2500L))

        // Manual swipe pauses tracking for 5s
        tracker.notifyManualPtz(nowMs = 3000L)
        assertNull(tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 6000L))
        assertNotNull(tracker.evaluate(listOf(personAt(0.15f, 0.50f)), flipH = false, flipV = false, nowMs = 8500L))
    }
}
