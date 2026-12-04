package com.tontonyuta.yoloaicam

import kotlin.math.abs

data class TrackingMove(
    val direction: PtzDirection,
    val speed: Int,
    val durationMs: Long
)

/**
 * Computes gentle PTZ pan/tilt steps to keep the primary detected person centered
 * in the camera frame, with deadzone, cooldown, flip compensation, and manual-PTZ pause.
 */
class AutoTracker(
    private val deadzoneX: Float = 0.16f,
    private val deadzoneY: Float = 0.22f,
    private val cooldownMs: Long = 1100L,
    private val manualPauseMs: Long = 5000L
) {
    @Volatile
    private var lastMoveAtMs = 0L

    @Volatile
    private var pausedUntilMs = 0L

    fun notifyManualPtz(nowMs: Long = System.currentTimeMillis()) {
        pausedUntilMs = nowMs + manualPauseMs
    }

    fun evaluate(
        detections: List<Detection>,
        flipH: Boolean,
        flipV: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): TrackingMove? {
        if (nowMs < pausedUntilMs) return null
        if (nowMs - lastMoveAtMs < cooldownMs) return null

        val target = selectPrimaryPerson(detections) ?: return null
        val cx = (target.x1 + target.x2) / 2f
        val cy = (target.y1 + target.y2) / 2f
        val dx = cx - 0.5f
        val dy = cy - 0.5f

        val absDx = abs(dx)
        val absDy = abs(dy)
        if (absDx <= deadzoneX && absDy <= deadzoneY) return null

        val move = if (absDx >= absDy) {
            val rawDir = if (dx > 0f) PtzDirection.RIGHT else PtzDirection.LEFT
            val dir = if (flipH) invertHorizontal(rawDir) else rawDir
            val duration = if (absDx > 0.30f) 240L else 150L
            TrackingMove(dir, speed = 3, durationMs = duration)
        } else {
            val rawDir = if (dy > 0f) PtzDirection.DOWN else PtzDirection.UP
            val dir = if (flipV) invertVertical(rawDir) else rawDir
            TrackingMove(dir, speed = 3, durationMs = 150L)
        }

        lastMoveAtMs = nowMs
        return move
    }

    private fun selectPrimaryPerson(detections: List<Detection>): Detection? {
        return detections
            .asSequence()
            .filter { it.label.equals("person", ignoreCase = true) && it.confidence >= 0.40f }
            .filter { ((it.x2 - it.x1) * (it.y2 - it.y1)) >= 0.004f }
            .maxByOrNull { (it.x2 - it.x1) * (it.y2 - it.y1) }
    }

    private fun invertHorizontal(dir: PtzDirection): PtzDirection = when (dir) {
        PtzDirection.LEFT -> PtzDirection.RIGHT
        PtzDirection.RIGHT -> PtzDirection.LEFT
        else -> dir
    }

    private fun invertVertical(dir: PtzDirection): PtzDirection = when (dir) {
        PtzDirection.UP -> PtzDirection.DOWN
        PtzDirection.DOWN -> PtzDirection.UP
        else -> dir
    }
}
