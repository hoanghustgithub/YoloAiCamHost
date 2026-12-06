package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoClipStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun formatClipLabelParsesTimestampFilename() {
        assertEquals("03:55:12 04/12", VideoClipStorage.formatClipLabel("clip_20261204_035512.mp4", 0L))
    }

    @Test
    fun resolveSafeClipFileBlocksTraversalAndTempFiles() {
        val dir = tempFolder.newFolder("clips")
        val valid = File(dir, "clip_20261204_035512.mp4").apply { writeBytes(ByteArray(2048)) }
        File(dir, "clip_20261204_035600.tmp.mp4").apply { writeBytes(ByteArray(2048)) }

        assertNotNull(VideoClipStorage.resolveSafeClipFile(dir, valid.name))
        assertNull(VideoClipStorage.resolveSafeClipFile(dir, "../secret.mp4"))
        assertNull(VideoClipStorage.resolveSafeClipFile(dir, "clip_20261204_035600.tmp.mp4"))
    }

    @Test
    fun pruneOldClipsEnforcesMaxCount() {
        val dir = tempFolder.newFolder("clips_prune")
        for (i in 1..5) {
            val f = File(dir, "clip_20261204_03550$i.mp4")
            f.writeBytes(ByteArray(2048))
            f.setLastModified(i * 1000L)
        }
        VideoClipStorage.pruneOldClips(dir, maxClips = 3, maxTotalBytes = 10_000_000L)
        val remaining = VideoClipStorage.listClips(dir)
        assertEquals(3, remaining.size)
        assertEquals("clip_20261204_035505.mp4", remaining.first().name)
    }

    @Test
    fun base64LengthMatchesEncodedOutputSize() {
        assertEquals(0L, DrivePayloadHelper.base64Length(0L))
        assertEquals(4L, DrivePayloadHelper.base64Length(1L))
        assertEquals(4L, DrivePayloadHelper.base64Length(3L))
        assertEquals(8L, DrivePayloadHelper.base64Length(4L))
    }
}
