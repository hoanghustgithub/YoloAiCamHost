package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YoloPostProcessorTest {

    @Test
    fun parseOutput_detectsPersonAndAppliesNms() {
        val numChannels = 84
        val numBoxes = 2
        val inputSize = 320f
        val output = FloatArray(numChannels * numBoxes)

        // Box 0: person at center (160, 160), size 80x160, conf = 0.85
        output[0 * numBoxes + 0] = 160f
        output[1 * numBoxes + 0] = 160f
        output[2 * numBoxes + 0] = 80f
        output[3 * numBoxes + 0] = 160f
        output[4 * numBoxes + 0] = 0.85f

        // Box 1: overlapping person with lower conf = 0.60 (should be suppressed by NMS)
        output[0 * numBoxes + 1] = 162f
        output[1 * numBoxes + 1] = 162f
        output[2 * numBoxes + 1] = 80f
        output[3 * numBoxes + 1] = 160f
        output[4 * numBoxes + 1] = 0.60f

        val detections = YoloPostProcessor.parseOutput(
            output = output,
            numChannels = numChannels,
            numBoxes = numBoxes,
            inputSize = inputSize,
            confThreshold = 0.4f,
            iouThreshold = 0.45f,
            personOnly = true
        )

        assertEquals(1, detections.size)
        assertEquals("person", detections[0].label)
        assertEquals(0.85f, detections[0].confidence, 0.001f)
    }

    @Test
    fun parseOutput_filtersNonPersonWhenPersonOnlyEnabled() {
        val numChannels = 84
        val numBoxes = 1
        val output = FloatArray(numChannels * numBoxes)

        // Class 2 = car
        output[0] = 100f
        output[1] = 100f
        output[2] = 50f
        output[3] = 50f
        output[(4 + 2) * numBoxes + 0] = 0.9f

        val personOnlyResult = YoloPostProcessor.parseOutput(output, numChannels, numBoxes, 320f, personOnly = true)
        assertTrue(personOnlyResult.isEmpty())

        val allObjectsResult = YoloPostProcessor.parseOutput(output, numChannels, numBoxes, 320f, personOnly = false)
        assertEquals(1, allObjectsResult.size)
        assertEquals("car", allObjectsResult[0].label)
    }
}
