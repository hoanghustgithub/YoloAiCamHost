package com.tontonyuta.yoloaicam

import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object OnvifSoapBuilder {
    fun buildPasswordDigest(nonceBytes: ByteArray, createdUtc: String, password: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(nonceBytes)
        md.update(createdUtc.toByteArray(Charsets.UTF_8))
        md.update(password.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(md.digest(), Base64.NO_WRAP)
    }

    fun buildContinuousMoveEnvelope(
        username: String,
        passwordDigest: String,
        nonceBase64: String,
        createdUtc: String,
        profileToken: String,
        pan: Float,
        tilt: Float
    ): String {
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope">
              <s:Header>
                <wsse:Security s:mustUnderstand="1" xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">
                  <wsse:UsernameToken>
                    <wsse:Username>$username</wsse:Username>
                    <wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">$passwordDigest</wsse:Password>
                    <wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">$nonceBase64</wsse:Nonce>
                    <wsu:Created>$createdUtc</wsu:Created>
                  </wsse:UsernameToken>
                </wsse:Security>
              </s:Header>
              <s:Body>
                <ContinuousMove xmlns="http://www.onvif.org/ver20/ptz/wsdl">
                  <ProfileToken>$profileToken</ProfileToken>
                  <Velocity>
                    <PanTilt x="$pan" y="$tilt" xmlns="http://www.onvif.org/ver10/schema"/>
                  </Velocity>
                </ContinuousMove>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildStopEnvelope(
        username: String,
        passwordDigest: String,
        nonceBase64: String,
        createdUtc: String,
        profileToken: String
    ): String {
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope">
              <s:Header>
                <wsse:Security s:mustUnderstand="1" xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">
                  <wsse:UsernameToken>
                    <wsse:Username>$username</wsse:Username>
                    <wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">$passwordDigest</wsse:Password>
                    <wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">$nonceBase64</wsse:Nonce>
                    <wsu:Created>$createdUtc</wsu:Created>
                  </wsse:UsernameToken>
                </wsse:Security>
              </s:Header>
              <s:Body>
                <Stop xmlns="http://www.onvif.org/ver20/ptz/wsdl">
                  <ProfileToken>$profileToken</ProfileToken>
                  <PanTilt>true</PanTilt>
                  <Zoom>false</Zoom>
                </Stop>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildPresetEnvelope(
        actionName: String, // "GotoPreset" or "SetPreset"
        username: String,
        passwordDigest: String,
        nonceBase64: String,
        createdUtc: String,
        profileToken: String,
        presetToken: String
    ): String {
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope">
              <s:Header>
                <wsse:Security s:mustUnderstand="1" xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">
                  <wsse:UsernameToken>
                    <wsse:Username>$username</wsse:Username>
                    <wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">$passwordDigest</wsse:Password>
                    <wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">$nonceBase64</wsse:Nonce>
                    <wsu:Created>$createdUtc</wsu:Created>
                  </wsse:UsernameToken>
                </wsse:Security>
              </s:Header>
              <s:Body>
                <$actionName xmlns="http://www.onvif.org/ver20/ptz/wsdl">
                  <ProfileToken>$profileToken</ProfileToken>
                  <PresetToken>$presetToken</PresetToken>
                </$actionName>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }
}

class OnvifPtzClient {
    private val random = SecureRandom()

    fun nudge(cfg: DahuaConfig, direction: PtzDirection): Pair<Boolean, String> {
        if (!cfg.isConfigured()) {
            return false to "Chưa cấu hình IP/Mật khẩu Dahua"
        }
        val ip = cfg.ip.trim()
        val ptzUrl = "http://$ip:${cfg.port}/onvif/ptz_service"
        val profileToken = "MediaProfile000"

        return try {
            val (nonce, nonceB64, created, digest) = createAuth(cfg.password)
            val moveXml = OnvifSoapBuilder.buildContinuousMoveEnvelope(
                cfg.username.trim(), digest, nonceB64, created, profileToken, direction.pan, direction.tilt
            )
            val moveRes = postSoap(ptzUrl, moveXml)
            if (!moveRes.first) {
                return false to "PTZ lỗi (${moveRes.second})"
            }
            Thread.sleep(320)
            val (_, stopNonceB64, stopCreated, stopDigest) = createAuth(cfg.password)
            val stopXml = OnvifSoapBuilder.buildStopEnvelope(
                cfg.username.trim(), stopDigest, stopNonceB64, stopCreated, profileToken
            )
            postSoap(ptzUrl, stopXml)
            true to "Đã xoay ${direction.label}"
        } catch (t: Throwable) {
            AppLogger.logError("OnvifPtz", t)
            false to "Lỗi PTZ: ${t.message}"
        }
    }

    fun setPreset(cfg: DahuaConfig, presetToken: String = "1"): Boolean = sendPreset("SetPreset", cfg, presetToken)

    fun gotoPreset(cfg: DahuaConfig, presetToken: String = "1"): Boolean = sendPreset("GotoPreset", cfg, presetToken)

    private fun sendPreset(action: String, cfg: DahuaConfig, presetToken: String): Boolean {
        if (!cfg.isConfigured()) return false
        val ptzUrl = "http://${cfg.ip.trim()}:${cfg.port}/onvif/ptz_service"
        return try {
            val (_, nonceB64, created, digest) = createAuth(cfg.password)
            val xml = OnvifSoapBuilder.buildPresetEnvelope(
                action, cfg.username.trim(), digest, nonceB64, created, "MediaProfile000", presetToken
            )
            postSoap(ptzUrl, xml).first
        } catch (_: Throwable) {
            false
        }
    }

    private data class AuthTokens(val nonce: ByteArray, val nonceB64: String, val created: String, val digest: String)

    private fun createAuth(password: String): AuthTokens {
        val nonce = ByteArray(16).also { random.nextBytes(it) }
        val nonceB64 = Base64.encodeToString(nonce, Base64.NO_WRAP)
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val created = sdf.format(Date())
        val digest = OnvifSoapBuilder.buildPasswordDigest(nonce, created, password)
        return AuthTokens(nonce, nonceB64, created, digest)
    }

    private fun postSoap(urlStr: String, xml: String): Pair<Boolean, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 3000
            readTimeout = 3000
            doOutput = true
            setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8")
        }
        return try {
            conn.outputStream.use { it.write(xml.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                true to "OK"
            } else {
                val err = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
                val reason = if (err.contains("NotAuthorized")) "ONVIF chưa bật/sai auth" else "HTTP $code"
                false to reason
            }
        } finally {
            conn.disconnect()
        }
    }
}
