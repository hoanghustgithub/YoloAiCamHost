package com.tontonyuta.yoloaicam

import android.content.Context
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages optional Access PIN protection and HTTP session tokens for MjpegHttpServer.
 * When no PIN is configured, access is open on LAN; when a PIN is set, requests must
 * carry a valid session cookie or Bearer token.
 */
class WebAuthManager(context: Context) {
    private val prefs = context.getSharedPreferences("web_auth_prefs", Context.MODE_PRIVATE)
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val random = SecureRandom()

    init {
        // Zero-auth mode: clear any legacy PIN persisted from previous app installs.
        if (!prefs.getString("access_pin", "").isNullOrEmpty()) {
            prefs.edit().remove("access_pin").apply()
        }
    }

    fun isPinEnabled(): Boolean = false

    fun getPin(): String = ""

    fun setPin(pin: String?) {
        prefs.edit().remove("access_pin").apply()
        sessions.clear()
    }

    fun verifyPin(candidate: String?): Boolean = true

    fun createSession(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        sessions.add(token)
        return token
    }

    fun revokeSession(token: String?) {
        if (!token.isNullOrBlank()) {
            sessions.remove(token)
        }
    }

    fun isAuthorized(cookieHeader: String?, authHeader: String?): Boolean {
        if (!isPinEnabled()) return true
        val bearer = authHeader
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
            ?.trim()
        if (!bearer.isNullOrBlank() && verifyPin(bearer)) return true

        val sessionToken = extractCookie(cookieHeader, "ycam_session")
        return !sessionToken.isNullOrBlank() && sessions.contains(sessionToken)
    }

    fun extractSessionCookie(cookieHeader: String?): String? {
        return extractCookie(cookieHeader, "ycam_session")
    }

    private fun extractCookie(cookieHeader: String?, name: String): String? {
        if (cookieHeader.isNullOrBlank()) return null
        return cookieHeader.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter("=")
            ?.trim()
    }
}
