package com.tontonyuta.yoloaicam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import java.util.Collections

class YoloOnnxDetector(
    private val context: Context,
    private val detectAssetName: String = "yolo26n.onnx"
) : AutoCloseable {
    companion object {
        const val INPUT_SIZE = 320
        const val LUMA_GRID = 40
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val detectSession: OrtSession = loadAssetSession(detectAssetName)
    private val detectInputName: String = detectSession.inputNames.first()

    // Pre-allocated buffers reused across frames to avoid GC churn on mobile
    private val letterboxBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val floatData = FloatArray(3 * INPUT_SIZE * INPUT_SIZE)
    private val floatBuffer: FloatBuffer = FloatBuffer.wrap(floatData)
    private val lumaSample = IntArray(LUMA_GRID * LUMA_GRID)
    private var lumaRowPixels = IntArray(0)
    private var detectOutputBuffer = FloatArray(0)

    private fun loadAssetSession(assetName: String): OrtSession {
        val modelBytes = context.assets.open(assetName).use { it.readBytes() }
        val session = createSessionWithFallback(modelBytes)
        AppLogger.log("ONNX model loaded ($assetName)")
        return session
    }

    private fun createSessionWithFallback(modelBytes: ByteArray): OrtSession {
        try {
            val nnapiOptions = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                addNnapi()
            }
            val s = env.createSession(modelBytes, nnapiOptions)
            try {
                warmupSession(s)
            } catch (wt: Throwable) {
                try { s.close() } catch (_: Throwable) {}
                throw wt
            }
            AppLogger.log("ONNX Runtime using NNAPI acceleration")
            return s
        } catch (t: Throwable) {
            AppLogger.log("NNAPI unavailable (${t.message}), falling back to CPU (4 threads)")
            val cpuOptions = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return env.createSession(modelBytes, cpuOptions)
        }
    }

    private fun warmupSession(session: OrtSession) {
        val inputName = session.inputNames.first()
        val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        floatBuffer.rewind()
        OnnxTensor.createTensor(env, floatBuffer, shape).use { t ->
            session.run(Collections.singletonMap(inputName, t)).use { }
        }
    }

    private fun ensureRowBuffer(width: Int): IntArray {
        if (lumaRowPixels.size < width) {
            lumaRowPixels = IntArray(width)
        }
        return lumaRowPixels
    }

    private fun ensureDetectBuffer(requiredSize: Int): FloatArray {
        if (detectOutputBuffer.size != requiredSize) {
            detectOutputBuffer = FloatArray(requiredSize)
        }
        return detectOutputBuffer
    }

    fun extractLumaGrid(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val stepX = (w / LUMA_GRID).coerceAtLeast(1)
        val stepY = (h / LUMA_GRID).coerceAtLeast(1)
        val rowBuf = ensureRowBuffer(w)
        var idx = 0
        for (gy in 0 until LUMA_GRID) {
            val y = (gy * stepY).coerceAtMost(h - 1)
            bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
            for (gx in 0 until LUMA_GRID) {
                val x = (gx * stepX).coerceAtMost(w - 1)
                val px = rowBuf[x]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                lumaSample[idx++] = (r * 77 + g * 150 + b * 29) shr 8
            }
        }
        return lumaSample
    }

    private fun prepareInputTensor(bitmap: Bitmap, roiFraction: Float = 1.0f): LetterboxInfo {
        val info = LetterboxHelper.letterboxBitmap(bitmap, INPUT_SIZE, letterboxBitmap, roiFraction)
        letterboxBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

        val planeSize = INPUT_SIZE * INPUT_SIZE
        for (idx in 0 until planeSize) {
            val px = pixels[idx]
            floatData[idx] = ((px shr 16) and 0xFF) / 255.0f
            floatData[planeSize + idx] = ((px shr 8) and 0xFF) / 255.0f
            floatData[2 * planeSize + idx] = (px and 0xFF) / 255.0f
        }
        floatBuffer.rewind()
        return info
    }

    fun detect(bitmap: Bitmap, personOnly: Boolean = true, roiFraction: Float = 1.0f): List<Detection> {
        val info = prepareInputTensor(bitmap, roiFraction)
        val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        OnnxTensor.createTensor(env, floatBuffer, shape).use { inputTensor ->
            detectSession.run(Collections.singletonMap(detectInputName, inputTensor)).use { outputs ->
                val outTensor = outputs[0] as OnnxTensor
                val outShape = outTensor.info.shape
                val numChannels = outShape[1].toInt()
                val numBoxes = outShape[2].toInt()
                val raw = ensureDetectBuffer(numChannels * numBoxes)
                outTensor.floatBuffer.get(raw)

                return YoloPostProcessor.parseOutput(
                    output = raw,
                    numChannels = numChannels,
                    numBoxes = numBoxes,
                    inputSize = INPUT_SIZE.toFloat(),
                    personOnly = personOnly
                ).map { d ->
                    d.copy(
                        x1 = info.unpadX(d.x1),
                        y1 = info.unpadY(d.y1),
                        x2 = info.unpadX(d.x2),
                        y2 = info.unpadY(d.y2)
                    )
                }
            }
        }
    }

    override fun close() {
        detectSession.close()
    }
}
