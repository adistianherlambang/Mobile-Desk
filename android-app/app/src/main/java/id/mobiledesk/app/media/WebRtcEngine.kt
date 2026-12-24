package id.mobiledesk.app.media

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import id.mobiledesk.app.data.QualityPreset
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer

class WebRtcEngine(
    context: Context,
    private val onLocalSdp: (type: String, sdp: String) -> Unit,
    private val onLocalIce: (candidate: IceCandidate) -> Unit,
    private val onControlMessage: (JSONObject) -> Unit,
    private val onIceStateChanged: (PeerConnection.IceConnectionState) -> Unit,
    private val onConnectionTypeChanged: (String) -> Unit,
    private val onRttUpdated: (Long) -> Unit,
    private val onRemoteResolutionChanged: (Int, Int) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val factory: PeerConnectionFactory
    private val audioReceiver = SystemAudioReceiver()

    private val screenReceiver = DirectScreenReceiver(
        onRequestKeyFrame = {
            sendControl(JSONObject().put("type", "request_idr"))
        },
        onResolutionChanged = { w, h ->
            mainHandler.post { onRemoteResolutionChanged(w, h) }
        },
    )

    private var peerConnection: PeerConnection? = null
    private var controlChannel: DataChannel? = null
    private var videoChannel: DataChannel? = null
    private var audioChannel: DataChannel? = null
    private var screenSender: DirectScreenSender? = null
    private var audioSender: SystemAudioSender? = null
    private var activeProjection: MediaProjection? = null
    private var activeDensityDpi: Int = 420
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
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions(),
        )
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    fun attachRemoteSurface(surface: Surface?) {
        screenReceiver.attachSurface(surface)
    }

    fun updateRemoteStreamSize(width: Int, height: Int) {
        screenReceiver.updateStreamSize(width, height)
    }

    fun currentEncodedSize(): Pair<Int, Int>? {
        val sender = screenSender ?: return null
        return sender.encodedWidth to sender.encodedHeight
    }

    fun requestHostKeyFrame() {
        screenSender?.resendConfigAndKeyFrame()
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
                    Log.e("MobileDeskDiag", "role=${if (isHostRole) "HOST" else "CTRL"} ice=$state")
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
                    "video" -> bindVideoChannel(channel)
                    "audio" -> bindAudioChannel(channel)
                }
            }

            override fun onRenegotiationNeeded() {}
        }) ?: return

        peerConnection = pc
        if (isHost) {
            bindControlChannel(
                pc.createDataChannel("control", DataChannel.Init().apply { ordered = true }),
            )
            bindVideoChannel(
                pc.createDataChannel("video", DataChannel.Init().apply { ordered = true }),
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
        activeProjection = mediaProjection
        activeDensityDpi = densityDpi

        val sender = DirectScreenSender(mediaProjection, densityDpi) { videoChannel }
        sender.start(screenWidth, screenHeight, quality)
        screenSender = sender

        if (captureAudio) {
            audioSender = SystemAudioSender(mediaProjection) { audioChannel }.apply { start() }
        }

        createOffer()
    }

    fun updateCaptureSize(screenWidth: Int, screenHeight: Int) {
        val sender = screenSender ?: return
        sender.start(screenWidth, screenHeight, currentQuality)
    }

    fun handleRemoteOffer(sdp: String) {
        val pc = peerConnection ?: return
        val desc = SessionDescription(SessionDescription.Type.OFFER, sdp)
        pc.setRemoteDescription(SimpleSdpObserver(onSetOk = { createAnswer() }), desc)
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

        screenSender?.stop()
        screenSender = null
        activeProjection = null
        screenReceiver.stop()

        controlChannel?.close()
        controlChannel?.dispose()
        controlChannel = null
        videoChannel?.close()
        videoChannel?.dispose()
        videoChannel = null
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
    }

    private fun createOffer() {
        val pc = peerConnection ?: return
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                pc.setLocalDescription(SimpleSdpObserver(onSetOk = {
                    mainHandler.post { onLocalSdp("offer", desc.description) }
                }), desc)
            }
        }, MediaConstraints())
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
            override fun onStateChange() {
                if (!isHostRole && channel.state() == DataChannel.State.OPEN) {
                    sendControl(JSONObject().put("type", "request_idr"))
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || buffer.binary) return
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                val json = try {
                    JSONObject(String(data, Charsets.UTF_8))
                } catch (_: Exception) {
                    return
                }
                when (json.optString("type")) {
                    "ping" -> {
                        sendControl(JSONObject().put("type", "pong").put("ts", json.optLong("ts")))
                        return
                    }
                    "pong" -> {
                        val sentTs = json.optLong("ts", 0L)
                        if (sentTs > 0L) {
                            val rtt = (System.currentTimeMillis() - sentTs).coerceAtLeast(0L)
                            mainHandler.post { onRttUpdated(rtt) }
                        }
                        return
                    }
                    "request_idr" -> {
                        if (isHostRole) requestHostKeyFrame()
                        return
                    }
                }
                mainHandler.post { onControlMessage(json) }
            }
        })
    }

    private fun bindVideoChannel(channel: DataChannel) {
        videoChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (isHostRole && channel.state() == DataChannel.State.OPEN) {
                    requestHostKeyFrame()
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || !buffer.binary) return
                if (!isHostRole) {
                    screenReceiver.onPacket(buffer.data)
                }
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
            for (stat in report.statsMap.values) {
                if (stat.type == "candidate-pair" && stat.members["state"] == "succeeded" &&
                    stat.members["nominated"] == true
                ) {
                    activePairLocalId = stat.members["localCandidateId"] as? String ?: ""
                    break
                }
            }
            if (activePairLocalId.isEmpty()) return@getStats
            val localStat = report.statsMap[activePairLocalId]
            val candidateType = localStat?.members?.get("candidateType") as? String ?: return@getStats
            val label = if (candidateType == "relay") "Relay TURN" else "P2P Langsung"
            mainHandler.post { onConnectionTypeChanged(label) }
        }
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
