package id.mobiledesk.app.media

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.view.Surface
import id.mobiledesk.app.data.QualityPreset
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "MobileDeskDiag"
private const val HEADER_BYTES = 8
private const val MAX_CHUNK_PAYLOAD = 16_384
private const val FLAG_CONFIG = 0x01
private const val FLAG_KEYFRAME = 0x02
private const val FLAG_FIRST = 0x04
private const val FLAG_LAST = 0x08

// ponytail: direct VirtualDisplay -> MediaCodec H.264 -> WebRTC DataChannel pipeline bypasses libwebrtc's RTP pacer and 55ms jitter buffer.
class DirectScreenSender(
    private val mediaProjection: MediaProjection,
    private val densityDpi: Int,
    private val dataChannelProvider: () -> DataChannel?,
) {
    private val running = AtomicBoolean(false)
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null

    @Volatile
    private var cachedConfig: ByteArray? = null

    @Volatile
    private var cachedKeyFrame: ByteArray? = null

    private var frameCounter = 0
    private val sendLock = Any()

    var encodedWidth: Int = 576
        private set
    var encodedHeight: Int = 1280
        private set

    fun start(screenWidth: Int, screenHeight: Int, quality: QualityPreset) {
        stop()
        val (w, h) = computeAlignedSize(screenWidth, screenHeight, quality)
        encodedWidth = w
        encodedHeight = h
        cachedConfig = null
        cachedKeyFrame = null

        val codec = createConfiguredEncoder(w, h, quality) ?: return
        val surface = codec.createInputSurface()
        codec.start()
        encoder = codec
        inputSurface = surface

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "MobileDeskDirect",
            w,
            h,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null,
        )

        running.set(true)
        drainThread = Thread({ drainLoop(codec, w, h) }, "MobileDeskH264Enc").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun resendConfigAndKeyFrame() {
        cachedConfig?.let { cfg ->
            sendFrameChunks(cfg, isConfig = true, isKeyFrame = false)
        }
        cachedKeyFrame?.let { idr ->
            sendFrameChunks(idr, isConfig = false, isKeyFrame = true)
        }
        requestKeyFrame()
    }

    fun requestKeyFrame() {
        val active = encoder ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            active.setParameters(params)
        } catch (_: Throwable) {
            // Ignore if codec is stopping.
        }
    }

    fun stop() {
        if (!running.getAndSet(false) && encoder == null) return
        drainThread?.join(400L)
        drainThread = null

        virtualDisplay?.release()
        virtualDisplay = null

        val active = encoder
        encoder = null
        if (active != null) {
            try {
                active.stop()
            } catch (_: Throwable) {}
            try {
                active.release()
            } catch (_: Throwable) {}
        }
        inputSurface?.release()
        inputSurface = null
    }

    // Try progressive low-latency tiers using a fresh MediaCodec instance per attempt so strict OMX drivers never stay in an error state.
    private fun createConfiguredEncoder(width: Int, height: Int, quality: QualityPreset): MediaCodec? {
        for (tier in 1..3) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, quality.maxBitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, quality.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 80_000L)

                    if (tier <= 2) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, quality.fps)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        }
                    }
                    if (tier == 1) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                        setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
                        setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
                        setInteger("vendor.rtc-ext-enc-low-latency.enable", 1)
                        setInteger("vendor.sec-enc-low-latency.enable", 1)
                    }
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.e(TAG, "HOST encoder configured tier=$tier name=${codec.name} ${width}x${height}@${quality.fps}")
                return codec
            } catch (t: Throwable) {
                Log.e(TAG, "HOST encoder tier=$tier rejected: ${t.message}")
                try {
                    codec?.release()
                } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun drainLoop(codec: MediaCodec, width: Int, height: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        val info = MediaCodec.BufferInfo()
        val codecName = try {
            codec.name
        } catch (_: Throwable) {
            "avc-enc"
        }

        var windowStartMs = System.currentTimeMillis()
        var windowFrames = 0
        var windowBytes = 0L
        var congested = false

        while (running.get()) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, 15_000L)
            } catch (_: Throwable) {
                break
            }
            if (outIndex < 0) continue

            try {
                if (info.size > 0) {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            cachedConfig = bytes
                            sendFrameChunks(bytes, isConfig = true, isKeyFrame = false)
                        } else {
                            if (isKey) cachedKeyFrame = bytes
                            val dc = dataChannelProvider()
                            val buffered = dc?.bufferedAmount() ?: 0L
                            if (buffered > 260_000L) {
                                congested = true
                            } else if (congested && buffered < 64_000L) {
                                if (isKey) {
                                    congested = false
                                    sendFrameChunks(bytes, isConfig = false, isKeyFrame = true)
                                    windowFrames++
                                    windowBytes += bytes.size
                                } else {
                                    requestKeyFrame()
                                }
                            } else if (!congested) {
                                sendFrameChunks(bytes, isConfig = false, isKeyFrame = isKey)
                                windowFrames++
                                windowBytes += bytes.size
                            }
                        }
                    }
                }
            } finally {
                try {
                    codec.releaseOutputBuffer(outIndex, false)
                } catch (_: Throwable) {}
            }

            val now = System.currentTimeMillis()
            val elapsed = now - windowStartMs
            if (elapsed >= 2_500L) {
                val fps = (windowFrames * 1000f) / elapsed
                val kbps = (windowBytes * 8L) / elapsed
                val bufKb = (dataChannelProvider()?.bufferedAmount() ?: 0L) / 1024L
                Log.e(
                    TAG,
                    "HOST enc=$codecName size=${width}x${height} fps=${"%.1f".format(fps)} kbps=$kbps bufKB=$bufKb",
                )
                windowStartMs = now
                windowFrames = 0
                windowBytes = 0L
            }
        }
    }

    private fun sendFrameChunks(bytes: ByteArray, isConfig: Boolean, isKeyFrame: Boolean) {
        val dc = dataChannelProvider() ?: return
        if (dc.state() != DataChannel.State.OPEN) return

        synchronized(sendLock) {
            val frameId = (frameCounter++ and 0xFFFF)
            val total = bytes.size
            var offset = 0
            while (offset < total) {
                val chunkLen = minOf(MAX_CHUNK_PAYLOAD, total - offset)
                var flags = 0
                if (isConfig) flags = flags or FLAG_CONFIG
                if (isKeyFrame) flags = flags or FLAG_KEYFRAME
                if (offset == 0) flags = flags or FLAG_FIRST
                if (offset + chunkLen == total) flags = flags or FLAG_LAST

                val packet = ByteBuffer.allocateDirect(HEADER_BYTES + chunkLen)
                packet.put(flags.toByte())
                packet.put(0.toByte())
                packet.putShort(frameId.toShort())
                packet.putInt(total)
                packet.put(bytes, offset, chunkLen)
                packet.flip()
                if (!dc.send(DataChannel.Buffer(packet, true))) break
                offset += chunkLen
            }
        }
    }

    companion object {
        fun computeAlignedSize(screenW: Int, screenH: Int, preset: QualityPreset): Pair<Int, Int> {
            val isPortrait = screenH >= screenW
            val longSide = maxOf(screenW, screenH).toFloat()
            val shortSide = minOf(screenW, screenH).toFloat()
            val targetLong = maxOf(preset.maxWidth, preset.maxHeight).toFloat()
            val targetShort = minOf(preset.maxWidth, preset.maxHeight).toFloat()
            val scale = minOf(1f, targetLong / longSide, targetShort / shortSide)
            val outLong = (((longSide * scale).toInt() + 8) / 16) * 16
            val outShort = (((shortSide * scale).toInt() + 8) / 16) * 16
            return if (isPortrait) {
                outShort.coerceAtLeast(240) to outLong.coerceAtLeast(320)
            } else {
                outLong.coerceAtLeast(320) to outShort.coerceAtLeast(240)
            }
        }
    }
}

class DirectScreenReceiver(
    private val onRequestKeyFrame: () -> Unit,
    private val onResolutionChanged: (Int, Int) -> Unit,
) {
    private class EncodedAccessUnit(val bytes: ByteArray, val isKeyFrame: Boolean)

    private val running = AtomicBoolean(false)
    private val frameQueue = LinkedBlockingDeque<EncodedAccessUnit>(12)
    private val decoderLock = Any()

    @Volatile
    private var outputSurface: Surface? = null

    @Volatile
    private var latestConfig: ByteArray? = null

    @Volatile
    private var forceSoftwareZeroDelay = false

    private var decoder: MediaCodec? = null
    private var inputThread: Thread? = null
    private var outputThread: Thread? = null
    private val codecRunning = AtomicBoolean(false)
    private val framesQueued = AtomicLong(0L)
    private val framesRendered = AtomicLong(0L)

    @Volatile
    private var firstQueuedAtMs = 0L
    private var decWidth = 576
    private var decHeight = 1280

    private var assemblingFrameId = -1
    private var assemblingBuffer: ByteArray? = null
    private var assemblingWritePos = 0
    private var assemblingFlags = 0

    fun attachSurface(surface: Surface?, width: Int = 576, height: Int = 1280) {
        synchronized(decoderLock) {
            if (outputSurface === surface) return
            stopDecoderLocked()
            outputSurface = surface
            if (width > 0 && height > 0) {
                decWidth = width
                decHeight = height
            }
            if (surface != null) {
                running.set(true)
                val cfg = latestConfig
                if (cfg != null) {
                    startDecoderLocked(surface, cfg)
                }
                onRequestKeyFrame()
            } else {
                running.set(false)
            }
        }
    }

    fun updateStreamSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        decWidth = width
        decHeight = height
    }

    fun onPacket(buffer: ByteBuffer) {
        if (buffer.remaining() <= HEADER_BYTES) return
        val flags = buffer.get().toInt() and 0xFF
        buffer.get()
        val frameId = buffer.short.toInt() and 0xFFFF
        val totalLen = buffer.int
        if (totalLen <= 0 || totalLen > 4_000_000) return

        val payloadLen = buffer.remaining()
        if ((flags and FLAG_FIRST) != 0) {
            assemblingFrameId = frameId
            assemblingBuffer = ByteArray(totalLen)
            assemblingWritePos = 0
            assemblingFlags = flags
        }

        val target = assemblingBuffer
        if (frameId != assemblingFrameId || target == null || assemblingWritePos + payloadLen > target.size) {
            assemblingFrameId = -1
            assemblingBuffer = null
            onRequestKeyFrame()
            return
        }

        buffer.get(target, assemblingWritePos, payloadLen)
        assemblingWritePos += payloadLen

        if ((flags and FLAG_LAST) != 0) {
            val complete = target
            val completeFlags = assemblingFlags or flags
            assemblingFrameId = -1
            assemblingBuffer = null
            if (assemblingWritePos == totalLen) {
                handleCompleteAccessUnit(complete, completeFlags)
            }
        }
    }

    fun stop() {
        running.set(false)
        synchronized(decoderLock) {
            stopDecoderLocked()
            outputSurface = null
        }
        frameQueue.clear()
    }

    private fun handleCompleteAccessUnit(bytes: ByteArray, flags: Int) {
        val isConfig = (flags and FLAG_CONFIG) != 0
        val isKey = (flags and FLAG_KEYFRAME) != 0

        if (isConfig) {
            val prev = latestConfig
            latestConfig = bytes
            if (prev == null || !Arrays.equals(prev, bytes) || decoder == null) {
                synchronized(decoderLock) {
                    val surface = outputSurface
                    if (surface != null) {
                        stopDecoderLocked()
                        startDecoderLocked(surface, bytes)
                    }
                }
            }
            return
        }

        if (!frameQueue.offerLast(EncodedAccessUnit(bytes, isKey))) {
            frameQueue.clear()
            if (isKey) {
                frameQueue.offerLast(EncodedAccessUnit(bytes, true))
            } else {
                onRequestKeyFrame()
            }
        }
    }

    private fun startDecoderLocked(surface: Surface, configBytes: ByteArray) {
        var startedCodec: MediaCodec? = null
        for (tier in 1..3) {
            var candidate: MediaCodec? = null
            try {
                candidate = if (forceSoftwareZeroDelay) {
                    MediaCodec.createByCodecName("c2.android.avc.decoder")
                } else {
                    MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, decWidth, decHeight).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(configBytes))
                    if (tier <= 2) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                    }
                    if (tier == 1) {
                        setInteger("low-latency", 1)
                        setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                        setInteger("vendor.sec-dec-low-latency.enable", 1)
                        setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
                        setInteger("vendor.mtk.vdec.avc.lowlatency", 1)
                    }
                }
                candidate.configure(format, surface, null, 0)
                candidate.start()
                Log.e(TAG, "CTRL decoder started tier=$tier name=${candidate.name}")
                startedCodec = candidate
                break
            } catch (t: Throwable) {
                Log.e(TAG, "CTRL decoder tier=$tier rejected: ${t.message}")
                try {
                    candidate?.release()
                } catch (_: Throwable) {}
            }
        }

        val codec = startedCodec ?: return
        decoder = codec
        framesQueued.set(0L)
        framesRendered.set(0L)
        firstQueuedAtMs = 0L
        codecRunning.set(true)

        val codecName = try {
            codec.name
        } catch (_: Throwable) {
            "avc-dec"
        }

        inputThread = Thread({ feedInputLoop(codec, codecName) }, "MobileDeskH264DecIn").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        outputThread = Thread({ drainOutputLoop(codec, codecName) }, "MobileDeskH264DecOut").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopDecoderLocked() {
        codecRunning.set(false)
        inputThread?.interrupt()
        inputThread?.join(300L)
        inputThread = null
        outputThread?.join(300L)
        outputThread = null

        val active = decoder
        decoder = null
        if (active != null) {
            try {
                active.stop()
            } catch (_: Throwable) {}
            try {
                active.release()
            } catch (_: Throwable) {}
        }
    }

    private fun feedInputLoop(codec: MediaCodec, codecName: String) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var ptsUs = 0L
        while (codecRunning.get()) {
            val unit = try {
                frameQueue.pollFirst(30L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue

            while (codecRunning.get()) {
                val inIdx = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (_: Throwable) {
                    return
                }
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(unit.bytes)
                        val flags = if (unit.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        try {
                            codec.queueInputBuffer(inIdx, 0, unit.bytes.size, ptsUs, flags)
                            ptsUs += 16_666L
                            val q = framesQueued.incrementAndGet()
                            if (q == 1L) firstQueuedAtMs = System.currentTimeMillis()
                            val r = framesRendered.get()
                            if (!forceSoftwareZeroDelay && r > 0L && q - r >= 6L) {
                                Log.e(TAG, "CTRL hw decoder $codecName buffered ${q - r} in-flight frames; switching to c2.android.avc.decoder")
                                switchToZeroDelaySoftwareDecoder()
                                return
                            }
                        } catch (_: Throwable) {
                            return
                        }
                    }
                    break
                }
            }
        }
    }

    private fun switchToZeroDelaySoftwareDecoder() {
        forceSoftwareZeroDelay = true
        Thread({
            synchronized(decoderLock) {
                val surface = outputSurface ?: return@synchronized
                val cfg = latestConfig ?: return@synchronized
                stopDecoderLocked()
                frameQueue.clear()
                startDecoderLocked(surface, cfg)
                onRequestKeyFrame()
            }
        }, "MobileDeskDecSwitch").start()
    }

    private fun drainOutputLoop(codec: MediaCodec, codecName: String) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        val info = MediaCodec.BufferInfo()
        var windowStartMs = System.currentTimeMillis()
        var windowRendered = 0

        while (codecRunning.get()) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 15_000L)
            } catch (_: Throwable) {
                break
            }
            when {
                outIdx >= 0 -> {
                    try {
                        codec.releaseOutputBuffer(outIdx, true)
                        framesRendered.incrementAndGet()
                        windowRendered++
                    } catch (_: Throwable) {
                        break
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        val fmt = codec.outputFormat
                        val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        val cropW = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                        } else {
                            w
                        }
                        val cropH = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                        } else {
                            h
                        }
                        if (cropW > 0 && cropH > 0) {
                            onResolutionChanged(cropW, cropH)
                        }
                    } catch (_: Throwable) {}
                }
            }

            val now = System.currentTimeMillis()
            if (!forceSoftwareZeroDelay &&
                framesQueued.get() >= 1L &&
                framesRendered.get() == 0L &&
                firstQueuedAtMs > 0L &&
                now - firstQueuedAtMs >= 160L
            ) {
                Log.e(TAG, "CTRL hw decoder $codecName held initial frame >=160ms; switching to c2.android.avc.decoder")
                switchToZeroDelaySoftwareDecoder()
                return
            }
            val elapsed = now - windowStartMs
            if (elapsed >= 2_500L) {
                val fps = (windowRendered * 1000f) / elapsed
                val inFlight = (framesQueued.get() - framesRendered.get()).coerceAtLeast(0L)
                Log.e(
                    TAG,
                    "CTRL dec=$codecName fps=${"%.1f".format(fps)} inFlight=$inFlight qSize=${frameQueue.size}",
                )
                windowStartMs = now
                windowRendered = 0
            }
        }
    }
}
