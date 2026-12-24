package id.mobiledesk.app.data

enum class QualityPreset(
    val label: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val fps: Int,
    val minBitrateBps: Int,
    val startBitrateBps: Int,
    val maxBitrateBps: Int,
) {
    LOW("Hemat (480p)", 480, 960, 30, 500_000, 1_000_000, 1_500_000),
    BALANCED("Seimbang (720p)", 720, 1280, 30, 900_000, 2_200_000, 3_500_000),
    HIGH("Tinggi (1080p)", 720, 1600, 45, 1_500_000, 3_200_000, 5_500_000),
}

enum class ThemeMode(val label: String) {
    SYSTEM("Ikuti Sistem"),
    LIGHT("Terang"),
    DARK("Gelap"),
}

enum class SignalingStatus {
    DISCONNECTED,
    CONNECTING,
    ONLINE,
    ERROR,
}

enum class SessionRole {
    NONE,
    HOST,
    CONTROLLER,
}

enum class SessionPhase {
    IDLE,
    OUTGOING_CALL,
    WAITING_PERMISSION,
    CONNECTING_MEDIA,
    ACTIVE,
}

data class IncomingCall(
    val fromId: String,
    val fromName: String,
)

data class RecentDevice(
    val id: String,
    val name: String,
    val lastConnectedAt: Long,
)

data class AppUiState(
    val deviceId: String = "",
    val deviceName: String = "",
    val serverUrl: String = "",
    val qualityPreset: QualityPreset = QualityPreset.BALANCED,
    val audioEnabled: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val signalingStatus: SignalingStatus = SignalingStatus.DISCONNECTED,
    val signalingError: String? = null,
    val accessibilityEnabled: Boolean = false,
    val recentDevices: List<RecentDevice> = emptyList(),
    val sessionRole: SessionRole = SessionRole.NONE,
    val sessionPhase: SessionPhase = SessionPhase.IDLE,
    val peerId: String? = null,
    val peerName: String? = null,
    val incomingCall: IncomingCall? = null,
    val statusNotice: String? = null,
    val errorNotice: String? = null,
    val connectionType: String? = null,
    val rttMs: Long? = null,
    val remoteClipboard: String? = null,
    val remoteAudioMuted: Boolean = false,
    val remoteVideoAspect: Float = 9f / 19.5f,
    val turnEnabled: Boolean? = null,
)
