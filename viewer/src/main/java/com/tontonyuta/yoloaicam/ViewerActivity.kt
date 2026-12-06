package com.tontonyuta.yoloaicam

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * User/Viewer mode UI: connects to a Host device via LAN or Online tunnel,
 * renders live MJPEG frames, and sends PTZ / AI control commands remotely.
 */
class ViewerActivity : AppCompatActivity() {

    private lateinit var roleManager: AppRoleManager
    private lateinit var directoryClient: CloudDirectoryClient
    private lateinit var appUpdater: AppUpdater
    private val apiClient = HostApiClient()
    private val talkSender = TalkAudioSender()
    private val cmdExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)

    private lateinit var imageView: ImageView
    private lateinit var connText: TextView
    private lateinit var statusText: TextView
    private lateinit var topBanner: View
    private lateinit var controlPanel: View

    private lateinit var btnVTalk: com.google.android.material.button.MaterialButton
    private lateinit var btnQuality: Button
    private lateinit var btnRotate: Button
    private lateinit var btnAlerts: Button

    @Volatile
    private var activeBaseUrl: String? = null

    @Volatile
    private var activeModeLabel: String = ""

    @Volatile
    private var currentBitmap: Bitmap? = null

    private val pendingBitmap = AtomicReference<Bitmap?>(null)
    private val uiRenderScheduled = AtomicBoolean(false)

    @Volatile
    private var latestStatus: HostStatus? = null

    private var hudVisible = true

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            toggleTalk()
        } else {
            Toast.makeText(this, "Cần quyền Micro để nói", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && ViewerNotificationHelper.isAlertsEnabled(this)) {
            startAlertService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_viewer)
        roleManager = AppRoleManager(this)
        directoryClient = CloudDirectoryClient(this)
        appUpdater = AppUpdater(this)
        UpdateDialogHelper.checkSilentlyOnStartup(this, appUpdater)

        imageView = findViewById(R.id.viewerImageView)
        connText = findViewById(R.id.viewerConnText)
        statusText = findViewById(R.id.viewerStatusText)
        topBanner = findViewById(R.id.topViewerBanner)
        controlPanel = findViewById(R.id.viewerControlPanel)

        btnVTalk = findViewById(R.id.btnVTalk)
        btnQuality = findViewById(R.id.btnVQuality)
        btnRotate = findViewById(R.id.btnVRotate)
        btnAlerts = findViewById(R.id.btnVAlerts)

        findViewById<Button>(R.id.btnViewerMenu).setOnClickListener { showOptionsMenu() }

        imageView.setOnTouchListener(
            SwipePtzTouchListener(
                onPtz = { dir -> sendCmd("/api/ptz?dir=${dir.name}") },
                onTap = {
                    hudVisible = !hudVisible
                    val vis = if (hudVisible) View.VISIBLE else View.GONE
                    topBanner.visibility = vis
                    controlPanel.visibility = vis
                }
            )
        )

        btnVTalk.setOnClickListener {
            if (talkSender.isTalking()) {
                toggleTalk()
            } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                toggleTalk()
            } else {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        btnQuality.setOnClickListener { sendCmd("/api/toggle-quality") }
        btnRotate.setOnClickListener { toggleScreenOrientation() }
        btnAlerts.setOnClickListener { showAlertsDialog() }
        applyOrientationUi(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        ensureNotificationSetup()
    }

    private fun ensureNotificationSetup() {
        ViewerNotificationHelper.ensureChannels(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (ViewerNotificationHelper.isAlertsEnabled(this)) {
            startAlertService()
        }
    }

    private fun startAlertService() {
        val intent = Intent(this, ViewerAlertService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationUi(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    private fun toggleScreenOrientation() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun applyOrientationUi(isLandscape: Boolean) {
        btnRotate.text = if (isLandscape) "⛶ Dọc" else "⛶ Ngang"
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (isLandscape) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            hudVisible = false
            topBanner.visibility = View.GONE
            controlPanel.visibility = View.GONE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            hudVisible = true
            topBanner.visibility = View.VISIBLE
            controlPanel.visibility = View.VISIBLE
        }
    }

    override fun onStart() {
        super.onStart()
        startLoops()
    }

    override fun onStop() {
        super.onStop()
        stopLoops()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopLoops()
        appUpdater.shutdown()
        directoryClient.shutdown()
        cmdExecutor.shutdownNow()
    }

    private fun restartConnection() {
        stopLoops()
        startLoops()
    }

    private fun startLoops() {
        if (!running.compareAndSet(false, true)) return

        Thread({
            while (running.get()) {
                val curCfg = roleManager.getHostConnection()
                val resolved = apiClient.resolveBestEndpoint(curCfg, directoryClient, roleManager)
                if (resolved == null) {
                    activeBaseUrl = null
                    runOnUiThread {
                        connText.text = "○ Đang tìm camera..."
                        connText.setTextColor(0xFFFBBF24.toInt())
                        statusText.text = if (curCfg.isConfigured()) {
                            "Đang kết nối lại, vui lòng đợi..."
                        } else {
                            "Đang tìm camera trong Wi-Fi nhà..."
                        }
                    }
                    sleepQuietly(2500L)
                    continue
                }

                activeBaseUrl = resolved.first
                activeModeLabel = resolved.second
                runOnUiThread {
                    val isLan = activeModeLabel.startsWith("LAN")
                    connText.text = if (isLan) "● Trực tiếp • Wi-Fi" else "● Trực tiếp • Online"
                    connText.setTextColor(if (isLan) 0xFF34D399.toInt() else 0xFF38BDF8.toInt())
                }

                apiClient.streamMjpeg(
                    baseUrl = resolved.first,
                    pin = curCfg.pin,
                    running = running,
                    onFrame = { bmp ->
                        val dropped = pendingBitmap.getAndSet(bmp)
                        if (dropped != null && !dropped.isRecycled) {
                            dropped.recycle()
                        }
                        if (uiRenderScheduled.compareAndSet(false, true)) {
                            runOnUiThread {
                                uiRenderScheduled.set(false)
                                val latest = pendingBitmap.getAndSet(null) ?: return@runOnUiThread
                                val old = currentBitmap
                                currentBitmap = latest
                                imageView.setImageBitmap(latest)
                                if (old != null && !old.isRecycled) {
                                    old.recycle()
                                }
                            }
                        }
                    },
                    onDisconnected = { reason ->
                        if (running.get()) {
                            runOnUiThread {
                                statusText.text = "Tạm ngắt ($reason), đang nối lại..."
                            }
                        }
                    }
                )
                sleepQuietly(1500L)
            }
        }, "ViewerStreamThread").start()

        Thread({
            while (running.get()) {
                val base = activeBaseUrl
                val pin = roleManager.getHostConnection().pin
                if (base != null) {
                    val st = apiClient.fetchStatus(base, pin)
                    if (st != null) {
                        latestStatus = st
                        ViewerNotificationHelper.notifyIfNewAlert(this, st)
                        if (st.remoteUrl.isNotBlank()) {
                            val cur = roleManager.getHostConnection()
                            if (cur.remoteUrl != st.remoteUrl) {
                                roleManager.saveHostConnection(cur.copy(remoteUrl = st.remoteUrl))
                            }
                        }
                        runOnUiThread { applyStatusUi(st) }
                    }
                }
                sleepQuietly(1800L)
            }
        }, "ViewerStatusThread").start()
    }

    private fun toggleTalk() {
        if (talkSender.isTalking()) {
            talkSender.stop()
            updateTalkButtonUi(false)
            return
        }
        if (activeBaseUrl == null) {
            Toast.makeText(this, "Chưa kết nối tới máy Host", Toast.LENGTH_SHORT).show()
            return
        }
        talkSender.start(
            baseUrlProvider = { activeBaseUrl },
            pinProvider = { roleManager.getHostConnection().pin },
            onError = { err ->
                runOnUiThread {
                    updateTalkButtonUi(false)
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
            }
        )
        updateTalkButtonUi(true)
    }

    private fun updateTalkButtonUi(talking: Boolean) {
        if (talking) {
            btnVTalk.text = "🎙️ Đang nói"
            btnVTalk.setBackgroundColor(0xFF991B1B.toInt())
        } else {
            btnVTalk.text = "🎙️ Nói"
            btnVTalk.setBackgroundColor(0xFF27272A.toInt())
        }
    }

    private fun stopLoops() {
        running.set(false)
        talkSender.stop()
        pendingBitmap.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
        runOnUiThread { updateTalkButtonUi(false) }
        activeBaseUrl = null
    }

    private fun applyStatusUi(st: HostStatus) {
        val isLan = activeModeLabel.startsWith("LAN")
        connText.text = if (isLan) "● Trực tiếp • Wi-Fi" else "● Trực tiếp • Online"
        connText.setTextColor(if (isLan) 0xFF34D399.toInt() else 0xFF38BDF8.toInt())
        statusText.text = if (st.objects > 0) {
            "Phát hiện ${st.objects} người • ${st.alertCount} ảnh đã lưu"
        } else {
            "An toàn • ${st.alertCount} ảnh cảnh báo"
        }
        btnQuality.text = "✨ ${st.qualityLabel}"
        btnAlerts.text = if (st.alertCount > 0) "🎬 Xem (${st.alertCount})" else "🎬 Xem lại"
    }

    private fun showOptionsMenu() {
        val st = latestStatus
        val alertsOn = ViewerNotificationHelper.isAlertsEnabled(this)
        val items = arrayOf(
            "📸 Chụp ảnh lưu vào máy",
            "🔔 Thông báo trực tiếp" + if (alertsOn) " (Đang bật)" else " (Đang tắt)",
            "🎯 Tự xoay theo người" + if (st?.autoTrack != false) " (Đang bật)" else " (Đang tắt)",
            "🏠 Đặt góc hiện tại làm góc chính (Home)",
            "🔄 Lật hình dọc" + if (st?.flipV == true) " (Đang bật)" else "",
            "↔️ Lật hình ngang" + if (st?.flipH == true) " (Đang bật)" else "",
            "🔍 Phóng to trung tâm" + if (st?.roiZoom == true) " (Đang bật)" else "",
            "🔋 Chế độ: ${st?.scanModeLabel ?: "Mặc định"}",
            "🌐 Nhập địa chỉ Camera"
        )
        AlertDialog.Builder(this)
            .setTitle("Tùy chọn Camera")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> saveSnapshotToGallery()
                    1 -> {
                        val next = !alertsOn
                        ViewerNotificationHelper.setAlertsEnabled(this, next)
                        if (next) {
                            ensureNotificationSetup()
                            Toast.makeText(this, "Đã bật thông báo trực tiếp", Toast.LENGTH_SHORT).show()
                        } else {
                            stopService(Intent(this, ViewerAlertService::class.java))
                            Toast.makeText(this, "Đã tắt thông báo trực tiếp", Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> sendCmd("/api/toggle-autotracking")
                    3 -> {
                        sendCmd("/api/set-home-preset")
                        Toast.makeText(this, "Đã lưu góc chính (Home Preset 1)", Toast.LENGTH_SHORT).show()
                    }
                    4 -> sendCmd("/api/toggle-flip-v")
                    5 -> sendCmd("/api/toggle-flip-h")
                    6 -> sendCmd("/api/toggle-roi")
                    7 -> sendCmd("/api/toggle-power")
                    8 -> showConnectDialog()
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun saveSnapshotToGallery() {
        val bmp = currentBitmap
        if (bmp == null || bmp.isRecycled) {
            Toast.makeText(this, "Chưa có khung hình để chụp", Toast.LENGTH_SHORT).show()
            return
        }
        val copy = try {
            bmp.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            Toast.makeText(this, "Không sao chép được ảnh", Toast.LENGTH_SHORT).show()
            return
        }
        cmdExecutor.execute {
            try {
                val name = "YCAM_${System.currentTimeMillis()}.jpg"
                val values = android.content.ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/YOLO_AI_Cam")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore trả về null")
                contentResolver.openOutputStream(uri)?.use { out ->
                    copy.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                }
                runOnUiThread {
                    Toast.makeText(this, "Đã lưu ảnh vào Thư viện (YOLO_AI_Cam)", Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Lỗi lưu ảnh: ${t.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (!copy.isRecycled) copy.recycle()
            }
        }
    }

    private fun sendCmd(path: String) {
        val base = activeBaseUrl
        if (base == null) {
            Toast.makeText(this, "Chưa kết nối tới máy Host", Toast.LENGTH_SHORT).show()
            return
        }
        val pin = roleManager.getHostConnection().pin
        cmdExecutor.execute {
            val ok = apiClient.sendCommand(base, pin, path)
            if (ok) {
                val st = apiClient.fetchStatus(base, pin)
                if (st != null) {
                    latestStatus = st
                    runOnUiThread { applyStatusUi(st) }
                }
            } else {
                runOnUiThread {
                    Toast.makeText(this, "Gửi lệnh thất bại", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showConnectDialog() {
        val cur = roleManager.getHostConnection()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etLan = EditText(this).apply {
            hint = "Link LAN (tự tìm nếu cùng Wi-Fi)"
            setText(cur.lanUrl)
        }
        val etRemote = EditText(this).apply {
            hint = "Link Online cố định (vd: https://cam.domain.com)"
            setText(cur.remoteUrl)
        }
        box.addView(etLan)
        box.addView(etRemote)

        AlertDialog.Builder(this)
            .setTitle("Địa chỉ Camera")
            .setView(box)
            .setPositiveButton("Lưu & Kết nối") { _, _ ->
                val cfg = cur.copy(
                    lanUrl = etLan.text.toString().trim().trimEnd('/'),
                    remoteUrl = etRemote.text.toString().trim().trimEnd('/'),
                    pin = ""
                )
                roleManager.saveHostConnection(cfg)
                restartConnection()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showAlertsDialog() {
        val base = activeBaseUrl
        if (base == null) {
            Toast.makeText(this, "Chưa kết nối tới Camera", Toast.LENGTH_SHORT).show()
            return
        }
        val alerts = latestStatus?.alerts ?: emptyList()
        val pin = roleManager.getHostConnection().pin
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        val tvLoading = TextView(this).apply {
            text = "Đang tải danh sách video & ảnh từ máy Host..."
            setPadding(0, 8, 0, 12)
        }
        listLayout.addView(tvLoading)

        val scroll = ScrollView(this).apply { addView(listLayout) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Xem lại Video & Ảnh")
            .setView(scroll)
            .setNegativeButton("Đóng", null)
            .create()
        dlg.show()

        cmdExecutor.execute {
            val videos = apiClient.fetchVideos(base, pin)
            runOnUiThread {
                listLayout.removeView(tvLoading)
                val tvVidTitle = TextView(this).apply {
                    text = if (videos.isNotEmpty()) "🎬 Video đã lưu (${videos.size})" else "🎬 Chưa có video nào (tự ghi khi có chuyển động)"
                    textSize = 14f
                    setPadding(0, 4, 0, 8)
                }
                listLayout.addView(tvVidTitle)
                for (clip in videos.take(15)) {
                    val sizeMb = String.format("%.1f MB", clip.sizeKb / 1024.0)
                    val btn = Button(this).apply {
                        text = "▶  ${clip.label}  ($sizeMb)"
                        isAllCaps = false
                        setOnClickListener {
                            dlg.dismiss()
                            playRemoteVideo(base, clip)
                        }
                    }
                    listLayout.addView(btn)
                }

                if (alerts.isNotEmpty()) {
                    val tvImgTitle = TextView(this).apply {
                        text = "📸 Ảnh cảnh báo gần nhất (${alerts.size})"
                        textSize = 14f
                        setPadding(0, 20, 0, 8)
                    }
                    listLayout.addView(tvImgTitle)
                }
            }

            for (i in alerts.indices.take(5)) {
                val bytes = apiClient.fetchAlertBytes(base, pin, i) ?: continue
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                runOnUiThread {
                    val tv = TextView(this).apply {
                        text = alerts[i]
                        setPadding(0, 12, 0, 4)
                    }
                    val iv = ImageView(this).apply {
                        adjustViewBounds = true
                        setImageBitmap(bmp)
                    }
                    listLayout.addView(tv)
                    listLayout.addView(iv)
                }
            }
        }
    }

    private fun playRemoteVideo(baseUrl: String, clip: VideoClipInfo) {
        if (clip.url.startsWith("https://drive.google.com", ignoreCase = true)) {
            downloadAndPlayDriveVideo(clip)
            return
        }
        openVideoPlayerDialog(clip.label, Uri.parse("$baseUrl/videos/${clip.name}"))
    }

    private fun downloadAndPlayDriveVideo(clip: VideoClipInfo) {
        val cacheDir = java.io.File(cacheDir, "video_cache").apply { mkdirs() }
        val localFile = java.io.File(cacheDir, clip.name)
        if (localFile.exists() && localFile.length() > 2048L) {
            openVideoPlayerDialog(clip.label, Uri.fromFile(localFile))
            return
        }

        val tvStatus = TextView(this).apply {
            text = "Đang tải video từ Google Drive..."
            setPadding(40, 28, 40, 20)
        }
        val cancelled = AtomicBoolean(false)
        val progressDlg = AlertDialog.Builder(this)
            .setTitle("▶ ${clip.label}")
            .setView(tvStatus)
            .setNegativeButton("Hủy") { _, _ -> cancelled.set(true) }
            .setOnCancelListener { cancelled.set(true) }
            .create()
        progressDlg.show()

        cmdExecutor.execute {
            val tmpFile = java.io.File(cacheDir, "${clip.name}.tmp")
            try {
                val conn = (java.net.URL(clip.url).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 10_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "YoloAiCam/1.0")
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw IllegalStateException("HTTP ${conn.responseCode}")
                    }
                    val total = conn.contentLengthLong
                    var downloaded = 0L
                    var lastPct = -1
                    conn.inputStream.use { inp ->
                        java.io.FileOutputStream(tmpFile).use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (!cancelled.get()) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                downloaded += n
                                if (total > 0) {
                                    val pct = ((downloaded * 100) / total).toInt()
                                    if (pct != lastPct && pct % 5 == 0) {
                                        lastPct = pct
                                        runOnUiThread { tvStatus.text = "Đang tải video từ Drive: $pct%" }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (cancelled.get()) {
                    tmpFile.delete()
                    return@execute
                }
                tmpFile.renameTo(localFile)
                pruneVideoCache(cacheDir)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        progressDlg.dismiss()
                        openVideoPlayerDialog(clip.label, Uri.fromFile(localFile))
                    }
                }
            } catch (t: Throwable) {
                tmpFile.delete()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        progressDlg.dismiss()
                        // Fallback to direct URI if caching failed
                        openVideoPlayerDialog(clip.label, Uri.parse(clip.url))
                    }
                }
            }
        }
    }

    private fun pruneVideoCache(dir: java.io.File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > 10) {
            files.drop(10).forEach { it.delete() }
        }
    }

    private fun openVideoPlayerDialog(title: String, uri: Uri) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        val videoView = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                680
            )
        }
        val controller = MediaController(this).apply {
            setAnchorView(videoView)
        }
        videoView.setMediaController(controller)
        videoView.setVideoURI(uri)
        videoView.setOnPreparedListener { mp ->
            mp.start()
        }
        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Không phát được video $title", Toast.LENGTH_SHORT).show()
            true
        }
        box.addView(videoView)

        AlertDialog.Builder(this)
            .setTitle("▶ $title")
            .setView(box)
            .setNegativeButton("Đóng") { _, _ ->
                try {
                    videoView.stopPlayback()
                } catch (_: Throwable) {
                }
            }
            .setOnDismissListener {
                try {
                    videoView.stopPlayback()
                } catch (_: Throwable) {
                }
            }
            .show()
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
