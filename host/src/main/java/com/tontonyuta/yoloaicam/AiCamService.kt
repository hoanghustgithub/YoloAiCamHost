package com.tontonyuta.yoloaicam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicReference
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class CameraSource(val label: String) {
    PHONE("Cam Máy"),
    DAHUA("Dahua IP")
}

interface ServiceUiListener {
    fun onResultsUpdated(
        detections: List<Detection>,
        poses: List<PoseDetection>,
        statusLine: String,
        imgWidth: Int = 0,
        imgHeight: Int = 0,
        isFrontCamera: Boolean = false,
        externalFrame: Bitmap? = null
    )
    fun onModeUpdated(
        personOnly: Boolean,
        scanMode: ScanMode,
        aiMode: AiMode,
        backgroundEnabled: Boolean,
        cameraSource: CameraSource,
        flipV: Boolean,
        flipH: Boolean,
        dahuaQuality: DahuaQuality
    )
    fun onDahuaVideoSize(videoWidth: Int, videoHeight: Int)
}

class AiCamService : LifecycleService(), RemoteControlListener, RemoteTunnelListener {

    companion object {
        const val CHANNEL_ID = "yolo_ai_cam_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.tontonyuta.yoloaicam.ACTION_STOP"
    }

    inner class LocalBinder : Binder() {
        fun getService(): AiCamService = this@AiCamService
    }

    private val binder = LocalBinder()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val dahuaExecutor = Executors.newSingleThreadExecutor()
    private val dahuaLoopActive = AtomicBoolean(false)
    private val isProcessingDahuaFrame = AtomicBoolean(false)

    private val motionDetector = MotionDetector()
    private val thermalGuard = ThermalBatteryGuard()
    private val jpegEncoder = FrameJpegEncoder()
    private val talkPlayer = TalkAudioPlayer()
    private val ptzClient = DahuaDvripPtzClient()
    private val onvifPtzClient = OnvifPtzClient()
    private val autoTracker = AutoTracker()
    private val ptzExecutor = Executors.newSingleThreadExecutor()
    private var heartbeatExecutor: ScheduledExecutorService? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastNetworkHealMs = 0L

    private var detector: YoloOnnxDetector? = null
    private lateinit var webAuthManager: WebAuthManager
    private lateinit var remoteTunnelManager: RemoteTunnelManager
    private lateinit var cloudDirectory: CloudDirectoryClient
    private lateinit var dahuaFetcher: DahuaSnapshotFetcher
    private lateinit var videoClipRecorder: VideoClipRecorder
    private lateinit var driveUploader: GoogleDriveUploader
    private lateinit var dahuaTalkClient: DahuaTalkClient
    private var dahuaRtspReader: DahuaRtspReader? = null
    private lateinit var httpServer: MjpegHttpServer
    private val pendingSnapshotCallback = AtomicReference<((ByteArray?) -> Unit)?>(null)

    @Volatile
    private var uiListener: ServiceUiListener? = null

    @Volatile
    private var previewSurfaceProvider: Preview.SurfaceProvider? = null

    @Volatile
    var personOnly: Boolean = true
        private set

    @Volatile
    var roiZoomEnabled: Boolean = false
        private set

    @Volatile
    var autoTrackEnabled: Boolean = true
        private set

    @Volatile
    var scanMode: ScanMode = ScanMode.BALANCED
        private set

    @Volatile
    var aiMode: AiMode = AiMode.DETECT
        private set

    @Volatile
    var backgroundEnabled: Boolean = true
        private set

    @Volatile
    var cameraSource: CameraSource = CameraSource.DAHUA
        private set

    @Volatile
    var dahuaQuality: DahuaQuality = DahuaQuality.QHD_2K
        private set

    @Volatile
    var useBackCamera: Boolean = true
        private set

    @Volatile
    var flipVertical: Boolean = false
        private set

    @Volatile
    var flipHorizontal: Boolean = false
        private set

    @Volatile
    var hostUrl: String = "http://127.0.0.1:8080"
        private set

    @Volatile
    private var lastDahuaFrameMs = 0L

    @Volatile
    private var lastYoloInferenceMs = 0L

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var lastNotifiedOnlineUrl: String? = null

    @Volatile
    private var lastYoloFps = 0.0

    private var lastAnalyzedMs = 0L
    private var lastAlertMs = 0L
    private var lastBatteryCheckMs = 0L
    private var latestBattery = BatterySnapshot(30.0f, 100, false)
    private var lastDetections: List<Detection> = emptyList()
    private var lastPoses: List<PoseDetection> = emptyList()
    private var cameraStarted = false

    override fun onCreate() {
        super.onCreate()
        AppLogger.install(this)
        webAuthManager = WebAuthManager(this)
        dahuaFetcher = DahuaSnapshotFetcher(this)
        dahuaTalkClient = DahuaTalkClient { dahuaFetcher.resolveReachableConfig() }
        driveUploader = GoogleDriveUploader(this)
        driveUploader.refreshRemoteClipsAsync(VideoClipStorage.getClipsDir(this))
        videoClipRecorder = VideoClipRecorder(this) { clipFile ->
            driveUploader.enqueueUpload(clipFile)
        }
        httpServer = MjpegHttpServer(port = 8080, remoteListener = this, authManager = webAuthManager)
        remoteTunnelManager = RemoteTunnelManager(this, localPort = 8080, listener = this)
        cloudDirectory = CloudDirectoryClient(this)

        val ip = getLocalIpAddress() ?: "127.0.0.1"
        hostUrl = "http://$ip:8080"
        httpServer.start()
        remoteTunnelManager.startIfEnabled()
        LanDiscoveryManager.startHostResponder(
            deviceIdProvider = { cloudDirectory.getOrCreateDeviceId() },
            lanUrlProvider = { hostUrl },
            remoteUrlProvider = { remoteTunnelManager.publicUrl }
        )
        cloudDirectory.publishHostEndpoints(hostUrl, remoteTunnelManager.publicUrl)
        acquireKeepAliveLocks()
        registerNetworkHealCallback()
        startHeartbeatLoop()
        AppLogger.log("AiCamService created; HTTP Server on $hostUrl")

        analysisExecutor.execute {
            try {
                detector = YoloOnnxDetector(applicationContext)
            } catch (t: Throwable) {
                AppLogger.logError("DetectorInit", t)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            AppLogger.log("AiCamService stop requested from notification")
            stopSelf()
            return START_NOT_STICKY
        }

        ensureForeground()
        if (!cameraStarted) {
            startActiveSource()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    private var uiSurface: Surface? = null

    fun setDahuaDisplaySurface(surface: Surface?) {
        uiSurface = surface
        dahuaRtspReader?.setUiSurface(surface)
    }

    fun getEffectiveIntervalMs(): Long {
        val now = System.currentTimeMillis()
        if (cameraSource == CameraSource.DAHUA && dahuaLoopActive.get() && lastDahuaFrameMs > 0L) {
            if (now - lastDahuaFrameMs > 25_000L) {
                lastDahuaFrameMs = now
                AppLogger.log("RTSP Watchdog: No Dahua frame for 25s -> restarting stream")
                stopDahuaLoop()
                startDahuaLoop()
            }
        }
        val aiInterval = evaluateThermalMode(now).intervalMs
        return if (httpServer.hasActiveStreamClients()) {
            aiInterval.coerceAtMost(45L)
        } else {
            aiInterval
        }
    }

    fun getRecommendedGrabWidth(): Int {
        if (httpServer.hasActiveLanStreamClients() || pendingSnapshotCallback.get() != null) {
            return when (dahuaQuality) {
                DahuaQuality.QHD_2K -> 2304
                DahuaQuality.HD_1080P -> 1920
                DahuaQuality.SD_360P -> 640
            }
        }
        if (httpServer.hasActiveRemoteStreamClients()) {
            return when (dahuaQuality) {
                DahuaQuality.QHD_2K, DahuaQuality.HD_1080P -> 1280
                DahuaQuality.SD_360P -> 640
            }
        }
        return if (dahuaQuality == DahuaQuality.SD_360P) 640 else 1280
    }

    fun submitExternalFrame(bitmap: Bitmap) {
        if (!dahuaLoopActive.get() || cameraSource != CameraSource.DAHUA) {
            bitmap.recycle()
            return
        }
        if (!isProcessingDahuaFrame.compareAndSet(false, true)) {
            bitmap.recycle()
            return
        }
        dahuaExecutor.execute {
            try {
                processBitmap(bitmap, isFrontCamera = false, externalFrame = null)
            } catch (t: Throwable) {
                AppLogger.logError("DahuaUiFrame", t)
            } finally {
                isProcessingDahuaFrame.set(false)
            }
        }
    }

    fun attachUi(listener: ServiceUiListener, surfaceProvider: Preview.SurfaceProvider?) {
        uiListener = listener
        previewSurfaceProvider = surfaceProvider
        listener.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        if (cameraStarted) {
            startActiveSource()
        }
    }

    fun detachUi() {
        uiListener = null
        previewSurfaceProvider = null
        if (!cameraStarted) return
        if (backgroundEnabled) {
            if (cameraSource == CameraSource.PHONE) {
                bindCameraUseCases()
            }
        } else {
            stopDahuaLoop()
            unbindPhoneCamera()
            httpServer.updateStatusOnly(0, 0.0, "Tạm dừng (Tắt chạy ngầm)")
            AppLogger.log("Background disabled -> source paused")
        }
    }

    fun startCameraIfReady() {
        ensureForeground()
        startActiveSource()
    }

    private fun startActiveSource() {
        if (cameraSource == CameraSource.DAHUA) {
            unbindPhoneCamera()
            startDahuaLoop()
            cameraStarted = true
        } else {
            stopDahuaLoop()
            bindCameraUseCases()
        }
    }

    private fun ensureForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "YOLO AI Cam Host",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AiCamService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val bgText = if (backgroundEnabled) "Chạy ngầm: BẬT" else "Chạy ngầm: TẮT"
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("YOLO AI Cam (${cameraSource.label} | $bgText)")
            .setContentText("Web: $hostUrl | ${scanMode.label}")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng Cam", stopIntent)
            .setOngoing(true)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
    }

    private fun unbindPhoneCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                providerFuture.get().unbindAll()
            } catch (_: Throwable) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            AppLogger.log("Camera permission not granted yet")
            uiListener?.onResultsUpdated(emptyList(), emptyList(), "Chưa cấp quyền Camera cho Host")
            return
        }
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                if (cameraSource != CameraSource.PHONE) return@addListener
                val cameraProvider = providerFuture.get()
                val selector = resolveAvailableCameraSelector(cameraProvider)
                if (selector == null) {
                    AppLogger.log("No camera available on device")
                    uiListener?.onResultsUpdated(emptyList(), emptyList(), "Thiết bị không có Camera khả dụng")
                    return@addListener
                }

                val surface = previewSurfaceProvider
                val bound = tryBindWithResolution(cameraProvider, selector, surface, Size(640, 480))
                    || tryBindWithDefaultResolution(cameraProvider, selector, surface)
                    || (surface != null && tryBindWithDefaultResolution(cameraProvider, selector, null))

                if (bound) {
                    cameraStarted = true
                    AppLogger.log("Phone camera bound (preview=${surface != null}, back=$useBackCamera)")
                } else {
                    uiListener?.onResultsUpdated(emptyList(), emptyList(), "Không khởi tạo được Camera trên máy này")
                }
            } catch (t: Throwable) {
                AppLogger.logError("ServiceBindCamera", t)
                uiListener?.onResultsUpdated(emptyList(), emptyList(), "Lỗi Camera: ${t.message ?: "không rõ"}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun resolveAvailableCameraSelector(cameraProvider: ProcessCameraProvider): CameraSelector? {
        val preferred = if (useBackCamera) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }
        val fallback = if (useBackCamera) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        return try {
            when {
                cameraProvider.hasCamera(preferred) -> preferred
                cameraProvider.hasCamera(fallback) -> {
                    useBackCamera = !useBackCamera
                    fallback
                }
                cameraProvider.availableCameraInfos.isNotEmpty() -> {
                    cameraProvider.availableCameraInfos.first().cameraSelector
                }
                else -> null
            }
        } catch (t: Throwable) {
            AppLogger.logError("ResolveCameraSelector", t)
            preferred
        }
    }

    private fun tryBindWithResolution(
        cameraProvider: ProcessCameraProvider,
        selector: CameraSelector,
        surface: Preview.SurfaceProvider?,
        targetSize: Size
    ): Boolean {
        return try {
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        targetSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(analysisExecutor) { imageProxy -> analyzePhoneFrame(imageProxy) }
                }
            bindPreviewAndAnalysis(cameraProvider, selector, surface, analysis)
            true
        } catch (t: Throwable) {
            AppLogger.log("Bind ${targetSize.width}x${targetSize.height} failed, trying fallback: ${t.message}")
            false
        }
    }

    private fun tryBindWithDefaultResolution(
        cameraProvider: ProcessCameraProvider,
        selector: CameraSelector,
        surface: Preview.SurfaceProvider?
    ): Boolean {
        return try {
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(analysisExecutor) { imageProxy -> analyzePhoneFrame(imageProxy) }
                }
            bindPreviewAndAnalysis(cameraProvider, selector, surface, analysis)
            true
        } catch (t: Throwable) {
            AppLogger.logError("BindDefaultCamera", t)
            false
        }
    }

    private fun bindPreviewAndAnalysis(
        cameraProvider: ProcessCameraProvider,
        selector: CameraSelector,
        surface: Preview.SurfaceProvider?,
        analysis: ImageAnalysis
    ) {
        cameraProvider.unbindAll()
        if (surface != null) {
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(surface)
            }
            cameraProvider.bindToLifecycle(this, selector, preview, analysis)
        } else {
            cameraProvider.bindToLifecycle(this, selector, analysis)
        }
    }

    private fun startDahuaLoop() {
        if (!dahuaLoopActive.compareAndSet(false, true)) return
        val cfg = dahuaFetcher.getConfig()
        if (!cfg.isConfigured()) {
            dahuaLoopActive.set(false)
            uiListener?.onResultsUpdated(emptyList(), emptyList(), "Chưa cấu hình IP/Mật khẩu Dahua")
            return
        }

        val reader = dahuaRtspReader ?: DahuaRtspReader(
            context = applicationContext,
            onFrame = { frame ->
                if (!dahuaLoopActive.get() || cameraSource != CameraSource.DAHUA) {
                    frame.recycle()
                    return@DahuaRtspReader
                }
                val now = System.currentTimeMillis()
                val effectiveMode = evaluateThermalMode(now)
                val gateIntervalMs = if (httpServer.hasActiveStreamClients()) {
                    if (httpServer.hasActiveRemoteStreamClients()) 90L else 55L
                } else {
                    effectiveMode.intervalMs.coerceAtLeast(150L)
                }
                if (now - lastAnalyzedMs < gateIntervalMs) {
                    frame.recycle()
                    return@DahuaRtspReader
                }
                if (!isProcessingDahuaFrame.compareAndSet(false, true)) {
                    frame.recycle()
                    return@DahuaRtspReader
                }
                dahuaExecutor.execute {
                    try {
                        processBitmap(frame, isFrontCamera = false, externalFrame = frame)
                    } catch (t: Throwable) {
                        AppLogger.logError("DahuaProcessFrame", t)
                    } finally {
                        isProcessingDahuaFrame.set(false)
                    }
                }
            },
            onVideoSize = { vw, vh ->
                uiListener?.onDahuaVideoSize(vw, vh)
            },
            onError = { err ->
                uiListener?.onResultsUpdated(emptyList(), emptyList(), err)
            }
        ).also { dahuaRtspReader = it }

        reader.setUiSurface(uiSurface)
        dahuaExecutor.execute {
            val activeCfg = dahuaFetcher.resolveReachableConfig()
            if (!dahuaLoopActive.get() || cameraSource != CameraSource.DAHUA) return@execute
            reader.start(
                cfg = activeCfg,
                quality = dahuaQuality,
                minIntervalProvider = {
                    if (httpServer.hasActiveStreamClients()) {
                        if (httpServer.hasActiveRemoteStreamClients()) 90L else 55L
                    } else {
                        evaluateThermalMode(System.currentTimeMillis()).intervalMs.coerceAtLeast(150L)
                    }
                }
            )
        }
    }

    private fun stopDahuaLoop() {
        dahuaLoopActive.set(false)
        dahuaRtspReader?.stop()
    }

    private fun analyzePhoneFrame(imageProxy: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            val effectiveMode = evaluateThermalMode(now)
            if (now - lastAnalyzedMs < effectiveMode.intervalMs) {
                return
            }
            val rawBitmap = imageProxy.toBitmap()
            val rotated = rotateBitmap(rawBitmap, imageProxy.imageInfo.rotationDegrees.toFloat())
            processBitmap(rotated, isFrontCamera = !useBackCamera, externalFrame = null)
        } catch (t: Throwable) {
            AppLogger.logError("ServiceAnalyzeFrame", t)
            uiListener?.onResultsUpdated(emptyList(), emptyList(), "Lỗi xử lý: ${t.message}")
        } finally {
            imageProxy.close()
        }
    }

    private fun evaluateThermalMode(now: Long): ScanMode {
        if (now - lastBatteryCheckMs >= 5000L) {
            lastBatteryCheckMs = now
            val wasThrottled = thermalGuard.isThrottled
            latestBattery = readBatterySnapshot()
            val evaluated = thermalGuard.evaluate(scanMode, latestBattery)
            if (thermalGuard.isThrottled != wasThrottled) {
                if (thermalGuard.isThrottled) {
                    AppLogger.log("Thermal/Battery guard active: ${thermalGuard.throttleReason} -> ECO (1 FPS)")
                } else {
                    AppLogger.log("Thermal/Battery guard cleared (${latestBattery.tempCelsius}°C) -> Restored ${scanMode.label}")
                }
                ensureForeground()
                uiListener?.onModeUpdated(personOnly, evaluated, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
            }
        }
        return if (thermalGuard.isThrottled) ScanMode.ECO else scanMode
    }

    private fun processBitmap(rawInput: Bitmap, isFrontCamera: Boolean, externalFrame: Bitmap?) {
        val bitmap = flipBitmapIfNeeded(rawInput)
        val effectiveExternal = if (externalFrame != null) bitmap else null
        val now = System.currentTimeMillis()
        if (cameraSource == CameraSource.DAHUA) {
            lastDahuaFrameMs = now
        }
        val effectiveMode = evaluateThermalMode(now)
        val activeDetector = detector
        if (activeDetector == null) {
            if (httpServer.hasActiveStreamClients() && jpegEncoder.shouldEncodeStream(now)) {
                val jpegBytes = jpegEncoder.encode(bitmap, isAlertOrTelegram = false)
                httpServer.updateFrame(jpegBytes, 0, 0.0, "Đang tải AI YOLO26n...", false)
            }
            return
        }
        lastAnalyzedMs = now

        val targetYoloInterval = if (cameraSource == CameraSource.DAHUA && autoTrackEnabled && lastDetections.isNotEmpty()) {
            effectiveMode.intervalMs.coerceAtMost(200L)
        } else {
            effectiveMode.intervalMs
        }
        val skipYoloForStream = httpServer.hasActiveStreamClients() &&
            (now - lastYoloInferenceMs < targetYoloInterval) &&
            pendingSnapshotCallback.get() == null

        if (skipYoloForStream) {
            videoClipRecorder.onFrame(bitmap, hasActivity = lastDetections.isNotEmpty())
            if (jpegEncoder.shouldEncodeStream(now)) {
                val activeCount = lastDetections.size
                val annotated = OverlayView.drawResultsOnBitmap(bitmap, lastDetections, emptyList())
                val (lanBytes, remoteBytes) = encodeStreamDual(annotated, isAlertOrTelegram = false)
                httpServer.updateFrame(lanBytes, activeCount, lastYoloFps, "Đang quét Người", false, remoteBytes)
            }
            return
        }
        lastYoloInferenceMs = now

        val lumaGrid = activeDetector.extractLumaGrid(bitmap)
        val hasMotion = !effectiveMode.useMotionGate || motionDetector.hasMotion(lumaGrid)
        val guardTag = if (thermalGuard.isThrottled) " | ${thermalGuard.throttleReason} → 1 FPS" else ""

        if (!hasMotion) {
            val activeCount = lastDetections.size
            if (cameraSource == CameraSource.DAHUA && autoTrackEnabled) {
                handleAutoTrackCommand(autoTracker.evaluate(emptyList(), flipHorizontal, flipVertical, now))
            }
            val snapCb = pendingSnapshotCallback.getAndSet(null)
            if (snapCb != null || (httpServer.hasActiveStreamClients() && jpegEncoder.shouldEncodeStream(now))) {
                val annotated = OverlayView.drawResultsOnBitmap(bitmap, lastDetections, emptyList())
                val jpegBytes = jpegEncoder.encode(annotated, isAlertOrTelegram = snapCb != null)
                httpServer.updateFrame(jpegBytes, activeCount, 0.0, "Nghỉ (Không chuyển động)$guardTag", false)
                snapCb?.invoke(jpegBytes)
            } else {
                httpServer.updateStatusOnly(activeCount, 0.0, "Nghỉ (Không chuyển động)$guardTag")
            }
            uiListener?.onResultsUpdated(
                emptyList(),
                emptyList(),
                "Nghỉ (Không chuyển động) | ${effectiveMode.label}$guardTag",
                bitmap.width,
                bitmap.height,
                isFrontCamera,
                effectiveExternal
            )
            return
        }

        val startNs = System.nanoTime()
        val roiFraction = if (roiZoomEnabled) 0.6f else 1.0f
        val detResults: List<Detection> = activeDetector.detect(bitmap, personOnly = true, roiFraction = roiFraction)
        val poseResults: List<PoseDetection> = emptyList()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val fps = if (elapsedMs > 0) 1000.0 / elapsedMs else 0.0
        lastYoloFps = fps
        lastDetections = detResults
        lastPoses = poseResults

        if (cameraSource == CameraSource.DAHUA && autoTrackEnabled) {
            handleAutoTrackCommand(autoTracker.evaluate(detResults, flipHorizontal, flipVertical, now))
        }

        val totalObjects = detResults.size
        videoClipRecorder.onFrame(bitmap, hasActivity = hasMotion || totalObjects > 0)
        val triggerAlert = totalObjects > 0 && (now - lastAlertMs > 5000L)
        if (triggerAlert) {
            lastAlertMs = now
        }

        val snapCb = pendingSnapshotCallback.getAndSet(null)
        val needAlertOrTelegram = triggerAlert || snapCb != null
        val needStream = httpServer.hasActiveStreamClients() && jpegEncoder.shouldEncodeStream(now)

        if (needStream || needAlertOrTelegram) {
            val annotated = OverlayView.drawResultsOnBitmap(bitmap, detResults, poseResults)
            val (lanBytes, remoteBytes) = encodeStreamDual(annotated, isAlertOrTelegram = needAlertOrTelegram)
            httpServer.updateFrame(lanBytes, totalObjects, fps, "Đang quét Người", triggerAlert, remoteBytes)
            snapCb?.invoke(lanBytes)
        } else {
            httpServer.updateStatusOnly(totalObjects, fps, "Đang quét Người")
        }

        val statusLine = String.format(Locale.US, "[Person] Phát hiện: %d | %.0f ms (%.1f FPS)", totalObjects, elapsedMs, fps) + guardTag
        uiListener?.onResultsUpdated(
            detResults,
            poseResults,
            statusLine,
            bitmap.width,
            bitmap.height,
            isFrontCamera,
            effectiveExternal
        )
    }

    override fun onToggleFilter(): Boolean {
        personOnly = !personOnly
        AppLogger.log("Filter toggled: personOnly=$personOnly")
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        return personOnly
    }

    override fun onToggleRoiZoom(): Boolean {
        roiZoomEnabled = !roiZoomEnabled
        AppLogger.log("ROI Zoom toggled: roiZoomEnabled=$roiZoomEnabled")
        return roiZoomEnabled
    }

    override fun isRoiZoomEnabled(): Boolean = roiZoomEnabled

    override fun onToggleAiMode(): AiMode {
        aiMode = aiMode.toggle()
        lastDetections = emptyList()
        lastPoses = emptyList()
        AppLogger.log("AiMode changed: ${aiMode.label}")
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        return aiMode
    }

    override fun onCyclePowerMode(): ScanMode {
        scanMode = scanMode.next()
        AppLogger.log("ScanMode changed: ${scanMode.label}")
        ensureForeground()
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        return scanMode
    }

    override fun onToggleBackground(): Boolean {
        backgroundEnabled = !backgroundEnabled
        AppLogger.log("Background mode toggled: backgroundEnabled=$backgroundEnabled")
        ensureForeground()
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        return backgroundEnabled
    }

    override fun onToggleFlipVertical(): Boolean {
        flipVertical = !flipVertical
        AppLogger.log("Flip vertical: $flipVertical")
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        return flipVertical
    }

    override fun onToggleFlipHorizontal(): Boolean {
        flipHorizontal = !flipHorizontal
        AppLogger.log("Flip horizontal: $flipHorizontal")
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        return flipHorizontal
    }

    override fun onCycleDahuaQuality(): DahuaQuality {
        dahuaQuality = dahuaQuality.next()
        AppLogger.log("Dahua quality changed: ${dahuaQuality.label} (${dahuaQuality.width}x${dahuaQuality.height})")
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        if (cameraSource == CameraSource.DAHUA) {
            stopDahuaLoop()
            ContextCompat.getMainExecutor(this).execute {
                startActiveSource()
            }
        }
        return dahuaQuality
    }

    override fun getDahuaQualityLabel(): String = dahuaQuality.label

    override fun getFlipState(): Pair<Boolean, Boolean> = Pair(flipVertical, flipHorizontal)

    override fun onMovePtz(direction: PtzDirection, callback: ((Boolean, String) -> Unit)?) {
        autoTracker.notifyManualPtz()
        ptzExecutor.execute {
            val activeCfg = dahuaFetcher.resolveReachableConfig()
            val result = ptzClient.nudge(activeCfg, direction)
            AppLogger.log("PTZ ${direction.name}: ${result.second}")
            callback?.invoke(result.first, result.second)
        }
    }

    override fun onToggleSource() {
        val next = if (cameraSource == CameraSource.PHONE) CameraSource.DAHUA else CameraSource.PHONE
        setCameraSource(next)
    }

    fun setCameraSource(source: CameraSource) {
        stopDahuaLoop()
        cameraSource = source
        motionDetector.reset()
        lastDetections = emptyList()
        lastPoses = emptyList()
        AppLogger.log("CameraSource switched to ${source.label}")
        ensureForeground()
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
        ContextCompat.getMainExecutor(this).execute {
            startActiveSource()
        }
    }

    override fun onSaveDahuaConfig(ip: String, port: Int, user: String, pass: String) {
        val old = dahuaFetcher.getConfig()
        dahuaFetcher.saveConfig(
            ip = ip,
            port = port,
            username = user,
            password = pass,
            channel = 1,
            remoteHost = old.remoteHost,
            rtspPort = old.rtspPort,
            remoteRtspPort = old.remoteRtspPort,
            ptzPort = old.ptzPort,
            remotePtzPort = old.remotePtzPort
        )
    }

    fun saveDahuaFullConfig(
        ip: String,
        port: Int,
        user: String,
        pass: String,
        remoteHost: String,
        remoteRtspPort: Int,
        remotePtzPort: Int
    ) {
        dahuaFetcher.saveConfig(
            ip = ip,
            port = port,
            username = user,
            password = pass,
            channel = 1,
            remoteHost = remoteHost,
            rtspPort = 554,
            remoteRtspPort = remoteRtspPort,
            ptzPort = 37777,
            remotePtzPort = remotePtzPort
        )
    }

    fun getDahuaConfig(): DahuaConfig = dahuaFetcher.getConfig()

    override fun isBackgroundEnabled(): Boolean = backgroundEnabled

    override fun getSourceLabel(): String = cameraSource.label

    override fun getAiModeLabel(): String = aiMode.label

    override fun getBatterySummary(): String {
        val chg = if (latestBattery.isCharging) " (Đang sạc)" else ""
        return String.format(Locale.US, "%.1f°C | %d%%$chg", latestBattery.tempCelsius, latestBattery.batteryPercent)
    }

    private fun readBatterySnapshot(): BatterySnapshot {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (intent == null) return latestBattery
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return BatterySnapshot(
            tempCelsius = tempTenths / 10.0f,
            batteryPercent = (level * 100) / scale,
            isCharging = isCharging
        )
    }

    override fun onSwitchCamera() {
        if (cameraSource != CameraSource.PHONE) return
        useBackCamera = !useBackCamera
        motionDetector.reset()
        AppLogger.log("Camera switched: useBack=$useBackCamera")
        ContextCompat.getMainExecutor(this).execute {
            bindCameraUseCases()
        }
    }

    override fun getStateSummary(): Triple<Boolean, String, String> {
        return Triple(personOnly, scanMode.label, if (useBackCamera) "Back" else "Front")
    }

    override fun getTelegramStatus(): Pair<Boolean, Boolean> = Pair(false, false)

    override fun onSaveTelegramConfig(enabled: Boolean, botToken: String, chatId: String) {}

    override fun onTestTelegram(callback: ((Boolean, String) -> Unit)?) {
        callback?.invoke(false, "Tính năng Telegram đã được gỡ bỏ")
    }

    override fun onTalkAudioChunk(pcmBytes: ByteArray) {
        if (cameraSource == CameraSource.DAHUA) {
            dahuaTalkClient.pushPcm16k(pcmBytes)
        } else {
            talkPlayer.playPcmChunk(pcmBytes)
        }
    }

    override fun getRemoteUrl(): String = remoteTunnelManager.publicUrl ?: ""

    override fun listRecordedClips(): List<RecordedClip> {
        val local = videoClipRecorder.listClips()
        val remote = driveUploader.getUploadedClips()
        if (remote.isEmpty()) return local
        val merged = linkedMapOf<String, RecordedClip>()
        for (c in local) merged[c.name] = c
        for (c in remote) {
            if (!merged.containsKey(c.name)) {
                merged[c.name] = c
            }
        }
        return merged.values.sortedByDescending { it.name }
    }

    override fun getRecordedClipFile(name: String): java.io.File? = videoClipRecorder.getClipFile(name)

    override fun onToggleAutoTracking(): Boolean {
        autoTrackEnabled = !autoTrackEnabled
        if (!autoTrackEnabled && autoTracker.reset()) {
            ptzExecutor.execute {
                ptzClient.stopMovement(dahuaFetcher.resolveReachableConfig())
            }
        }
        AppLogger.log("Auto-Tracking toggled: $autoTrackEnabled")
        return autoTrackEnabled
    }

    private fun handleAutoTrackCommand(cmd: TrackingCommand) {
        when (cmd) {
            is TrackingCommand.Start -> {
                ptzExecutor.execute {
                    val activeCfg = dahuaFetcher.resolveReachableConfig()
                    if (activeCfg.isConfigured()) {
                        ptzClient.startContinuous(activeCfg, cmd.direction, cmd.speed)
                    }
                }
            }
            TrackingCommand.Stop -> {
                ptzExecutor.execute {
                    ptzClient.stopMovement(dahuaFetcher.resolveReachableConfig())
                }
            }
            TrackingCommand.ReturnHome -> {
                ptzExecutor.execute {
                    val activeCfg = dahuaFetcher.resolveReachableConfig()
                    if (activeCfg.isConfigured()) {
                        ptzClient.stopMovement(activeCfg)
                        onvifPtzClient.gotoPreset(activeCfg, "1")
                        autoTracker.markAtHome()
                    }
                }
            }
            TrackingCommand.None -> Unit
        }
    }

    override fun onSetHomePreset(): Boolean {
        ptzExecutor.execute {
            val activeCfg = dahuaFetcher.resolveReachableConfig()
            if (activeCfg.isConfigured()) {
                val ok = onvifPtzClient.setPreset(activeCfg, "1")
                if (ok) autoTracker.markAtHome()
                AppLogger.log("Set Home Preset 1: $ok")
            }
        }
        return true
    }

    override fun isAutoTrackingEnabled(): Boolean = autoTrackEnabled

    fun onRemoteSetWebPin(pin: String?): Boolean {
        webAuthManager.setPin(pin)
        return webAuthManager.isPinEnabled()
    }

    fun setRemoteTunnelEnabled(enabled: Boolean) {
        remoteTunnelManager.setEnabled(enabled)
    }

    fun isRemoteTunnelEnabled(): Boolean = remoteTunnelManager.isEnabled()

    fun getRemoteTunnelUrl(): String? = remoteTunnelManager.publicUrl

    fun getRemoteTunnelStatus(): String = remoteTunnelManager.statusText

    fun isWebPinEnabled(): Boolean = webAuthManager.isPinEnabled()

    fun getWebPin(): String = webAuthManager.getPin()

    fun getCustomSshConfig(): CustomSshConfig = remoteTunnelManager.getCustomSshConfig()

    fun saveCustomSshConfig(cfg: CustomSshConfig) {
        remoteTunnelManager.saveCustomSshConfig(cfg)
        remoteTunnelManager.restartIfEnabled()
    }

    fun getHostDeviceId(): String = cloudDirectory.getOrCreateDeviceId()

    fun getCloudDirectoryUrl(): String = cloudDirectory.getDirectoryUrl()

    fun saveCloudDirectoryUrl(url: String) {
        cloudDirectory.saveDirectoryUrl(url)
        cloudDirectory.publishHostEndpoints(hostUrl, remoteTunnelManager.publicUrl)
    }

    override fun onTunnelStateChanged(enabled: Boolean, publicUrl: String?, status: String) {
        cloudDirectory.publishHostEndpoints(hostUrl, publicUrl)
        if (publicUrl != null && publicUrl != lastNotifiedOnlineUrl) {
            lastNotifiedOnlineUrl = publicUrl
        }
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
    }

    private fun registerNetworkHealCallback() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged()
                }

                override fun onLost(network: Network) {
                    val newIp = getLocalIpAddress() ?: "127.0.0.1"
                    hostUrl = "http://$newIp:8080"
                }
            }
            networkCallback = cb
            cm.registerNetworkCallback(req, cb)
        } catch (t: Throwable) {
            AppLogger.log("NetworkCallback warning: ${t.message}")
        }
    }

    private fun onNetworkChanged() {
        val now = System.currentTimeMillis()
        if (now - lastNetworkHealMs < 5000L) return
        lastNetworkHealMs = now
        val newIp = getLocalIpAddress() ?: "127.0.0.1"
        val newHostUrl = "http://$newIp:8080"
        val ipChanged = newHostUrl != hostUrl
        hostUrl = newHostUrl
        if (ipChanged) {
            AppLogger.log("Network changed -> Host LAN URL: $hostUrl")
        }
        cloudDirectory.publishHostEndpoints(hostUrl, remoteTunnelManager.publicUrl)
        remoteTunnelManager.restartIfEnabled()
        uiListener?.onModeUpdated(personOnly, scanMode, aiMode, backgroundEnabled, cameraSource, flipVertical, flipHorizontal, dahuaQuality)
    }

    private fun startHeartbeatLoop() {
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor().also { exec ->
            exec.scheduleAtFixedRate({
                try {
                    val ip = getLocalIpAddress()
                    if (ip != null) {
                        hostUrl = "http://$ip:8080"
                    }
                    cloudDirectory.publishHostEndpoints(hostUrl, remoteTunnelManager.publicUrl)
                } catch (_: Throwable) {
                }
            }, 45L, 45L, TimeUnit.SECONDS)
        }
    }

    private fun acquireKeepAliveLocks() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YoloAiCam:HostCpuLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "YoloAiCam:HostWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLogger.log("KeepAlive lock warning: ${t.message}")
        }
    }

    private fun releaseKeepAliveLocks() {
        try {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        } catch (_: Throwable) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
        cpuWakeLock = null
        wifiLock = null
    }

    private fun encodeStreamDual(annotated: Bitmap, isAlertOrTelegram: Boolean): Pair<ByteArray, ByteArray?> {
        val hasRemote = httpServer.hasActiveRemoteStreamClients()
        val hasLan = httpServer.hasActiveLanStreamClients()
        if (hasRemote && !hasLan && !isAlertOrTelegram) {
            val remoteOnly = jpegEncoder.encode(
                annotated,
                isAlertOrTelegram = false,
                isRemoteStream = true,
                remoteQuality = httpServer.getEffectiveRemoteQuality()
            )
            return remoteOnly to remoteOnly
        }
        val lanBytes = jpegEncoder.encode(annotated, isAlertOrTelegram = isAlertOrTelegram)
        if (!hasRemote) {
            return lanBytes to null
        }
        val remoteBytes = if (annotated.width > 1280) {
            val targetH = ((1280 * annotated.height) / annotated.width).coerceAtLeast(2)
            val scaled = Bitmap.createScaledBitmap(annotated, 1280, targetH, true)
            try {
                jpegEncoder.encode(
                    scaled,
                    isAlertOrTelegram = false,
                    isRemoteStream = true,
                    remoteQuality = httpServer.getEffectiveRemoteQuality()
                )
            } finally {
                if (scaled !== annotated && !scaled.isRecycled) {
                    scaled.recycle()
                }
            }
        } else {
            jpegEncoder.encode(
                annotated,
                isAlertOrTelegram = false,
                isRemoteStream = true,
                remoteQuality = httpServer.getEffectiveRemoteQuality()
            )
        }
        return lanBytes to remoteBytes
    }

    private fun flipBitmapIfNeeded(bitmap: Bitmap): Bitmap {
        if (!flipVertical && !flipHorizontal) return bitmap
        val sx = if (flipHorizontal) -1f else 1f
        val sy = if (flipVertical) -1f else 1f
        val matrix = Matrix().apply { postScale(sx, sy, bitmap.width / 2f, bitmap.height / 2f) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun rotateBitmap(bitmap: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun getLocalIpAddress(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (intf in interfaces) {
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Throwable) {
        }
        networkCallback = null
        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = null
        stopDahuaLoop()
        videoClipRecorder.stopAndRelease()
        driveUploader.shutdown()
        LanDiscoveryManager.stopHostResponder()
        cloudDirectory.shutdown()
        releaseKeepAliveLocks()
        talkPlayer.release()
        dahuaTalkClient.release()
        remoteTunnelManager.stop()
        httpServer.stop()
        ptzClient.close()
        analysisExecutor.shutdownNow()
        dahuaExecutor.shutdownNow()
        ptzExecutor.shutdownNow()
        detector?.close()
        AppLogger.log("AiCamService destroyed")
    }
}
