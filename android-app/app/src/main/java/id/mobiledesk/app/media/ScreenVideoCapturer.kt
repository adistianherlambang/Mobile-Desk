package id.mobiledesk.app.media

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer

// Uses one caller-owned MediaProjection so Android 14/15 can share it with AudioPlaybackCapture.
class ScreenVideoCapturer(
    private val mediaProjection: MediaProjection,
    private val densityDpi: Int,
) : VideoCapturer {
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = 576
    private var height = 1280
    private var minFrameIntervalNs = 27_000_000L
    private var lastFrameNs = 0L
    private var hasFirstFrame = false
    private var trailingScheduled = false
    private var capturing = false

    // Delivers a trailing frame if rate-limiting skipped the final animation frame.
    private val trailingFrameRunnable = Runnable {
        trailingScheduled = false
        if (capturing && hasFirstFrame) {
            surfaceTextureHelper?.forceFrame()
        }
    }

    // Keeps WebRTC BWE warm and flushes decoder/jitter pipelines during static screens (~15 fps floor).
    private val idleRepeatRunnable = object : Runnable {
        override fun run() {
            val helper = surfaceTextureHelper ?: return
            if (!capturing) return
            if (hasFirstFrame && System.nanoTime() - lastFrameNs >= IDLE_REPEAT_NS) {
                helper.forceFrame()
            }
            helper.handler.postDelayed(this, IDLE_CHECK_MS)
        }
    }

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver,
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        this.width = align16(width)
        this.height = align16(height)
        val targetFps = framerate.coerceIn(15, 60)
        minFrameIntervalNs = ((1_000_000_000L / targetFps) * 82L) / 100L
        lastFrameNs = 0L
        hasFirstFrame = false
        trailingScheduled = false
        capturing = true

        val helper = surfaceTextureHelper ?: return
        val observer = capturerObserver ?: return

        helper.setTextureSize(this.width, this.height)
        surface = Surface(helper.surfaceTexture)
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "MobileDeskScreen",
            this.width,
            this.height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null,
        )
        observer.onCapturerStarted(true)
        helper.startListening { frame ->
            hasFirstFrame = true
            val now = System.nanoTime()
            val elapsed = now - lastFrameNs
            if (elapsed < minFrameIntervalNs) {
                if (!trailingScheduled) {
                    trailingScheduled = true
                    val delayMs = ((minFrameIntervalNs - elapsed) / 1_000_000L + 1L).coerceAtLeast(4L)
                    helper.handler.postDelayed(trailingFrameRunnable, delayMs)
                }
                return@startListening
            }
            if (trailingScheduled) {
                helper.handler.removeCallbacks(trailingFrameRunnable)
                trailingScheduled = false
            }
            lastFrameNs = now
            observer.onFrameCaptured(frame)
        }
        helper.handler.postDelayed(idleRepeatRunnable, IDLE_CHECK_MS)
    }

    override fun stopCapture() {
        capturing = false
        surfaceTextureHelper?.handler?.removeCallbacks(trailingFrameRunnable)
        surfaceTextureHelper?.handler?.removeCallbacks(idleRepeatRunnable)
        trailingScheduled = false
        surfaceTextureHelper?.stopListening()
        virtualDisplay?.release()
        virtualDisplay = null
        surface?.release()
        surface = null
        capturerObserver?.onCapturerStopped()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        val w = align16(width)
        val h = align16(height)
        minFrameIntervalNs = ((1_000_000_000L / framerate.coerceIn(15, 60)) * 82L) / 100L
        if (w == this.width && h == this.height) return
        this.width = w
        this.height = h
        val helper = surfaceTextureHelper ?: return
        helper.setTextureSize(w, h)
        virtualDisplay?.resize(w, h, densityDpi)
    }

    private fun align16(value: Int): Int {
        return ((value.coerceAtLeast(16) + 8) / 16) * 16
    }

    override fun dispose() {
        stopCapture()
    }

    override fun isScreencast(): Boolean = true

    companion object {
        private const val IDLE_CHECK_MS = 66L
        private const val IDLE_REPEAT_NS = 66_000_000L
    }
}
