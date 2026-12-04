package com.tontonyuta.yoloaicam

import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Translates direct swipe/drag gestures on a video view into PTZ pan/tilt commands,
 * removing the need for a 4-button directional pad.
 */
class SwipePtzTouchListener(
    private val thresholdPx: Float = 55f,
    private val cooldownMs: Long = 350L,
    private val onPtz: (PtzDirection) -> Unit,
    private val onTap: (() -> Unit)? = null
) : View.OnTouchListener {

    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var lastTriggerMs = 0L

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (abs(dx) > thresholdPx || abs(dy) > thresholdPx) {
                    moved = true
                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs >= cooldownMs) {
                        lastTriggerMs = now
                        val dir = if (abs(dx) >= abs(dy)) {
                            if (dx > 0f) PtzDirection.RIGHT else PtzDirection.LEFT
                        } else {
                            if (dy > 0f) PtzDirection.DOWN else PtzDirection.UP
                        }
                        onPtz(dir)
                        downX = event.x
                        downY = event.y
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    onTap?.invoke()
                    v.performClick()
                }
                return true
            }
        }
        return false
    }
}
