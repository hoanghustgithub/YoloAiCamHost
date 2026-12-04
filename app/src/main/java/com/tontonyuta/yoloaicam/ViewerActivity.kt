package com.tontonyuta.yoloaicam

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    private lateinit var btnPower: Button
    private lateinit var btnQuality: Button
    private lateinit var btnFlipV: Button
    private lateinit var btnFlipH: Button
    private lateinit var btnUpdate: Button
    private lateinit var btnRoi: Button
    private lateinit var btnAlerts: Button

    @Volatile
    private var activeBaseUrl: String? = null

    @Volatile
    private var activeModeLabel: String = ""

    @Volatile
    private var currentBitmap: Bitmap? = null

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

    private val qrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val raw = res.data?.getStringExtra(QrScannerActivity.EXTRA_QR_RESULT) ?: return@registerForActivityResult
            val parsed = HostConnectionConfig.fromInput(raw)
            if (parsed != null) {
                roleManager.saveHostConnection(parsed)
                Toast.makeText(this, "Đã lưu cấu hình Host từ QR!", Toast.LENGTH_SHORT).show()
                restartConnection()
            } else {
                Toast.makeText(this, "Mã QR không hợp lệ", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        btnPower = findViewById(R.id.btnVPower)
        btnQuality = findViewById(R.id.btnVQuality)
        btnFlipV = findViewById(R.id.btnVFlipV)
        btnFlipH = findViewById(R.id.btnVFlipH)
        btnUpdate = findViewById(R.id.btnVUpdate)
        btnRoi = findViewById(R.id.btnVRoi)
        btnAlerts = findViewById(R.id.btnVAlerts)

        findViewById<Button>(R.id.btnViewerConnect).setOnClickListener { showConnectDialog() }
        findViewById<Button>(R.id.btnViewerRole).setOnClickListener {
            stopLoops()
            roleManager.setRole(AppRole.HOST)
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }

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

        btnPower.setOnClickListener { sendCmd("/api/toggle-power") }
        btnQuality.setOnClickListener { sendCmd("/api/toggle-quality") }
        btnFlipV.setOnClickListener { sendCmd("/api/toggle-flip-v") }
        btnFlipH.setOnClickListener { sendCmd("/api/toggle-flip-h") }
        btnUpdate.setOnClickListener { UpdateDialogHelper.showUpdateDialog(this, appUpdater) }
        btnRoi.setOnClickListener { sendCmd("/api/toggle-roi") }
        btnAlerts.setOnClickListener { showAlertsDialog() }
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
                        connText.text = "Đang tự tìm máy Host (LAN / Online)..."
                        statusText.text = if (curCfg.isConfigured()) {
                            "Đang thử kết nối lại tới Host..."
                        } else {
                            "Đặt cùng Wi-Fi với Host hoặc bấm 'Kết nối' quét QR"
                        }
                    }
                    sleepQuietly(2500L)
                    continue
                }

                activeBaseUrl = resolved.first
                activeModeLabel = resolved.second
                runOnUiThread {
                    connText.text = "Đã kết nối ($activeModeLabel): ${resolved.first}"
                }

                apiClient.streamMjpeg(
                    baseUrl = resolved.first,
                    pin = curCfg.pin,
                    running = running,
                    onFrame = { bmp ->
                        runOnUiThread {
                            val old = currentBitmap
                            currentBitmap = bmp
                            imageView.setImageBitmap(bmp)
                            if (old != null && !old.isRecycled) {
                                old.recycle()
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
        runOnUiThread { updateTalkButtonUi(false) }
        activeBaseUrl = null
    }

    private fun applyStatusUi(st: HostStatus) {
        connText.text = "[$activeModeLabel] AI: ${st.fps} FPS | Pin Host: ${st.battery}"
        statusText.text = "${st.state} | Phát hiện: ${st.objects} | Cảnh báo: ${st.alertCount}"
        btnPower.text = st.scanModeLabel
        btnQuality.text = st.qualityLabel
        btnFlipV.text = if (st.flipV) "Lật Dọc ✓" else "Lật Dọc"
        btnFlipH.text = if (st.flipH) "Lật Ngang ✓" else "Lật Ngang"
        btnRoi.text = if (st.roiZoom) "ROI 60%" else "Toàn cảnh"
        btnAlerts.text = "Cảnh báo (${st.alertCount})"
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
        val btnScan = Button(this).apply {
            text = "📷 Quét mã QR từ máy Host"
        }
        val etLan = EditText(this).apply {
            hint = "Link LAN (vd: http://192.168.1.5:8080)"
            setText(cur.lanUrl)
        }
        val etRemote = EditText(this).apply {
            hint = "Link Online (vd: https://xxxx.pinggy-free.link)"
            setText(cur.remoteUrl)
        }
        val etPin = EditText(this).apply {
            hint = "Access PIN (nếu Host có bật)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(cur.pin)
        }
        box.addView(btnScan)
        box.addView(etLan)
        box.addView(etRemote)
        box.addView(etPin)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Kết nối tới máy Host")
            .setView(box)
            .setPositiveButton("Lưu & Kết nối") { _, _ ->
                val cfg = HostConnectionConfig(
                    lanUrl = etLan.text.toString().trim().trimEnd('/'),
                    remoteUrl = etRemote.text.toString().trim().trimEnd('/'),
                    pin = etPin.text.toString().trim()
                )
                roleManager.saveHostConnection(cfg)
                restartConnection()
            }
            .setNegativeButton("Đóng", null)
            .create()

        btnScan.setOnClickListener {
            dialog.dismiss()
            qrLauncher.launch(Intent(this, QrScannerActivity::class.java))
        }
        dialog.show()
    }

    private fun showAlertsDialog() {
        val base = activeBaseUrl ?: return
        val alerts = latestStatus?.alerts ?: emptyList()
        if (alerts.isEmpty()) {
            Toast.makeText(this, "Chưa có ảnh cảnh báo nào", Toast.LENGTH_SHORT).show()
            return
        }
        val pin = roleManager.getHostConnection().pin
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        val scroll = ScrollView(this).apply { addView(listLayout) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Ảnh cảnh báo gần nhất (${alerts.size})")
            .setView(scroll)
            .setNegativeButton("Đóng", null)
            .create()
        dlg.show()

        cmdExecutor.execute {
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

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
