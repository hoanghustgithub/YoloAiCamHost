package com.tontonyuta.yoloaicam

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class RemoteVersionInfo(
    val versionCode: Long,
    val versionName: String,
    val apkFileName: String
)

object UpdateMetadataParser {
    private val codeRegex = Regex(""""versionCode"\s*:\s*(\d+)""")
    private val nameRegex = Regex(""""versionName"\s*:\s*"([^"]+)"""")
    private val apkRegex = Regex(""""apkFile"\s*:\s*"([^"]+)"""")
    private val hostApkRegex = Regex(""""hostApkFile"\s*:\s*"([^"]+)"""")
    private val viewerApkRegex = Regex(""""viewerApkFile"\s*:\s*"([^"]+)"""")

    fun parse(jsonText: String, isViewer: Boolean = false): RemoteVersionInfo? {
        val code = codeRegex.find(jsonText)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return null
        if (code <= 0L) return null
        val name = nameRegex.find(jsonText)?.groupValues?.getOrNull(1) ?: code.toString()
        val specificApk = if (isViewer) {
            viewerApkRegex.find(jsonText)?.groupValues?.getOrNull(1)
        } else {
            hostApkRegex.find(jsonText)?.groupValues?.getOrNull(1)
        }
        val fallbackApk = apkRegex.find(jsonText)?.groupValues?.getOrNull(1)
            ?: if (isViewer) "viewer-debug.apk" else "host-debug.apk"
        return RemoteVersionInfo(
            versionCode = code,
            versionName = name,
            apkFileName = specificApk ?: fallbackApk
        )
    }

    fun isUpdateAvailable(remoteCode: Long, localCode: Long): Boolean {
        return remoteCode > localCode
    }
}

class AppUpdater(private val context: Context) {
    companion object {
        const val DEFAULT_SERVER_URL =
            "https://github.com/hoanghustgithub/YoloAiCam-Releases/releases/latest/download"
        private const val LEGACY_LOCAL_URL = "http://192.168.1.77:8765"
    }

    private val prefs = context.getSharedPreferences("updater_prefs", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()
    private val isViewerApp: Boolean = context.packageName.endsWith(".viewer")

    fun getServerUrl(): String {
        val saved = prefs.getString("server_url", null)
        return if (saved.isNullOrBlank() || saved == LEGACY_LOCAL_URL) {
            DEFAULT_SERVER_URL
        } else {
            saved
        }
    }

    fun saveServerUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        if (cleaned.isNotEmpty()) {
            prefs.edit().putString("server_url", cleaned).apply()
        }
    }

    fun getCurrentVersion(): Pair<Long, String> {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return Pair(code, info.versionName ?: "1.0")
    }

    fun checkUpdateMetadata(
        onAvailable: (RemoteVersionInfo) -> Unit,
        onUpToDate: (Long, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val baseUrl = getServerUrl()
        executor.execute {
            try {
                val versionJson = fetchText("$baseUrl/version.json")
                val remote = UpdateMetadataParser.parse(versionJson, isViewer = isViewerApp)
                    ?: throw IllegalStateException("Không đọc được version.json")
                val (localCode, localName) = getCurrentVersion()
                if (UpdateMetadataParser.isUpdateAvailable(remote.versionCode, localCode)) {
                    onAvailable(remote)
                } else {
                    onUpToDate(localCode, localName)
                }
            } catch (t: Throwable) {
                onError("Lỗi kiểm tra cập nhật: ${t.message}")
            }
        }
    }

    fun checkAndDownload(
        forceDownload: Boolean = false,
        onProgress: ((Int) -> Unit)? = null,
        onStatus: (String) -> Unit,
        onReadyToInstall: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        val baseUrl = getServerUrl()
        executor.execute {
            try {
                onStatus("Đang kiểm tra phiên bản từ $baseUrl...")
                val versionJson = fetchText("$baseUrl/version.json")
                val remote = UpdateMetadataParser.parse(versionJson, isViewer = isViewerApp)
                    ?: throw IllegalStateException("Không đọc được version.json")

                val (localCode, localName) = getCurrentVersion()
                if (!forceDownload && !UpdateMetadataParser.isUpdateAvailable(remote.versionCode, localCode)) {
                    onStatus("Đang ở bản mới nhất: v$localName (code $localCode)")
                    return@execute
                }

                onStatus("Đang tải v${remote.versionName} (${remote.apkFileName})...")
                val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updatesDir, remote.apkFileName)
                downloadFile("$baseUrl/${remote.apkFileName}", apkFile) { pct ->
                    onProgress?.invoke(pct)
                    onStatus("Đang tải bản mới v${remote.versionName}: $pct%")
                }

                AppLogger.log("Downloaded APK update v${remote.versionName} (${apkFile.length()} bytes)")
                onReadyToInstall(apkFile)
            } catch (t: Throwable) {
                AppLogger.logError("AppUpdater", t)
                onError("Lỗi cập nhật: ${t.message}")
            }
        }
    }

    fun launchInstaller(apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun fetchText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "YoloAiCam/1.0")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            return conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(urlStr: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("User-Agent", "YoloAiCam/1.0")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt()
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
