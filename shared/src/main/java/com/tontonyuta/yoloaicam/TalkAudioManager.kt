package com.tontonyuta.yoloaicam

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

object TalkAudioConfig {
    const val SAMPLE_RATE = 16000
    const val CHUNK_BYTES = 3840 // 120ms of 16kHz 16-bit mono PCM (fast & proxy-safe)
}

/**
 * Captures microphone audio on the User/Viewer device (MediaRecorder.AudioSource.MIC)
 * and sends 120ms fixed-length PCM packets over HTTP Keep-Alive (/api/talk),
 * working reliably over both LAN and Pinggy HTTP reverse proxies.
 */
class TalkAudioSender {
    private val active = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun isTalking(): Boolean = active.get()

    @SuppressLint("MissingPermission")
    fun start(
        baseUrlProvider: () -> String?,
        pinProvider: () -> String,
        onError: (String) -> Unit
    ) {
        if (!active.compareAndSet(false, true)) return
        workerThread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                TalkAudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(TalkAudioConfig.CHUNK_BYTES * 2)

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    TalkAudioConfig.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    active.set(false)
                    onError("Không mở được micro")
                    return@Thread
                }
                recorder.startRecording()

                val chunk = ByteArray(TalkAudioConfig.CHUNK_BYTES)
                var currentUrl: String? = null
                var streamConn: HttpURLConnection? = null
                var streamOut: java.io.OutputStream? = null

                fun closeStream() {
                    try {
                        streamOut?.close()
                    } catch (_: Throwable) {
                    }
                    try {
                        streamConn?.disconnect()
                    } catch (_: Throwable) {
                    }
                    streamOut = null
                    streamConn = null
                    currentUrl = null
                }

                try {
                    while (active.get()) {
                        var offset = 0
                        while (offset < chunk.size && active.get()) {
                            val read = recorder.read(chunk, offset, chunk.size - offset)
                            if (read <= 0) break
                            offset += read
                        }
                        if (offset > 0 && active.get()) {
                            val baseUrl = baseUrlProvider()
                            if (baseUrl == null) {
                                closeStream()
                                continue
                            }
                            if (baseUrl.startsWith("https://")) {
                                closeStream()
                                sendPacket(baseUrl, pinProvider(), chunk, offset)
                                continue
                            }
                            if (baseUrl != currentUrl || streamOut == null) {
                                closeStream()
                                try {
                                    val conn = (URL("$baseUrl/api/talk-stream").openConnection() as HttpURLConnection).apply {
                                        requestMethod = "POST"
                                        doOutput = true
                                        connectTimeout = 4000
                                        readTimeout = 4000
                                        setChunkedStreamingMode(TalkAudioConfig.CHUNK_BYTES)
                                        setRequestProperty("Content-Type", "application/octet-stream")
                                        val pin = pinProvider()
                                        if (pin.isNotBlank()) {
                                            setRequestProperty("Authorization", "Bearer $pin")
                                        }
                                    }
                                    streamConn = conn
                                    streamOut = conn.outputStream
                                    currentUrl = baseUrl
                                } catch (_: Throwable) {
                                    closeStream()
                                    sendPacket(baseUrl, pinProvider(), chunk, offset)
                                    continue
                                }
                            }
                            try {
                                streamOut?.write(chunk, 0, offset)
                                streamOut?.flush()
                            } catch (_: Throwable) {
                                closeStream()
                                sendPacket(baseUrl, pinProvider(), chunk, offset)
                            }
                        }
                    }
                } finally {
                    closeStream()
                }
            } catch (t: Throwable) {
                if (active.get()) {
                    onError("Lỗi micro: ${t.message}")
                }
            } finally {
                active.set(false)
                try {
                    recorder?.stop()
                } catch (_: Throwable) {
                }
                try {
                    recorder?.release()
                } catch (_: Throwable) {
                }
            }
        }, "TalkAudioSender").apply { start() }
    }

    fun stop() {
        active.set(false)
        workerThread?.interrupt()
        workerThread = null
    }

    private fun sendPacket(baseUrl: String, pin: String, data: ByteArray, length: Int) {
        val conn = (URL("$baseUrl/api/talk").openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("Connection", "Keep-Alive")
            if (pin.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $pin")
            }
            conn.setFixedLengthStreamingMode(length)
            conn.outputStream.use { it.write(data, 0, length) }
            conn.inputStream.use { it.read() }
        } catch (_: Throwable) {
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Plays incoming 16kHz 16-bit mono PCM packets on the Host speaker using a small
 * jitter buffer (drops stale bursts > 8 packets) so 4G audio stays smooth and low-latency.
 */
class TalkAudioPlayer {
    private val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(8)
    private val running = AtomicBoolean(false)
    private var playThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    fun playPcmChunk(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        ensurePlayerStarted()
        while (!queue.offer(pcm)) {
            queue.poll()
        }
    }

    @Synchronized
    private fun ensurePlayerStarted() {
        if (!running.compareAndSet(false, true)) return
        playThread = Thread({
            while (running.get()) {
                val chunk = queue.poll(3000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    pauseTrackIfIdle()
                    continue
                }
                val track = ensureTrack() ?: continue
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                track.write(chunk, 0, chunk.size)
            }
        }, "TalkAudioPlayer").apply { start() }
    }

    @Synchronized
    private fun pauseTrackIfIdle() {
        try {
            if (audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack?.pause()
                audioTrack?.flush()
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun release() {
        running.set(false)
        playThread?.interrupt()
        playThread = null
        queue.clear()
        try {
            audioTrack?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioTrack?.release()
        } catch (_: Throwable) {
        }
        audioTrack = null
    }

    private fun ensureTrack(): AudioTrack? {
        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return existing
        }
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                TalkAudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(TalkAudioConfig.CHUNK_BYTES * 2)

            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(TalkAudioConfig.SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            } catch (_: Throwable) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(TalkAudioConfig.SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }
            track.setVolume(AudioTrack.getMaxVolume())
            audioTrack = track
            track
        } catch (_: Throwable) {
            null
        }
    }
}
