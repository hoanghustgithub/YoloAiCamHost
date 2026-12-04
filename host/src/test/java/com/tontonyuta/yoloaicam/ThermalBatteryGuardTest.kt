package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalBatteryGuardTest {

    @Test
    fun evaluate_throttlesOnHighTempAndRestoresMaxWhenCooled() {
        val guard = ThermalBatteryGuard()
        val userTarget = ScanMode.MAX

        // Normal temperature -> stays MAX
        assertEquals(ScanMode.MAX, guard.evaluate(userTarget, BatterySnapshot(35.0f, 80, false)))
        assertFalse(guard.isThrottled)

        // Hits 42.5C -> throttles to ECO
        assertEquals(ScanMode.ECO, guard.evaluate(userTarget, BatterySnapshot(42.5f, 80, false)))
        assertTrue(guard.isThrottled)

        // Still warm at 40.0C (between 38C and 42C) -> stays throttled (hysteresis)
        assertEquals(ScanMode.ECO, guard.evaluate(userTarget, BatterySnapshot(40.0f, 80, false)))
        assertTrue(guard.isThrottled)

        // Cools down to 37.5C -> automatically restores MAX
        assertEquals(ScanMode.MAX, guard.evaluate(userTarget, BatterySnapshot(37.5f, 80, false)))
        assertFalse(guard.isThrottled)
    }

    @Test
    fun evaluate_throttlesOnLowBatteryUnlessCharging() {
        val guard = ThermalBatteryGuard()
        val userTarget = ScanMode.MAX

        // 14% and not charging -> throttles to ECO
        assertEquals(ScanMode.ECO, guard.evaluate(userTarget, BatterySnapshot(33.0f, 14, false)))
        assertTrue(guard.isThrottled)

        // Plugged in to charge -> restores MAX
        assertEquals(ScanMode.MAX, guard.evaluate(userTarget, BatterySnapshot(33.0f, 14, true)))
        assertFalse(guard.isThrottled)
    }
}
