package com.tontonyuta.yoloaicam

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

object DahuaNetworkScanner {

    fun extractSubnetPrefixes(localIps: List<String>): List<String> {
        return localIps
            .mapNotNull { ip ->
                val parts = ip.trim().split(".")
                if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}" else null
            }
            .distinct()
    }

    fun getLocalIpv4Addresses(): List<String> {
        val list = ArrayList<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return list
        for (intf in interfaces) {
            if (!intf.isUp || intf.isLoopback) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    addr.hostAddress?.let { list.add(it) }
                }
            }
        }
        return list
    }

    /**
     * Scan all active /24 subnets (including Android Hotspot & Wi-Fi) for Dahua RTSP (554) / Private (37777) ports.
     */
    fun findDahuaCameraIps(): List<String> {
        val localIps = getLocalIpv4Addresses()
        val prefixes = extractSubnetPrefixes(localIps)
        if (prefixes.isEmpty()) return emptyList()

        val pool = Executors.newFixedThreadPool(48)
        val tasks = ArrayList<Callable<String?>>()
        for (prefix in prefixes) {
            for (host in 2..254) {
                val ip = "$prefix.$host"
                if (ip in localIps) continue
                tasks.add(Callable {
                    if (isPortOpen(ip, 554, 250) || isPortOpen(ip, 37777, 250)) ip else null
                })
            }
        }

        val found = ArrayList<String>()
        try {
            val futures = pool.invokeAll(tasks)
            for (f in futures) {
                try {
                    f.get()?.let { found.add(it) }
                } catch (_: Exception) {
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return found
    }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
