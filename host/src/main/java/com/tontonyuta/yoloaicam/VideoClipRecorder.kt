package com.tontonyuta.yoloaicam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class RecordedClip(
    val name: String,
    val label: String,
    val sizeKb: Long,
    val url: String = ""
)

object VideoClipStorage {
    private const val MAX_CLIPS = 30
    private const val MAX_TOTAL_BYTES = 250L * 1024L * 1024L

    fun getClipsDir(context: Context): File {
        return File(context.filesDir, "clips").apply { mkdirs() }
    }

    fun listClips(clipsDir: File): List<RecordedClip> {
        val files = clipsDir.listFiles { f ->
            f.isFile && f.name.endsWith(".mp4") && !f.name.endsWith(".tmp.mp4") && f.length() > 1024L
        } ?: return emptyList()

        return files
            .sortedByDescending { it.lastModified() }
            .map { f ->
                RecordedClip(
                    name = f.name,
                    label = formatClipLabel(f.name, f.lastModified()),
                    sizeKb = (f.length() / 1024L).coerceAtLeast(1L)
                )
            }
    }

    fun pruneOldClips(clipsDir: File, maxClips: Int = MAX_CLIPS, maxTotalBytes: Long = MAX_TOTAL_BYTES) {
        val files = clipsDir.listFiles { f ->
            f.isFile && f.name.endsWith(".mp4") && !f.name.endsWith(".tmp.mp4")
        }?.sortedByDescending { it.lastModified() }?.toMutableList() ?: return

        while (files.size > maxClips) {
            val oldest = files.removeAt(files.lastIndex)
            oldest.delete()
        }
        var total = files.sumOf { it.length() }
        while (total > maxTotalBytes && files.size > 1) {
            val oldest = files.removeAt(files.lastIndex)
            total -= oldest.length()
            oldest.delete()
        }
    }

    fun resolveSafeClipFile(clipsDir: File, requestedName: String): File? {
        val clean = requestedName.substringAfterLast('/').substringAfterLast('\\')
        if (!clean.endsWith(".mp4") || clean.contains("..") || clean.endsWith(".tmp.mp4")) return null
        val file = File(clipsDir, clean)
        return if (file.exists() && file.isFile) file else null
    }

    fun formatClipLabel(fileName: String, lastModifiedMs: Long): String {
        val match = Regex("""clip_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})\.mp4""").find(fileName)
        if (match != null) {
            val (_, mm, dd, hh, min, ss) = match.destructured
            return "$hh:$min:$ss $dd/$mm"
        }
        return SimpleDateFormat("HH:mm:ss dd/MM", Locale.getDefault()).format(Date(lastModifiedMs))
    }
}

/**
 * Records hardware-encoded H.264 MP4 clips onto the Host when motion or people are detected,
 * rotating every 20 seconds and automatically finalizing after 4 seconds of idle.
 */
class VideoClipRecorder(
    context: Context,
    private val onClipSaved: ((File) -> Unit)? = null
) {
    private val clipsDir = VideoClipStorage.getClipsDir(context)
    private val executor = Executors.newSingleThreadExecutor()
    private val active = AtomicBoolean(false)

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var tempFile: File? = null
    private var finalFile: File? = null

    private var encW = 0
    private var encH = 0
    private var clipStartMs = 0L
    private var lastFramePushMs = 0L
    private var lastActivityMs = 0L

    companion object {
        private const val MAX_CLIP_DURATION_MS = 120_000L
        private const val IDLE_STOP_MS = 15_000L
        private const val MIN_FRAME_INTERVAL_MS = 95L
        private const val MAX_CLIP_BYTES = 26L * 1024L * 1024L
    }

    fun onFrame(bitmap: Bitmap, hasActivity: Boolean) {
        val now = System.currentTimeMillis()
        if (hasActivity) {
            lastActivityMs = now
        }
        if (!active.get() && !hasActivity) {
            return
        }
        if (active.get() && !hasActivity && (now - lastActivityMs > IDLE_STOP_MS)) {
            executor.execute { finishCurrentClip() }
            return
        }
        if (now - lastFramePushMs < MIN_FRAME_INTERVAL_MS) {
            return
        }
        lastFramePushMs = now

        val copy = try {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            return
        }

        executor.execute {
            try {
                encodeBitmapInternal(copy, now)
            } catch (t: Throwable) {
                AppLogger.logError("VideoClipRecorder", t)
                abortCurrentClip()
            } finally {
                if (!copy.isRecycled) {
                    copy.recycle()
                }
            }
        }
    }

    fun listClips(): List<RecordedClip> = VideoClipStorage.listClips(clipsDir)

    fun getClipFile(name: String): File? = VideoClipStorage.resolveSafeClipFile(clipsDir, name)

    fun stopAndRelease() {
        executor.execute { finishCurrentClip() }
        executor.shutdown()
    }

    private fun encodeBitmapInternal(bitmap: Bitmap, nowMs: Long) {
        val targetW = ((bitmap.width.coerceAtMost(1280)) / 2) * 2
        val targetH = ((bitmap.height.coerceAtMost(720)) / 2) * 2
        if (targetW < 64 || targetH < 64) return

        val fileTooLarge = (tempFile?.length() ?: 0L) >= MAX_CLIP_BYTES
        if (active.get() && (nowMs - clipStartMs >= MAX_CLIP_DURATION_MS || fileTooLarge || targetW != encW || targetH != encH)) {
            finishCurrentClip()
        }

        if (!active.get()) {
            if (!startNewClip(targetW, targetH, nowMs)) return
        }

        val surf = inputSurface ?: return
        val canvas = surf.lockCanvas(null)
        try {
            canvas.drawBitmap(bitmap, null, Rect(0, 0, encW, encH), null)
        } finally {
            surf.unlockCanvasAndPost(canvas)
        }
        drainEncoder(endOfStream = false)
    }

    private fun startNewClip(w: Int, h: Int, nowMs: Long): Boolean {
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
            val tmp = File(clipsDir, "clip_$stamp.tmp.mp4")
            val dst = File(clipsDir, "clip_$stamp.mp4")

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 1_400_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 10)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surf = mc.createInputSurface()
            mc.start()

            codec = mc
            inputSurface = surf
            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            trackIndex = -1
            muxerStarted = false
            tempFile = tmp
            finalFile = dst
            encW = w
            encH = h
            clipStartMs = nowMs
            active.set(true)
            true
        } catch (t: Throwable) {
            AppLogger.logError("VideoClipStart", t)
            abortCurrentClip()
            false
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val mc = codec ?: return
        val mx = muxer ?: return
        if (endOfStream) {
            try {
                mc.signalEndOfInputStream()
            } catch (_: Throwable) {
            }
        }
        val info = MediaCodec.BufferInfo()
        while (true) {
            val idx = mc.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = mx.addTrack(mc.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                }
                idx >= 0 -> {
                    val buf = mc.getOutputBuffer(idx)
                    if (buf != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        mx.writeSampleData(trackIndex, buf, info)
                    }
                    mc.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun finishCurrentClip() {
        if (!active.compareAndSet(true, false)) return
        try {
            drainEncoder(endOfStream = true)
        } catch (_: Throwable) {
        }
        val wasStarted = muxerStarted
        val tmp = tempFile
        val dst = finalFile
        releaseCodecAndMuxer()
        if (wasStarted && tmp != null && dst != null && tmp.exists() && tmp.length() > 2048L) {
            if (tmp.renameTo(dst)) {
                onClipSaved?.invoke(dst)
            }
            VideoClipStorage.pruneOldClips(clipsDir)
        } else {
            tmp?.delete()
        }
    }

    private fun abortCurrentClip() {
        active.set(false)
        val tmp = tempFile
        releaseCodecAndMuxer()
        tmp?.delete()
    }

    private fun releaseCodecAndMuxer() {
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        try {
            if (muxerStarted) muxer?.stop()
        } catch (_: Throwable) {
        }
        try {
            muxer?.release()
        } catch (_: Throwable) {
        }
        codec = null
        inputSurface = null
        muxer = null
        trackIndex = -1
        muxerStarted = false
        tempFile = null
        finalFile = null
    }
}
