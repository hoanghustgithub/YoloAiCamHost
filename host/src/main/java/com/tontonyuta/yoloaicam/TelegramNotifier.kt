package com.tontonyuta.yoloaicam

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class TelegramConfig(
    val enabled: Boolean,
    val botToken: String,
    val chatId: String,
    val cooldownMs: Long = 15_000L
) {
    fun isConfigured(): Boolean = botToken.isNotBlank() && chatId.isNotBlank()
}

object TelegramFormatter {
    fun buildCaption(detections: List<Detection>, timestamp: String): String {
        val summary = detections
            .groupingBy { it.label }
            .eachCount()
            .entries
            .joinToString(", ") { "${it.key}: ${it.value}" }
        return "YOLO AI Cam ($timestamp)\nPhát hiện: $summary"
    }

    fun buildPoseCaption(poses: List<PoseDetection>, timestamp: String): String {
        val fallenCount = poses.count { it.isFallen }
        return if (fallenCount > 0) {
            "⚠️ CẢNH BÁO TÉ NGÃ! ($timestamp)\nPhát hiện $fallenCount người có dấu hiệu té ngã / nằm!"
        } else {
            "YOLO Pose ($timestamp)\nPhát hiện ${poses.size} người"
        }
    }

    fun buildMultipartPhotoPayload(
        boundary: String,
        chatId: String,
        caption: String,
        jpegBytes: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { dos ->
            dos.writeBytes("--$boundary\r\n")
            dos.writeBytes("Content-Disposition: form-data; name=\"chat_id\"\r\n\r\n")
            dos.writeBytes("$chatId\r\n")

            dos.writeBytes("--$boundary\r\n")
            dos.writeBytes("Content-Disposition: form-data; name=\"caption\"\r\n\r\n")
            dos.write(caption.toByteArray(Charsets.UTF_8))
            dos.writeBytes("\r\n")

            dos.writeBytes("--$boundary\r\n")
            dos.writeBytes("Content-Disposition: form-data; name=\"photo\"; filename=\"alert.jpg\"\r\n")
            dos.writeBytes("Content-Type: image/jpeg\r\n\r\n")
            dos.write(jpegBytes)
            dos.writeBytes("\r\n")
            dos.writeBytes("--$boundary--\r\n")
            dos.flush()
        }
        return out.toByteArray()
    }
}

class TelegramNotifier(context: Context) {
    private val prefs = context.getSharedPreferences("telegram_prefs", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var lastSentMs = 0L

    fun getConfig(): TelegramConfig {
        return TelegramConfig(
            enabled = prefs.getBoolean("enabled", false),
            botToken = prefs.getString("bot_token", "") ?: "",
            chatId = prefs.getString("chat_id", "") ?: "",
            cooldownMs = prefs.getLong("cooldown_ms", 15_000L)
        )
    }

    fun saveConfig(enabled: Boolean, botToken: String, chatId: String) {
        prefs.edit()
            .putBoolean("enabled", enabled)
            .putString("bot_token", botToken.trim())
            .putString("chat_id", chatId.trim())
            .apply()
        AppLogger.log("Telegram config saved (enabled=$enabled, configured=${botToken.isNotBlank() && chatId.isNotBlank()})")
    }

    fun sendAlertIfReady(jpegBytes: ByteArray, detections: List<Detection>) {
        val cfg = getConfig()
        if (!cfg.enabled || !cfg.isConfigured()) return

        val now = System.currentTimeMillis()
        if (now - lastSentMs < cfg.cooldownMs) return
        lastSentMs = now

        val ts = SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.getDefault()).format(Date())
        val caption = TelegramFormatter.buildCaption(detections, ts)

        executor.execute {
            sendPhoto(cfg, jpegBytes, caption)
        }
    }

    fun sendPoseAlertIfReady(jpegBytes: ByteArray, poses: List<PoseDetection>) {
        val cfg = getConfig()
        if (!cfg.enabled || !cfg.isConfigured()) return

        val now = System.currentTimeMillis()
        if (now - lastSentMs < cfg.cooldownMs) return
        lastSentMs = now

        val ts = SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.getDefault()).format(Date())
        val caption = TelegramFormatter.buildPoseCaption(poses, ts)

        executor.execute {
            sendPhoto(cfg, jpegBytes, caption)
        }
    }

    fun sendTestMessage(callback: ((Boolean, String) -> Unit)? = null) {
        val cfg = getConfig()
        if (!cfg.isConfigured()) {
            callback?.invoke(false, "Chưa nhập Bot Token hoặc Chat ID")
            return
        }
        executor.execute {
            try {
                val url = URL("https://api.telegram.org/bot${cfg.botToken}/sendMessage")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                }
                try {
                    val body = "chat_id=${java.net.URLEncoder.encode(cfg.chatId, "UTF-8")}" +
                        "&text=${java.net.URLEncoder.encode("YOLO AI Cam Host: Kết nối Telegram thành công!", "UTF-8")}"
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                    val code = conn.responseCode
                    if (code in 200..299) {
                        AppLogger.log("Telegram test message sent OK")
                        callback?.invoke(true, "Gửi tin nhắn test thành công!")
                    } else {
                        val err = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
                        AppLogger.log("Telegram test failed: $err")
                        callback?.invoke(false, "Lỗi Telegram ($code): $err")
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                AppLogger.logError("TelegramTest", t)
                callback?.invoke(false, "Lỗi kết nối: ${t.message}")
            }
        }
    }

    fun sendTextNotification(message: String) {
        val cfg = getConfig()
        if (!cfg.enabled || !cfg.isConfigured()) return
        executor.execute {
            try {
                val url = URL("https://api.telegram.org/bot${cfg.botToken}/sendMessage")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                }
                try {
                    val body = "chat_id=${java.net.URLEncoder.encode(cfg.chatId, "UTF-8")}" +
                        "&text=${java.net.URLEncoder.encode(message, "UTF-8")}"
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun sendPhoto(cfg: TelegramConfig, jpegBytes: ByteArray, caption: String) {
        try {
            val boundary = "----YoloAiCamBoundary${System.currentTimeMillis()}"
            val payload = TelegramFormatter.buildMultipartPhotoPayload(boundary, cfg.chatId, caption, jpegBytes)
            val url = URL("https://api.telegram.org/bot${cfg.botToken}/sendPhoto")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("Content-Length", payload.size.toString())
            }
            try {
                conn.outputStream.use { it.write(payload) }
                val code = conn.responseCode
                if (code in 200..299) {
                    AppLogger.log("Telegram photo alert sent")
                } else {
                    val err = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
                    AppLogger.log("Telegram sendPhoto failed ($code): $err")
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            AppLogger.logError("TelegramSendPhoto", t)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
