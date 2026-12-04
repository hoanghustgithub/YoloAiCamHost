package com.tontonyuta.yoloaicam

import java.security.MessageDigest

enum class DahuaQuality(
    val subtype: Int,
    val width: Int,
    val height: Int,
    val label: String
) {
    SD_360P(subtype = 1, width = 640, height = 360, label = "360p"),
    HD_1080P(subtype = 0, width = 1920, height = 1080, label = "HD"),
    QHD_2K(subtype = 0, width = 2304, height = 1296, label = "2K");

    fun next(): DahuaQuality {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

data class DahuaConfig(
    val ip: String = "",
    val port: Int = 80,
    val username: String = "admin",
    val password: String = "",
    val channel: Int = 1,
    val remoteHost: String = "",
    val rtspPort: Int = 554,
    val remoteRtspPort: Int = 554,
    val ptzPort: Int = 37777,
    val remotePtzPort: Int = 37777
) {
    fun isConfigured(): Boolean =
        (ip.isNotBlank() || remoteHost.isNotBlank()) && username.isNotBlank() && password.isNotBlank()

    fun withRemoteEndpoint(): DahuaConfig {
        val host = remoteHost.trim()
        if (host.isEmpty()) return this
        return copy(
            ip = host,
            rtspPort = remoteRtspPort,
            ptzPort = remotePtzPort
        )
    }

    fun snapshotPath(): String = "/cgi-bin/snapshot.cgi?channel=$channel"

    fun snapshotUrl(): String = "http://${ip.trim()}:$port${snapshotPath()}"

    fun rtspUrl(quality: DahuaQuality = DahuaQuality.SD_360P): String {
        val encUser = java.net.URLEncoder.encode(username.trim(), "UTF-8")
        val encPass = java.net.URLEncoder.encode(password, "UTF-8")
        return "rtsp://$encUser:$encPass@${ip.trim()}:$rtspPort/cam/realmonitor?channel=$channel&subtype=${quality.subtype}"
    }
}

object DahuaAuthHelper {
    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun parseChallengeParams(header: String): Map<String, String> {
        val cleaned = header.trim().removePrefix("Digest ").removePrefix("digest ")
        val map = HashMap<String, String>()
        val regex = Regex("""(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))""")
        for (match in regex.findAll(cleaned)) {
            val key = match.groupValues[1]
            val valQuoted = match.groupValues[2]
            val valUnquoted = match.groupValues[3]
            map[key] = if (valQuoted.isNotEmpty()) valQuoted else valUnquoted
        }
        return map
    }

    fun buildDigestAuthorization(
        method: String,
        uri: String,
        username: String,
        password: String,
        wwwAuthenticate: String,
        cnonce: String = "0a4f113b",
        nc: String = "00000001"
    ): String? {
        val params = parseChallengeParams(wwwAuthenticate)
        val realm = params["realm"] ?: return null
        val nonce = params["nonce"] ?: return null
        val qopRaw = params["qop"]
        val qop = qopRaw?.split(",")?.map { it.trim() }?.firstOrNull { it == "auth" }

        val ha1 = md5Hex("$username:$realm:$password")
        val ha2 = md5Hex("$method:$uri")
        val response = if (qop != null) {
            md5Hex("$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
        } else {
            md5Hex("$ha1:$nonce:$ha2")
        }

        val sb = StringBuilder()
        sb.append("Digest username=\"$username\", ")
        sb.append("realm=\"$realm\", ")
        sb.append("nonce=\"$nonce\", ")
        sb.append("uri=\"$uri\", ")
        sb.append("response=\"$response\"")
        if (qop != null) {
            sb.append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
        }
        params["opaque"]?.let { sb.append(", opaque=\"$it\"") }
        return sb.toString()
    }
}
