package com.tontonyuta.yoloaicam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QrScannerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_QR_RESULT = "qr_result"
    }

    private lateinit var previewView: PreviewView
    private val executor = Executors.newSingleThreadExecutor()
    private val found = AtomicBoolean(false)

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "Cần quyền Camera để quét QR", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewView = PreviewView(this)
        val root = FrameLayout(this).apply {
            addView(previewView)
            addView(
                TextView(this@QrScannerActivity).apply {
                    text = "Đưa mã QR từ máy Host vào khung hình"
                    setTextColor(0xFFFFFFFF.toInt())
                    setBackgroundColor(0x99000000.toInt())
                    setPadding(32, 24, 32, 24)
                    gravity = Gravity.CENTER
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            )
        }
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            camPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().apply {
                setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .apply {
                    setAnalyzer(executor) { imageProxy ->
                        try {
                            if (!found.get() && imageProxy.planes.isNotEmpty()) {
                                val yPlane = imageProxy.planes[0].buffer
                                val bytes = ByteArray(yPlane.remaining())
                                yPlane.get(bytes)
                                val decoded = QrCodeHelper.decodeYuvQr(bytes, imageProxy.width, imageProxy.height)
                                if (!decoded.isNullOrBlank() && found.compareAndSet(false, true)) {
                                    runOnUiThread {
                                        setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_RESULT, decoded))
                                        finish()
                                    }
                                }
                            }
                        } finally {
                            imageProxy.close()
                        }
                    }
                }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdownNow()
    }
}
