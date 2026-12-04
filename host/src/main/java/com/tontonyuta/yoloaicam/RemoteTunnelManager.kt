package com.tontonyuta.yoloaicam

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

data class CustomSshConfig(
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val password: String = "",
    val remotePort: Int = 8080,
    val publicUrl: String = ""
) {
    fun isConfigured(): Boolean = host.isNotBlank() && username.isNotBlank() && publicUrl.isNotBlank()
}

interface RemoteTunnelListener {
    fun onTunnelStateChanged(enabled: Boolean, publicUrl: String?, status: String)
}

/**
 * Pure-JVM SSH Reverse Tunnel manager supporting:
 * 1) Custom fixed SSH server (zero 60-min timeout, permanent URL)
 * 2) Free localhost.run (JSON mode, primary) & Pinggy (port 443, fallback)
 * Includes a 12s URL-discovery watchdog so it never hangs silently at "Connecting...".
 */
class RemoteTunnelManager(
    private val context: Context,
    private val localPort: Int = 8080,
    private val listener: RemoteTunnelListener
) {
    private val prefs = context.getSharedPreferences("remote_tunnel_prefs", Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var activeSession: Session? = null

    @Volatile
    var publicUrl: String? = null
        private set

    @Volatile
    var statusText: String = "TẮT"
        private set

    private val urlRegex = Regex("""https://[a-zA-Z0-9-]+\.[a-zA-Z0-9.-]*(?:pinggy-free\.link|free\.pinggy\.link|pinggy\.link|free\.pinggy\.online|lhr\.life)[a-zA-Z0-9.-]*(?::\d+)?""")
    private val ansiRegex = Regex("""\u001B\[[0-9;]*[a-zA-Z]""")

    companion object {
        private val TUNNEL_URL_REGEX = Regex("""https://[a-zA-Z0-9-]+\.[a-zA-Z0-9.-]*(?:pinggy-free\.link|free\.pinggy\.link|pinggy\.link|free\.pinggy\.online|lhr\.life)[a-zA-Z0-9.-]*(?::\d+)?""")
        private val ANSI_REGEX = Regex("""\u001B\[[0-9;]*[a-zA-Z]""")

        fun extractTunnelUrl(rawOutput: String): String? {
            val clean = ANSI_REGEX.replace(rawOutput, "")
            return TUNNEL_URL_REGEX.findAll(clean)
                .map { it.value }
                .firstOrNull { u ->
                    !u.contains("dashboard.pinggy") &&
                        !u.contains("admin.localhost.run") &&
                        !u.contains("localhost.run/docs")
                }
        }
    }

    fun isEnabled(): Boolean = prefs.getBoolean("enabled", true)

    fun getCustomSshConfig(): CustomSshConfig {
        return CustomSshConfig(
            host = prefs.getString("custom_host", "") ?: "",
            port = prefs.getInt("custom_port", 22),
            username = prefs.getString("custom_user", "") ?: "",
            password = prefs.getString("custom_pass", "") ?: "",
            remotePort = prefs.getInt("custom_remote_port", 8080),
            publicUrl = prefs.getString("custom_public_url", "") ?: ""
        )
    }

    fun saveCustomSshConfig(cfg: CustomSshConfig) {
        prefs.edit()
            .putString("custom_host", cfg.host.trim())
            .putInt("custom_port", cfg.port)
            .putString("custom_user", cfg.username.trim())
            .putString("custom_pass", cfg.password)
            .putInt("custom_remote_port", cfg.remotePort)
            .putString("custom_public_url", cfg.publicUrl.trim().trimEnd('/'))
            .apply()
    }

    fun startIfEnabled() {
        if (isEnabled()) {
            start()
        }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("enabled", enabled).apply()
        if (enabled) {
            start()
        } else {
            stop()
        }
    }

    fun restartIfEnabled() {
        if (!isEnabled()) return
        stop()
        start()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        statusText = "Đang kết nối Internet..."
        listener.onTunnelStateChanged(true, publicUrl, statusText)

        workerThread = Thread({
            val jsch = createJschWithEphemeralKey()
            var consecutiveFailures = 0
            while (running.get()) {
                if (!hasInternetConnection()) {
                    publicUrl = null
                    statusText = "Chờ kết nối mạng..."
                    listener.onTunnelStateChanged(true, null, statusText)
                    sleepQuietly(4000L)
                    continue
                }

                val custom = getCustomSshConfig()
                val usePrimaryPinggy = (consecutiveFailures < 2) || (consecutiveFailures % 2 == 0)
                val sessionStartMs = System.currentTimeMillis()
                try {
                    if (custom.isConfigured()) {
                        connectCustomTunnel(jsch, custom)
                    } else if (usePrimaryPinggy) {
                        connectFreeTunnel(jsch, host = "a.pinggy.io", port = 443, user = "qr", remotePort = 80)
                    } else {
                        connectFreeTunnel(jsch, host = "free.pinggy.io", port = 443, user = "qr", remotePort = 80)
                    }
                    if (System.currentTimeMillis() - sessionStartMs > 20_000L) {
                        consecutiveFailures = 0
                    } else {
                        consecutiveFailures++
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    consecutiveFailures++
                    val label = if (custom.isConfigured()) "custom" else if (usePrimaryPinggy) "a.pinggy" else "free.pinggy"
                    AppLogger.log("RemoteTunnel error ($label, fail#$consecutiveFailures): ${t.message}")
                    publicUrl = null
                    if (running.get()) {
                        statusText = "Lỗi (${t.message?.take(36) ?: "mạng"}), đang thử lại..."
                        listener.onTunnelStateChanged(true, null, statusText)
                    }
                }
                if (running.get()) {
                    val backoffMs = when {
                        consecutiveFailures <= 1 -> 4_000L
                        consecutiveFailures == 2 -> 8_000L
                        consecutiveFailures == 3 -> 15_000L
                        else -> 30_000L
                    }
                    sleepQuietly(backoffMs)
                }
            }
            publicUrl = null
            statusText = "TẮT"
            listener.onTunnelStateChanged(false, null, statusText)
        }, "RemoteTunnelManager").apply { start() }
    }

    fun stop() {
        running.set(false)
        try {
            activeSession?.disconnect()
        } catch (_: Throwable) {
        }
        activeSession = null
        workerThread?.interrupt()
        workerThread = null
        publicUrl = null
        statusText = "TẮT"
        listener.onTunnelStateChanged(false, null, statusText)
    }

    private fun createJschWithEphemeralKey(): JSch {
        val jsch = JSch()
        try {
            val kp = KeyPair.genKeyPair(jsch, KeyPair.RSA, 2048)
            val privOut = ByteArrayOutputStream()
            val pubOut = ByteArrayOutputStream()
            kp.writePrivateKey(privOut)
            kp.writePublicKey(pubOut, "yoloaicam")
            kp.dispose()
            jsch.addIdentity("ephemeral", privOut.toByteArray(), pubOut.toByteArray(), null)
        } catch (t: Throwable) {
            AppLogger.log("Ephemeral key gen warning: ${t.message}")
        }
        return jsch
    }

    private fun connectCustomTunnel(jsch: JSch, cfg: CustomSshConfig) {
        val session = jsch.getSession(cfg.username, cfg.host, cfg.port)
        activeSession = session
        if (cfg.password.isNotEmpty()) {
            @Suppress("DEPRECATION")
            session.setPassword(cfg.password)
        }
        session.setConfig(Properties().apply {
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", "password,keyboard-interactive,publickey")
        })
        session.serverAliveInterval = 15_000
        session.serverAliveCountMax = 3
        session.connect(12_000)
        session.setPortForwardingR(cfg.remotePort, "127.0.0.1", localPort)

        publicUrl = cfg.publicUrl
        statusText = "Online (Cố định)"
        AppLogger.log("RemoteTunnel connected (Custom): ${cfg.publicUrl}")
        listener.onTunnelStateChanged(true, cfg.publicUrl, statusText)

        while (running.get() && session.isConnected) {
            Thread.sleep(2000L)
        }
        session.disconnect()
        activeSession = null
    }

    private fun connectFreeTunnel(
        jsch: JSch,
        host: String,
        port: Int,
        user: String,
        remotePort: Int
    ) {
        val session = jsch.getSession(user, host, port)
        activeSession = session
        session.setConfig(Properties().apply {
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", "publickey,keyboard-interactive,password,none")
        })
        session.serverAliveInterval = 20_000
        session.serverAliveCountMax = 4
        session.connect(15_000)

        session.setPortForwardingR(remotePort, "127.0.0.1", localPort)
        val channel: Channel = if (host == "localhost.run") {
            (session.openChannel("exec") as ChannelExec).apply {
                setCommand("-- --output json")
                setPty(false)
            }
        } else {
            (session.openChannel("shell") as ChannelShell).apply {
                setPty(true)
                setPtyType("vt100")
            }
        }
        val inputStream = channel.inputStream
        channel.connect(10_000)

        val buf = ByteArray(2048)
        val acc = StringBuilder()
        val connectStartMs = System.currentTimeMillis()
        var urlAcquiredAtMs = 0L
        while (running.get() && session.isConnected && !channel.isClosed) {
            val now = System.currentTimeMillis()
            if (publicUrl != null && urlAcquiredAtMs > 0L && now - urlAcquiredAtMs > 52 * 60_000L) {
                AppLogger.log("RemoteTunnel proactive 52m rotate")
                break
            }
            if (inputStream.available() > 0) {
                val n = inputStream.read(buf)
                if (n < 0) break
                val chunk = String(buf, 0, n, Charsets.UTF_8)
                acc.append(chunk)
                if (acc.length > 8192) {
                    acc.delete(0, acc.length - 4096)
                }
                if (publicUrl == null) {
                    val foundUrl = extractTunnelUrl(acc.toString())
                    if (foundUrl != null) {
                        publicUrl = foundUrl
                        urlAcquiredAtMs = System.currentTimeMillis()
                        statusText = "Online"
                        AppLogger.log("RemoteTunnel connected: $foundUrl")
                        listener.onTunnelStateChanged(true, foundUrl, statusText)
                    }
                }
            } else {
                if (publicUrl == null && now - connectStartMs > 15_000L) {
                    throw IllegalStateException("Timeout lấy URL từ $host")
                }
                Thread.sleep(150L)
            }
        }

        channel.disconnect()
        session.disconnect()
        activeSession = null
    }

    private fun hasInternetConnection(): Boolean {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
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
