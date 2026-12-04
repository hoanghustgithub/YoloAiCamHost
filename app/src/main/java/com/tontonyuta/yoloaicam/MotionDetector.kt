package com.tontonyuta.yoloaicam

import kotlin.math.abs

/**
 * Lightweight frame-difference motion detector operating on sampled grayscale pixels.
 */
class MotionDetector(
    private val pixelDiffThreshold: Int = 25,
    private val changedRatioThreshold: Float = 0.015f
) {
    private var previousLuma: IntArray? = null

    fun hasMotion(currentLuma: IntArray): Boolean {
        val prev = previousLuma
        if (prev == null || prev.size != currentLuma.size) {
            previousLuma = currentLuma.copyOf()
            return true
        }

        var changed = 0
        for (i in currentLuma.indices) {
            if (abs(currentLuma[i] - prev[i]) > pixelDiffThreshold) {
                changed++
            }
            prev[i] = currentLuma[i]
        }

        val ratio = changed.toFloat() / currentLuma.size.toFloat()
        return ratio >= changedRatioThreshold
    }

    fun reset() {
        previousLuma = null
    }
}
