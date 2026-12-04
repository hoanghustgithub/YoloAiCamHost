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
    val alerts: List<String>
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
            lanThread.join(1900L)
        } catch (_: InterruptedException) {
        }
        lanResult.get()?.let { return it }

        try {
            latch.await(2200L, TimeUnit.MILLISECONDS)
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
                alerts = alerts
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
            conn.readTimeout = 4500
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

            val input = BufferedInputStream(conn.inputStream, 32 * 1024)
            val jpegBuf = ByteArrayOutputStream(64 * 1024)
            val readBuf = ByteArray(8192)
            var inJpeg = false
            var prev = -1

            while (running.get()) {
                val n = input.read(readBuf)
                if (n == -1) break
                for (i in 0 until n) {
                    val cur = readBuf[i].toInt() and 0xFF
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
                            inJpeg = false
                            val bytes = jpegBuf.toByteArray()
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                onFrame(bmp)
                            }
                        }
                    }
                    prev = cur
                }
            }
            onDisconnected("Luồng kết thúc")
        } catch (t: Throwable) {
            onDisconnected(t.message ?: "Mất kết nối")
        } finally {
            conn.disconnect()
        }
    }
}
