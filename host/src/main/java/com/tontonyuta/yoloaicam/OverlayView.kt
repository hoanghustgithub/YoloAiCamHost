package com.tontonyuta.yoloaicam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var detections: List<Detection> = emptyList()
    private var poses: List<PoseDetection> = emptyList()
    private var imgWidth: Int = 0
    private var imgHeight: Int = 0
    private var mirrorX: Boolean = false

    private val boxPaint = Paint().apply {
        color = Color.parseColor("#10B981")
        style = Paint.Style.STROKE
        strokeWidth = 5f
        isAntiAlias = true
    }

    private val fallBoxPaint = Paint().apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }

    private val skeletonPaint = Paint().apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    private val keypointPaint = Paint().apply {
        color = Color.parseColor("#FACC15")
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val bgPaint = Paint().apply {
        color = Color.parseColor("#E609090B")
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 32f
        isAntiAlias = true
    }

    fun setResults(
        detList: List<Detection>,
        poseList: List<PoseDetection>,
        imageWidth: Int = 0,
        imageHeight: Int = 0,
        isFrontCamera: Boolean = false
    ) {
        detections = detList
        poses = poseList
        imgWidth = imageWidth
        imgHeight = imageHeight
        mirrorX = isFrontCamera
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (imgWidth > 0 && imgHeight > 0) {
            val scale = min(viewW / imgWidth, viewH / imgHeight)
            val drawW = imgWidth * scale
            val drawH = imgHeight * scale
            val offsetX = (viewW - drawW) / 2f
            val offsetY = (viewH - drawH) / 2f
            canvas.save()
            canvas.translate(offsetX, offsetY)
            drawDetections(canvas, drawW, drawH, detections, mirrorX, boxPaint, bgPaint, textPaint)
            drawPoses(canvas, drawW, drawH, poses, mirrorX, boxPaint, fallBoxPaint, skeletonPaint, keypointPaint, bgPaint, textPaint)
            canvas.restore()
        } else {
            drawDetections(canvas, viewW, viewH, detections, mirrorX, boxPaint, bgPaint, textPaint)
            drawPoses(canvas, viewW, viewH, poses, mirrorX, boxPaint, fallBoxPaint, skeletonPaint, keypointPaint, bgPaint, textPaint)
        }
    }

    companion object {
        private val sharedBoxPaint by lazy {
            Paint().apply {
                color = Color.parseColor("#10B981")
                style = Paint.Style.STROKE
                strokeWidth = 4f
                isAntiAlias = true
            }
        }
        private val sharedFallBoxPaint by lazy {
            Paint().apply {
                color = Color.parseColor("#EF4444")
                style = Paint.Style.STROKE
                strokeWidth = 5f
                isAntiAlias = true
            }
        }
        private val sharedSkeletonPaint by lazy {
            Paint().apply {
                color = Color.parseColor("#38BDF8")
                style = Paint.Style.STROKE
                strokeWidth = 3f
                isAntiAlias = true
            }
        }
        private val sharedKeypointPaint by lazy {
            Paint().apply {
                color = Color.parseColor("#FACC15")
                style = Paint.Style.FILL
                isAntiAlias = true
            }
        }
        private val sharedBgPaint by lazy {
            Paint().apply {
                color = Color.parseColor("#E609090B")
                style = Paint.Style.FILL
                isAntiAlias = true
            }
        }
        private val sharedTextPaint by lazy {
            Paint().apply {
                color = Color.WHITE
                textSize = 24f
                isAntiAlias = true
            }
        }

        fun drawResultsOnBitmap(
            source: Bitmap,
            detections: List<Detection>,
            poses: List<PoseDetection>
        ): Bitmap {
            if (detections.isEmpty() && poses.isEmpty()) {
                return source
            }
            val copy = if (source.isMutable) source else source.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(copy)
            val w = copy.width.toFloat()
            val h = copy.height.toFloat()
            drawDetections(canvas, w, h, detections, false, sharedBoxPaint, sharedBgPaint, sharedTextPaint)
            drawPoses(
                canvas, w, h, poses, false,
                sharedBoxPaint, sharedFallBoxPaint, sharedSkeletonPaint, sharedKeypointPaint,
                sharedBgPaint, sharedTextPaint
            )
            return copy
        }

        private fun mapX(normX: Float, mirror: Boolean): Float {
            return if (mirror) 1f - normX else normX
        }

        private fun drawDetections(
            canvas: Canvas,
            w: Float,
            h: Float,
            detections: List<Detection>,
            mirror: Boolean,
            boxPaint: Paint,
            bgPaint: Paint,
            textPaint: Paint
        ) {
            for (d in detections) {
                val mx1 = mapX(d.x1, mirror) * w
                val mx2 = mapX(d.x2, mirror) * w
                val left = min(mx1, mx2)
                val right = max(mx1, mx2)
                val rect = RectF(left, d.y1 * h, right, d.y2 * h)
                canvas.drawRoundRect(rect, 12f, 12f, boxPaint)

                val labelText = "${d.label} ${(d.confidence * 100).toInt()}%"
                drawLabel(canvas, rect.left, rect.top, labelText, bgPaint, textPaint)
            }
        }

        private fun drawPoses(
            canvas: Canvas,
            w: Float,
            h: Float,
            poses: List<PoseDetection>,
            mirror: Boolean,
            boxPaint: Paint,
            fallBoxPaint: Paint,
            skeletonPaint: Paint,
            keypointPaint: Paint,
            bgPaint: Paint,
            textPaint: Paint
        ) {
            for (p in poses) {
                val mx1 = mapX(p.x1, mirror) * w
                val mx2 = mapX(p.x2, mirror) * w
                val left = min(mx1, mx2)
                val right = max(mx1, mx2)
                val rect = RectF(left, p.y1 * h, right, p.y2 * h)
                canvas.drawRoundRect(rect, 12f, 12f, if (p.isFallen) fallBoxPaint else boxPaint)

                val label = if (p.isFallen) {
                    "TE NGA! ${(p.confidence * 100).toInt()}%"
                } else {
                    "Pose ${(p.confidence * 100).toInt()}%"
                }
                drawLabel(canvas, rect.left, rect.top, label, bgPaint, textPaint)

                for ((a, b) in PosePostProcessor.SKELETON_CONNECTIONS) {
                    val ka = p.keypoints.getOrNull(a) ?: continue
                    val kb = p.keypoints.getOrNull(b) ?: continue
                    if (ka.confidence > 0.4f && kb.confidence > 0.4f) {
                        canvas.drawLine(
                            mapX(ka.x, mirror) * w,
                            ka.y * h,
                            mapX(kb.x, mirror) * w,
                            kb.y * h,
                            skeletonPaint
                        )
                    }
                }

                for (k in p.keypoints) {
                    if (k.confidence > 0.4f) {
                        canvas.drawCircle(mapX(k.x, mirror) * w, k.y * h, 5f, keypointPaint)
                    }
                }
            }
        }

        private fun drawLabel(
            canvas: Canvas,
            left: Float,
            rectTop: Float,
            labelText: String,
            bgPaint: Paint,
            textPaint: Paint
        ) {
            val textWidth = textPaint.measureText(labelText)
            val textHeight = textPaint.textSize
            val top = (rectTop - textHeight - 12f).coerceAtLeast(0f)
            val pill = RectF(left, top, left + textWidth + 20f, top + textHeight + 12f)
            canvas.drawRoundRect(pill, 8f, 8f, bgPaint)
            canvas.drawText(labelText, left + 10f, top + textHeight, textPaint)
        }
    }
}
