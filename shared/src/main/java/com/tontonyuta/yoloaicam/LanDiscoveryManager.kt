package com.tontonyuta.yoloaicam

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class DiscoveredHost(
    val deviceId: String,
    val lanUrl: String,
    val remoteUrl: String
)

/**
 * Zero-config UDP broadcast discovery on LAN (port 8888) so a User device
 * on the same Wi-Fi automatically finds the Host without scanning QR codes.
 */
object LanDiscoveryManager {
    const val DISCOVERY_PORT = 8888
    private const val MAGIC_QUERY = "YCAM_DISCOVER_V1"

    private val responderRunning = AtomicBoolean(false)
    private var responderSocket: DatagramSocket? = null
    private var responderThread: Thread? = null

    fun startHostResponder(
        deviceIdProvider: () -> String,
        lanUrlProvider: () -> String,
        remoteUrlProvider: () -> String?
    ) {
        if (!responderRunning.compareAndSet(false, true)) return
        responderThread = Thread({
            try {
                val socket = DatagramSocket(DISCOVERY_PORT).apply {
                    broadcast = true
                    reuseAddress = true
                }
                responderSocket = socket
                val buf = ByteArray(512)
                while (responderRunning.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg == MAGIC_QUERY) {
                        val payload = HostConnectionConfig(
                            deviceId = deviceIdProvider(),
                            lanUrl = lanUrlProvider(),
                            remoteUrl = remoteUrlProvider() ?: ""
                        ).toPairingJson().toByteArray(Charsets.UTF_8)
                        val reply = DatagramPacket(payload, payload.size, packet.address, packet.port)
                        socket.send(reply)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                stopHostResponder()
            }
        }, "LanDiscoveryResponder").apply { start() }
    }

    fun stopHostResponder() {
        responderRunning.set(false)
        try {
            responderSocket?.close()
        } catch (_: Throwable) {
        }
        responderSocket = null
        responderThread = null
    }

    fun discoverHostInLan(timeoutMs: Int = 1500): DiscoveredHost? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = timeoutMs
            }
            val queryBytes = MAGIC_QUERY.toByteArray(Charsets.UTF_8)
            val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        ia.broadcast?.let { targets.add(it) }
                    }
                }
            } catch (_: Throwable) {
            }
            for (addr in targets) {
                try {
                    socket.send(DatagramPacket(queryBytes, queryBytes.size, addr, DISCOVERY_PORT))
                } catch (_: Throwable) {
                }
            }

            val recvBuf = ByteArray(2048)
            val replyPacket = DatagramPacket(recvBuf, recvBuf.size)
            socket.receive(replyPacket)
            val text = String(replyPacket.data, 0, replyPacket.length, Charsets.UTF_8)
            val parsed = HostConnectionConfig.fromInput(text) ?: return null
            val senderIp = replyPacket.address?.hostAddress
            val resolvedLanUrl = if (
                (parsed.lanUrl.isBlank() || parsed.lanUrl.contains("127.0.0.1") || parsed.lanUrl.contains("localhost")) &&
                !senderIp.isNullOrBlank()
            ) {
                "http://$senderIp:8080"
            } else {
                parsed.lanUrl
            }
            if (resolvedLanUrl.isBlank()) return null
            DiscoveredHost(
                deviceId = parsed.deviceId,
                lanUrl = resolvedLanUrl,
                remoteUrl = parsed.remoteUrl
            )
        } catch (_: Throwable) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Fallback LAN discovery when UDP broadcast is blocked by the router or Android Wi-Fi stack:
     * scans the local /24 subnet on port 8080 in parallel and verifies /status.
     */
    fun scanLanSubnetForHost(port: Int = 8080, connectTimeoutMs: Int = 180): DiscoveredHost? {
        val prefixes = collectLocalIpv4Prefixes()
        if (prefixes.isEmpty()) return null

        val found = AtomicReference<DiscoveredHost?>(null)
        val pool = Executors.newFixedThreadPool(64)
        try {
            for (prefix in prefixes) {
                for (hostNum in 1..254) {
                    val ip = "$prefix.$hostNum"
                    pool.execute {
                        if (found.get() != null) return@execute
                        if (!isTcpPortOpen(ip, port, connectTimeoutMs)) return@execute
                        val baseUrl = "http://$ip:$port"
                        if (isYoloHostStatus(baseUrl)) {
                            found.compareAndSet(
                                null,
                                DiscoveredHost(deviceId = "", lanUrl = baseUrl, remoteUrl = "")
                            )
                        }
                    }
                }
            }
            pool.shutdown()
            pool.awaitTermination(2500L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        } finally {
            pool.shutdownNow()
        }
        return found.get()
    }

    private fun collectLocalIpv4Prefixes(): List<String> {
        val wifiOrEth = linkedSetOf<String>()
        val otherLan = linkedSetOf<String>()
        val ignoredIfaces = listOf("rmnet", "ccmni", "pdp", "tun", "tap", "ppp", "dummy", "v4-")
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = (iface.name ?: "").lowercase()
                if (ignoredIfaces.any { name.contains(it) }) continue
                val isWifiOrEth = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap") || name.startsWith("en")
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
                            if (isWifiOrEth) wifiOrEth.add(prefix) else otherLan.add(prefix)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return (wifiOrEth + otherLan).toList()
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        val sock = Socket()
        return try {
            sock.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun isYoloHostStatus(baseUrl: String): Boolean {
        val conn = (URL("$baseUrl/status").openConnection() as HttpURLConnection)
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 600
            conn.readTimeout = 600
            if (conn.responseCode !in 200..299) return false
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            body.contains("\"fps\"") && body.contains("\"state\"")
        } catch (_: Throwable) {
            false
        } finally {
            conn.disconnect()
        }
    }
}
