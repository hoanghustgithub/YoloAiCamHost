package com.tontonyuta.yoloaicam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

class DahuaSnapshotFetcher(context: Context) {
    private val prefs = context.getSharedPreferences("dahua_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var cachedChallenge: String? = null

    fun getConfig(): DahuaConfig {
        return DahuaConfig(
            ip = prefs.getString("ip", "") ?: "",
            port = prefs.getInt("port", 80),
            username = prefs.getString("username", "admin") ?: "admin",
            password = prefs.getString("password", "") ?: "",
            channel = prefs.getInt("channel", 1),
            remoteHost = prefs.getString("remote_host", "") ?: "",
            rtspPort = prefs.getInt("rtsp_port", 554),
            remoteRtspPort = prefs.getInt("remote_rtsp_port", 554),
            ptzPort = prefs.getInt("ptz_port", 37777),
            remotePtzPort = prefs.getInt("remote_ptz_port", 37777)
        )
    }

    fun saveConfig(
        ip: String,
        port: Int,
        username: String,
        password: String,
        channel: Int,
        remoteHost: String = "",
        rtspPort: Int = 554,
        remoteRtspPort: Int = 554,
        ptzPort: Int = 37777,
        remotePtzPort: Int = 37777
    ) {
        cachedChallenge = null
        prefs.edit()
            .putString("ip", ip.trim())
            .putInt("port", port.coerceIn(1, 65535))
            .putString("username", username.trim().ifEmpty { "admin" })
            .putString("password", password)
            .putInt("channel", channel.coerceAtLeast(1))
            .putString("remote_host", remoteHost.trim())
            .putInt("rtsp_port", rtspPort.coerceIn(1, 65535))
            .putInt("remote_rtsp_port", remoteRtspPort.coerceIn(1, 65535))
            .putInt("ptz_port", ptzPort.coerceIn(1, 65535))
            .putInt("remote_ptz_port", remotePtzPort.coerceIn(1, 65535))
            .apply()
        AppLogger.log("Dahua config saved: lan=${ip.trim()}:$rtspPort remote=${remoteHost.trim()}:$remoteRtspPort ch=$channel")
    }

    fun resolveReachableConfig(): DahuaConfig {
        val cfg = getConfig()
        val remote = cfg.remoteHost.trim()
        if (remote.isEmpty()) return cfg
        val lan = cfg.ip.trim()
        if (lan.isNotEmpty() && isTcpPortOpen(lan, cfg.rtspPort, 700)) {
            return cfg
        }
        if (isTcpPortOpen(remote, cfg.remoteRtspPort, 1500)) {
            return cfg.withRemoteEndpoint()
        }
        return if (lan.isNotEmpty()) cfg else cfg.withRemoteEndpoint()
    }

    private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    fun fetchFrame(): Bitmap? {
        val cfg = getConfig()
        if (!cfg.isConfigured()) return null

        val url = URL(cfg.snapshotUrl())
        val firstAuth = cachedChallenge?.let { buildAuth(cfg, it) }
        val firstConn = openGet(url, firstAuth)
        try {
            val code = firstConn.responseCode
            if (code in 200..299) {
                return decodeBitmap(firstConn)
            }
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                val challenge = firstConn.getHeaderField("WWW-Authenticate")
                if (!challenge.isNullOrBlank()) {
                    cachedChallenge = challenge
                    val retryAuth = buildAuth(cfg, challenge)
                    if (retryAuth != null) {
                        val retryConn = openGet(url, retryAuth)
                        try {
                            if (retryConn.responseCode in 200..299) {
                                return decodeBitmap(retryConn)
                            }
                            throw IllegalStateException("Dahua HTTP ${retryConn.responseCode}")
                        } finally {
                            retryConn.disconnect()
                        }
                    }
                }
            }
            throw IllegalStateException("Dahua HTTP $code")
        } finally {
            firstConn.disconnect()
        }
    }

    private fun buildAuth(cfg: DahuaConfig, challenge: String): String? {
        return if (challenge.startsWith("Basic", ignoreCase = true)) {
            val raw = "${cfg.username}:${cfg.password}".toByteArray(Charsets.UTF_8)
            "Basic ${Base64.encodeToString(raw, Base64.NO_WRAP)}"
        } else {
            DahuaAuthHelper.buildDigestAuthorization(
                method = "GET",
                uri = cfg.snapshotPath(),
                username = cfg.username,
                password = cfg.password,
                wwwAuthenticate = challenge
            )
        }
    }

    private fun openGet(url: URL, authHeader: String?): HttpURLConnection {
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4000
            readTimeout = 4000
            if (authHeader != null) {
                setRequestProperty("Authorization", authHeader)
            }
        }
    }

    private fun decodeBitmap(conn: HttpURLConnection): Bitmap? {
        val bytes = conn.inputStream.use { it.readBytes() }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }
}
