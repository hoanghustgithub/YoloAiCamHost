package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanModeTest {

    @Test
    fun scanMode_cyclesThroughEcoBalancedMax() {
        assertEquals(ScanMode.BALANCED, ScanMode.ECO.next())
        assertEquals(ScanMode.MAX, ScanMode.BALANCED.next())
        assertEquals(ScanMode.ECO, ScanMode.MAX.next())
        assertTrue(ScanMode.ECO.useMotionGate)
        assertEquals(1000L, ScanMode.ECO.intervalMs)
        assertFalse(ScanMode.MAX.useMotionGate)
    }
}
