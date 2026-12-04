package com.tontonyuta.yoloaicam

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource

/**
 * Hardware-accelerated RTSP reader with dual-surface support:
 * - Renders directly to a UI TextureView Surface at native 25-30 FPS when screen is on.
 * - Falls back to offscreen GlSurfaceFrameGrabber when running in background / screen off.
 */
class DahuaRtspReader(
    private val context: Context,
    private val onFrame: (Bitmap) -> Unit,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onError: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var grabber: GlSurfaceFrameGrabber? = null
    private var glSurface: Surface? = null
    private var uiSurface: Surface? = null
    private var player: ExoPlayer? = null
    private var rtspProxy: RtspDigestProxy? = null

    fun setUiSurface(surface: Surface?) {
        uiSurface = surface
        mainHandler.post {
            val target = surface ?: glSurface
            if (target != null) {
                try {
                    player?.setVideoSurface(target)
                } catch (_: Throwable) {
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun start(
        cfg: DahuaConfig,
        quality: DahuaQuality = DahuaQuality.SD_360P,
        minIntervalProvider: () -> Long = { 250L }
    ) {
        stop()

        val frameGrabber = GlSurfaceFrameGrabber(
            width = quality.width,
            height = quality.height,
            minGrabIntervalProvider = minIntervalProvider,
            onFrame = onFrame
        )
        grabber = frameGrabber

        frameGrabber.start(
            onReady = { offscreenSurface ->
                glSurface = offscreenSurface
                try {
                    val proxy = RtspDigestProxy(
                        targetHost = cfg.ip.trim(),
                        targetPort = 554,
                        username = cfg.username.trim(),
                        password = cfg.password
                    )
                    val localPort = proxy.start()
                    rtspProxy = proxy
                    val localUrl = "rtsp://127.0.0.1:$localPort/cam/realmonitor?channel=${cfg.channel}&subtype=${quality.subtype}"

                    mainHandler.post {
                        try {
                            val loadControl = DefaultLoadControl.Builder()
                                .setBufferDurationsMs(150, 500, 80, 120)
                                .setPrioritizeTimeOverSizeThresholds(true)
                                .build()
                            val exo = ExoPlayer.Builder(context)
                                .setLoadControl(loadControl)
                                .build().apply {
                                setVideoSurface(uiSurface ?: offscreenSurface)
                                val mediaSource = RtspMediaSource.Factory()
                                    .setForceUseRtpTcp(true)
                                    .createMediaSource(MediaItem.fromUri(localUrl))
                                setMediaSource(mediaSource)
                                addListener(object : Player.Listener {
                                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                                        if (videoSize.width > 0 && videoSize.height > 0) {
                                            onVideoSize(videoSize.width, videoSize.height)
                                        }
                                    }

                                    override fun onPlayerError(error: PlaybackException) {
                                        val rootCause = generateSequence<Throwable>(error) { it.cause }
                                            .mapNotNull { it.message }
                                            .distinct()
                                            .joinToString(" -> ")
                                        AppLogger.log("ERROR [RtspPlayer]: $rootCause")
                                        val friendly = if (rootCause.contains("401")) {
                                            "Sai tài khoản/mật khẩu Dahua (401)"
                                        } else {
                                            "Lỗi RTSP: $rootCause"
                                        }
                                        onError(friendly)
                                    }
                                })
                                prepare()
                                playWhenReady = true
                            }
                            player = exo
                            AppLogger.log("Media3 RTSP started (4 threads + TextureView/GL) -> ${cfg.ip.trim()}:554")
                        } catch (t: Throwable) {
                            AppLogger.logError("RtspStart", t)
                            onError("Không khởi tạo được RTSP: ${t.message}")
                        }
                    }
                } catch (t: Throwable) {
                    AppLogger.logError("RtspProxyStart", t)
                    onError("Lỗi proxy RTSP: ${t.message}")
                }
            },
            onError = { err ->
                onError("Lỗi GL Surface: ${err.message}")
            }
        )
    }

    fun stop() {
        glSurface = null
        val oldPlayer = player
        player = null
        mainHandler.post {
            try {
                oldPlayer?.release()
            } catch (_: Throwable) {
            }
        }
        try {
            rtspProxy?.stop()
        } catch (_: Throwable) {
        }
        rtspProxy = null
        try {
            grabber?.stop()
        } catch (_: Throwable) {
        }
        grabber = null
    }
}
