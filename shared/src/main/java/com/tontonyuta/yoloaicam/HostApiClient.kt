package com.tontonyuta.yoloaicam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class VideoClipInfo(
    val name: String,
    val label: String,
    val sizeKb: Long,
    val url: String = ""
)

data class HostStatus(
    val objects: Int,
    val alertCount: Int,
    val lastAlert: String,
    val fps: String,
    val state: String,
    val personOnly: Boolean,
    val scanModeLabel: String,
    val aiModeLabel: String,
    val backgroundEnabled: Boolean,
    val battery: String,
    val sourceLabel: String,
    val qualityLabel: String,
    val flipV: Boolean,
    val flipH: Boolean,
    val roiZoom: Boolean,
    val alerts: List<String>,
    val remoteUrl: String = "",
    val autoTrack: Boolean = true
)

/**
 * HTTP/MJPEG client used by User/Viewer mode to talk to a Host device over LAN or Online tunnel.
 */
class HostApiClient {

    fun resolveBestEndpoint(
        cfg: HostConnectionConfig,
        directoryClient: CloudDirectoryClient? = null,
        roleManager: AppRoleManager? = null
    ): Pair<String, String>? {
        val lanResult = AtomicReference<Pair<String, String>?>(null)
        val onlineResult = AtomicReference<Pair<String, String>?>(null)
        val latch = CountDownLatch(2)

        val lanThread = Thread({
            try {
                if (cfg.lanUrl.isNotBlank() && probeStatus(cfg.lanUrl, cfg.pin, timeoutMs = 900)) {
                    lanResult.set(cfg.lanUrl to "LAN")
                    return@Thread
                }
                val discovered = LanDiscoveryManager.discoverHostInLan(timeoutMs = 900)
                    ?: LanDiscoveryManager.scanLanSubnetForHost()
                if (discovered != null && probeStatus(discovered.lanUrl, cfg.pin, timeoutMs = 900)) {
                    roleManager?.saveHostConnection(
                        cfg.copy(
                            deviceId = discovered.deviceId.ifBlank { cfg.deviceId },
                            lanUrl = discovered.lanUrl,
                            remoteUrl = discovered.remoteUrl.ifBlank { cfg.remoteUrl }
                        )
                    )
                    lanResult.set(discovered.lanUrl to "LAN (Auto)")
                }
            } finally {
                latch.countDown()
            }
        }, "ResolveLanThread")

        val onlineThread = Thread({
            try {
                if (cfg.remoteUrl.isNotBlank() && probeStatus(cfg.remoteUrl, cfg.pin, timeoutMs = 3000)) {
                    onlineResult.set(cfg.remoteUrl to "Online")
                    return@Thread
                }
                if (directoryClient != null && cfg.directoryUrl.isNotBlank() && cfg.deviceId.isNotBlank()) {
                    val fresh = directoryClient.fetchHostEndpoints(cfg.directoryUrl, cfg.deviceId)
                    if (fresh != null) {
                        val (freshLan, freshRemote) = fresh
                        roleManager?.saveHostConnection(
                            cfg.copy(
                                lanUrl = freshLan.ifBlank { cfg.lanUrl },
                                remoteUrl = freshRemote.ifBlank { cfg.remoteUrl }
                            )
                        )
                        if (freshRemote.isNotBlank() && probeStatus(freshRemote, cfg.pin, timeoutMs = 3000)) {
                            onlineResult.set(freshRemote to "Online (Sync)")
                        }
                    }
                }
            } finally {
                latch.countDown()
            }
        }, "ResolveOnlineThread")

        lanThread.start()
        onlineThread.start()

        try {
            lanThread.join(4500L)
        } catch (_: InterruptedException) {
        }
        lanResult.get()?.let { return it }

        try {
            latch.await(4500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        return lanResult.get() ?: onlineResult.get()
    }

    private fun probeStatus(baseUrl: String, pin: String, timeoutMs: Int): Boolean {
        val conn = (URL("$baseUrl/status").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            conn.responseCode in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            conn.disconnect()
        }
    }

    fun fetchStatus(baseUrl: String, pin: String): HostStatus? {
        val conn = (URL("$baseUrl/status").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JSONObject(text)
            val arr = obj.optJSONArray("alerts")
            val alerts = mutableListOf<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    alerts.add(arr.optString(i))
                }
            }
            HostStatus(
                objects = obj.optInt("objects", 0),
                alertCount = obj.optInt("alertCount", 0),
                lastAlert = obj.optString("lastAlert", "Chưa có"),
                fps = obj.optString("fps", "0.0"),
                state = obj.optString("state", ""),
                personOnly = obj.optBoolean("personOnly", true),
                scanModeLabel = obj.optString("scanModeLabel", ""),
                aiModeLabel = obj.optString("aiModeLabel", "Detect"),
                backgroundEnabled = obj.optBoolean("backgroundEnabled", true),
                battery = obj.optString("battery", "--"),
                sourceLabel = obj.optString("sourceLabel", ""),
                qualityLabel = obj.optString("qualityLabel", "360p"),
                flipV = obj.optBoolean("flipV", false),
                flipH = obj.optBoolean("flipH", false),
                roiZoom = obj.optBoolean("roiZoom", false),
                alerts = alerts,
                remoteUrl = obj.optString("remoteUrl", "").trim().trimEnd('/'),
                autoTrack = obj.optBoolean("autoTrack", true)
            )
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun sendCommand(baseUrl: String, pin: String, path: String): Boolean {
        val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            conn.responseCode in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            conn.disconnect()
        }
    }

    fun fetchVideos(baseUrl: String, pin: String): List<VideoClipInfo> {
        val conn = (URL("$baseUrl/api/videos").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            if (conn.responseCode !in 200..299) return emptyList()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(text).optJSONArray("videos") ?: return emptyList()
            val list = mutableListOf<VideoClipInfo>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name")
                if (name.isNotBlank()) {
                    list.add(
                        VideoClipInfo(
                            name = name,
                            label = item.optString("label", name),
                            sizeKb = item.optLong("sizeKb", 0L),
                            url = item.optString("url", "")
                        )
                    )
                }
            }
            list
        } catch (_: Throwable) {
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    fun fetchAlertBytes(baseUrl: String, pin: String, index: Int): ByteArray? {
        val conn = (URL("$baseUrl/alerts/$index.jpg").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 8000
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun streamMjpeg(
        baseUrl: String,
        pin: String,
        running: AtomicBoolean,
        onFrame: (Bitmap) -> Unit,
        onDisconnected: (String) -> Unit
    ) {
        val conn = (URL("$baseUrl/stream").openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 6000
            conn.readTimeout = 10000
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            val code = conn.responseCode
            if (code == 401) {
                onDisconnected("Sai Access PIN (401)")
                return
            }
            if (code !in 200..299) {
                onDisconnected("HTTP $code")
                return
            }

            val input = BufferedInputStream(conn.inputStream, 64 * 1024)
            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            while (running.get()) {
                val contentLength = readNextPartContentLength(input)
                if (contentLength == -2) break
                if (contentLength > 0 && contentLength <= 4 * 1024 * 1024) {
                    val frameBytes = ByteArray(contentLength)
                    if (!readExact(input, frameBytes)) break
                    val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size, decodeOpts)
                    if (bmp != null) {
                        onFrame(bmp)
                    }
                } else {
                    val frameBytes = readJpegByMarkers(input, running) ?: break
                    val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size, decodeOpts)
                    if (bmp != null) {
                        onFrame(bmp)
                    }
                }
            }
            onDisconnected("Luồng kết thúc")
        } catch (t: Throwable) {
            onDisconnected(t.message ?: "Mất kết nối")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Reads multipart part headers until the blank line; returns Content-Length if present,
     * -1 if headers had no Content-Length, or -2 on EOF.
     */
    private fun readNextPartContentLength(input: BufferedInputStream): Int {
        var contentLength = -1
        var sawHeader = false
        while (true) {
            val line = readAsciiLine(input) ?: return -2
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                if (contentLength >= 0) return contentLength
                if (sawHeader) return -1
                continue
            }
            if (trimmed.startsWith("--")) {
                contentLength = -1
                sawHeader = false
                continue
            }
            sawHeader = true
            if (trimmed.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = trimmed.substringAfter(":").trim().toIntOrNull() ?: -1
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 1024) return sb.toString()
        }
    }

    private fun readExact(input: BufferedInputStream, dst: ByteArray): Boolean {
        var offset = 0
        while (offset < dst.size) {
            val n = input.read(dst, offset, dst.size - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    private fun readJpegByMarkers(input: BufferedInputStream, running: AtomicBoolean): ByteArray? {
        val jpegBuf = ByteArrayOutputStream(64 * 1024)
        var inJpeg = false
        var prev = -1
        while (running.get()) {
            val cur = input.read()
            if (cur == -1) return null
            if (!inJpeg) {
                if (prev == 0xFF && cur == 0xD8) {
                    inJpeg = true
                    jpegBuf.reset()
                    jpegBuf.write(0xFF)
                    jpegBuf.write(0xD8)
                }
            } else {
                jpegBuf.write(cur)
                if (prev == 0xFF && cur == 0xD9) {
                    return jpegBuf.toByteArray()
                }
            }
            prev = cur
        }
        return null
    }
}
