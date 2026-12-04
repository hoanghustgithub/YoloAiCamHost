package com.tontonyuta.yoloaicam

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

object DvripCodec {
    const val HEADER_SIZE = 32
    const val CMD_LOGIN = 0xa0
    const val CMD_PTZ = 0x12

    fun md5Upper(s: String): String =
        MessageDigest.getInstance("MD5")
            .digest(s.toByteArray(Charsets.ISO_8859_1))
            .joinToString("") { "%02X".format(it) }

    fun gen1Hash(password: String): String {
        val d = MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.ISO_8859_1))
        val sb = StringBuilder()
        for (i in 0 until 16 step 2) {
            val v = ((d[i].toInt() and 0xff) + (d[i + 1].toInt() and 0xff)) % 62
            sb.append((if (v < 10) v + 48 else if (v < 36) v + 55 else v + 61).toChar())
        }
        return sb.toString()
    }

    fun header(cmd: Int, payloadLen: Int = 0): ByteArray = ByteArray(HEADER_SIZE).also {
        it[0] = cmd.toByte()
        it[4] = payloadLen.toByte()
        it[5] = (payloadLen shr 8).toByte()
        it[6] = (payloadLen shr 16).toByte()
        it[7] = (payloadLen shr 24).toByte()
    }

    fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)

    fun realmRequest(): ByteArray = header(CMD_LOGIN).also {
        it[1] = 0x01
        hexInto(it, 24, "050201010000a1aa")
    }

    fun loginRequest(user: String, password: String, realm: String, random: String): Pair<ByteArray, ByteArray> {
        val ha1 = md5Upper("$user:$realm:$password")
        val h2 = md5Upper("$user:$random:$ha1")
        val h1 = md5Upper(gen1Hash(password))
        val body = "$user&&$h2$h1".toByteArray(Charsets.ISO_8859_1)
        val h = header(CMD_LOGIN, body.size)
        h[1] = 0x05
        hexInto(h, 24, "050200080000a1aa")
        return h to body
    }

    fun ptzPacket(channel: Int, action: Int, speed: Int, stop: Boolean): ByteArray = header(CMD_PTZ).also {
        it[8] = if (stop) 1 else 0
        it[9] = channel.toByte()
        it[10] = action.toByte()
        if (!stop) {
            it[11] = 0
            it[12] = speed.toByte()
        }
    }

    fun directionToAction(direction: PtzDirection): Int = when (direction) {
        PtzDirection.UP -> 0
        PtzDirection.DOWN -> 1
        PtzDirection.LEFT -> 2
        PtzDirection.RIGHT -> 3
    }

    private fun hexInto(b: ByteArray, off: Int, hex: String) {
        for (i in 0 until hex.length / 2) {
            b[off + i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

class DahuaDvripPtzClient {
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: BufferedOutputStream? = null
    private var connectedKey: String? = null
    private var activeDirection: PtzDirection? = null
    private var activeSpeed: Int = 0

    @Synchronized
    fun startContinuous(cfg: DahuaConfig, direction: PtzDirection, speed: Int): Boolean {
        if (!cfg.isConfigured()) return false
        val clampedSpeed = speed.coerceIn(1, 8)
        if (activeDirection == direction && activeSpeed == clampedSpeed && socket?.isClosed == false) {
            return true
        }
        val key = "${cfg.ip.trim()}:${cfg.ptzPort}|${cfg.username.trim()}|${cfg.password}"
        for (attempt in 1..2) {
            try {
                if (socket == null || socket?.isClosed == true || connectedKey != key) {
                    close()
                    connectAndLogin(cfg.ip.trim(), cfg.ptzPort, cfg.username.trim(), cfg.password)
                    connectedKey = key
                }
                val out = output ?: throw IllegalStateException("Chưa kết nối 37777")
                val ch = (cfg.channel - 1).coerceAtLeast(0)
                activeDirection?.let { prev ->
                    if (prev != direction) {
                        out.write(DvripCodec.ptzPacket(ch, DvripCodec.directionToAction(prev), speed = 0, stop = true))
                    }
                }
                val action = DvripCodec.directionToAction(direction)
                out.write(DvripCodec.ptzPacket(ch, action, speed = clampedSpeed, stop = false))
                out.flush()
                activeDirection = direction
                activeSpeed = clampedSpeed
                return true
            } catch (t: Throwable) {
                close()
                if (attempt == 2) {
                    AppLogger.logError("DvripContinuousPtz", t)
                }
            }
        }
        return false
    }

    @Synchronized
    fun stopMovement(cfg: DahuaConfig) {
        val dir = activeDirection ?: return
        activeDirection = null
        activeSpeed = 0
        if (!cfg.isConfigured()) return
        try {
            val out = output ?: return
            val ch = (cfg.channel - 1).coerceAtLeast(0)
            out.write(DvripCodec.ptzPacket(ch, DvripCodec.directionToAction(dir), speed = 0, stop = true))
            out.flush()
        } catch (_: Throwable) {
            close()
        }
    }

    @Synchronized
    fun nudge(
        cfg: DahuaConfig,
        direction: PtzDirection,
        speed: Int = 5,
        durationMs: Long = 280L
    ): Pair<Boolean, String> {
        if (!cfg.isConfigured()) {
            return false to "Chưa cấu hình IP/Mật khẩu Dahua"
        }
        val key = "${cfg.ip.trim()}:${cfg.ptzPort}|${cfg.username.trim()}|${cfg.password}"
        for (attempt in 1..2) {
            try {
                if (socket == null || socket?.isClosed == true || connectedKey != key) {
                    close()
                    connectAndLogin(cfg.ip.trim(), cfg.ptzPort, cfg.username.trim(), cfg.password)
                    connectedKey = key
                }
                val out = output ?: throw IllegalStateException("Chưa kết nối 37777")
                val action = DvripCodec.directionToAction(direction)
                val ch = (cfg.channel - 1).coerceAtLeast(0)

                out.write(DvripCodec.ptzPacket(ch, action, speed = speed.coerceIn(1, 8), stop = false))
                out.flush()
                Thread.sleep(durationMs.coerceIn(80L, 600L))
                out.write(DvripCodec.ptzPacket(ch, action, speed = 0, stop = true))
                out.flush()
                return true to "Đã xoay ${direction.label}"
            } catch (t: Throwable) {
                close()
                if (attempt == 2) {
                    AppLogger.logError("DvripPtz", t)
                    return false to "Lỗi PTZ 37777: ${t.message}"
                }
            }
        }
        return false to "Lỗi PTZ 37777"
    }

    private fun connectAndLogin(host: String, port: Int, user: String, password: String) {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 4000)
        s.soTimeout = 5000
        val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
        val out = BufferedOutputStream(s.getOutputStream())

        out.write(DvripCodec.realmRequest())
        out.flush()
        val (_, challengeBody) = readPacket(inp)
        val kv = parseKv(String(challengeBody, Charsets.ISO_8859_1))
        val realm = kv["Realm"] ?: throw IllegalStateException("Không nhận được Realm từ camera")
        val random = kv["Random"] ?: throw IllegalStateException("Không nhận được Random từ camera")

        val (lh, lb) = DvripCodec.loginRequest(user, password, realm, random)
        out.write(lh)
        out.write(lb)
        out.flush()
        val (replyHeader, _) = readPacket(inp)
        val result = ((replyHeader[8].toInt() and 0xff) shl 8) or (replyHeader[9].toInt() and 0xff)
        if (result != 0x0008) {
            throw IllegalStateException("Đăng nhập 37777 thất bại (0x%04x)".format(result))
        }

        socket = s
        input = inp
        output = out
        AppLogger.log("DVRIP 37777 logged in to $host")
    }

    private fun readPacket(inp: DataInputStream): Pair<ByteArray, ByteArray> {
        val h = ByteArray(DvripCodec.HEADER_SIZE)
        inp.readFully(h)
        val len = DvripCodec.le32(h, 4).coerceIn(0, 1024 * 1024)
        val body = ByteArray(len)
        if (len > 0) inp.readFully(body)
        return h to body
    }

    private fun parseKv(text: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }

    @Synchronized
    fun close() {
        try { socket?.close() } catch (_: Throwable) {}
        socket = null
        input = null
        output = null
        connectedKey = null
        activeDirection = null
        activeSpeed = 0
    }
}
