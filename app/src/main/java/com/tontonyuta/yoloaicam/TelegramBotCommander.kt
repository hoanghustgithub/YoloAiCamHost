package com.tontonyuta.yoloaicam

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

interface TelegramCommandListener {
    fun onRemoteMovePtz(direction: PtzDirection, callback: (Boolean, String) -> Unit)
    fun onRemoteSnapshot(callback: (ByteArray?) -> Unit)
    fun onRemoteToggleAiMode(): AiMode
    fun onRemoteToggleFilter(): Boolean
    fun onRemoteCyclePowerMode(): ScanMode
    fun onRemoteSetWebPin(pin: String?): Boolean
    fun getRemoteStatusReport(): String
}

/**
 * Two-way Telegram Bot long-polling controller allowing remote PTZ, snapshot,
 * status inspection, and AI mode switching from anywhere over 4G/Wi-Fi.
 */
class TelegramBotCommander(
    private val notifier: TelegramNotifier,
    private val listener: TelegramCommandListener
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var lastUpdateOffset = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({
            AppLogger.log("TelegramBotCommander started")
            while (running.get()) {
                val cfg = notifier.getConfig()
                if (!cfg.enabled || !cfg.isConfigured()) {
                    sleepQuietly(3000L)
                    continue
                }
                try {
                    pollOnce(cfg)
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    AppLogger.log("TelegramBot poll error: ${t.message}")
                    sleepQuietly(4000L)
                }
            }
            AppLogger.log("TelegramBotCommander stopped")
        }, "TelegramBotCommander").apply { start() }
    }

    fun stop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
    }

    private fun pollOnce(cfg: TelegramConfig) {
        val url = URL("https://api.telegram.org/bot${cfg.botToken}/getUpdates?timeout=20&offset=$lastUpdateOffset")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 10_000
            conn.readTimeout = 25_000
            if (conn.responseCode !in 200..299) {
                sleepQuietly(3000L)
                return
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            if (!root.optBoolean("ok", false)) return
            val results = root.optJSONArray("result") ?: return
            for (i in 0 until results.length()) {
                val update = results.getJSONObject(i)
                val updateId = update.optLong("update_id", 0L)
                if (updateId >= lastUpdateOffset) {
                    lastUpdateOffset = updateId + 1L
                }
                handleUpdate(cfg, update)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun handleUpdate(cfg: TelegramConfig, update: JSONObject) {
        val callbackQuery = update.optJSONObject("callback_query")
        if (callbackQuery != null) {
            val fromChatId = callbackQuery.optJSONObject("message")?.optJSONObject("chat")?.optLong("id")?.toString()
            if (fromChatId != cfg.chatId) return
            val queryId = callbackQuery.optString("id")
            val data = callbackQuery.optString("data")
            answerCallbackQuery(cfg, queryId)
            executeAction(cfg, data)
            return
        }

        val message = update.optJSONObject("message") ?: return
        val chatId = message.optJSONObject("chat")?.optLong("id")?.toString() ?: return
        if (chatId != cfg.chatId) return
        val text = message.optString("text", "").trim()
        if (text.isEmpty()) return
        handleTextCommand(cfg, text)
    }

    private fun handleTextCommand(cfg: TelegramConfig, text: String) {
        val parts = text.split(Regex("\\s+"))
        val cmd = parts[0].substringBefore("@").lowercase()
        when (cmd) {
            "/start", "/menu", "/help" -> sendControlMenu(cfg, "🎛️ Bảng điều khiển từ xa YOLO AI Cam")
            "/status" -> sendText(cfg, listener.getRemoteStatusReport(), includeMenu = true)
            "/snap" -> executeAction(cfg, "snap")
            "/mode" -> executeAction(cfg, "mode")
            "/filter" -> executeAction(cfg, "filter")
            "/power" -> executeAction(cfg, "power")
            "/ptz" -> {
                val dirArg = parts.getOrNull(1)?.uppercase() ?: ""
                val dir = PtzDirection.entries.firstOrNull { it.name == dirArg }
                if (dir != null) {
                    executeAction(cfg, "ptz:${dir.name}")
                } else {
                    sendText(cfg, "Dùng: /ptz left | right | up | down | zoom_in | zoom_out")
                }
            }
            "/pin" -> {
                val arg = parts.getOrNull(1)
                if (arg.isNullOrBlank()) {
                    sendText(cfg, "Dùng: /pin <mã_pin> hoặc /pin off")
                } else {
                    val enabled = listener.onRemoteSetWebPin(if (arg.equals("off", true)) null else arg)
                    sendText(cfg, if (enabled) "🔒 Đã đặt mã PIN Web Dashboard mới." else "🔓 Đã tắt khóa PIN Web Dashboard.")
                }
            }
        }
    }

    private fun executeAction(cfg: TelegramConfig, action: String) {
        when {
            action == "status" -> sendText(cfg, listener.getRemoteStatusReport(), includeMenu = true)
            action == "snap" -> {
                listener.onRemoteSnapshot { bytes ->
                    if (bytes != null) {
                        sendPhotoBytes(cfg, "📸 Ảnh trực tiếp\n${listener.getRemoteStatusReport()}", bytes)
                    } else {
                        sendText(cfg, "⚠️ Chưa có khung hình nào từ camera, thử lại sau 1 giây.")
                    }
                }
            }
            action == "mode" -> {
                val m = listener.onRemoteToggleAiMode()
                sendText(cfg, "🤖 Đã chuyển AI sang: ${m.label}", includeMenu = true)
            }
            action == "filter" -> {
                val personOnly = listener.onRemoteToggleFilter()
                sendText(cfg, if (personOnly) "👤 Đã bật lọc: Chỉ người" else "🌐 Đã bật lọc: Tất cả vật thể", includeMenu = true)
            }
            action == "power" -> {
                val mode = listener.onRemoteCyclePowerMode()
                sendText(cfg, "⚡ Chế độ quét: ${mode.label}", includeMenu = true)
            }
            action.startsWith("ptz:") -> {
                val dirName = action.removePrefix("ptz:")
                val dir = PtzDirection.entries.firstOrNull { it.name == dirName } ?: return
                listener.onRemoteMovePtz(dir) { ok, msg ->
                    val statusIcon = if (ok) "✅" else "❌"
                    sendText(cfg, "$statusIcon PTZ ${dir.name}: $msg")
                }
            }
        }
    }

    private fun sendControlMenu(cfg: TelegramConfig, text: String) {
        sendText(cfg, text, includeMenu = true)
    }

    private fun buildInlineKeyboard(): JSONObject {
        fun btn(label: String, data: String) = JSONObject().put("text", label).put("callback_data", data)
        val rows = JSONArray()
            .put(JSONArray().put(btn("⬆️ Lên", "ptz:UP")).put(btn("📸 Chụp", "snap")).put(btn("📊 Trạng thái", "status")))
            .put(JSONArray().put(btn("⬅️ Trái", "ptz:LEFT")).put(btn("⬇️ Xuống", "ptz:DOWN")).put(btn("➡️ Phải", "ptz:RIGHT")))
            .put(JSONArray().put(btn("🔍 Zoom +", "ptz:ZOOM_IN")).put(btn("🔎 Zoom -", "ptz:ZOOM_OUT")).put(btn("🤖 Đổi AI", "mode")))
            .put(JSONArray().put(btn("👤 Lọc người", "filter")).put(btn("⚡ Chế độ quét", "power")))
        return JSONObject().put("inline_keyboard", rows)
    }

    private fun sendText(cfg: TelegramConfig, text: String, includeMenu: Boolean = false) {
        val payload = JSONObject()
            .put("chat_id", cfg.chatId)
            .put("text", text)
        if (includeMenu) {
            payload.put("reply_markup", buildInlineKeyboard())
        }
        postJson("https://api.telegram.org/bot${cfg.botToken}/sendMessage", payload)
    }

    private fun answerCallbackQuery(cfg: TelegramConfig, queryId: String) {
        if (queryId.isBlank()) return
        val payload = JSONObject().put("callback_query_id", queryId)
        postJson("https://api.telegram.org/bot${cfg.botToken}/answerCallbackQuery", payload)
    }

    private fun postJson(endpoint: String, payload: JSONObject) {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            conn.disconnect()
        }
    }

    private fun sendPhotoBytes(cfg: TelegramConfig, caption: String, jpegBytes: ByteArray) {
        val boundary = "----YoloRemoteSnap${System.currentTimeMillis()}"
        val payload = TelegramFormatter.buildMultipartPhotoPayload(boundary, cfg.chatId, caption, jpegBytes)
        val conn = URL("https://api.telegram.org/bot${cfg.botToken}/sendPhoto").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            DataOutputStream(conn.outputStream).use { it.write(payload) }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            conn.disconnect()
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
