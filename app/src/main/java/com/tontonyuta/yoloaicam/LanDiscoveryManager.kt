package com.tontonyuta.yoloaicam

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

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
            if (parsed.lanUrl.isBlank()) return null
            DiscoveredHost(
                deviceId = parsed.deviceId,
                lanUrl = parsed.lanUrl,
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
}
