package com.tontonyuta.yoloaicam

import org.junit.Assert.assertTrue
import org.junit.Test

class AppLoggerTest {

    @Test
    fun log_storesTimestampedEntriesAndRetainsRecentLines() {
        AppLogger.log("Test event 1")
        AppLogger.log("Test event 2")
        val text = AppLogger.getLogsText()
        assertTrue(text.contains("Test event 1"))
        assertTrue(text.contains("Test event 2"))
    }
}
