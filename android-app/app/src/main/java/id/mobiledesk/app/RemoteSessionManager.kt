package id.mobiledesk.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import id.mobiledesk.app.data.AppPrefs
import id.mobiledesk.app.data.AppUiState
import id.mobiledesk.app.data.IncomingCall
import id.mobiledesk.app.data.QualityPreset
import id.mobiledesk.app.data.SessionPhase
import id.mobiledesk.app.data.SessionRole
import id.mobiledesk.app.data.SignalingStatus
import id.mobiledesk.app.data.ThemeMode
import id.mobiledesk.app.media.WebRtcEngine
import id.mobiledesk.app.network.SignalingClient
import id.mobiledesk.app.service.HostCaptureService
import id.mobiledesk.app.service.RemoteControlAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.util.concurrent.Executors

class RemoteSessionManager(private val context: Context) {
    private val prefs = AppPrefs(context)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _uiState = MutableStateFlow(
        AppUiState(
            deviceId = prefs.getOrCreateDeviceId(),
            deviceName = prefs.getDeviceName(),
            serverUrl = prefs.getServerUrl(),
            qualityPreset = prefs.getQualityPreset(),
            audioEnabled = prefs.isAudioEnabled(),
            themeMode = prefs.getThemeMode(),
            accessibilityEnabled = isAccessibilityServiceEnabled(),
            recentDevices = prefs.getRecentDevices(),
        ),
    )
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()

    private val signaling = SignalingClient(
        onConnected = {
            _uiState.update {
                it.copy(
                    signalingStatus = SignalingStatus.ONLINE,
                    signalingError = null,
                )
            }
        },
        onDisconnected = { reason ->
            _uiState.update {
                it.copy(
                    signalingStatus = if (reason == null) SignalingStatus.DISCONNECTED else SignalingStatus.ERROR,
                    signalingError = reason,
                )
            }
        },
        onMessage = ::handleSignalingMessage,
    )

    private val webRtc = WebRtcEngine(
        context = context,
        onLocalSdp = { type, sdp ->
            val target = _uiState.value.peerId ?: return@WebRtcEngine
            signaling.send(
                JSONObject()
                    .put("type", type)
                    .put("target", target)
                    .put("sdp", sdp),
            )
        },
        onLocalIce = { candidate: IceCandidate ->
            val target = _uiState.value.peerId ?: return@WebRtcEngine
            signaling.send(
                JSONObject()
                    .put("type", "ice")
                    .put("target", target)
                    .put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid ?: "")
                    .put("sdpMLineIndex", candidate.sdpMLineIndex),
            )
        },
        onControlMessage = ::handleControlMessage,
        onIceStateChanged = ::handleIceState,
        onConnectionTypeChanged = { label ->
            _uiState.update { it.copy(connectionType = label) }
        },
        onRttUpdated = { rtt ->
            _uiState.update { it.copy(rttMs = rtt) }
        },
        onRemoteResolutionChanged = { w, h ->
            if (w > 0 && h > 0) {
                _uiState.update { it.copy(remoteVideoAspect = w.toFloat() / h.toFloat()) }
            }
        },
    )

    private val pendingIce = mutableListOf<Triple<String, String, Int>>()
    private var peerConnectionReady = false
    private var cachedOfferSdp: String? = null
    private var captureActive = false

    var onRequestMediaProjection: (() -> Unit)? = null

    init {
        RemoteControlAccessibilityService.onConnectionChanged = { enabled ->
            mainHandler.post {
                _uiState.update { it.copy(accessibilityEnabled = enabled) }
            }
        }
        connectSignaling()
    }

    fun connectSignaling() {
        val state = _uiState.value
        _uiState.update { it.copy(signalingStatus = SignalingStatus.CONNECTING, signalingError = null) }
        signaling.connect(state.serverUrl, state.deviceId, state.deviceName)
    }

    fun refreshAccessibilityStatus() {
        _uiState.update { it.copy(accessibilityEnabled = isAccessibilityServiceEnabled()) }
    }

    fun attachRemoteSurface(surface: Surface?) {
        webRtc.attachRemoteSurface(surface)
    }

    fun callDevice(rawTargetId: String) {
        val targetId = rawTargetId.filter(Char::isDigit)
        if (targetId.length != 9) {
            setError("ID perangkat harus 9 digit angka.")
            return
        }
        if (targetId == _uiState.value.deviceId) {
            setError("Tidak dapat menghubungi ID perangkat sendiri.")
            return
        }
        if (_uiState.value.signalingStatus != SignalingStatus.ONLINE) {
            setError("Belum terhubung ke server signaling. Tunggu status Online lalu coba lagi.")
            return
        }
        clearNotices()
        pendingIce.clear()
        peerConnectionReady = false
        cachedOfferSdp = null
        _uiState.update {
            it.copy(
                sessionRole = SessionRole.CONTROLLER,
                sessionPhase = SessionPhase.OUTGOING_CALL,
                peerId = targetId,
                peerName = null,
                connectionType = null,
                rttMs = null,
                remoteClipboard = null,
            )
        }
        signaling.send(JSONObject().put("type", "call").put("target", targetId))
    }

    fun acceptIncomingCall() {
        val call = _uiState.value.incomingCall ?: return
        clearNotices()
        pendingIce.clear()
        peerConnectionReady = false
        cachedOfferSdp = null
        // Auto-enable Accessibility when WRITE_SECURE_SETTINGS has been granted once via ADB.
        setAccessibilityEnabledViaSecureSettings(true)
        _uiState.update {
            it.copy(
                incomingCall = null,
                sessionRole = SessionRole.HOST,
                sessionPhase = SessionPhase.WAITING_PERMISSION,
                peerId = call.fromId,
                peerName = call.fromName,
                connectionType = null,
                rttMs = null,
            )
        }
        signaling.send(JSONObject().put("type", "accept").put("target", call.fromId))
        onRequestMediaProjection?.invoke()
    }

    fun rejectIncomingCall(reason: String = "declined") {
        val call = _uiState.value.incomingCall ?: return
        _uiState.update { it.copy(incomingCall = null) }
        signaling.send(
            JSONObject()
                .put("type", "reject")
                .put("target", call.fromId)
                .put("reason", reason),
        )
    }

    fun onProjectionDenied() {
        hangup("ended")
        setError("Izin berbagi layar ditolak.")
    }

    fun onProjectionFailed() {
        hangup("ended")
        setError("Gagal memulai penangkapan layar.")
    }

    fun onProjectionStoppedBySystem() {
        if (_uiState.value.sessionRole == SessionRole.HOST && _uiState.value.sessionPhase != SessionPhase.IDLE) {
            hangup("ended")
            setNotice("Berbagi layar dihentikan dari sistem.")
        }
    }

    fun onMediaProjectionReady(projection: MediaProjection) {
        if (_uiState.value.sessionRole != SessionRole.HOST) {
            projection.stop()
            return
        }
        val state = _uiState.value
        _uiState.update { it.copy(sessionPhase = SessionPhase.CONNECTING_MEDIA) }
        captureActive = true

        executor.execute {
            val iceConfig = signaling.fetchIceServers(state.serverUrl, state.deviceId)
            mainHandler.post {
                if (_uiState.value.sessionRole != SessionRole.HOST || _uiState.value.peerId == null) {
                    projection.stop()
                    return@post
                }
                _uiState.update { it.copy(turnEnabled = iceConfig.turnEnabled) }
                webRtc.createPeerConnection(iceConfig.iceServers, isHost = true)
                peerConnectionReady = true
                flushPendingIce()

                val (w, h, dpi) = currentDisplayMetrics()
                val canRecordAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    state.audioEnabled &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED

                webRtc.startHostMediaAndOffer(
                    mediaProjection = projection,
                    screenWidth = w,
                    screenHeight = h,
                    densityDpi = dpi,
                    quality = state.qualityPreset,
                    captureAudio = canRecordAudio,
                )
            }
        }
    }

    fun onConfigurationChanged() {
        if (_uiState.value.sessionRole != SessionRole.HOST || !captureActive) return
        val (w, h, _) = currentDisplayMetrics()
        webRtc.updateCaptureSize(w, h)
        sendScreenInfo()
    }

    fun hangup(reason: String = "ended") {
        val peerId = _uiState.value.peerId
        if (peerId != null && reason == "ended") {
            signaling.send(JSONObject().put("type", "hangup").put("target", peerId))
        }
        cleanupSession()
    }

    fun sendTap(x: Float, y: Float) {
        webRtc.sendControl(JSONObject().put("type", "tap").put("x", x.toDouble()).put("y", y.toDouble()))
    }

    fun sendLongPress(x: Float, y: Float, durationMs: Long = 600L) {
        webRtc.sendControl(
            JSONObject()
                .put("type", "long_press")
                .put("x", x.toDouble())
                .put("y", y.toDouble())
                .put("durationMs", durationMs),
        )
    }

    fun sendSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 280L) {
        webRtc.sendControl(
            JSONObject()
                .put("type", "swipe")
                .put("x1", x1.toDouble())
                .put("y1", y1.toDouble())
                .put("x2", x2.toDouble())
                .put("y2", y2.toDouble())
                .put("durationMs", durationMs),
        )
    }

    fun sendNav(action: String) {
        webRtc.sendControl(JSONObject().put("type", "nav").put("action", action))
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        webRtc.sendControl(JSONObject().put("type", "text").put("text", text))
    }

    fun sendKey(action: String) {
        webRtc.sendControl(JSONObject().put("type", "key").put("action", action))
    }

    fun sendVolume(action: String) {
        webRtc.sendControl(JSONObject().put("type", "volume").put("action", action))
    }

    fun pushLocalClipboardToHost() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (text.isEmpty()) {
            setNotice("Clipboard perangkat ini kosong.")
            return
        }
        val sent = webRtc.sendControl(JSONObject().put("type", "clipboard_set").put("text", text))
        if (sent) setNotice("Clipboard dikirim ke Host.")
    }

    fun requestHostClipboard() {
        webRtc.sendControl(JSONObject().put("type", "clipboard_get"))
    }

    fun toggleRemoteAudioMute() {
        val next = !_uiState.value.remoteAudioMuted
        webRtc.setRemoteAudioMuted(next)
        _uiState.update { it.copy(remoteAudioMuted = next) }
    }

    fun copyDeviceId() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Mobile Desk ID", _uiState.value.deviceId))
        setNotice("ID perangkat disalin.")
    }

    fun removeRecentDevice(id: String) {
        val updated = prefs.removeRecentDevice(id)
        _uiState.update { it.copy(recentDevices = updated) }
    }

    fun updateSettings(
        deviceName: String,
        serverUrl: String,
        qualityPreset: QualityPreset,
        audioEnabled: Boolean,
        themeMode: ThemeMode,
    ) {
        val normalizedUrl = serverUrl.trim().trimEnd('/').ifEmpty { AppPrefs.DEFAULT_SERVER_URL }
        val normalizedName = deviceName.trim().ifEmpty { Build.MODEL.ifBlank { "Android" } }.take(32)
        val urlOrNameChanged =
            normalizedUrl != _uiState.value.serverUrl || normalizedName != _uiState.value.deviceName

        prefs.setDeviceName(normalizedName)
        prefs.setServerUrl(normalizedUrl)
        prefs.setQualityPreset(qualityPreset)
        prefs.setAudioEnabled(audioEnabled)
        prefs.setThemeMode(themeMode)

        _uiState.update {
            it.copy(
                deviceName = normalizedName,
                serverUrl = normalizedUrl,
                qualityPreset = qualityPreset,
                audioEnabled = audioEnabled,
                themeMode = themeMode,
                statusNotice = "Pengaturan disimpan.",
                errorNotice = null,
            )
        }
        if (urlOrNameChanged) connectSignaling()
    }

    fun clearNotices() {
        _uiState.update { it.copy(statusNotice = null, errorNotice = null) }
    }

    fun release() {
        cleanupSession()
        signaling.disconnect()
        webRtc.release()
        executor.shutdownNow()
    }

    private fun handleSignalingMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "registered" -> {
                _uiState.update { it.copy(signalingStatus = SignalingStatus.ONLINE, signalingError = null) }
            }

            "incoming_call" -> {
                val from = msg.optString("from")
                val fromName = msg.optString("fromName", "Android")
                if (_uiState.value.sessionPhase != SessionPhase.IDLE || _uiState.value.incomingCall != null) {
                    signaling.send(
                        JSONObject()
                            .put("type", "reject")
                            .put("target", from)
                            .put("reason", "busy"),
                    )
                    return
                }
                _uiState.update {
                    it.copy(incomingCall = IncomingCall(fromId = from, fromName = fromName))
                }
            }

            "call_accepted" -> {
                if (_uiState.value.sessionRole != SessionRole.CONTROLLER) return
                val fromName = msg.optString("fromName", "Android")
                _uiState.update {
                    it.copy(
                        peerName = fromName,
                        sessionPhase = SessionPhase.CONNECTING_MEDIA,
                    )
                }
                val state = _uiState.value
                executor.execute {
                    val iceConfig = signaling.fetchIceServers(state.serverUrl, state.deviceId)
                    mainHandler.post {
                        if (_uiState.value.sessionRole != SessionRole.CONTROLLER) return@post
                        _uiState.update { it.copy(turnEnabled = iceConfig.turnEnabled) }
                        webRtc.createPeerConnection(iceConfig.iceServers, isHost = false)
                        peerConnectionReady = true
                        flushPendingIce()
                        cachedOfferSdp?.let { sdp ->
                            cachedOfferSdp = null
                            webRtc.handleRemoteOffer(sdp)
                        }
                    }
                }
            }

            "call_rejected" -> {
                val reason = msg.optString("reason", "declined")
                cleanupSession()
                val text = when (reason) {
                    "offline" -> "Perangkat tujuan sedang offline."
                    "busy" -> "Perangkat tujuan sedang dalam sesi lain."
                    else -> "Permintaan ditolak oleh perangkat Host."
                }
                setError(text)
            }

            "offer" -> {
                if (_uiState.value.sessionRole != SessionRole.CONTROLLER) return
                val sdp = msg.optString("sdp")
                if (peerConnectionReady) {
                    webRtc.handleRemoteOffer(sdp)
                } else {
                    cachedOfferSdp = sdp
                }
            }

            "answer" -> {
                if (_uiState.value.sessionRole != SessionRole.HOST) return
                webRtc.handleRemoteAnswer(msg.optString("sdp"))
            }

            "ice" -> {
                val candidate = msg.optString("candidate")
                val mid = msg.optString("sdpMid")
                val index = msg.optInt("sdpMLineIndex", 0)
                if (peerConnectionReady) {
                    webRtc.addRemoteIce(candidate, mid, index)
                } else {
                    pendingIce.add(Triple(candidate, mid, index))
                }
            }

            "hangup" -> {
                val incomingFrom = msg.optString("from")
                if (_uiState.value.incomingCall?.fromId == incomingFrom) {
                    _uiState.update { it.copy(incomingCall = null) }
                    return
                }
                cleanupSession()
                val msgText = if (msg.optString("reason") == "disconnected") {
                    "Perangkat lawan terputus."
                } else {
                    "Sesi diakhiri."
                }
                setNotice(msgText)
            }

            "error" -> {
                val err = msg.optString("message", "Terjadi kesalahan signaling")
                setError("Server signaling: $err")
            }
        }
    }

    private fun handleIceState(state: PeerConnection.IceConnectionState) {
        when (state) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> {
                val peerId = _uiState.value.peerId
                val peerName = _uiState.value.peerName ?: "Android"
                val updatedRecent = if (peerId != null) {
                    prefs.saveRecentDevice(peerId, peerName)
                } else {
                    _uiState.value.recentDevices
                }
                _uiState.update {
                    it.copy(
                        sessionPhase = SessionPhase.ACTIVE,
                        errorNotice = null,
                        recentDevices = updatedRecent,
                    )
                }
                if (_uiState.value.sessionRole == SessionRole.HOST) {
                    sendScreenInfo()
                }
            }
            PeerConnection.IceConnectionState.FAILED -> {
                hangup("ended")
                setError("Koneksi WebRTC gagal. Periksa jaringan atau aktifkan Cloudflare TURN.")
            }
            else -> {}
        }
    }

    private fun handleControlMessage(msg: JSONObject) {
        val type = msg.optString("type")
        if (_uiState.value.sessionRole == SessionRole.CONTROLLER) {
            when (type) {
                "screen_info" -> {
                    val w = msg.optInt("width", 1080).coerceAtLeast(1)
                    val h = msg.optInt("height", 2400).coerceAtLeast(1)
                    val sw = msg.optInt("streamWidth", 0)
                    val sh = msg.optInt("streamHeight", 0)
                    if (sw > 0 && sh > 0) {
                        webRtc.updateRemoteStreamSize(sw, sh)
                    }
                    _uiState.update { it.copy(remoteVideoAspect = w.toFloat() / h.toFloat()) }
                }
                "clipboard_data" -> {
                    val text = msg.optString("text", "")
                    if (text.isNotEmpty()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Mobile Desk Host", text))
                        _uiState.update {
                            it.copy(remoteClipboard = text, statusNotice = "Clipboard Host disalin.")
                        }
                    } else {
                        setNotice("Clipboard Host kosong.")
                    }
                }
            }
            return
        }

        // Host execution path.
        val a11y = RemoteControlAccessibilityService.instance
        when (type) {
            "tap" -> a11y?.performTap(msg.optDouble("x", 0.5).toFloat(), msg.optDouble("y", 0.5).toFloat())
            "long_press" -> a11y?.performLongPress(
                msg.optDouble("x", 0.5).toFloat(),
                msg.optDouble("y", 0.5).toFloat(),
                msg.optLong("durationMs", 600L),
            )
            "swipe" -> a11y?.performSwipe(
                msg.optDouble("x1", 0.5).toFloat(),
                msg.optDouble("y1", 0.5).toFloat(),
                msg.optDouble("x2", 0.5).toFloat(),
                msg.optDouble("y2", 0.5).toFloat(),
                msg.optLong("durationMs", 280L),
            )
            "nav" -> a11y?.performNav(msg.optString("action"))
            "text" -> a11y?.inputText(msg.optString("text"))
            "key" -> a11y?.performKey(msg.optString("action"))
            "volume" -> adjustDeviceVolume(msg.optString("action"))
            "clipboard_set" -> {
                val text = msg.optString("text", "")
                if (text.isNotEmpty()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Mobile Desk Remote", text))
                }
            }
            "clipboard_get" -> {
                val text = a11y?.readClipboard() ?: run {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                }
                webRtc.sendControl(JSONObject().put("type", "clipboard_data").put("text", text))
            }
        }
    }

    private fun adjustDeviceVolume(action: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (action) {
            "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_TOGGLE_MUTE,
                AudioManager.FLAG_SHOW_UI,
            )
        }
    }

    private fun sendScreenInfo() {
        val (w, h, _) = currentDisplayMetrics()
        val enc = webRtc.currentEncodedSize()
        val payload = JSONObject()
            .put("type", "screen_info")
            .put("width", w)
            .put("height", h)
        if (enc != null) {
            payload.put("streamWidth", enc.first).put("streamHeight", enc.second)
        }
        webRtc.sendControl(payload)
    }

    private fun flushPendingIce() {
        if (pendingIce.isEmpty()) return
        val copy = pendingIce.toList()
        pendingIce.clear()
        copy.forEach { (cand, mid, idx) -> webRtc.addRemoteIce(cand, mid, idx) }
    }

    private fun cleanupSession() {
        val wasHost = _uiState.value.sessionRole == SessionRole.HOST
        captureActive = false
        peerConnectionReady = false
        cachedOfferSdp = null
        pendingIce.clear()
        webRtc.closeSession()
        if (wasHost) {
            HostCaptureService.stop(context)
            RemoteControlAccessibilityService.disableNow()
            setAccessibilityEnabledViaSecureSettings(false)
        }
        _uiState.update {
            it.copy(
                sessionRole = SessionRole.NONE,
                sessionPhase = SessionPhase.IDLE,
                peerId = null,
                peerName = null,
                incomingCall = null,
                connectionType = null,
                rttMs = null,
                remoteAudioMuted = false,
                accessibilityEnabled = if (wasHost) false else isAccessibilityServiceEnabled(),
            )
        }
    }

    private fun currentDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Triple(b.width(), b.height(), dpi)
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            Triple(m.widthPixels, m.heightPixels, dpi)
        }
    }

    private fun setAccessibilityEnabledViaSecureSettings(enable: Boolean): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val expected = ComponentName(context, RemoteControlAccessibilityService::class.java)
        val current = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        val entries = current.split(':')
            .filter { it.isNotBlank() }
            .filterNot { ComponentName.unflattenFromString(it) == expected }
            .toMutableList()

        if (enable) {
            entries.add(expected.flattenToString())
        }

        return try {
            if (entries.isEmpty()) {
                Settings.Secure.putString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    "",
                )
                Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            } else {
                Settings.Secure.putString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    entries.joinToString(":"),
                )
                Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (RemoteControlAccessibilityService.instance != null) return true
        val expected = ComponentName(context, RemoteControlAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == expected
        }
    }

    private fun setNotice(text: String) {
        _uiState.update { it.copy(statusNotice = text, errorNotice = null) }
    }

    private fun setError(text: String) {
        _uiState.update { it.copy(errorNotice = text, statusNotice = null) }
    }
}
