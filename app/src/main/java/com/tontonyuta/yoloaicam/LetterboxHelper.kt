package com.tontonyuta.yoloaicam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.min

data class LetterboxInfo(
    val scale: Float,
    val padX: Float,
    val padY: Float,
    val origWidth: Int,
    val origHeight: Int,
    val targetSize: Int,
    val roiOffsetX: Float = 0f,
    val roiOffsetY: Float = 0f,
    val roiScale: Float = 1f
) {
    /**
     * Map normalized [0..1] coordinates from letterboxed square space back to original [0..1] image space.
     */
    fun unpadX(normX: Float): Float {
        val px = normX * targetSize - padX
        val localX = (px / (origWidth * scale)).coerceIn(0f, 1f)
        return (roiOffsetX + localX * roiScale).coerceIn(0f, 1f)
    }

    fun unpadY(normY: Float): Float {
        val py = normY * targetSize - padY
        val localY = (py / (origHeight * scale)).coerceIn(0f, 1f)
        return (roiOffsetY + localY * roiScale).coerceIn(0f, 1f)
    }
}

object LetterboxHelper {
    private const val PAD_COLOR = 0xFF727272.toInt()
    private val paint by lazy { Paint(Paint.FILTER_BITMAP_FLAG) }

    fun computeInfo(
        origWidth: Int,
        origHeight: Int,
        targetSize: Int,
        roiOffsetX: Float = 0f,
        roiOffsetY: Float = 0f,
        roiScale: Float = 1f
    ): LetterboxInfo {
        val scale = min(targetSize.toFloat() / origWidth, targetSize.toFloat() / origHeight)
        val newW = origWidth * scale
        val newH = origHeight * scale
        val padX = (targetSize - newW) / 2f
        val padY = (targetSize - newH) / 2f
        return LetterboxInfo(scale, padX, padY, origWidth, origHeight, targetSize, roiOffsetX, roiOffsetY, roiScale)
    }

    fun letterboxBitmap(
        source: Bitmap,
        targetSize: Int,
        destBitmap: Bitmap,
        roiFraction: Float = 1.0f
    ): LetterboxInfo {
        val clampedRoi = roiFraction.coerceIn(0.35f, 1.0f)
        val cropW = (source.width * clampedRoi).toInt().coerceAtLeast(1)
        val cropH = (source.height * clampedRoi).toInt().coerceAtLeast(1)
        val left = (source.width - cropW) / 2
        val top = (source.height - cropH) / 2
        val roiOffsetX = left.toFloat() / source.width
        val roiOffsetY = top.toFloat() / source.height

        val info = computeInfo(cropW, cropH, targetSize, roiOffsetX, roiOffsetY, clampedRoi)
        val canvas = Canvas(destBitmap)
        canvas.drawColor(PAD_COLOR)
        val srcRect = if (clampedRoi < 0.99f) Rect(left, top, left + cropW, top + cropH) else null
        val dstRect = RectF(
            info.padX,
            info.padY,
            info.padX + cropW * info.scale,
            info.padY + cropH * info.scale
        )
        canvas.drawBitmap(source, srcRect, dstRect, paint)
        return info
    }
}
