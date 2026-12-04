package com.tontonyuta.yoloaicam

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Lightweight Cloud Directory client compatible with both Firebase Realtime Database
 * REST API and the bundled Cloudflare Worker script.
 * Keeps Host LAN/Online URLs synced by Device ID so User devices reconnect seamlessly
 * even when free tunnel URLs rotate.
 */
class CloudDirectoryClient(context: Context) {
    companion object {
        const val DEFAULT_DEVICE_ID = "YCAM-HOME01"
        const val DEFAULT_DIRECTORY_URL = "https://yoloaicam.hoang-th237337.workers.dev"
    }

    private val prefs = context.getSharedPreferences("cloud_dir_prefs", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()

    fun getOrCreateDeviceId(): String {
        val customDir = prefs.getString("directory_url", "") ?: ""
        if (customDir.isBlank() && DEFAULT_DIRECTORY_URL.isNotBlank()) {
            return DEFAULT_DEVICE_ID
        }
        val existing = prefs.getString("device_id", null)
        if (!existing.isNullOrBlank()) return existing
        prefs.edit().putString("device_id", DEFAULT_DEVICE_ID).apply()
        return DEFAULT_DEVICE_ID
    }

    fun getDirectoryUrl(): String {
        val saved = prefs.getString("directory_url", "") ?: ""
        return saved.ifBlank { DEFAULT_DIRECTORY_URL }.trim().trimEnd('/')
    }

    fun saveDirectoryUrl(url: String) {
        prefs.edit().putString("directory_url", url.trim().trimEnd('/')).apply()
    }

    fun publishHostEndpoints(lanUrl: String, remoteUrl: String?) {
        val dirUrl = getDirectoryUrl()
        if (dirUrl.isBlank()) return
        val deviceId = getOrCreateDeviceId()
        executor.execute {
            val endpoint = "$dirUrl/devices/$deviceId.json"
            val payload = """{"lan":"${esc(lanUrl)}","remote":"${esc(remoteUrl ?: "")}","updatedAt":${System.currentTimeMillis()}}"""
            val conn = (URL(endpoint).openConnection() as HttpURLConnection)
            try {
                conn.requestMethod = "PUT"
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (_: Throwable) {
            } finally {
                conn.disconnect()
            }
        }
    }

    fun fetchHostEndpoints(directoryUrl: String, deviceId: String): Pair<String, String>? {
        val cleanDir = directoryUrl.trim().trimEnd('/')
        if (cleanDir.isBlank() || deviceId.isBlank()) return null
        val conn = (URL("$cleanDir/devices/$deviceId.json").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (conn.responseCode !in 200..299) return null
            val json = conn.inputStream.bufferedReader().use { it.readText() }
            val lan = extractField(json, "lan").trimEnd('/')
            val remote = extractField(json, "remote").trimEnd('/')
            if (lan.isBlank() && remote.isBlank()) null else (lan to remote)
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun extractField(json: String, key: String): String {
        val regex = Regex(""""$key"\s*:\s*"([^"]*)"""")
        return regex.find(json)?.groupValues?.getOrNull(1)?.trim() ?: ""
    }

    private fun esc(s: String): String = s.trim().replace("\\", "\\\\").replace("\"", "\\\"")
}
