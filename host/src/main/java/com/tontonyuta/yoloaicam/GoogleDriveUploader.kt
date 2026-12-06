package com.tontonyuta.yoloaicam

import android.content.Context
import android.util.Base64
import android.util.Base64OutputStream
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

object DrivePayloadHelper {
    fun base64Length(rawByteCount: Long): Long {
        if (rawByteCount <= 0L) return 0L
        return ((rawByteCount + 2L) / 3L) * 4L
    }
}

/**
 * Background uploader that pushes recorded MP4 clips to the user's 5TB Google Drive
 * via a pre-configured Google Apps Script Web App URL (zero setup on Host device).
 */
class GoogleDriveUploader(context: Context) {
    companion object {
        // Pre-configured Google Apps Script Web App URL for 5TB Google Drive storage:
        const val DEFAULT_APPS_SCRIPT_URL =
            "https://script.google.com/macros/s/AKfycbyWV-XsV36r_nccvPJGSQv1HYpK66cw35sBUXuIydkGS9jXgR2qfTLnTb1FFl-uPCaLLA/exec"
    }

    private val prefs = context.getSharedPreferences("gdrive_prefs", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()
    private val uploadedClips = CopyOnWriteArrayList<RecordedClip>()

    fun getScriptUrl(): String {
        val saved = prefs.getString("apps_script_url", "") ?: ""
        return saved.ifBlank { DEFAULT_APPS_SCRIPT_URL }.trim()
    }

    fun isConfigured(): Boolean = getScriptUrl().startsWith("https://")

    fun enqueueUpload(file: File) {
        val urlStr = getScriptUrl()
        if (!urlStr.startsWith("https://") || !file.exists()) return
        executor.execute {
            val delays = longArrayOf(5_000L, 15_000L)
            for (attempt in 0..delays.size) {
                try {
                    if (!file.exists()) return@execute
                    if (uploadInternal(urlStr, file)) return@execute
                } catch (t: Throwable) {
                    AppLogger.logError("DriveUpload(try=${attempt + 1})", t)
                }
                if (attempt < delays.size) {
                    try {
                        Thread.sleep(delays[attempt])
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                }
            }
        }
    }

    fun getUploadedClips(): List<RecordedClip> = uploadedClips.toList()

    fun refreshRemoteClipsAsync(clipsDir: File? = null) {
        val urlStr = getScriptUrl()
        if (!urlStr.startsWith("https://")) return
        executor.execute {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection)
            try {
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 8000
                conn.readTimeout = 10000
                if (conn.responseCode !in 200..299) return@execute
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONObject(text).optJSONArray("videos") ?: return@execute
                val list = mutableListOf<RecordedClip>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name")
                    val url = obj.optString("url")
                    if (name.isNotBlank() && url.isNotBlank()) {
                        list.add(
                            RecordedClip(
                                name = name,
                                label = obj.optString("label", name),
                                sizeKb = obj.optLong("sizeKb", 0L),
                                url = url
                            )
                        )
                    }
                }
                if (list.isNotEmpty()) {
                    uploadedClips.clear()
                    uploadedClips.addAll(list)
                }
            } catch (_: Throwable) {
            } finally {
                conn.disconnect()
            }
            if (clipsDir != null && clipsDir.exists()) {
                val uploadedSet = getUploadedNamesSet()
                val remoteNames = uploadedClips.map { it.name }.toSet()
                val pending = VideoClipStorage.listClips(clipsDir)
                    .filter { it.name !in uploadedSet && it.name !in remoteNames }
                    .take(10)
                for (clip in pending) {
                    val f = File(clipsDir, clip.name)
                    if (f.exists()) enqueueUpload(f)
                }
            }
        }
    }

    private fun getUploadedNamesSet(): Set<String> {
        return prefs.getStringSet("uploaded_names", emptySet()) ?: emptySet()
    }

    private fun markUploaded(name: String) {
        val next = getUploadedNamesSet().toMutableSet()
        next.add(name)
        if (next.size > 200) {
            val trimmed = next.sortedDescending().take(150).toSet()
            prefs.edit().putStringSet("uploaded_names", trimmed).apply()
        } else {
            prefs.edit().putStringSet("uploaded_names", next).apply()
        }
    }

    private fun uploadInternal(urlStr: String, file: File): Boolean {
        val rawLen = file.length()
        if (rawLen <= 0L) return true

        val safeName = file.name.replace("\\", "\\\\").replace("\"", "\\\"")
        val prefix = """{"filename":"$safeName","mimeType":"video/mp4","dataBase64":"""".toByteArray(Charsets.UTF_8)
        val suffix = """"}""".toByteArray(Charsets.UTF_8)
        val totalLen = prefix.size.toLong() + DrivePayloadHelper.base64Length(rawLen) + suffix.size.toLong()

        val conn = (URL(urlStr).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 12_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setFixedLengthStreamingMode(totalLen)
            conn.outputStream.use { rawOut ->
                rawOut.write(prefix)
                val nonClosing = object : FilterOutputStream(rawOut) {
                    override fun close() {
                        flush()
                    }
                }
                Base64OutputStream(nonClosing, Base64.NO_WRAP).use { b64Out ->
                    FileInputStream(file).use { fis ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            b64Out.write(buf, 0, n)
                        }
                    }
                }
                rawOut.write(suffix)
                rawOut.flush()
            }

            val code = conn.responseCode
            val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code in 200..299) {
                val obj = JSONObject(resp)
                if (obj.optBoolean("ok", false)) {
                    val driveUrl = obj.optString("url", "")
                    val sizeKb = obj.optLong("sizeKb", (rawLen / 1024L).coerceAtLeast(1L))
                    val clip = RecordedClip(
                        name = file.name,
                        label = VideoClipStorage.formatClipLabel(file.name, file.lastModified()),
                        sizeKb = sizeKb,
                        url = driveUrl
                    )
                    uploadedClips.removeAll { it.name == file.name }
                    uploadedClips.add(0, clip)
                    if (uploadedClips.size > 40) {
                        uploadedClips.removeAt(uploadedClips.lastIndex)
                    }
                    markUploaded(file.name)
                    AppLogger.log("Drive uploaded: ${file.name} (${sizeKb} KB)")
                    return true
                } else {
                    AppLogger.log("Drive upload failed: ${obj.optString("error")}")
                }
            } else {
                AppLogger.log("Drive upload HTTP $code: ${resp.take(120)}")
            }
            return false
        } finally {
            conn.disconnect()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
