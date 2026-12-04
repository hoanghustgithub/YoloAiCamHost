package com.tontonyuta.yoloaicam

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity(), ServiceUiListener {

    private lateinit var previewView: PreviewView
    private lateinit var dahuaPreview: TextureView
    private lateinit var overlayView: OverlayView
    private lateinit var hostUrlText: TextView
    private lateinit var statusText: TextView
    private lateinit var btnPower: Button
    private lateinit var btnBgMode: Button
    private lateinit var btnDahua: Button
    private lateinit var btnFlipV: Button
    private lateinit var btnFlipH: Button
    private lateinit var ptzPanel: View
    private lateinit var btnQuality: Button
    private lateinit var btnLogs: Button
    private lateinit var btnRemote: Button
    private lateinit var btnUpdate: Button
    private lateinit var btnSwitchToViewer: Button

    private lateinit var appUpdater: AppUpdater
    private var camService: AiCamService? = null
    private var serviceBound = false

    private var dahuaSurface: Surface? = null
    private var videoWidth = 16
    private var videoHeight = 9
    private lateinit var frameGrabber: DahuaFrameGrabber

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as AiCamService.LocalBinder
            val svc = binder.getService()
            camService = svc
            serviceBound = true
            svc.attachUi(this@MainActivity, previewView.surfaceProvider)
            dahuaSurface?.let { svc.setDahuaDisplaySurface(it) }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                svc.startCameraIfReady()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            camService = null
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms[Manifest.permission.CAMERA] == true) {
            AppLogger.log("Camera permission granted")
            startAndBindService()
        } else {
            AppLogger.log("Camera permission denied")
            Toast.makeText(this, "Cần cấp quyền Camera để quét AI", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.install(this)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        dahuaPreview = findViewById(R.id.dahuaPreview)
        overlayView = findViewById(R.id.overlayView)
        hostUrlText = findViewById(R.id.hostUrlText)
        statusText = findViewById(R.id.statusText)
        btnPower = findViewById(R.id.btnPower)
        btnBgMode = findViewById(R.id.btnBgMode)
        btnDahua = findViewById(R.id.btnDahua)
        btnFlipV = findViewById(R.id.btnFlipV)
        btnFlipH = findViewById(R.id.btnFlipH)
        ptzPanel = findViewById(R.id.ptzPanel)
        btnQuality = findViewById(R.id.btnQuality)
        btnLogs = findViewById(R.id.btnLogs)
        btnRemote = findViewById(R.id.btnRemote)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnSwitchToViewer = findViewById(R.id.btnSwitchToViewer)

        appUpdater = AppUpdater(this)
        UpdateDialogHelper.checkSilentlyOnStartup(this, appUpdater)
        frameGrabber = DahuaFrameGrabber(dahuaPreview) { camService }

        dahuaPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                dahuaSurface?.release()
                val s = Surface(st)
                dahuaSurface = s
                frameGrabber.updateSurface(s)
                camService?.setDahuaDisplaySurface(s)
                applyFitCenterTransform(width, height, camService?.flipHorizontal == true, camService?.flipVertical == true)
                startGrabLoop()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                applyFitCenterTransform(width, height, camService?.flipHorizontal == true, camService?.flipVertical == true)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stopGrabLoop()
                frameGrabber.updateSurface(null)
                camService?.setDahuaDisplaySurface(null)
                dahuaSurface?.release()
                dahuaSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        btnPower.setOnClickListener { camService?.onCyclePowerMode() }
        btnBgMode.setOnClickListener { camService?.onToggleBackground() }
        btnDahua.setOnClickListener { showDahuaDialog() }
        btnFlipV.setOnClickListener { camService?.onToggleFlipVertical() }
        btnFlipH.setOnClickListener { camService?.onToggleFlipHorizontal() }
        btnQuality.setOnClickListener { camService?.onCycleDahuaQuality() }
        overlayView.setOnTouchListener(
            SwipePtzTouchListener(
                onPtz = { dir ->
                    if (camService?.cameraSource == CameraSource.DAHUA) {
                        sendPtz(dir)
                    }
                }
            )
        )
        btnLogs.setOnClickListener { showLogDialog("System Logs", AppLogger.getLogsText()) }
        btnRemote.setOnClickListener { showRemoteInternetDialog() }
        hostUrlText.setOnClickListener { showRemoteInternetDialog() }
        btnUpdate.setOnClickListener { showUpdateDialog() }
        btnSwitchToViewer.setOnClickListener { switchToViewerMode() }

        AppLogger.consumeLastCrash()?.let { crashReport ->
            showLogDialog("Crash Report (Lần chạy trước)", crashReport)
        }

        requestNeededPermissions()
    }

    private fun startGrabLoop() {
        frameGrabber.start()
    }

    private fun stopGrabLoop() {
        frameGrabber.stop()
    }

    private fun applyFitCenterTransform(viewW: Int, viewH: Int, flipH: Boolean, flipV: Boolean) {
        if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val viewAspect = viewW.toFloat() / viewH
        val videoAspect = videoWidth.toFloat() / videoHeight
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        val m = Matrix()
        m.setScale(
            if (flipH) -scaleX else scaleX,
            if (flipV) -scaleY else scaleY,
            viewW / 2f,
            viewH / 2f
        )
        dahuaPreview.setTransform(m)
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startAndBindService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, AiCamService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStart() {
        super.onStart()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            camService?.attachUi(this, previewView.surfaceProvider)
            dahuaSurface?.let { camService?.setDahuaDisplaySurface(it) }
        }
    }

    override fun onStop() {
        super.onStop()
        stopGrabLoop()
        camService?.setDahuaDisplaySurface(null)
        camService?.detachUi()
    }

    override fun onDahuaVideoSize(videoWidth: Int, videoHeight: Int) {
        this.videoWidth = videoWidth
        this.videoHeight = videoHeight
        frameGrabber.updateVideoSize(videoWidth, videoHeight)
        runOnUiThread {
            if (dahuaPreview.width > 0 && dahuaPreview.height > 0) {
                applyFitCenterTransform(
                    dahuaPreview.width,
                    dahuaPreview.height,
                    camService?.flipHorizontal == true,
                    camService?.flipVertical == true
                )
            }
        }
    }

    override fun onResultsUpdated(
        detections: List<Detection>,
        poses: List<PoseDetection>,
        statusLine: String,
        imgWidth: Int,
        imgHeight: Int,
        isFrontCamera: Boolean,
        externalFrame: Bitmap?
    ) {
        overlayView.setResults(detections, poses, imgWidth, imgHeight, isFrontCamera)
        runOnUiThread {
            statusText.text = statusLine
        }
    }

    override fun onModeUpdated(
        personOnly: Boolean,
        scanMode: ScanMode,
        aiMode: AiMode,
        backgroundEnabled: Boolean,
        cameraSource: CameraSource,
        flipV: Boolean,
        flipH: Boolean,
        dahuaQuality: DahuaQuality
    ) {
        runOnUiThread {
            btnPower.text = scanMode.label
            btnBgMode.text = if (backgroundEnabled) "Ngầm: BẬT" else "Ngầm: TẮT"
            btnDahua.text = if (cameraSource == CameraSource.DAHUA) "Dahua*" else "Dahua"
            btnFlipV.text = if (flipV) "Lật Dọc*" else "Lật Dọc"
            btnFlipH.text = if (flipH) "Lật Ngang*" else "Lật Ngang"
            btnQuality.text = dahuaQuality.label

            if (cameraSource == CameraSource.DAHUA) {
                previewView.visibility = View.INVISIBLE
                dahuaPreview.visibility = View.VISIBLE
                ptzPanel.visibility = View.VISIBLE
                if (dahuaPreview.width > 0 && dahuaPreview.height > 0) {
                    applyFitCenterTransform(dahuaPreview.width, dahuaPreview.height, flipH, flipV)
                }
                startGrabLoop()
            } else {
                stopGrabLoop()
                dahuaPreview.visibility = View.GONE
                ptzPanel.visibility = View.GONE
                previewView.visibility = View.VISIBLE
                previewView.scaleX = if (flipH) -1f else 1f
                previewView.scaleY = if (flipV) -1f else 1f
            }

            val host = camService?.hostUrl ?: ""
            val remoteUrl = camService?.getRemoteTunnelUrl()
            val remoteEnabled = camService?.isRemoteTunnelEnabled() == true
            val bgLabel = if (backgroundEnabled) "Ngầm: BẬT" else "Ngầm: TẮT"
            btnRemote.text = if (remoteUrl != null) "Online ✓" else if (remoteEnabled) "Đang nối..." else "Online"
            hostUrlText.text = if (remoteUrl != null) {
                "Online: $remoteUrl"
            } else {
                "Host: $host (${cameraSource.label} | $bgLabel)"
            }
        }
    }

    private fun sendPtz(direction: PtzDirection) {
        camService?.onMovePtz(direction) { ok, msg ->
            if (!ok) {
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showRemoteInternetDialog() {
        val svc = camService ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val remoteUrl = svc.getRemoteTunnelUrl()
        val pairingPayload = HostConnectionConfig(
            deviceId = svc.getHostDeviceId(),
            directoryUrl = svc.getCloudDirectoryUrl(),
            lanUrl = svc.hostUrl,
            remoteUrl = remoteUrl ?: "",
            pin = svc.getWebPin()
        ).toPairingJson()

        val statusLabel = TextView(this).apply {
            text = buildString {
                append("UID: ${svc.getHostDeviceId()}\n")
                append("LAN: ${svc.hostUrl}\n")
                if (remoteUrl != null) {
                    append("Online: $remoteUrl")
                } else {
                    append("Online: ${svc.getRemoteTunnelStatus()} (Bật để xem qua 4G)")
                }
            }
            textSize = 13f
            setPadding(0, 0, 0, 12)
        }
        container.addView(statusLabel)

        val qrBitmap = QrCodeHelper.generateQrBitmap(pairingPayload, 440)
        if (qrBitmap != null) {
            val qrHint = TextView(this).apply {
                text = "Quét QR này bằng app ở chế độ USER trên máy khác:"
                textSize = 12f
                setPadding(0, 4, 0, 6)
            }
            val qrView = android.widget.ImageView(this).apply {
                setImageBitmap(qrBitmap)
                adjustViewBounds = true
                setPadding(0, 0, 0, 12)
            }
            container.addView(qrHint)
            container.addView(qrView)
        }

        val etPin = EditText(this).apply {
            hint = if (svc.isWebPinEnabled()) "Đang BẬT PIN (nhập PIN mới hoặc để trống để tắt)" else "Đặt Access PIN bảo vệ (khuyên dùng)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(etPin)

        val btnShare = Button(this).apply {
            text = "Chia sẻ cấu hình kết nối (Zalo / Tele)"
            setOnClickListener {
                val shareText = if (remoteUrl != null) {
                    "YOLO AI Cam\nOnline: $remoteUrl\nLAN: ${svc.hostUrl}\nMã ghép nối: $pairingPayload"
                } else {
                    "YOLO AI Cam\nLAN: ${svc.hostUrl}\nMã ghép nối: $pairingPayload"
                }
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, shareText)
                        },
                        "Chia sẻ kết nối Host"
                    )
                )
            }
        }
        container.addView(btnShare)

        val btnCustomSsh = Button(this).apply {
            text = "⚙️ SSH Cố định (VPS/Server riêng)"
            setOnClickListener { showCustomSshDialog() }
        }
        container.addView(btnCustomSsh)

        val btnCloudDir = Button(this).apply {
            text = "☁️ Cloud Directory (Tự đồng bộ 4G)"
            setOnClickListener { showCloudDirectoryDialog() }
        }
        container.addView(btnCloudDir)

        val btnBlackout = Button(this).apply {
            text = "🌙 Tắt sáng màn hình (Tiết kiệm pin)"
            setOnClickListener {
                setBlackoutMode(true)
            }
        }
        container.addView(btnBlackout)

        val btnSwitchRole = Button(this).apply {
            text = "Đổi máy này sang chế độ USER (Máy xem)"
            setOnClickListener {
                AppRoleManager(this@MainActivity).setRole(AppRole.NONE)
                startActivity(
                    Intent(this@MainActivity, RoleSelectActivity::class.java)
                        .putExtra(RoleSelectActivity.EXTRA_FORCE_CHOOSE, true)
                )
                finish()
            }
        }
        container.addView(btnSwitchRole)

        val scroll = android.widget.ScrollView(this).apply { addView(container) }

        val builder = AlertDialog.Builder(this)
            .setTitle("Ghép nối & Truy cập Online")
            .setView(scroll)
            .setPositiveButton(if (svc.isRemoteTunnelEnabled()) "Tắt Online" else "Bật Online") { _, _ ->
                val pinInput = etPin.text.toString().trim()
                if (pinInput.isNotEmpty()) {
                    svc.onRemoteSetWebPin(pinInput)
                }
                svc.setRemoteTunnelEnabled(!svc.isRemoteTunnelEnabled())
                Toast.makeText(
                    this,
                    if (svc.isRemoteTunnelEnabled()) "Đang tạo link Online..." else "Đã tắt Remote Online",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNeutralButton("Lưu PIN") { _, _ ->
                val pinInput = etPin.text.toString().trim()
                val enabled = svc.onRemoteSetWebPin(if (pinInput.isEmpty()) null else pinInput)
                Toast.makeText(this, if (enabled) "Đã bật Access PIN!" else "Đã tắt Access PIN!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)

        builder.show()
    }

    private fun showCloudDirectoryDialog() {
        val svc = camService ?: return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val tvInfo = TextView(this).apply {
            text = "Device UID: ${svc.getHostDeviceId()}\nNhập URL Cloudflare Worker hoặc Firebase Realtime DB để tự đồng bộ link 4G kiểu DMSS:"
            textSize = 12f
            setPadding(0, 0, 0, 12)
        }
        val etDir = EditText(this).apply {
            hint = "https://your-worker.workers.dev"
            setText(svc.getCloudDirectoryUrl())
        }
        box.addView(tvInfo)
        box.addView(etDir)

        AlertDialog.Builder(this)
            .setTitle("Cloud Directory (DMSS UID)")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                svc.saveCloudDirectoryUrl(etDir.text.toString())
                Toast.makeText(this, "Đã lưu Cloud Directory!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showCustomSshDialog() {
        val svc = camService ?: return
        val cur = svc.getCustomSshConfig()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etHost = EditText(this).apply {
            hint = "IP/Domain VPS (để trống = dùng miễn phí)"
            setText(cur.host)
        }
        val etPort = EditText(this).apply {
            hint = "Port SSH (mặc định 22)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cur.port.toString())
        }
        val etUser = EditText(this).apply {
            hint = "Username SSH"
            setText(cur.username)
        }
        val etPass = EditText(this).apply {
            hint = "Mật khẩu SSH"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(cur.password)
        }
        val etRemotePort = EditText(this).apply {
            hint = "Remote Port trên VPS (mặc định 8080)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cur.remotePort.toString())
        }
        val etPublicUrl = EditText(this).apply {
            hint = "Link cố định (vd: https://cam.tenmiencuaban.com)"
            setText(cur.publicUrl)
        }
        box.addView(etHost)
        box.addView(etPort)
        box.addView(etUser)
        box.addView(etPass)
        box.addView(etRemotePort)
        box.addView(etPublicUrl)

        AlertDialog.Builder(this)
            .setTitle("Cấu hình SSH Cố định (24/7)")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                svc.saveCustomSshConfig(
                    CustomSshConfig(
                        host = etHost.text.toString(),
                        port = etPort.text.toString().toIntOrNull() ?: 22,
                        username = etUser.text.toString(),
                        password = etPass.text.toString(),
                        remotePort = etRemotePort.text.toString().toIntOrNull() ?: 8080,
                        publicUrl = etPublicUrl.text.toString()
                    )
                )
                Toast.makeText(this, "Đã lưu cấu hình SSH!", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Xóa (Dùng miễn phí)") { _, _ ->
                svc.saveCustomSshConfig(CustomSshConfig())
                Toast.makeText(this, "Đã chuyển về Tunnel miễn phí", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private var lastBlackoutTapMs = 0L

    private fun setBlackoutMode(enabled: Boolean) {
        val overlay = findViewById<View>(R.id.blackoutOverlay)
        if (enabled) {
            overlay.visibility = View.VISIBLE
            overlay.setOnClickListener {
                val now = System.currentTimeMillis()
                if (now - lastBlackoutTapMs < 400L) {
                    setBlackoutMode(false)
                }
                lastBlackoutTapMs = now
            }
            window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        } else {
            overlay.visibility = View.GONE
            window.attributes = window.attributes.apply { screenBrightness = -1f }
        }
    }

    private fun showDahuaDialog() {
        val svc = camService ?: return
        val cfg = svc.getDahuaConfig()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etIp = EditText(this).apply {
            hint = "IP Camera Dahua (vd: 192.168.1.100)"
            setText(cfg.ip)
        }
        val etPort = EditText(this).apply {
            hint = "Port HTTP (mặc định 80)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cfg.port.toString())
        }
        val etUser = EditText(this).apply {
            hint = "Tài khoản (mặc định admin)"
            setText(cfg.username)
        }
        val etPass = EditText(this).apply {
            hint = "Mật khẩu Camera"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(cfg.password)
        }
        val etRemoteHost = EditText(this).apply {
            hint = "DDNS / IP Public Online (vd: nhaban.duckdns.org)"
            setText(cfg.remoteHost)
        }
        val etRemoteRtspPort = EditText(this).apply {
            hint = "Port RTSP Online (mặc định 554)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cfg.remoteRtspPort.toString())
        }
        val etRemotePtzPort = EditText(this).apply {
            hint = "Port PTZ Online (mặc định 37777)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cfg.remotePtzPort.toString())
        }
        val tvScanStatus = TextView(this).apply {
            text = ""
            textSize = 12f
        }
        val btnAutoFind = Button(this).apply {
            text = "Tự tìm IP Cam (Quét mạng)"
            setOnClickListener {
                tvScanStatus.text = "Đang quét tìm Camera Dahua (cổng 554/37777)..."
                isEnabled = false
                Thread {
                    val found = DahuaNetworkScanner.findDahuaCameraIps()
                    runOnUiThread {
                        isEnabled = true
                        if (found.isNotEmpty()) {
                            etIp.setText(found.first())
                            tvScanStatus.text = "Tìm thấy Camera: ${found.joinToString(", ")}"
                        } else {
                            tvScanStatus.text = "Không tìm thấy camera nào (kiểm tra cùng Wi-Fi/Hotspot)."
                        }
                    }
                }.start()
            }
        }
        container.addView(etIp)
        container.addView(btnAutoFind)
        container.addView(tvScanStatus)
        container.addView(etPort)
        container.addView(etUser)
        container.addView(etPass)
        container.addView(etRemoteHost)
        container.addView(etRemoteRtspPort)
        container.addView(etRemotePtzPort)

        val scroll = ScrollView(this).apply { addView(container) }
        AlertDialog.Builder(this)
            .setTitle("Cấu hình Camera Dahua IP")
            .setView(scroll)
            .setPositiveButton("Dùng Dahua") { _, _ ->
                val port = etPort.text.toString().toIntOrNull() ?: 80
                val rRtsp = etRemoteRtspPort.text.toString().toIntOrNull() ?: 554
                val rPtz = etRemotePtzPort.text.toString().toIntOrNull() ?: 37777
                svc.saveDahuaFullConfig(
                    ip = etIp.text.toString(),
                    port = port,
                    user = etUser.text.toString(),
                    pass = etPass.text.toString(),
                    remoteHost = etRemoteHost.text.toString(),
                    remoteRtspPort = rRtsp,
                    remotePtzPort = rPtz
                )
                svc.setCameraSource(CameraSource.DAHUA)
            }
            .setNeutralButton("Dùng Cam Máy") { _, _ ->
                svc.setCameraSource(CameraSource.PHONE)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun switchToViewerMode() {
        stopGrabLoop()
        if (serviceBound) {
            try {
                unbindService(connection)
            } catch (_: Throwable) {
            }
            serviceBound = false
        }
        camService = null
        stopService(Intent(this, AiCamService::class.java))
        AppRoleManager(this).setRole(AppRole.USER)
        startActivity(Intent(this, ViewerActivity::class.java))
        finish()
    }

    private fun showUpdateDialog() {
        UpdateDialogHelper.showUpdateDialog(this, appUpdater)
    }

    private fun showLogDialog(title: String, content: String) {
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = content.ifBlank { "(Chưa có log)" }
            textSize = 11f
            setPadding(32, 24, 32, 24)
            setTextIsSelectable(true)
        }
        scroll.addView(tv)

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Copy Log") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("yolo_log", content))
                Toast.makeText(this, "Đã copy log!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        frameGrabber.shutdown()
        appUpdater.shutdown()
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
    }
}
