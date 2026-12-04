package com.tontonyuta.yoloaicam

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Grabs scaled frames from the Dahua preview surface on a dedicated background thread
 * so GPU->CPU readback does not block the main UI thread.
 */
class DahuaFrameGrabber(
    private val textureView: TextureView,
    private val serviceProvider: () -> AiCamService?
) {
    private val thread = HandlerThread("DahuaFrameGrabber").apply { start() }
    private val grabHandler = Handler(thread.looper)
    private val active = AtomicBoolean(false)
    private val copyInFlight = AtomicBoolean(false)

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var videoWidth = 16

    @Volatile
    private var videoHeight = 9

    @Volatile
    private var preferFallback = false

    private val grabTask = object : Runnable {
        override fun run() {
            if (!active.get()) return
            val svc = serviceProvider()
            if (svc != null && svc.cameraSource == CameraSource.DAHUA && textureView.isAvailable) {
                val grabW = svc.getRecommendedGrabWidth()
                val grabH = computeGrabHeight(grabW)
                captureFrame(grabW, grabH, svc)
                val delay = svc.getEffectiveIntervalMs().coerceAtLeast(33L)
                grabHandler.postDelayed(this, delay)
            } else {
                grabHandler.postDelayed(this, 250L)
            }
        }
    }

    fun updateSurface(surface: Surface?) {
        this.surface = surface
        preferFallback = false
    }

    fun updateVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            videoWidth = width
            videoHeight = height
        }
    }

    fun start() {
        if (active.compareAndSet(false, true)) {
            grabHandler.post(grabTask)
        }
    }

    fun stop() {
        active.set(false)
        grabHandler.removeCallbacks(grabTask)
    }

    fun shutdown() {
        stop()
        thread.quitSafely()
    }

    private fun computeGrabHeight(grabW: Int): Int {
        return if (videoWidth > 0 && videoHeight > 0) {
            (grabW * videoHeight / videoWidth).coerceIn(180, grabW)
        } else {
            (grabW * 9 / 16).coerceAtLeast(180)
        }
    }

    private fun captureFrame(grabW: Int, grabH: Int, svc: AiCamService) {
        val targetSurface = surface
        if (!preferFallback && targetSurface != null && targetSurface.isValid) {
            if (!copyInFlight.compareAndSet(false, true)) return
            val bmp = Bitmap.createBitmap(grabW, grabH, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(targetSurface, bmp, { result ->
                    copyInFlight.set(false)
                    if (result == PixelCopy.SUCCESS && active.get()) {
                        svc.submitExternalFrame(bmp)
                    } else {
                        bmp.recycle()
                        if (result != PixelCopy.SUCCESS) {
                            preferFallback = true
                            captureViaTextureView(grabW, grabH, svc)
                        }
                    }
                }, grabHandler)
                return
            } catch (_: Throwable) {
                copyInFlight.set(false)
                bmp.recycle()
                preferFallback = true
            }
        }
        captureViaTextureView(grabW, grabH, svc)
    }

    private fun captureViaTextureView(grabW: Int, grabH: Int, svc: AiCamService) {
        textureView.post {
            if (!active.get() || !textureView.isAvailable) return@post
            val bmp = textureView.getBitmap(grabW, grabH) ?: return@post
            svc.submitExternalFrame(bmp)
        }
    }
}
