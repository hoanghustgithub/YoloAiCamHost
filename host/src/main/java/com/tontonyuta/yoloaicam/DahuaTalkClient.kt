package com.tontonyuta.yoloaicam

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class BackchannelTrackInfo(
    val controlUrl: String,
    val payloadType: Int, // 8 = PCMA (G.711A), 0 = PCMU (G.711U)
    val sampleRate: Int = 8000
)

object G711Codec {
    /**
     * Downsamples 16kHz 16-bit little-endian mono PCM to 8kHz and encodes as G.711 A-law (PCMA) or u-law (PCMU).
     */
    fun encode16kPcmToG711(pcm16kBytes: ByteArray, payloadType: Int): ByteArray {
        val sampleCount16k = pcm16kBytes.size / 2
        val outCount = sampleCount16k / 2
        if (outCount <= 0) return ByteArray(0)
        val out = ByteArray(outCount)
        val bb = ByteBuffer.wrap(pcm16kBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outCount) {
            val s1 = bb.getShort(i * 4).toInt()
            val s2 = bb.getShort(i * 4 + 2).toInt()
            val avg = ((s1 + s2) / 2).toShort()
            out[i] = if (payloadType == 0) linearToUlaw(avg) else linearToAlaw(avg)
        }
        return out
    }

    fun linearToAlaw(sample: Short): Byte {
        var pcm = sample.toInt()
        val mask: Int
        if (pcm >= 0) {
            mask = 0xD5
        } else {
            mask = 0x55
            pcm = -pcm - 1
        }
        if (pcm > 32767) pcm = 32767
        val seg = when {
            pcm >= 16384 -> 7
            pcm >= 8192 -> 6
            pcm >= 4096 -> 5
            pcm >= 2048 -> 4
            pcm >= 1024 -> 3
            pcm >= 512 -> 2
            pcm >= 256 -> 1
            else -> 0
        }
        val aval = if (seg == 0) {
            (pcm shr 4) and 0x0F
        } else {
            (seg shl 4) or ((pcm shr (seg + 3)) and 0x0F)
        }
        return (aval xor mask).toByte()
    }

    fun linearToUlaw(sample: Short): Byte {
        var pcm = sample.toInt()
        val sign: Int
        if (pcm < 0) {
            sign = 0x80
            pcm = -pcm
        } else {
            sign = 0x00
        }
        if (pcm > 32635) pcm = 32635
        pcm += 132
        var seg = 7
        var mask = 0x4000
        while (seg > 0 && (pcm and mask) == 0) {
            seg--
            mask = mask shr 1
        }
        val mant = (pcm shr (seg + 3)) and 0x0F
        return ((sign or (seg shl 4) or mant) xor 0xFF).toByte()
    }
}

object RtspBackchannelParser {
    fun parseBackchannelTrack(sdp: String, baseRtspUrl: String): BackchannelTrackInfo? {
        val lines = sdp.replace("\r\n", "\n").split("\n")
        var inAudioSection = false
        var isSendOnly = false
        var payloadType = 8
        var control: String? = null
        var sampleRate = 8000

        fun finalizeSection(): BackchannelTrackInfo? {
            if (inAudioSection && isSendOnly && !control.isNullOrBlank()) {
                val resolvedControl = resolveControlUrl(baseRtspUrl, control!!)
                return BackchannelTrackInfo(resolvedControl, payloadType, sampleRate)
            }
            return null
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("m=")) {
                finalizeSection()?.let { return it }
                inAudioSection = line.startsWith("m=audio ")
                isSendOnly = false
                control = null
                sampleRate = 8000
                if (inAudioSection) {
                    val parts = line.split(Regex("\\s+"))
                    val pts = parts.drop(3).mapNotNull { it.toIntOrNull() }
                    payloadType = when {
                        8 in pts -> 8
                        0 in pts -> 0
                        pts.isNotEmpty() -> pts.first()
                        else -> 8
                    }
                }
            } else if (inAudioSection) {
                when {
                    line == "a=sendonly" -> isSendOnly = true
                    line.startsWith("a=control:") -> control = line.removePrefix("a=control:").trim()
                    line.startsWith("a=rtpmap:") -> {
                        val rest = line.removePrefix("a=rtpmap:")
                        val pt = rest.substringBefore(" ").toIntOrNull()
                        val codecInfo = rest.substringAfter(" ", "")
                        if (codecInfo.contains("PCMU", ignoreCase = true) && payloadType != 8 && pt != null) {
                            payloadType = pt
                        } else if (codecInfo.contains("PCMA", ignoreCase = true) && pt != null) {
                            payloadType = pt
                        }
                        val rate = codecInfo.substringAfter("/", "").substringBefore("/").toIntOrNull()
                        if (rate != null && rate > 0) sampleRate = rate
                    }
                }
            }
        }
        return finalizeSection()
    }

    private fun resolveControlUrl(baseUrl: String, control: String): String {
        if (control.startsWith("rtsp://", ignoreCase = true)) return control
        val cleanBase = baseUrl.trimEnd('/')
        return if (control.startsWith("/")) {
            val hostEnd = cleanBase.indexOf('/', startIndex = "rtsp://".length)
            val root = if (hostEnd > 0) cleanBase.substring(0, hostEnd) else cleanBase
            root + control
        } else {
            "$cleanBase/$control"
        }
    }
}

/**
 * Streams 2-way talk audio directly to the Dahua camera speaker (e.g. Dahua H3I)
 * using ONVIF/RTSP Audio Backchannel over TCP interleaved RTP (G.711A / G.711U).
 */
class DahuaTalkClient(
    private val configProvider: () -> DahuaConfig
) {
    private val queue = ArrayBlockingQueue<ByteArray>(16)
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun pushPcm16k(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        val cfg = configProvider()
        if (!cfg.isConfigured()) return
        ensureStarted()
        while (!queue.offer(pcmBytes)) {
            queue.poll()
        }
    }

    @Synchronized
    private fun ensureStarted() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({
            runSessionLoop()
        }, "DahuaTalkBackchannel").apply { start() }
    }

    private fun runSessionLoop() {
        var socket: Socket? = null
        try {
            while (running.get()) {
                val firstChunk = queue.poll(4000L, TimeUnit.MILLISECONDS)
                if (firstChunk == null) {
                    socket?.let {
                        try { it.close() } catch (_: Throwable) {}
                    }
                    socket = null
                    continue
                }

                val cfg = configProvider()
                if (!cfg.isConfigured()) continue
                val host = cfg.ip.trim()
                val port = cfg.rtspPort
                val baseRtsp = "rtsp://$host:$port/cam/realmonitor?channel=${cfg.channel}&subtype=1"

                try {
                    val sock = Socket(host, port).apply { soTimeout = 4000 }
                    socket = sock
                    val rawIn = BufferedInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()

                    val track = setupBackchannel(rawIn, out, baseRtsp, cfg.username.trim(), cfg.password)
                    if (track == null) {
                        AppLogger.log("DahuaTalk: Camera does not advertise RTSP backchannel")
                        sock.close()
                        socket = null
                        queue.clear()
                        Thread.sleep(2000L)
                        continue
                    }

                    AppLogger.log("DahuaTalk: Backchannel ready (PT=${track.payloadType}, ${track.sampleRate}Hz)")
                    var seq = 1
                    var timestamp = 0L
                    val ssrc = 0x5943414D

                    fun sendPcmChunk(pcm16k: ByteArray) {
                        val g711 = G711Codec.encode16kPcmToG711(pcm16k, track.payloadType)
                        var offset = 0
                        while (offset < g711.size && running.get()) {
                            val sliceLen = minOf(160, g711.size - offset)
                            val rtp = buildRtpPacket(
                                payloadType = track.payloadType,
                                seq = seq++,
                                timestamp = timestamp,
                                ssrc = ssrc,
                                payload = g711,
                                offset = offset,
                                len = sliceLen
                            )
                            val frame = ByteArray(4 + rtp.size)
                            frame[0] = '$'.code.toByte()
                            frame[1] = 0
                            frame[2] = ((rtp.size shr 8) and 0xFF).toByte()
                            frame[3] = (rtp.size and 0xFF).toByte()
                            System.arraycopy(rtp, 0, frame, 4, rtp.size)
                            out.write(frame)
                            timestamp += sliceLen
                            offset += sliceLen
                        }
                        out.flush()
                    }

                    sendPcmChunk(firstChunk)
                    while (running.get()) {
                        val next = queue.poll(3500L, TimeUnit.MILLISECONDS) ?: break
                        sendPcmChunk(next)
                    }
                    try { sock.close() } catch (_: Throwable) {}
                    socket = null
                } catch (t: Throwable) {
                    AppLogger.log("DahuaTalk error: ${t.message}")
                    try { socket?.close() } catch (_: Throwable) {}
                    socket = null
                    Thread.sleep(1000L)
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            running.set(false)
            try { socket?.close() } catch (_: Throwable) {}
        }
    }

    private fun setupBackchannel(
        rawIn: BufferedInputStream,
        out: OutputStream,
        baseRtsp: String,
        user: String,
        pass: String
    ): BackchannelTrackInfo? {
        var cseq = 1
        var wwwAuth: String? = null

        fun sendRtsp(method: String, url: String, extraHeaders: List<String> = emptyList()): Pair<Int, Map<String, String>> {
            val sb = StringBuilder()
            sb.append("$method $url RTSP/1.0\r\n")
            sb.append("CSeq: ${cseq++}\r\n")
            sb.append("User-Agent: YoloAiCam/1.0\r\n")
            for (h in extraHeaders) sb.append("$h\r\n")
            wwwAuth?.let { challenge ->
                DahuaAuthHelper.buildDigestAuthorization(method, url, user, pass, challenge)?.let { auth ->
                    sb.append("Authorization: $auth\r\n")
                }
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return readRtspResponse(rawIn)
        }

        var (code, headers) = sendRtsp("DESCRIBE", baseRtsp, listOf("Require: www.onvif.org/ver20/backchannel", "Accept: application/sdp"))
        if (code == 401) {
            wwwAuth = headers["www-authenticate"] ?: return null
            val res = sendRtsp("DESCRIBE", baseRtsp, listOf("Require: www.onvif.org/ver20/backchannel", "Accept: application/sdp"))
            code = res.first
            headers = res.second
        }
        if (code != 200) return null
        val sdp = headers["_body"] ?: ""
        val track = RtspBackchannelParser.parseBackchannelTrack(sdp, baseRtsp) ?: return null

        val setupRes = sendRtsp(
            "SETUP",
            track.controlUrl,
            listOf(
                "Require: www.onvif.org/ver20/backchannel",
                "Transport: RTP/AVP/TCP;unicast;interleaved=0-1"
            )
        )
        if (setupRes.first != 200) return null
        val sessionId = setupRes.second["session"]?.substringBefore(";")?.trim()

        val playHeaders = mutableListOf("Require: www.onvif.org/ver20/backchannel")
        if (!sessionId.isNullOrBlank()) playHeaders.add("Session: $sessionId")
        val playRes = sendRtsp("PLAY", baseRtsp, playHeaders)
        if (playRes.first != 200) return null
        return track
    }

    private fun readRtspResponse(rawIn: BufferedInputStream): Pair<Int, Map<String, String>> {
        val statusLine = readAsciiLine(rawIn) ?: return 0 to emptyMap()
        val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
        val headers = HashMap<String, String>()
        var contentLength = 0
        while (true) {
            val line = readAsciiLine(rawIn) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val k = line.substring(0, idx).trim().lowercase()
                val v = line.substring(idx + 1).trim()
                headers[k] = v
                if (k == "content-length") {
                    contentLength = v.toIntOrNull() ?: 0
                }
            }
        }
        if (contentLength > 0 && contentLength <= 65536) {
            val bodyBytes = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = rawIn.read(bodyBytes, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            headers["_body"] = String(bodyBytes, 0, read, Charsets.UTF_8)
        }
        return code to headers
    }

    private fun readAsciiLine(rawIn: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = rawIn.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("ISO-8859-1")
    }

    private fun buildRtpPacket(
        payloadType: Int,
        seq: Int,
        timestamp: Long,
        ssrc: Int,
        payload: ByteArray,
        offset: Int,
        len: Int
    ): ByteArray {
        val pkt = ByteArray(12 + len)
        pkt[0] = 0x80.toByte()
        pkt[1] = (payloadType and 0x7F).toByte()
        pkt[2] = ((seq shr 8) and 0xFF).toByte()
        pkt[3] = (seq and 0xFF).toByte()
        pkt[4] = ((timestamp shr 24) and 0xFF).toByte()
        pkt[5] = ((timestamp shr 16) and 0xFF).toByte()
        pkt[6] = ((timestamp shr 8) and 0xFF).toByte()
        pkt[7] = (timestamp and 0xFF).toByte()
        pkt[8] = ((ssrc shr 24) and 0xFF).toByte()
        pkt[9] = ((ssrc shr 16) and 0xFF).toByte()
        pkt[10] = ((ssrc shr 8) and 0xFF).toByte()
        pkt[11] = (ssrc and 0xFF).toByte()
        System.arraycopy(payload, offset, pkt, 12, len)
        return pkt
    }

    fun release() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        queue.clear()
    }
}
