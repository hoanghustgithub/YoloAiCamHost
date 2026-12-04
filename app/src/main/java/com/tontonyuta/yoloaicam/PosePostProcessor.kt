package com.tontonyuta.yoloaicam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class AiMode(val label: String) {
    DETECT("Detect"),
    POSE("Pose / Té ngã");

    fun toggle(): AiMode = if (this == DETECT) POSE else DETECT
}

data class Keypoint(
    val x: Float,
    val y: Float,
    val confidence: Float
)

data class PoseDetection(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val confidence: Float,
    val keypoints: List<Keypoint>,
    val isFallen: Boolean
)

object PosePostProcessor {
    // COCO 17-keypoint skeleton bone pairs
    val SKELETON_CONNECTIONS = listOf(
        0 to 1, 0 to 2, 1 to 3, 2 to 4,         // Head
        5 to 6, 5 to 7, 7 to 9, 6 to 8, 8 to 10, // Arms
        5 to 11, 6 to 12, 11 to 12,              // Torso
        11 to 13, 13 to 15, 12 to 14, 14 to 16   // Legs
    )

    /**
     * Parse YOLO11-pose ONNX output tensor of shape [1, 56, numBoxes] flattened row-major.
     * Channels: 0..3 = cx,cy,w,h; 4 = person conf; 5..55 = 17 * (x, y, conf).
     */
    fun parsePoseOutput(
        output: FloatArray,
        numChannels: Int,
        numBoxes: Int,
        inputSize: Float,
        confThreshold: Float = 0.45f,
        iouThreshold: Float = 0.45f
    ): List<PoseDetection> {
        if (numChannels < 56 || output.size < numChannels * numBoxes) {
            return emptyList()
        }

        val candidates = ArrayList<PoseDetection>()
        for (i in 0 until numBoxes) {
            val conf = output[4 * numBoxes + i]
            if (conf <= confThreshold) continue

            val cx = output[0 * numBoxes + i] / inputSize
            val cy = output[1 * numBoxes + i] / inputSize
            val w = output[2 * numBoxes + i] / inputSize
            val h = output[3 * numBoxes + i] / inputSize

            val x1 = (cx - w / 2f).coerceIn(0f, 1f)
            val y1 = (cy - h / 2f).coerceIn(0f, 1f)
            val x2 = (cx + w / 2f).coerceIn(0f, 1f)
            val y2 = (cy + h / 2f).coerceIn(0f, 1f)
            if (x2 <= x1 || y2 <= y1) continue

            val kpts = ArrayList<Keypoint>(17)
            for (k in 0 until 17) {
                val base = 5 + k * 3
                val kx = (output[base * numBoxes + i] / inputSize).coerceIn(0f, 1f)
                val ky = (output[(base + 1) * numBoxes + i] / inputSize).coerceIn(0f, 1f)
                val kc = output[(base + 2) * numBoxes + i]
                kpts.add(Keypoint(kx, ky, kc))
            }

            val fallen = isFallPose(x2 - x1, y2 - y1, kpts)
            candidates.add(PoseDetection(x1, y1, x2, y2, conf, kpts, fallen))
        }

        return applyPoseNms(candidates, iouThreshold)
    }

    fun computeTorsoTiltDegrees(keypoints: List<Keypoint>): Float? {
        if (keypoints.size < 13) return null
        val lShoulder = keypoints[5]
        val rShoulder = keypoints[6]
        val lHip = keypoints[11]
        val rHip = keypoints[12]
        if (lShoulder.confidence <= 0.40f || rShoulder.confidence <= 0.40f ||
            lHip.confidence <= 0.40f || rHip.confidence <= 0.40f
        ) {
            return null
        }
        val sx = (lShoulder.x + rShoulder.x) / 2f
        val sy = (lShoulder.y + rShoulder.y) / 2f
        val hx = (lHip.x + rHip.x) / 2f
        val hy = (lHip.y + rHip.y) / 2f
        val dx = abs(sx - hx).toDouble()
        val dy = abs(sy - hy).toDouble()
        if (dx < 1e-4 && dy < 1e-4) return null
        return Math.toDegrees(kotlin.math.atan2(dx, dy)).toFloat()
    }

    fun computeHipMidpointY(keypoints: List<Keypoint>): Float? {
        if (keypoints.size < 13) return null
        val lHip = keypoints[11]
        val rHip = keypoints[12]
        if (lHip.confidence <= 0.40f || rHip.confidence <= 0.40f) return null
        return (lHip.y + rHip.y) / 2f
    }

    fun isFallPose(boxWidth: Float, boxHeight: Float, keypoints: List<Keypoint>): Boolean {
        if (boxHeight <= 0f) return false
        if (boxWidth > boxHeight * 1.25f) return true

        val tiltDeg = computeTorsoTiltDegrees(keypoints)
        if (tiltDeg != null && tiltDeg >= 52f) {
            return true
        }

        if (keypoints.size >= 13) {
            val lShoulder = keypoints[5]
            val rShoulder = keypoints[6]
            val lHip = keypoints[11]
            val rHip = keypoints[12]

            if (lShoulder.confidence > 0.45f && rShoulder.confidence > 0.45f &&
                lHip.confidence > 0.45f && rHip.confidence > 0.45f
            ) {
                val shoulderY = (lShoulder.y + rShoulder.y) / 2f
                val hipY = (lHip.y + rHip.y) / 2f
                if (abs(shoulderY - hipY) < boxHeight * 0.25f && boxWidth > boxHeight * 0.95f) {
                    return true
                }
            }
        }
        return false
    }

    private fun applyPoseNms(poses: List<PoseDetection>, iouThreshold: Float): List<PoseDetection> {
        if (poses.isEmpty()) return emptyList()
        val sorted = poses.sortedByDescending { it.confidence }
        val kept = ArrayList<PoseDetection>()
        val suppressed = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (suppressed[i]) continue
            val current = sorted[i]
            kept.add(current)
            for (j in (i + 1) until sorted.size) {
                if (!suppressed[j] && computeIou(current, sorted[j]) > iouThreshold) {
                    suppressed[j] = true
                }
            }
        }
        return kept
    }

    private fun computeIou(a: PoseDetection, b: PoseDetection): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        if (inter <= 0f) return 0f
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (union <= 0f) 0f else inter / union
    }
}
