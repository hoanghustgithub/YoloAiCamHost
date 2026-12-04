package com.tontonyuta.yoloaicam

import android.content.Context

enum class AppRole(val label: String) {
    NONE("Chưa chọn"),
    HOST("Máy Host"),
    USER("Máy Xem (User)")
}

data class HostConnectionConfig(
    val deviceId: String = "",
    val directoryUrl: String = "",
    val lanUrl: String = "",
    val remoteUrl: String = "",
    val pin: String = ""
) {
    fun isConfigured(): Boolean = lanUrl.isNotBlank() || remoteUrl.isNotBlank() || (deviceId.isNotBlank() && directoryUrl.isNotBlank())

    fun toPairingJson(): String {
        fun esc(s: String) = s.trim().replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"id":"${esc(deviceId)}","dir":"${esc(directoryUrl)}","lan":"${esc(lanUrl)}","remote":"${esc(remoteUrl)}","pin":"${esc(pin)}"}"""
    }

    companion object {
        private fun extractJsonField(json: String, key: String): String {
            val regex = Regex(""""$key"\s*:\s*"([^"]*)"""")
            return regex.find(json)?.groupValues?.getOrNull(1)?.trim() ?: ""
        }

        fun fromInput(raw: String, fallbackPin: String = ""): HostConnectionConfig? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("{")) {
                val id = extractJsonField(trimmed, "id")
                val dir = extractJsonField(trimmed, "dir").trimEnd('/')
                val lan = extractJsonField(trimmed, "lan").trimEnd('/')
                val remote = extractJsonField(trimmed, "remote").trimEnd('/')
                val pin = extractJsonField(trimmed, "pin").ifEmpty { fallbackPin.trim() }
                return HostConnectionConfig(
                    deviceId = id,
                    directoryUrl = dir,
                    lanUrl = lan,
                    remoteUrl = remote,
                    pin = pin
                ).takeIf { it.isConfigured() }
            }
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                val clean = trimmed.trimEnd('/')
                val isLan = clean.startsWith("http://192.168.") ||
                    clean.startsWith("http://10.") ||
                    clean.startsWith("http://172.") ||
                    clean.startsWith("http://localhost") ||
                    clean.startsWith("http://127.0.0.1")
                return if (isLan) {
                    HostConnectionConfig(lanUrl = clean, remoteUrl = "", pin = fallbackPin.trim())
                } else {
                    HostConnectionConfig(lanUrl = "", remoteUrl = clean, pin = fallbackPin.trim())
                }
            }
            return null
        }
    }
}

/**
 * Pre-configured endpoint defaults for the dedicated Viewer APK so end users
 * can open the app and connect immediately without entering URLs or PINs.
 */
object DefaultViewerEndpoint {
    const val DEVICE_ID = CloudDirectoryClient.DEFAULT_DEVICE_ID
    const val DIRECTORY_URL = CloudDirectoryClient.DEFAULT_DIRECTORY_URL
    const val REMOTE_URL = ""
}

class AppRoleManager(context: Context) {
    private val prefs = context.getSharedPreferences("app_role_prefs", Context.MODE_PRIVATE)

    fun getRole(): AppRole {
        val name = prefs.getString("role", AppRole.NONE.name) ?: AppRole.NONE.name
        return AppRole.entries.firstOrNull { it.name == name } ?: AppRole.NONE
    }

    fun setRole(role: AppRole) {
        prefs.edit().putString("role", role.name).apply()
    }

    fun getHostConnection(): HostConnectionConfig {
        val savedDeviceId = prefs.getString("host_device_id", "") ?: ""
        val savedDirUrl = prefs.getString("host_directory_url", "") ?: ""
        val savedLanUrl = prefs.getString("host_lan_url", "") ?: ""
        val savedRemoteUrl = prefs.getString("host_remote_url", "") ?: ""
        return HostConnectionConfig(
            deviceId = savedDeviceId.ifBlank { DefaultViewerEndpoint.DEVICE_ID },
            directoryUrl = savedDirUrl.ifBlank { DefaultViewerEndpoint.DIRECTORY_URL },
            lanUrl = savedLanUrl,
            remoteUrl = savedRemoteUrl.ifBlank { DefaultViewerEndpoint.REMOTE_URL },
            pin = prefs.getString("host_pin", "") ?: ""
        )
    }

    fun saveHostConnection(cfg: HostConnectionConfig) {
        prefs.edit()
            .putString("host_device_id", cfg.deviceId.trim())
            .putString("host_directory_url", cfg.directoryUrl.trim().trimEnd('/'))
            .putString("host_lan_url", cfg.lanUrl.trim().trimEnd('/'))
            .putString("host_remote_url", cfg.remoteUrl.trim().trimEnd('/'))
            .putString("host_pin", cfg.pin.trim())
            .apply()
    }
}
