package com.tontonyuta.yoloaicam

import kotlin.math.max
import kotlin.math.min

data class Detection(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val confidence: Float,
    val classId: Int,
    val label: String
)

object YoloPostProcessor {
    val COCO_LABELS = listOf(
        "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
        "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
        "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
        "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
        "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
        "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
        "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
        "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
        "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
        "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
        "toothbrush"
    )

    /**
     * Parse YOLO11 ONNX output tensor of shape [1, 4 + numClasses, numBoxes] flattened row-major.
     * Coordinates are normalized to [0f, 1f] relative to inputSize.
     */
    fun parseOutput(
        output: FloatArray,
        numChannels: Int,
        numBoxes: Int,
        inputSize: Float,
        confThreshold: Float = 0.28f,
        iouThreshold: Float = 0.45f,
        personOnly: Boolean = false
    ): List<Detection> {
        val numClasses = numChannels - 4
        if (numClasses <= 0 || output.size < numChannels * numBoxes) {
            return emptyList()
        }

        val candidates = ArrayList<Detection>()
        for (i in 0 until numBoxes) {
            var bestClass = -1
            var bestScore = confThreshold

            val classLimit = if (personOnly) 1 else min(numClasses, COCO_LABELS.size)
            for (c in 0 until classLimit) {
                val score = output[(4 + c) * numBoxes + i]
                if (score > bestScore) {
                    bestScore = score
                    bestClass = c
                }
            }

            if (bestClass == -1) continue

            val cx = output[0 * numBoxes + i] / inputSize
            val cy = output[1 * numBoxes + i] / inputSize
            val w = output[2 * numBoxes + i] / inputSize
            val h = output[3 * numBoxes + i] / inputSize

            val x1 = (cx - w / 2f).coerceIn(0f, 1f)
            val y1 = (cy - h / 2f).coerceIn(0f, 1f)
            val x2 = (cx + w / 2f).coerceIn(0f, 1f)
            val y2 = (cy + h / 2f).coerceIn(0f, 1f)

            if (x2 > x1 && y2 > y1) {
                candidates.add(
                    Detection(
                        x1 = x1,
                        y1 = y1,
                        x2 = x2,
                        y2 = y2,
                        confidence = bestScore,
                        classId = bestClass,
                        label = COCO_LABELS.getOrElse(bestClass) { "class_$bestClass" }
                    )
                )
            }
        }

        return applyNms(candidates, iouThreshold)
    }

    fun applyNms(detections: List<Detection>, iouThreshold: Float): List<Detection> {
        if (detections.isEmpty()) return emptyList()
        val sorted = detections.sortedByDescending { it.confidence }
        val kept = ArrayList<Detection>()
        val suppressed = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (suppressed[i]) continue
            val current = sorted[i]
            kept.add(current)
            for (j in (i + 1) until sorted.size) {
                if (!suppressed[j] && sorted[j].classId == current.classId) {
                    if (computeIou(current, sorted[j]) > iouThreshold) {
                        suppressed[j] = true
                    }
                }
            }
        }
        return kept
    }

    fun computeIou(a: Detection, b: Detection): Float {
        val interX1 = max(a.x1, b.x1)
        val interY1 = max(a.y1, b.y1)
        val interX2 = min(a.x2, b.x2)
        val interY2 = min(a.y2, b.y2)

        val interArea = max(0f, interX2 - interX1) * max(0f, interY2 - interY1)
        if (interArea <= 0f) return 0f

        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        val union = areaA + areaB - interArea
        return if (union <= 0f) 0f else interArea / union
    }
}
