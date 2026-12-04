package com.tontonyuta.yoloaicam

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local loopback RTSP proxy that handles Digest authentication transparently,
 * avoiding Media3 Uri parser issues when passwords contain '@' or other special characters.
 */
class RtspDigestProxy(
    private val targetHost: String,
    private val targetPort: Int,
    private val username: String,
    private val password: String
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    var localPort: Int = 0
        private set

    fun start(): Int {
        stop()
        val ss = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        localPort = ss.localPort
        running.set(true)
        acceptThread = Thread {
            while (running.get()) {
                try {
                    val client = ss.accept()
                    Thread { handleSession(client) }.start()
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { start() }
        return localPort
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread = null
    }

    private fun handleSession(client: Socket) {
        var upstream: Socket? = null
        try {
            upstream = Socket(targetHost, targetPort)
            val cIn = client.getInputStream()
            val cOut = client.getOutputStream()
            val uIn = upstream.getInputStream()
            val uOut = upstream.getOutputStream()

            var cachedChallenge: String? = null
            val lastRequestLock = Object()
            var lastMethod = "OPTIONS"
            var lastUri = "rtsp://$targetHost:$targetPort/"
            var lastRequestRaw = ""

            // Upstream -> Client pump (intercepts 401 to retry transparently)
            val upstreamPump = Thread {
                try {
                    while (running.get() && !upstream.isClosed && !client.isClosed) {
                        val firstByte = uIn.read()
                        if (firstByte == -1) break
                        if (firstByte == '$'.code) {
                            // RTP interleaved packet: '$' + channel(1) + length(2) + payload
                            val hdr = ByteArray(3)
                            if (!readFully(uIn, hdr)) break
                            val len = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                            val payload = ByteArray(len)
                            if (!readFully(uIn, payload)) break
                            synchronized(cOut) {
                                cOut.write(firstByte)
                                cOut.write(hdr)
                                cOut.write(payload)
                                cOut.flush()
                            }
                        } else {
                            val msgBytes = readRtspMessage(firstByte, uIn) ?: break
                            val msgText = msgBytes.toString(Charsets.ISO_8859_1)
                            if (msgText.startsWith("RTSP/1.0 401")) {
                                val challenge = extractHeader(msgText, "WWW-Authenticate")
                                if (challenge != null) {
                                    cachedChallenge = challenge
                                    val retryReq = synchronized(lastRequestLock) {
                                        injectAuthHeader(
                                            lastRequestRaw,
                                            DahuaAuthHelper.buildDigestAuthorization(
                                                lastMethod, lastUri, username, password, challenge
                                            )
                                        )
                                    }
                                    synchronized(uOut) {
                                        uOut.write(retryReq.toByteArray(Charsets.ISO_8859_1))
                                        uOut.flush()
                                    }
                                    continue
                                }
                            }
                            synchronized(cOut) {
                                cOut.write(msgBytes)
                                cOut.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            upstreamPump.start()

            // Client -> Upstream pump (rewrites 127.0.0.1:localPort -> targetHost:targetPort and injects Digest)
            while (running.get() && !client.isClosed && !upstream.isClosed) {
                val firstByte = cIn.read()
                if (firstByte == -1) break
                if (firstByte == '$'.code) {
                    val hdr = ByteArray(3)
                    if (!readFully(cIn, hdr)) break
                    val len = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val payload = ByteArray(len)
                    if (!readFully(cIn, payload)) break
                    synchronized(uOut) {
                        uOut.write(firstByte)
                        uOut.write(hdr)
                        uOut.write(payload)
                        uOut.flush()
                    }
                } else {
                    val msgBytes = readRtspMessage(firstByte, cIn) ?: break
                    val raw = msgBytes.toString(Charsets.ISO_8859_1)
                        .replace("127.0.0.1:$localPort", "$targetHost:$targetPort")
                    val firstLine = raw.substringBefore("\r\n").split(" ")
                    val method = firstLine.getOrNull(0) ?: "OPTIONS"
                    val uri = firstLine.getOrNull(1) ?: "rtsp://$targetHost:$targetPort/"

                    synchronized(lastRequestLock) {
                        lastMethod = method
                        lastUri = uri
                        lastRequestRaw = raw
                    }

                    val challenge = cachedChallenge
                    val outText = if (challenge != null) {
                        injectAuthHeader(
                            raw,
                            DahuaAuthHelper.buildDigestAuthorization(method, uri, username, password, challenge)
                        )
                    } else {
                        raw
                    }
                    synchronized(uOut) {
                        uOut.write(outText.toByteArray(Charsets.ISO_8859_1))
                        uOut.flush()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { upstream?.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    private fun readRtspMessage(firstByte: Int, input: InputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        baos.write(firstByte)
        var prev3 = 0
        var prev2 = 0
        var prev1 = firstByte
        while (true) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                break
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        val headersText = baos.toString("ISO-8859-1")
        val contentLen = extractHeader(headersText, "Content-Length")?.toIntOrNull() ?: 0
        if (contentLen > 0) {
            val body = ByteArray(contentLen)
            if (!readFully(input, body)) return null
            baos.write(body)
        }
        return baos.toByteArray()
    }

    companion object {
        fun extractHeader(message: String, headerName: String): String? {
            for (line in message.split("\r\n")) {
                if (line.startsWith("$headerName:", ignoreCase = true)) {
                    return line.substringAfter(":").trim()
                }
            }
            return null
        }

        fun injectAuthHeader(rawRequest: String, authHeader: String?): String {
            if (authHeader.isNullOrBlank()) return rawRequest
            val idx = rawRequest.indexOf("\r\n\r\n")
            if (idx < 0) return rawRequest
            val head = rawRequest.substring(0, idx)
            val tail = rawRequest.substring(idx)
            val filtered = head.split("\r\n")
                .filterNot { it.startsWith("Authorization:", ignoreCase = true) }
                .joinToString("\r\n")
            return "$filtered\r\nAuthorization: $authHeader$tail"
        }
    }
}
