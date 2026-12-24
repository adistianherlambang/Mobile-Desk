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
    private var minFrameIntervalNs = 1_000_000_000L / 30L
    private var lastFrameNs = 0L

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
        val targetFps = framerate.coerceIn(10, 60)
        // Use 82% interval so slight vsync jitter does not skip every second frame down to 20 fps.
        minFrameIntervalNs = ((1_000_000_000L / targetFps) * 82L) / 100L
        lastFrameNs = 0L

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
        // Pace SurfaceTexture bursts so Qualcomm/Exynos MediaCodec queues do not overflow and stall.
        helper.startListening { frame ->
            val now = System.nanoTime()
            if (now - lastFrameNs < minFrameIntervalNs) return@startListening
            lastFrameNs = now
            observer.onFrameCaptured(frame)
        }
    }

    override fun stopCapture() {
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
        minFrameIntervalNs = ((1_000_000_000L / framerate.coerceIn(10, 60)) * 82L) / 100L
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
}
