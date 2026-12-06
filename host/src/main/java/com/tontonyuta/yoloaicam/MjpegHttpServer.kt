package com.tontonyuta.yoloaicam

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class AlertEntry(
    val timestamp: String,
    val jpegBytes: ByteArray
)

interface RemoteControlListener {
    fun onToggleFilter(): Boolean
    fun onToggleAiMode(): AiMode
    fun onCyclePowerMode(): ScanMode
    fun onToggleBackground(): Boolean
    fun onSwitchCamera()
    fun getStateSummary(): Triple<Boolean, String, String>
    fun getAiModeLabel(): String
    fun isBackgroundEnabled(): Boolean
    fun getBatterySummary(): String
    fun getSourceLabel(): String
    fun onToggleSource()
    fun onToggleFlipVertical(): Boolean
    fun onToggleFlipHorizontal(): Boolean
    fun getFlipState(): Pair<Boolean, Boolean>
    fun onMovePtz(direction: PtzDirection, callback: ((Boolean, String) -> Unit)? = null)
    fun onCycleDahuaQuality(): DahuaQuality
    fun getDahuaQualityLabel(): String
    fun onSaveDahuaConfig(ip: String, port: Int, user: String, pass: String)
    fun getTelegramStatus(): Pair<Boolean, Boolean>
    fun onSaveTelegramConfig(enabled: Boolean, botToken: String, chatId: String)
    fun onTestTelegram(callback: ((Boolean, String) -> Unit)? = null)
    fun onTalkAudioChunk(pcmBytes: ByteArray) {}
    fun onToggleRoiZoom(): Boolean = false
    fun isRoiZoomEnabled(): Boolean = false
    fun getRemoteUrl(): String = ""
    fun listRecordedClips(): List<RecordedClip> = emptyList()
    fun getRecordedClipFile(name: String): java.io.File? = null
    fun onToggleAutoTracking(): Boolean = true
    fun isAutoTrackingEnabled(): Boolean = true
    fun onSetHomePreset(): Boolean = false
}

class MjpegHttpServer(
    private val port: Int = 8080,
    private val remoteListener: RemoteControlListener? = null,
    private val authManager: WebAuthManager? = null
) {
    private val running = AtomicBoolean(false)
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private val latestRemoteFrame = AtomicReference<ByteArray?>(null)
    private val alertHistory = ArrayList<AlertEntry>()
    private val currentObjects = AtomicInteger(0)
    private val alertCount = AtomicInteger(0)
    private val lastAlertTime = AtomicReference("Chưa có")
    private val currentFps = AtomicReference("0.0")
    private val motionState = AtomicReference("Đang quét")
    private val activeStreamClients = AtomicInteger(0)
    private val activeRemoteStreamClients = AtomicInteger(0)
    private val frameSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val remoteFrameSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val frameLock = Object()
    private val remoteFrameLock = Object()

    @Volatile
    private var adaptiveRemoteQuality = 82

    private var serverSocket: ServerSocket? = null
    private val clientPool = Executors.newCachedThreadPool()

    fun hasActiveStreamClients(): Boolean = activeStreamClients.get() > 0

    fun hasActiveLanStreamClients(): Boolean = (activeStreamClients.get() - activeRemoteStreamClients.get()) > 0

    fun hasActiveRemoteStreamClients(): Boolean = activeRemoteStreamClients.get() > 0

    fun getEffectiveRemoteQuality(): Int = adaptiveRemoteQuality

    fun getLatestFrame(): ByteArray? = latestFrame.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread {
            try {
                serverSocket = ServerSocket(port)
                while (running.get()) {
                    val socket = serverSocket?.accept() ?: break
                    clientPool.execute { handleClient(socket) }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        clientPool.shutdownNow()
    }

    fun updateStatusOnly(objectCount: Int, fps: Double, stateLabel: String) {
        currentObjects.set(objectCount)
        currentFps.set(String.format(Locale.US, "%.1f", fps))
        motionState.set(stateLabel)
    }

    fun updateFrame(
        jpegBytes: ByteArray,
        objectCount: Int,
        fps: Double,
        stateLabel: String,
        triggerAlert: Boolean,
        remoteJpegBytes: ByteArray? = null
    ) {
        latestFrame.set(jpegBytes)
        frameSeq.incrementAndGet()
        synchronized(frameLock) {
            frameLock.notifyAll()
        }
        latestRemoteFrame.set(remoteJpegBytes ?: jpegBytes)
        remoteFrameSeq.incrementAndGet()
        synchronized(remoteFrameLock) {
            remoteFrameLock.notifyAll()
        }
        updateStatusOnly(objectCount, fps, stateLabel)
        if (triggerAlert) {
            val timeStr = SimpleDateFormat("HH:mm:ss dd/MM", Locale.getDefault()).format(Date())
            lastAlertTime.set(timeStr)
            alertCount.incrementAndGet()
            synchronized(alertHistory) {
                alertHistory.add(0, AlertEntry(timeStr, jpegBytes))
                if (alertHistory.size > 10) {
                    alertHistory.removeAt(alertHistory.size - 1)
                }
            }
        }
    }

    private fun readHttpLine(input: java.io.BufferedInputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                sb.append(b.toChar())
            }
            b = input.read()
        }
        return sb.toString()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 10_000
                s.tcpNoDelay = true
                val rawIn = java.io.BufferedInputStream(s.getInputStream(), 16 * 1024)
            val requestLine = readHttpLine(rawIn) ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val path = parts.getOrNull(1) ?: "/"

            var contentLength = 0
            var isChunked = false
            var isRemoteProxy = false
            var cookieHeader: String? = null
            var authHeader: String? = null
            var rangeHeader: String? = null
            while (true) {
                val line = readHttpLine(rawIn) ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase(Locale.US)
                when {
                    lower.startsWith("content-length:") -> {
                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                    lower.startsWith("transfer-encoding:") && lower.contains("chunked") -> {
                        isChunked = true
                    }
                    lower.startsWith("x-forwarded-for:") || lower.startsWith("via:") ||
                        (lower.startsWith("host:") && (lower.contains("pinggy") || lower.contains("lhr.life"))) -> {
                        isRemoteProxy = true
                    }
                    lower.startsWith("cookie:") -> {
                        cookieHeader = line.substringAfter(":").trim()
                    }
                    lower.startsWith("authorization:") -> {
                        authHeader = line.substringAfter(":").trim()
                    }
                    lower.startsWith("range:") -> {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }
            }
            val bodyBytes = if (!path.startsWith("/api/talk-stream") && method == "POST" && contentLength > 0 && contentLength <= 65536) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = rawIn.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == contentLength) buf else buf.copyOf(read)
            } else {
                ByteArray(0)
            }
            val body = if (path.startsWith("/api/talk")) "" else String(bodyBytes, Charsets.UTF_8)

            val out = s.getOutputStream()

            if (path.startsWith("/login")) {
                serveLoginPage(out, hasError = path.contains("err=1"))
                return
            }
            if (method == "POST" && path.startsWith("/api/login")) {
                val params = parseFormUrlEncoded(body)
                val pin = params["pin"] ?: ""
                if (authManager == null || authManager.verifyPin(pin)) {
                    val token = authManager?.createSession() ?: ""
                    val resp = "HTTP/1.1 302 Found\r\nLocation: /\r\nSet-Cookie: ycam_session=$token; Path=/; HttpOnly; SameSite=Lax\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.flush()
                } else {
                    val resp = "HTTP/1.1 302 Found\r\nLocation: /login?err=1\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                return
            }
            if (method == "POST" && path.startsWith("/api/logout")) {
                authManager?.revokeSession(authManager.extractSessionCookie(cookieHeader))
                val resp = "HTTP/1.1 302 Found\r\nLocation: /login\r\nSet-Cookie: ycam_session=; Path=/; Max-Age=0\r\nConnection: close\r\n\r\n"
                out.write(resp.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            if (authManager != null && !authManager.isAuthorized(cookieHeader, authHeader)) {
                if (path == "/" || path.startsWith("/index")) {
                    val resp = "HTTP/1.1 302 Found\r\nLocation: /login\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.flush()
                } else {
                    val resp = "HTTP/1.1 401 Unauthorized\r\nContent-Type: text/plain\r\nContent-Length: 12\r\nConnection: close\r\n\r\nUnauthorized"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                return
            }

            if (method == "POST" && path.startsWith("/api/set-pin")) {
                val params = parseFormUrlEncoded(body)
                val newPin = params["pin"]?.trim() ?: ""
                authManager?.setPin(if (newPin.isEmpty()) null else newPin)
                serveStatus(out)
                return
            }

            if (method == "POST" && path.startsWith("/api/talk-stream")) {
                serveTalkStream(rawIn, out, isChunked)
                return
            }

            if (method == "POST" && path.startsWith("/api/talk")) {
                if (bodyBytes.isNotEmpty()) {
                    remoteListener?.onTalkAudioChunk(bodyBytes)
                }
                val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nOK"
                out.write(resp.toByteArray(Charsets.UTF_8))
                out.flush()
                handleKeepAliveTalk(rawIn, out)
                return
            }

            when {
                path.startsWith("/stream") -> {
                    try { s.sendBufferSize = 262144 } catch (_: Throwable) {}
                    serveStream(out, isRemoteProxy)
                }
                path.startsWith("/latest.jpg") -> serveJpeg(out, latestFrame.get())
                path.startsWith("/alert.jpg") -> {
                    val newest = synchronized(alertHistory) { alertHistory.firstOrNull()?.jpegBytes }
                    serveJpeg(out, newest)
                }
                path.startsWith("/alerts/") -> {
                    val idx = path.removePrefix("/alerts/").substringBefore(".").toIntOrNull()
                    val bytes = synchronized(alertHistory) {
                        if (idx != null && idx in alertHistory.indices) alertHistory[idx].jpegBytes else null
                    }
                    serveJpeg(out, bytes)
                }
                path.startsWith("/status") -> serveStatus(out)
                path.startsWith("/logs") -> serveLogs(out)
                path.startsWith("/api/videos") -> serveVideosJson(out)
                path.startsWith("/videos/") -> {
                    val fileName = path.removePrefix("/videos/").substringBefore("?")
                    serveVideoFile(out, fileName, rangeHeader)
                }
                method == "POST" && path.startsWith("/api/toggle-filter") -> {
                    remoteListener?.onToggleFilter()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-roi") -> {
                    remoteListener?.onToggleRoiZoom()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-autotracking") -> {
                    remoteListener?.onToggleAutoTracking()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/set-home-preset") -> {
                    remoteListener?.onSetHomePreset()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-ai-mode") -> {
                    remoteListener?.onToggleAiMode()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-power") -> {
                    remoteListener?.onCyclePowerMode()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-background") -> {
                    remoteListener?.onToggleBackground()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/switch-cam") -> {
                    remoteListener?.onSwitchCamera()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-source") -> {
                    remoteListener?.onToggleSource()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-flip-v") -> {
                    remoteListener?.onToggleFlipVertical()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-flip-h") -> {
                    remoteListener?.onToggleFlipHorizontal()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/ptz") -> {
                    val dirStr = path.substringAfter("dir=", "").uppercase(Locale.US)
                    val dir = PtzDirection.entries.firstOrNull { it.name == dirStr }
                    if (dir != null) {
                        remoteListener?.onMovePtz(dir)
                    }
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/toggle-quality") -> {
                    remoteListener?.onCycleDahuaQuality()
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/dahua-config") -> {
                    val params = parseFormUrlEncoded(body)
                    val ip = params["ip"] ?: ""
                    val port = params["port"]?.toIntOrNull() ?: 80
                    val user = params["user"] ?: "admin"
                    val pass = params["pass"] ?: ""
                    remoteListener?.onSaveDahuaConfig(ip, port, user, pass)
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/telegram-config") -> {
                    val params = parseFormUrlEncoded(body)
                    val enabled = params["enabled"] == "true"
                    val token = params["token"] ?: ""
                    val chatId = params["chatId"] ?: ""
                    remoteListener?.onSaveTelegramConfig(enabled, token, chatId)
                    serveStatus(out)
                }
                method == "POST" && path.startsWith("/api/telegram-test") -> {
                    remoteListener?.onTestTelegram()
                    serveStatus(out)
                }
                else -> serveDashboard(out)
            }
        }
        } catch (_: Exception) {
        }
    }

    private fun parseFormUrlEncoded(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        return body.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val k = java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                k to v
            }
        }.toMap()
    }

    private fun serveDashboard(out: OutputStream) {
        val html = """
            <!DOCTYPE html>
            <html lang="vi">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>YOLO AI Cam Host</title>
              <style>
                :root { --bg: #09090b; --card: #18181b; --border: #27272a; --text: #f4f4f5; --muted: #a1a1aa; --emerald: #10b981; --indigo: #6366f1; --sky: #0284c7; }
                * { box-sizing: border-box; }
                body { font-family: 'Inter', system-ui, -apple-system, sans-serif; background: var(--bg); color: var(--text); margin: 0; }
                header { position: sticky; top: 0; z-index: 40; backdrop-filter: blur(12px); background: rgba(9,9,11,0.82); border-bottom: 1px solid var(--border); padding: 12px 16px; }
                .header-inner { max-width: 1080px; margin: 0 auto; display: flex; flex-wrap: wrap; gap: 10px; align-items: center; justify-content: space-between; }
                .brand { font-size: 16px; font-weight: 700; display: flex; align-items: center; gap: 8px; }
                .dot { width: 10px; height: 10px; border-radius: 50%; background: var(--emerald); box-shadow: 0 0 10px var(--emerald); }
                .pills { display: flex; flex-wrap: wrap; gap: 6px; font-size: 12px; }
                .pill { background: var(--card); border: 1px solid var(--border); padding: 4px 10px; border-radius: 999px; color: var(--muted); white-space: nowrap; }
                .pill b { color: var(--text); }
                .wrap { max-width: 1080px; margin: 0 auto; padding: 16px; }
                .controls { display: flex; gap: 8px; overflow-x: auto; padding-bottom: 8px; margin-bottom: 14px; scrollbar-width: none; }
                .controls::-webkit-scrollbar { display: none; }
                button { background: #27272a; color: var(--text); border: 1px solid #3f3f46; padding: 9px 14px; border-radius: 10px; cursor: pointer; font-weight: 600; font-size: 13px; white-space: nowrap; transition: transform .1s, background .15s; }
                button:hover { background: #3f3f46; }
                button:active { transform: scale(0.97); }
                button.primary { background: #312e81; border-color: var(--indigo); color: #c7d2fe; }
                button.emerald { background: #064e3b; border-color: var(--emerald); color: #6ee7b7; }
                .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 16px; }
                .card { background: var(--card); border: 1px solid var(--border); border-radius: 16px; padding: 16px; }
                .card h3 { margin: 0 0 12px 0; font-size: 14px; color: var(--muted); font-weight: 600; text-transform: uppercase; letter-spacing: 0.04em; }
                .stream-box { width: 100%; aspect-ratio: 16/9; border-radius: 12px; background: #020617; overflow: hidden; border: 1px solid var(--border); }
                .stream-box img { width: 100%; height: 100%; object-fit: contain; display: block; }
                .thumbs { display: grid; grid-template-columns: repeat(auto-fill, minmax(120px, 1fr)); gap: 10px; }
                .thumb-card { background: #09090b; border: 1px solid var(--border); border-radius: 10px; overflow: hidden; }
                .thumb-card img { width: 100%; aspect-ratio: 4/3; object-fit: cover; display: block; }
                .thumb-label { font-size: 11px; color: var(--muted); padding: 6px; text-align: center; }
                .tg-row { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
                input[type="text"], input:not([type]) { background: #09090b; color: var(--text); border: 1px solid var(--border); padding: 9px 12px; border-radius: 8px; font-size: 13px; }
              </style>
            </head>
            <body>
              <header>
                <div class="header-inner">
                  <div class="brand"><span class="dot"></span>YOLO AI Cam Host</div>
                  <div class="pills">
                    <span class="pill" id="pState">Trạng thái: <b>Đang kết nối</b></span>
                    <span class="pill" id="pFps">AI: <b>0 FPS</b></span>
                    <span class="pill" id="pBatt">Pin: <b>--</b></span>
                    <span class="pill" id="pAlert">Cảnh báo: <b>0</b></span>
                  </div>
                </div>
              </header>
              <div class="wrap">
                <div class="controls">
                  <button onclick="sendCmd('/api/toggle-power')" id="btnPower">Mát (2 FPS)</button>
                  <button class="emerald" onclick="sendCmd('/api/toggle-background')" id="btnBg">Chạy ngầm: BẬT</button>
                  <button onclick="sendCmd('/api/toggle-quality')" id="btnQuality">Chất lượng: 360p</button>
                  <button onclick="sendCmd('/api/toggle-roi')" id="btnRoi">Toàn cảnh</button>
                  <button onclick="sendCmd('/api/toggle-flip-v')" id="btnFlipV">Lật Dọc: TẮT</button>
                  <button onclick="sendCmd('/api/toggle-flip-h')" id="btnFlipH">Lật Ngang: TẮT</button>
                  <button onclick="sendCmd('/api/ptz?dir=LEFT')">◀ Trái</button>
                  <button onclick="sendCmd('/api/ptz?dir=UP')">▲ Lên</button>
                  <button onclick="sendCmd('/api/ptz?dir=DOWN')">▼ Xuống</button>
                  <button onclick="sendCmd('/api/ptz?dir=RIGHT')">▶ Phải</button>
                  <button onclick="window.open('/logs', '_blank')">Xem Log</button>
                </div>
                <div class="grid">
                  <div class="card">
                    <h3>Live Camera AI</h3>
                    <div class="stream-box"><img src="/stream" alt="Live AI Stream" /></div>
                  </div>
                  <div class="card">
                    <h3>Lịch sử cảnh báo (10 ảnh gần nhất)</h3>
                    <div class="thumbs" id="history"></div>
                  </div>
                </div>
                <div class="card" style="margin-top:16px;">
                  <h3>Bảo mật truy cập từ xa (Access PIN)</h3>
                  <div style="font-size:13px;color:#a1a1aa;margin-bottom:10px;" id="pinStatus">Trạng thái PIN: Chưa đặt (Mở tự do trong LAN)</div>
                  <div class="tg-row">
                    <input id="webPin" type="password" placeholder="Nhập PIN mới (để trống để tắt)" style="width:220px;" />
                    <button class="primary" onclick="savePin()">Lưu PIN</button>
                    <button onclick="logout()">Đăng xuất</button>
                  </div>
                </div>
              </div>
              <script>
                async function sendCmd(url) {
                  await fetch(url, { method: 'POST' });
                  refreshStatus();
                }
                async function saveTg() {
                  const params = new URLSearchParams({
                    enabled: document.getElementById('tgEnabled').checked ? 'true' : 'false',
                    token: document.getElementById('tgToken').value,
                    chatId: document.getElementById('tgChatId').value
                  });
                  await fetch('/api/telegram-config', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
                    body: params.toString()
                  });
                  refreshStatus();
                }
                async function savePin() {
                  const params = new URLSearchParams({ pin: document.getElementById('webPin').value });
                  await fetch('/api/set-pin', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
                    body: params.toString()
                  });
                  location.reload();
                }
                async function logout() {
                  await fetch('/api/logout', { method: 'POST' });
                  location.href = '/login';
                }
                async function refreshStatus() {
                  try {
                    const r = await fetch('/status');
                    const d = await r.json();
                    document.getElementById('pState').innerHTML = 'Trạng thái: <b>' + d.state + ' (' + d.objects + ')</b>';
                    document.getElementById('pFps').innerHTML = 'AI: <b>' + d.fps + ' FPS</b>';
                    document.getElementById('pBatt').innerHTML = 'Pin: <b>' + d.battery + '</b>';
                    document.getElementById('pAlert').innerHTML = 'Cảnh báo: <b>' + d.alertCount + '</b>';
                    document.getElementById('btnPower').textContent = d.scanModeLabel;
                    document.getElementById('btnBg').textContent = d.backgroundEnabled ? 'Chạy ngầm: BẬT' : 'Chạy ngầm: TẮT';
                    document.getElementById('btnQuality').textContent = 'Chất lượng: ' + d.qualityLabel;
                    document.getElementById('btnRoi').textContent = d.roiZoom ? 'ROI 60%' : 'Toàn cảnh';
                    document.getElementById('btnFlipV').textContent = d.flipV ? 'Lật Dọc: BẬT' : 'Lật Dọc: TẮT';
                    document.getElementById('btnFlipH').textContent = d.flipH ? 'Lật Ngang: BẬT' : 'Lật Ngang: TẮT';
                    document.getElementById('pinStatus').textContent =
                      'Trạng thái PIN: ' + (d.pinEnabled ? 'Đang BẬT (Yêu cầu đăng nhập)' : 'Đang TẮT (Mở tự do)');
                    const hist = document.getElementById('history');
                    hist.innerHTML = d.alerts.map((t, i) =>
                      '<div class="thumb-card"><img src="/alerts/' + i + '.jpg?t=' + d.alertCount + '" /><div class="thumb-label">' + t + '</div></div>'
                    ).join('');
                  } catch (e) {}
                }
                setInterval(refreshStatus, 1800);
                refreshStatus();
              </script>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(html)
        out.flush()
    }

    private fun handleKeepAliveTalk(rawIn: java.io.BufferedInputStream, out: OutputStream) {
        while (running.get()) {
            val reqLine = readHttpLine(rawIn) ?: break
            val parts = reqLine.split(" ")
            val m = parts.getOrNull(0) ?: break
            val p = parts.getOrNull(1) ?: break
            var len = 0
            while (true) {
                val h = readHttpLine(rawIn) ?: return
                if (h.isEmpty()) break
                val low = h.lowercase(Locale.US)
                if (low.startsWith("content-length:")) {
                    len = h.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            if (m != "POST" || !p.startsWith("/api/talk") || len <= 0 || len > 65536) break
            val buf = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = rawIn.read(buf, read, len - read)
                if (n <= 0) break
                read += n
            }
            if (read > 0) {
                remoteListener?.onTalkAudioChunk(if (read == len) buf else buf.copyOf(read))
            }
            val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nOK"
            out.write(resp.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun serveTalkStream(rawIn: java.io.BufferedInputStream, out: OutputStream, isChunked: Boolean) {
        if (isChunked) {
            while (running.get()) {
                val sizeLine = readHttpLine(rawIn) ?: break
                val chunkSize = sizeLine.substringBefore(";").trim().toIntOrNull(16) ?: break
                if (chunkSize == 0) {
                    readHttpLine(rawIn)
                    break
                }
                if (chunkSize < 0 || chunkSize > 131072) break
                val buf = ByteArray(chunkSize)
                var read = 0
                while (read < chunkSize) {
                    val n = rawIn.read(buf, read, chunkSize - read)
                    if (n <= 0) break
                    read += n
                }
                if (read > 0) {
                    remoteListener?.onTalkAudioChunk(if (read == chunkSize) buf else buf.copyOf(read))
                }
                readHttpLine(rawIn) // trailing CRLF after chunk
            }
        } else {
            val buf = ByteArray(2048)
            while (running.get()) {
                val n = rawIn.read(buf)
                if (n <= 0) break
                remoteListener?.onTalkAudioChunk(buf.copyOf(n))
            }
        }
        val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
        out.write(resp.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun serveLoginPage(out: OutputStream, hasError: Boolean) {
        val errHtml = if (hasError) "<div style=\"color:#f87171;font-size:13px;margin-bottom:10px;\">Sai mã PIN, vui lòng thử lại.</div>" else ""
        val html = """
            <!DOCTYPE html>
            <html lang="vi">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>Đăng nhập - YOLO AI Cam</title>
              <style>
                body { font-family: system-ui, sans-serif; background: #09090b; color: #f4f4f5; display:flex; align-items:center; justify-content:center; min-height:100vh; margin:0; }
                .box { background:#18181b; border:1px solid #27272a; border-radius:16px; padding:24px; width:320px; }
                h2 { margin:0 0 12px 0; font-size:18px; }
                input { width:100%; box-sizing:border-box; padding:10px 12px; border-radius:8px; border:1px solid #3f3f46; background:#09090b; color:#f4f4f5; margin-bottom:12px; font-size:14px; }
                button { width:100%; padding:10px; border-radius:8px; border:none; background:#6366f1; color:#fff; font-weight:600; cursor:pointer; font-size:14px; }
              </style>
            </head>
            <body>
              <form class="box" method="POST" action="/api/login">
                <h2>🔒 YOLO AI Cam Host</h2>
                $errHtml
                <input type="password" name="pin" placeholder="Nhập Access PIN" autofocus />
                <button type="submit">Đăng nhập</button>
              </form>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(html)
        out.flush()
    }

    private fun serveLogs(out: OutputStream) {
        val text = AppLogger.getLogsText().toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${text.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(text)
        out.flush()
    }

    private fun escapeJson(s: String): String {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "")
    }

    private fun serveStatus(out: OutputStream) {
        val state = remoteListener?.getStateSummary() ?: Triple(true, ScanMode.BALANCED.label, "Back")
        val aiModeLabel = remoteListener?.getAiModeLabel() ?: AiMode.DETECT.label
        val bgEnabled = remoteListener?.isBackgroundEnabled() ?: true
        val battery = remoteListener?.getBatterySummary() ?: "--"
        val sourceLabel = remoteListener?.getSourceLabel() ?: "Cam Máy"
        val qualityLabel = remoteListener?.getDahuaQualityLabel() ?: "360p"
        val flip = remoteListener?.getFlipState() ?: Pair(false, false)
        val tg = remoteListener?.getTelegramStatus() ?: Pair(false, false)
        val alertTimes = synchronized(alertHistory) {
            alertHistory.joinToString(",") { "\"${escapeJson(it.timestamp)}\"" }
        }
        val pinEnabled = authManager?.isPinEnabled() ?: false
        val roiZoom = remoteListener?.isRoiZoomEnabled() ?: false
        val autoTrack = remoteListener?.isAutoTrackingEnabled() ?: true
        val remoteUrl = remoteListener?.getRemoteUrl() ?: ""
        val json = """{"objects":${currentObjects.get()},"alertCount":${alertCount.get()},"lastAlert":"${escapeJson(lastAlertTime.get())}","fps":"${escapeJson(currentFps.get())}","state":"${escapeJson(motionState.get())}","personOnly":${state.first},"scanModeLabel":"${escapeJson(state.second)}","aiModeLabel":"${escapeJson(aiModeLabel)}","backgroundEnabled":$bgEnabled,"battery":"${escapeJson(battery)}","sourceLabel":"${escapeJson(sourceLabel)}","qualityLabel":"${escapeJson(qualityLabel)}","flipV":${flip.first},"flipH":${flip.second},"telegramEnabled":${tg.first},"telegramConfigured":${tg.second},"pinEnabled":$pinEnabled,"roiZoom":$roiZoom,"autoTrack":$autoTrack,"remoteUrl":"${escapeJson(remoteUrl)}","alerts":[$alertTimes]}"""
            .toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(json)
        out.flush()
    }

    private fun serveJpeg(out: OutputStream, bytes: ByteArray?) {
        if (bytes == null) {
            val empty = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(empty.toByteArray(Charsets.UTF_8))
            out.flush()
            return
        }
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveVideosJson(out: OutputStream) {
        val clips = remoteListener?.listRecordedClips() ?: emptyList()
        val items = clips.joinToString(",") { clip ->
            """{"name":"${escapeJson(clip.name)}","label":"${escapeJson(clip.label)}","sizeKb":${clip.sizeKb},"url":"${escapeJson(clip.url)}"}"""
        }
        val json = """{"videos":[$items]}""".toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(json)
        out.flush()
    }

    private fun serveVideoFile(out: OutputStream, fileName: String, rangeHeader: String?) {
        val file = remoteListener?.getRecordedClipFile(fileName)
        if (file == null || !file.exists()) {
            val notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(notFound.toByteArray(Charsets.UTF_8))
            out.flush()
            return
        }
        val totalLen = file.length()
        var start = 0L
        var end = totalLen - 1L
        var isPartial = false
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val sPart = spec.substring(0, dash).trim()
                val ePart = spec.substring(dash + 1).trim()
                val parsedStart = sPart.toLongOrNull()
                val parsedEnd = ePart.toLongOrNull()
                if (parsedStart != null) {
                    start = parsedStart.coerceIn(0L, totalLen - 1L)
                    end = (parsedEnd ?: (totalLen - 1L)).coerceIn(start, totalLen - 1L)
                    isPartial = true
                }
            }
        }
        val len = (end - start + 1L).coerceAtLeast(0L)
        val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val rangeLine = if (isPartial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
        val headers = "$statusLine\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\n${rangeLine}Content-Length: $len\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))

        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(32 * 1024)
            var remaining = len
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = raf.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
        }
        out.flush()
    }

    private fun serveStream(out: OutputStream, isRemote: Boolean) {
        activeStreamClients.incrementAndGet()
        if (isRemote) activeRemoteStreamClients.incrementAndGet()
        try {
            val boundary = "frame"
            val header = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=$boundary\r\nConnection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            out.flush()

            var lastSentSeq = -1L
            var lastWriteAtMs = 0L
            val targetLock = if (isRemote) remoteFrameLock else frameLock
            while (running.get()) {
                val curSeq = if (isRemote) remoteFrameSeq.get() else frameSeq.get()
                val frame = if (isRemote) latestRemoteFrame.get() else latestFrame.get()
                val now = System.currentTimeMillis()
                val minIntervalOk = !isRemote || (now - lastWriteAtMs >= 85L)
                val keepaliveDue = frame != null && (now - lastWriteAtMs >= 2000L)
                if (frame != null && ((curSeq != lastSentSeq && minIntervalOk) || keepaliveDue)) {
                    lastSentSeq = curSeq
                    lastWriteAtMs = now
                    val writeStartMs = System.currentTimeMillis()
                    val partHeader = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n"
                    out.write(partHeader.toByteArray(Charsets.UTF_8))
                    out.write(frame)
                    out.write("\r\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    if (isRemote) {
                        val writeMs = System.currentTimeMillis() - writeStartMs
                        adaptiveRemoteQuality = when {
                            writeMs > 160L -> (adaptiveRemoteQuality - 4).coerceAtLeast(65)
                            writeMs < 55L -> (adaptiveRemoteQuality + 2).coerceAtMost(88)
                            else -> adaptiveRemoteQuality
                        }
                    }
                } else {
                    synchronized(targetLock) {
                        targetLock.wait(250L)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            activeStreamClients.decrementAndGet()
            if (isRemote) activeRemoteStreamClients.decrementAndGet()
        }
    }
}
