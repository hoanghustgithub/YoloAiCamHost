package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterboxHelperTest {

    @Test
    fun computeInfo_and_unpad_restoresOriginalNormalizedCoordinates() {
        // Portrait 480x640 -> letterboxed into 320x320: scale=0.5, newW=240, newH=320, padX=40, padY=0
        val info = LetterboxHelper.computeInfo(origWidth = 480, origHeight = 640, targetSize = 320)
        assertEquals(0.5f, info.scale, 0.001f)
        assertEquals(40f, info.padX, 0.001f)
        assertEquals(0f, info.padY, 0.001f)

        // Left edge of original image sits at x=40 in 320x320 -> normX = 40/320 = 0.125 -> unpadX = 0.0
        assertEquals(0.0f, info.unpadX(40f / 320f), 0.001f)
        // Right edge of original image sits at x=280 in 320x320 -> unpadX = 1.0
        assertEquals(1.0f, info.unpadX(280f / 320f), 0.001f)
        // Center remains 0.5
        assertEquals(0.5f, info.unpadX(0.5f), 0.001f)
        assertEquals(0.5f, info.unpadY(0.5f), 0.001f)
    }

    @Test
    fun computeInfo_withRoiZoom_mapsCroppedEdgesBackToFullFrame() {
        val info = LetterboxHelper.computeInfo(
            origWidth = 600,
            origHeight = 600,
            targetSize = 320,
            roiOffsetX = 0.2f,
            roiOffsetY = 0.2f,
            roiScale = 0.6f
        )
        assertEquals(0.2f, info.unpadX(0f), 0.001f)
        assertEquals(0.8f, info.unpadX(1f), 0.001f)
        assertEquals(0.5f, info.unpadY(0.5f), 0.001f)
    }
}
