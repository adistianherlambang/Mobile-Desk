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
    private var width = 720
    private var height = 1280

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver,
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        this.width = width.coerceAtLeast(2)
        this.height = height.coerceAtLeast(2)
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
        helper.startListening { frame -> observer.onFrameCaptured(frame) }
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
        val w = width.coerceAtLeast(2)
        val h = height.coerceAtLeast(2)
        if (w == this.width && h == this.height) return
        this.width = w
        this.height = h
        val helper = surfaceTextureHelper ?: return
        helper.setTextureSize(w, h)
        virtualDisplay?.resize(w, h, densityDpi)
    }

    override fun dispose() {
        stopCapture()
    }

    override fun isScreencast(): Boolean = true
}
