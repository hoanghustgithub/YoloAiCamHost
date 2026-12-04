package com.tontonyuta.yoloaicam

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * Reuses a single ByteArrayOutputStream for JPEG encoding and throttles
 * MJPEG web stream encoding to reduce CPU/thermal load.
 */
class FrameJpegEncoder(
    private val streamQuality: Int = 90,
    private val alertQuality: Int = 92,
    private val minStreamIntervalMs: Long = 40L
) {
    private val buffer = ByteArrayOutputStream(128 * 1024)

    @Volatile
    private var lastStreamEncodeMs = 0L

    fun shouldEncodeStream(nowMs: Long): Boolean {
        if (nowMs - lastStreamEncodeMs >= minStreamIntervalMs) {
            lastStreamEncodeMs = nowMs
            return true
        }
        return false
    }

    @Synchronized
    fun encode(
        bitmap: Bitmap,
        isAlertOrTelegram: Boolean,
        isRemoteStream: Boolean = false,
        remoteQuality: Int = 82
    ): ByteArray {
        val quality = when {
            isAlertOrTelegram -> alertQuality
            isRemoteStream -> remoteQuality.coerceIn(65, 88)
            else -> streamQuality
        }
        buffer.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer)
        return buffer.toByteArray()
    }
}
