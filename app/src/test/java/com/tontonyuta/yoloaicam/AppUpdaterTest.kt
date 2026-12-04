package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun parse_readsValidVersionJsonAndDetectsNewerVersion() {
        val json = """{"versionCode": 3, "versionName": "1.2.0", "apkFile": "app-debug.apk"}"""
        val info = UpdateMetadataParser.parse(json)
        assertNotNull(info)
        assertEquals(3L, info!!.versionCode)
        assertEquals("1.2.0", info.versionName)
        assertTrue(UpdateMetadataParser.isUpdateAvailable(info.versionCode, 2L))
        assertFalse(UpdateMetadataParser.isUpdateAvailable(info.versionCode, 3L))
    }
}
