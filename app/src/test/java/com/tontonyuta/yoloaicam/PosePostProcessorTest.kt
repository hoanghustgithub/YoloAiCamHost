package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PosePostProcessorTest {

    @Test
    fun parsePoseOutput_detectsStandingAndFallenPerson() {
        val numChannels = 56
        val numBoxes = 2
        val inputSize = 320f
        val output = FloatArray(numChannels * numBoxes)

        // Box 0: standing person (tall: 60x180)
        output[0 * numBoxes + 0] = 80f
        output[1 * numBoxes + 0] = 160f
        output[2 * numBoxes + 0] = 60f
        output[3 * numBoxes + 0] = 180f
        output[4 * numBoxes + 0] = 0.88f

        // Box 1: fallen person (wide: 180x70)
        output[0 * numBoxes + 1] = 200f
        output[1 * numBoxes + 1] = 240f
        output[2 * numBoxes + 1] = 180f
        output[3 * numBoxes + 1] = 70f
        output[4 * numBoxes + 1] = 0.91f

        val poses = PosePostProcessor.parsePoseOutput(output, numChannels, numBoxes, inputSize)
        assertEquals(2, poses.size)

        // Sorted by confidence descending -> Box 1 first
        assertTrue(poses[0].isFallen)
        assertFalse(poses[1].isFallen)
    }

    @Test
    fun isFallPose_detectsTiltedTorsoEvenWithoutWideBox() {
        val kpts = MutableList(17) { Keypoint(0f, 0f, 0f) }
        // Shoulders & hips tilted > 60 deg from vertical
        kpts[5] = Keypoint(0.20f, 0.50f, 0.9f)
        kpts[6] = Keypoint(0.22f, 0.52f, 0.9f)
        kpts[11] = Keypoint(0.55f, 0.62f, 0.9f)
        kpts[12] = Keypoint(0.57f, 0.64f, 0.9f)
        assertTrue(PosePostProcessor.isFallPose(boxWidth = 0.35f, boxHeight = 0.40f, keypoints = kpts))

        // Upright torso ~0 deg
        kpts[5] = Keypoint(0.45f, 0.25f, 0.9f)
        kpts[6] = Keypoint(0.55f, 0.25f, 0.9f)
        kpts[11] = Keypoint(0.45f, 0.55f, 0.9f)
        kpts[12] = Keypoint(0.55f, 0.55f, 0.9f)
        assertFalse(PosePostProcessor.isFallPose(boxWidth = 0.20f, boxHeight = 0.60f, keypoints = kpts))
    }
}
