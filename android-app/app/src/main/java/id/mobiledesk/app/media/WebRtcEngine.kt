package id.mobiledesk.app.media

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import id.mobiledesk.app.data.QualityPreset
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoDecoder
import org.webrtc.VideoDecoderFactory
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer

class WebRtcEngine(
    private val context: Context,
    private val onLocalSdp: (type: String, sdp: String) -> Unit,
    private val onLocalIce: (candidate: IceCandidate) -> Unit,
    private val onControlMessage: (JSONObject) -> Unit,
    private val onIceStateChanged: (PeerConnection.IceConnectionState) -> Unit,
    private val onConnectionTypeChanged: (String) -> Unit,
    private val onRttUpdated: (Long) -> Unit,
) {
    val eglBase: EglBase = EglBase.create()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val factory: PeerConnectionFactory
    private val audioReceiver = SystemAudioReceiver()

    private var peerConnection: PeerConnection? = null
    private var controlChannel: DataChannel? = null
    private var audioChannel: DataChannel? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: ScreenVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var audioSender: SystemAudioSender? = null
    private var remoteSink: VideoSink? = null
    private var currentQuality = QualityPreset.BALANCED
    private var isHostRole = false
    private var statsActive = false

    private val statsRunnable = object : Runnable {
        override fun run() {
            if (!statsActive) return
            val dc = controlChannel
            if (dc != null && dc.state() == DataChannel.State.OPEN) {
                sendControl(JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()))
            }
            pollCandidateType()
            mainHandler.postDelayed(this, 2_500L)
        }
    }

    init {
        // Force 0 ms playout jitter buffer and disable automatic resolution scaling for real-time remote desktop.
        val lowLatencyTrials =
            "WebRTC-ForcePlayoutDelay/min_ms:0,max_ms:0/" +
                "WebRTC-ForceSendPlayoutDelay/min_ms:0,max_ms:0/" +
                "WebRTC-ZeroPlayoutDelay/min_pacing:0ms,max_decode_queue_size:4/" +
                "WebRTC-Video-DisableAutomaticResize/Enabled/"
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setFieldTrials(lowLatencyTrials)
                .createInitializationOptions(),
        )
        // Prefer libvpx software decoding for VP8/VP9 to bypass Samsung/Qualcomm CCodec 10-17 frame output delay.
        val swDecoderFactory = SoftwareVideoDecoderFactory()
        val hwDecoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        val lowLatencyDecoderFactory = object : VideoDecoderFactory {
            override fun createDecoder(codecType: VideoCodecInfo): VideoDecoder? {
                if (codecType.name.equals("VP8", ignoreCase = true) ||
                    codecType.name.equals("VP9", ignoreCase = true)
                ) {
                    swDecoderFactory.createDecoder(codecType)?.let { return it }
                }
                return hwDecoderFactory.createDecoder(codecType) ?: swDecoderFactory.createDecoder(codecType)
            }

            override fun getSupportedCodecs(): Array<VideoCodecInfo> {
                val merged = LinkedHashMap<String, VideoCodecInfo>()
                swDecoderFactory.supportedCodecs.forEach { merged.putIfAbsent(it.name.uppercase(), it) }
                hwDecoderFactory.supportedCodecs.forEach { merged.putIfAbsent(it.name.uppercase(), it) }
                return merged.values.toTypedArray()
            }
        }
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, false))
            .setVideoDecoderFactory(lowLatencyDecoderFactory)
            .createPeerConnectionFactory()
    }

    private var sinkAttached = false

    fun attachRemoteSink(sink: VideoSink?) {
        val prev = remoteSink
        val track = remoteVideoTrack
        if (prev != null && track != null && sinkAttached) {
            track.removeSink(prev)
            sinkAttached = false
        }
        remoteSink = sink
        if (sink != null && track != null) {
            track.addSink(sink)
            sinkAttached = true
            Log.i("MobileDeskStats", "CTRL sink attached (from attachRemoteSink)")
        }
    }

    fun setRemoteAudioMuted(muted: Boolean) {
        audioReceiver.muted = muted
    }

    fun createPeerConnection(iceServers: List<PeerConnection.IceServer>, isHost: Boolean) {
        closeSession()
        isHostRole = isHost
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == null) return
                mainHandler.post {
                    Log.i("MobileDeskStats", "role=${if (isHostRole) "HOST" else "CTRL"} ice=$state")
                    if (state == PeerConnection.IceConnectionState.CONNECTED ||
                        state == PeerConnection.IceConnectionState.COMPLETED
                    ) {
                        statsActive = true
                        mainHandler.removeCallbacks(statsRunnable)
                        mainHandler.postDelayed(statsRunnable, 800L)
                    } else if (state == PeerConnection.IceConnectionState.CLOSED ||
                        state == PeerConnection.IceConnectionState.FAILED
                    ) {
                        statsActive = false
                        mainHandler.removeCallbacks(statsRunnable)
                    }
                    onIceStateChanged(state)
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                mainHandler.post { onLocalIce(candidate) }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}

            override fun onDataChannel(channel: DataChannel?) {
                if (channel == null) return
                when (channel.label()) {
                    "control" -> bindControlChannel(channel)
                    "audio" -> bindAudioChannel(channel)
                }
            }

            override fun onRenegotiationNeeded() {}

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track()
                if (track is VideoTrack) {
                    mainHandler.post {
                        attachIncomingTrack(track, "onTrack")
                    }
                }
            }

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track()
                if (track is VideoTrack && remoteVideoTrack == null) {
                    mainHandler.post {
                        attachIncomingTrack(track, "onAddTrack")
                    }
                }
            }
        }) ?: return

        peerConnection = pc
        if (isHost) {
            bindControlChannel(
                pc.createDataChannel("control", DataChannel.Init().apply { ordered = true }),
            )
            bindAudioChannel(
                pc.createDataChannel(
                    "audio",
                    DataChannel.Init().apply {
                        ordered = false
                        maxRetransmits = 0
                    },
                ),
            )
        } else {
            audioReceiver.start()
        }
    }

    fun startHostMediaAndOffer(
        mediaProjection: MediaProjection,
        screenWidth: Int,
        screenHeight: Int,
        densityDpi: Int,
        quality: QualityPreset,
        captureAudio: Boolean,
    ) {
        currentQuality = quality
        val pc = peerConnection ?: return
        val (capW, capH) = computeCaptureSize(screenWidth, screenHeight, quality)

        val helper = SurfaceTextureHelper.create("MobileDeskCapture", eglBase.eglBaseContext)
        surfaceTextureHelper = helper
        val capturer = ScreenVideoCapturer(mediaProjection, densityDpi)
        screenCapturer = capturer
        val source = factory.createVideoSource(true)
        videoSource = source
        source.adaptOutputFormat(capW, capH, quality.fps)
        capturer.initialize(helper, context.applicationContext, source.capturerObserver)
        capturer.startCapture(capW, capH, quality.fps)

        val track = factory.createVideoTrack("screen0", source)
        track.setEnabled(true)
        videoTrack = track
        val sender = pc.addTrack(track, listOf("mobiledesk"))
        preferLowLatencyVp8(pc)
        pc.setBitrate(quality.minBitrateBps, quality.startBitrateBps, quality.maxBitrateBps)
        applyVideoEncodingParams(sender.parameters, quality)?.let {
            sender.parameters = it
        }

        if (captureAudio) {
            audioSender = SystemAudioSender(mediaProjection) { audioChannel }.apply { start() }
        }

        createOffer()
    }

    fun updateCaptureSize(screenWidth: Int, screenHeight: Int) {
        val capturer = screenCapturer ?: return
        val (capW, capH) = computeCaptureSize(screenWidth, screenHeight, currentQuality)
        videoSource?.adaptOutputFormat(capW, capH, currentQuality.fps)
        capturer.changeCaptureFormat(capW, capH, currentQuality.fps)
    }

    fun handleRemoteOffer(sdp: String) {
        val pc = peerConnection ?: return
        val desc = SessionDescription(SessionDescription.Type.OFFER, sdp)
        pc.setRemoteDescription(
            SimpleSdpObserver(onSetOk = {
                preferLowLatencyVp8(pc)
                createAnswer()
            }),
            desc,
        )
    }

    fun handleRemoteAnswer(sdp: String) {
        val pc = peerConnection ?: return
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(SimpleSdpObserver(), desc)
    }

    fun addRemoteIce(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        peerConnection?.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
    }

    fun sendControl(json: JSONObject): Boolean {
        val dc = controlChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val buffer = ByteBuffer.wrap(bytes)
        return dc.send(DataChannel.Buffer(buffer, false))
    }

    fun closeSession() {
        statsActive = false
        mainHandler.removeCallbacks(statsRunnable)

        audioSender?.stop()
        audioSender = null
        audioReceiver.stop()

        try {
            screenCapturer?.dispose()
        } catch (_: Throwable) {
            // Ignore teardown races.
        }
        screenCapturer = null

        remoteSink?.let { sink ->
            if (sinkAttached) remoteVideoTrack?.removeSink(sink)
        }
        sinkAttached = false
        remoteVideoTrack = null

        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        controlChannel?.close()
        controlChannel?.dispose()
        controlChannel = null
        audioChannel?.close()
        audioChannel?.dispose()
        audioChannel = null

        peerConnection?.close()
        peerConnection?.dispose()
        peerConnection = null
    }

    fun release() {
        closeSession()
        factory.dispose()
        eglBase.release()
    }

    private fun attachIncomingTrack(track: VideoTrack, source: String) {
        if (remoteVideoTrack === track && sinkAttached) return
        val prevTrack = remoteVideoTrack
        val sink = remoteSink
        if (prevTrack != null && sink != null && sinkAttached) {
            prevTrack.removeSink(sink)
            sinkAttached = false
        }
        remoteVideoTrack = track
        if (sink != null) {
            track.addSink(sink)
            sinkAttached = true
            Log.i("MobileDeskStats", "CTRL sink attached (from $source)")
        }
    }

    private fun createOffer() {
        val pc = peerConnection ?: return
        val constraints = MediaConstraints()
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                pc.setLocalDescription(SimpleSdpObserver(onSetOk = {
                    mainHandler.post { onLocalSdp("offer", desc.description) }
                }), desc)
            }
        }, constraints)
    }

    private fun createAnswer() {
        val pc = peerConnection ?: return
        pc.createAnswer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                pc.setLocalDescription(SimpleSdpObserver(onSetOk = {
                    mainHandler.post { onLocalSdp("answer", desc.description) }
                }), desc)
            }
        }, MediaConstraints())
    }

    private fun bindControlChannel(channel: DataChannel) {
        controlChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || buffer.binary) return
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                val json = try {
                    JSONObject(String(data, Charsets.UTF_8))
                } catch (_: Exception) {
                    return
                }
                if (json.optString("type") == "ping") {
                    sendControl(JSONObject().put("type", "pong").put("ts", json.optLong("ts")))
                    return
                }
                if (json.optString("type") == "pong") {
                    val sentTs = json.optLong("ts", 0L)
                    if (sentTs > 0L) {
                        val rtt = (System.currentTimeMillis() - sentTs).coerceAtLeast(0L)
                        mainHandler.post { onRttUpdated(rtt) }
                    }
                    return
                }
                mainHandler.post { onControlMessage(json) }
            }
        })
    }

    private fun bindAudioChannel(channel: DataChannel) {
        audioChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || !buffer.binary) return
                audioReceiver.write(buffer.data)
            }
        })
    }

    private fun pollCandidateType() {
        val pc = peerConnection ?: return
        pc.getStats { report ->
            var activePairLocalId = ""
            var activeCodec = ""
            var fps = ""
            var frameSize = ""
            var dropped = ""
            var qLimit = ""
            var impl = ""
            var codecMs = ""
            var queueMs = ""
            for (stat in report.statsMap.values) {
                when (stat.type) {
                    "candidate-pair" -> {
                        if (stat.members["state"] == "succeeded" && stat.members["nominated"] == true) {
                            activePairLocalId = stat.members["localCandidateId"] as? String ?: ""
                        }
                    }
                    "outbound-rtp" -> {
                        if (stat.members["kind"] == "video") {
                            fps = stat.members["framesPerSecond"]?.toString().orEmpty()
                            qLimit = stat.members["qualityLimitationReason"]?.toString().orEmpty()
                            impl = stat.members["encoderImplementation"]?.toString().orEmpty()
                            val encTime = (stat.members["totalEncodeTime"] as? Number)?.toDouble() ?: 0.0
                            val encFrames = (stat.members["framesEncoded"] as? Number)?.toLong() ?: 0L
                            if (encFrames > 0L) codecMs = "%.1f".format((encTime * 1000.0) / encFrames)
                            val sendDelay = (stat.members["totalPacketSendDelay"] as? Number)?.toDouble() ?: 0.0
                            val pkts = (stat.members["packetsSent"] as? Number)?.toLong() ?: 0L
                            if (pkts > 0L) queueMs = "%.1f".format((sendDelay * 1000.0) / pkts)
                            val w = stat.members["frameWidth"]?.toString().orEmpty()
                            val h = stat.members["frameHeight"]?.toString().orEmpty()
                            if (w.isNotEmpty() && h.isNotEmpty()) frameSize = "${w}x${h}"
                            val codecId = stat.members["codecId"] as? String
                            if (codecId != null) {
                                activeCodec = report.statsMap[codecId]?.members?.get("mimeType") as? String ?: ""
                            }
                        }
                    }
                    "inbound-rtp" -> {
                        if (stat.members["kind"] == "video") {
                            fps = stat.members["framesPerSecond"]?.toString().orEmpty()
                            dropped = stat.members["framesDropped"]?.toString().orEmpty()
                            impl = stat.members["decoderImplementation"]?.toString().orEmpty()
                            val decTime = (stat.members["totalDecodeTime"] as? Number)?.toDouble() ?: 0.0
                            val decFrames = (stat.members["framesDecoded"] as? Number)?.toLong() ?: 0L
                            if (decFrames > 0L) codecMs = "%.1f".format((decTime * 1000.0) / decFrames)
                            val jbDelay = (stat.members["jitterBufferDelay"] as? Number)?.toDouble() ?: 0.0
                            val jbCount = (stat.members["jitterBufferEmittedCount"] as? Number)?.toLong() ?: 0L
                            if (jbCount > 0L) queueMs = "%.1f".format((jbDelay * 1000.0) / jbCount)
                            val w = stat.members["frameWidth"]?.toString().orEmpty()
                            val h = stat.members["frameHeight"]?.toString().orEmpty()
                            if (w.isNotEmpty() && h.isNotEmpty()) frameSize = "${w}x${h}"
                            val codecId = stat.members["codecId"] as? String
                            if (codecId != null) {
                                activeCodec = report.statsMap[codecId]?.members?.get("mimeType") as? String ?: ""
                            }
                        }
                    }
                }
            }
            if (activeCodec.isNotEmpty() || fps.isNotEmpty() || frameSize.isNotEmpty()) {
                val role = if (isHostRole) "HOST" else "CTRL"
                // Use Log.w so Vivo FuntouchOS does not strip diagnostic stats from logcat.
                Log.w(
                    "MobileDeskStats",
                    "$role codec=$activeCodec impl=$impl size=$frameSize fps=$fps codecMs=$codecMs queueMs=$queueMs dropped=$dropped qLimit=$qLimit",
                )
            }
            if (activePairLocalId.isEmpty()) return@getStats
            val localStat = report.statsMap[activePairLocalId]
            val candidateType = localStat?.members?.get("candidateType") as? String ?: return@getStats
            val label = if (candidateType == "relay") "Relay TURN" else "P2P Langsung"
            mainHandler.post { onConnectionTypeChanged(label) }
        }
    }

    // VP8 has no B-frame reorder buffer, avoiding Exynos H.264 decoder's 15-frame output delay.
    private fun preferLowLatencyVp8(pc: PeerConnection) {
        val caps = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        val codecs = caps?.codecs ?: return
        val vp8 = codecs.filter { it.mimeType.equals("video/VP8", ignoreCase = true) }
        val h264 = codecs.filter { it.mimeType.equals("video/H264", ignoreCase = true) }
        val others = codecs.filter {
            !it.mimeType.equals("video/VP8", ignoreCase = true) &&
                !it.mimeType.equals("video/H264", ignoreCase = true)
        }
        val ordered = vp8 + h264 + others
        if (ordered.isEmpty()) return
        for (transceiver in pc.transceivers) {
            if (transceiver.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) {
                try {
                    transceiver.setCodecPreferences(ordered)
                } catch (_: Throwable) {
                    // Older stacks fall back to default SDP order.
                }
            }
        }
    }

    private fun computeCaptureSize(screenW: Int, screenH: Int, preset: QualityPreset): Pair<Int, Int> {
        val isPortrait = screenH >= screenW
        val longSide = maxOf(screenW, screenH).toFloat()
        val shortSide = minOf(screenW, screenH).toFloat()
        val targetLong = maxOf(preset.maxWidth, preset.maxHeight).toFloat()
        val targetShort = minOf(preset.maxWidth, preset.maxHeight).toFloat()
        val scale = minOf(1f, targetLong / longSide, targetShort / shortSide)
        // Align to 16-pixel macroblocks so Qualcomm/Exynos hardware H.264 encoders stay fast.
        val outLong = (((longSide * scale).toInt() + 8) / 16) * 16
        val outShort = (((shortSide * scale).toInt() + 8) / 16) * 16
        return if (isPortrait) {
            outShort.coerceAtLeast(240) to outLong.coerceAtLeast(320)
        } else {
            outLong.coerceAtLeast(320) to outShort.coerceAtLeast(240)
        }
    }

    private fun applyVideoEncodingParams(params: RtpParameters?, quality: QualityPreset): RtpParameters? {
        if (params == null || params.encodings.isEmpty()) return null
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        params.encodings.forEach { enc ->
            enc.minBitrateBps = quality.minBitrateBps
            enc.maxBitrateBps = quality.maxBitrateBps
            enc.maxFramerate = quality.fps
            enc.scaleResolutionDownBy = 1.0
        }
        return params
    }

    private open class SimpleSdpObserver(
        private val onSetOk: (() -> Unit)? = null,
    ) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {
            onSetOk?.invoke()
        }
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
