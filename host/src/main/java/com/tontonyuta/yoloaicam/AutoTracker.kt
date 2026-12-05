package com.tontonyuta.yoloaicam

import kotlin.math.abs
import kotlin.math.hypot

sealed class TrackingCommand {
    data class Start(val direction: PtzDirection, val speed: Int) : TrackingCommand()
    data object Stop : TrackingCommand()
    data object ReturnHome : TrackingCommand()
    data object None : TrackingCommand()
}

/**
 * Smooth continuous PTZ tracker with hysteresis deadzone, EMA smoothing,
 * nearest-centroid target lock, proportional speed (1..6), and Auto-Home return.
 */
class AutoTracker(
    private val enterDeadzoneX: Float = 0.13f,
    private val exitDeadzoneX: Float = 0.06f,
    private val enterDeadzoneY: Float = 0.20f,
    private val exitDeadzoneY: Float = 0.12f,
    private val lostStopDelayMs: Long = 550L,
    private val autoHomeDelayMs: Long = 25_000L,
    private val manualPauseMs: Long = 5000L,
    private val emaAlpha: Float = 0.65f
) {
    @Volatile
    private var pausedUntilMs = 0L

    private var smoothCx: Float? = null
    private var smoothCy: Float? = null
    private var lastSeenAtMs = 0L
    private var isMoving = false
    private var movedAwayFromHome = false

    fun notifyManualPtz(nowMs: Long = System.currentTimeMillis()): Boolean {
        pausedUntilMs = nowMs + manualPauseMs
        resetTargetState()
        movedAwayFromHome = true
        val wasMoving = isMoving
        isMoving = false
        return wasMoving
    }

    fun markAtHome() {
        movedAwayFromHome = false
    }

    fun reset(): Boolean {
        resetTargetState()
        val wasMoving = isMoving
        isMoving = false
        return wasMoving
    }

    fun evaluate(
        detections: List<Detection>,
        flipH: Boolean,
        flipV: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): TrackingCommand {
        if (nowMs < pausedUntilMs) {
            return if (isMoving) {
                isMoving = false
                TrackingCommand.Stop
            } else {
                TrackingCommand.None
            }
        }

        val target = selectTargetPerson(detections)
        if (target == null) {
            if (isMoving && (nowMs - lastSeenAtMs >= lostStopDelayMs)) {
                isMoving = false
                resetTargetState()
                return TrackingCommand.Stop
            }
            if (nowMs - lastSeenAtMs >= 2000L) {
                resetTargetState()
            }
            if (movedAwayFromHome && lastSeenAtMs > 0L && (nowMs - lastSeenAtMs >= autoHomeDelayMs)) {
                movedAwayFromHome = false
                return TrackingCommand.ReturnHome
            }
            return TrackingCommand.None
        }

        lastSeenAtMs = nowMs
        val rawCx = (target.x1 + target.x2) / 2f
        val rawCy = (target.y1 + target.y2) / 2f
        val cx = smoothCx?.let { emaAlpha * rawCx + (1f - emaAlpha) * it } ?: rawCx
        val cy = smoothCy?.let { emaAlpha * rawCy + (1f - emaAlpha) * it } ?: rawCy
        smoothCx = cx
        smoothCy = cy

        val dx = cx - 0.5f
        val dy = cy - 0.5f
        val absDx = abs(dx)
        val absDy = abs(dy)

        val limitX = if (isMoving) exitDeadzoneX else enterDeadzoneX
        val limitY = if (isMoving) exitDeadzoneY else enterDeadzoneY

        if (absDx <= limitX && absDy <= limitY) {
            return if (isMoving) {
                isMoving = false
                TrackingCommand.Stop
            } else {
                TrackingCommand.None
            }
        }

        val (dir, speed) = if (absDx >= absDy) {
            val rawDir = if (dx > 0f) PtzDirection.RIGHT else PtzDirection.LEFT
            val resolvedDir = if (flipH) invertHorizontal(rawDir) else rawDir
            resolvedDir to proportionalSpeed(absDx)
        } else {
            val rawDir = if (dy > 0f) PtzDirection.DOWN else PtzDirection.UP
            val resolvedDir = if (flipV) invertVertical(rawDir) else rawDir
            resolvedDir to proportionalSpeed(absDy)
        }

        isMoving = true
        movedAwayFromHome = true
        return TrackingCommand.Start(dir, speed)
    }

    private fun proportionalSpeed(offset: Float): Int = when {
        offset > 0.34f -> 6
        offset > 0.24f -> 4
        offset > 0.15f -> 2
        else -> 1
    }

    private fun selectTargetPerson(detections: List<Detection>): Detection? {
        val candidates = detections
            .asSequence()
            .filter { it.label.equals("person", ignoreCase = true) && it.confidence >= 0.40f }
            .filter { ((it.x2 - it.x1) * (it.y2 - it.y1)) >= 0.004f }
            .toList()
        if (candidates.isEmpty()) return null

        val prevX = smoothCx
        val prevY = smoothCy
        if (prevX != null && prevY != null && candidates.size > 1) {
            val nearest = candidates.minByOrNull { d ->
                val cx = (d.x1 + d.x2) / 2f
                val cy = (d.y1 + d.y2) / 2f
                hypot(cx - prevX, cy - prevY)
            }
            if (nearest != null) {
                val dist = hypot(((nearest.x1 + nearest.x2) / 2f) - prevX, ((nearest.y1 + nearest.y2) / 2f) - prevY)
                if (dist < 0.35f) return nearest
            }
        }
        return candidates.maxByOrNull { (it.x2 - it.x1) * (it.y2 - it.y1) }
    }

    private fun resetTargetState() {
        smoothCx = null
        smoothCy = null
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
