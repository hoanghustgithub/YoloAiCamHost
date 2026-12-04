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

    @Test
    fun parse_selectsHostOrViewerApkFile() {
        val json = """{"versionCode": 45, "versionName": "4.3.1", "hostApkFile": "host-debug.apk", "viewerApkFile": "viewer-debug.apk"}"""
        val hostInfo = UpdateMetadataParser.parse(json, isViewer = false)
        val viewerInfo = UpdateMetadataParser.parse(json, isViewer = true)
        assertEquals("host-debug.apk", hostInfo!!.apkFileName)
        assertEquals("viewer-debug.apk", viewerInfo!!.apkFileName)
    }
}
