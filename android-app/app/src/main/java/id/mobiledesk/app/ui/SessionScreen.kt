package id.mobiledesk.app.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import id.mobiledesk.app.data.AppUiState
import id.mobiledesk.app.data.SessionPhase
import id.mobiledesk.app.data.SessionRole
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSink
import kotlin.math.hypot

@Composable
fun SessionScreen(
    state: AppUiState,
    eglBaseContext: EglBase.Context,
    attachRemoteSink: (VideoSink?) -> Unit,
    onTap: (Float, Float) -> Unit,
    onLongPress: (Float, Float, Long) -> Unit,
    onSwipe: (Float, Float, Float, Float, Long) -> Unit,
    onNav: (String) -> Unit,
    onSendText: (String) -> Unit,
    onSendKey: (String) -> Unit,
    onVolume: (String) -> Unit,
    onPushClipboard: () -> Unit,
    onPullClipboard: () -> Unit,
    onToggleAudioMute: () -> Unit,
    onHangup: () -> Unit,
) {
    if (state.sessionRole == SessionRole.HOST) {
        HostActiveScreen(state = state, onHangup = onHangup)
    } else {
        ControllerSessionScreen(
            state = state,
            eglBaseContext = eglBaseContext,
            attachRemoteSink = attachRemoteSink,
            onTap = onTap,
            onLongPress = onLongPress,
            onSwipe = onSwipe,
            onNav = onNav,
            onSendText = onSendText,
            onSendKey = onSendKey,
            onVolume = onVolume,
            onPushClipboard = onPushClipboard,
            onPullClipboard = onPullClipboard,
            onToggleAudioMute = onToggleAudioMute,
            onHangup = onHangup,
        )
    }
}

@Composable
private fun HostActiveScreen(
    state: AppUiState,
    onHangup: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "Sedang Dikontrol",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = "Perangkat: ${state.peerName ?: "Android"} (${formatDeviceId(state.peerId.orEmpty())})",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val phaseLabel = when (state.sessionPhase) {
                SessionPhase.WAITING_PERMISSION -> "Menunggu izin berbagi layar dari Anda"
                SessionPhase.CONNECTING_MEDIA -> "Membangun koneksi WebRTC"
                SessionPhase.ACTIVE -> buildString {
                    append("Sesi aktif")
                    state.connectionType?.let { append(" ($it)") }
                    state.rttMs?.let { append(" $it ms") }
                }
                else -> "Menyiapkan sesi"
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Text(
                    text = phaseLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
            if (!state.accessibilityEnabled) {
                Text(
                    text = "Aksesibilitas belum aktif, sehingga sentuhan dari perangkat pengontrol belum dapat dijalankan.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = "Anda dapat keluar dari aplikasi ini agar pengontrol mengoperasikan layar lain, atau tekan Putuskan kapan saja lewat notifikasi.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Button(
            onClick = onHangup,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
        ) {
            Icon(Icons.Outlined.CallEnd, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("Putuskan Sesi", fontWeight = FontWeight.Medium)
        }
    }
}

private enum class ToolPanel { NONE, KEYBOARD, CLIPBOARD, VOLUME }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ControllerSessionScreen(
    state: AppUiState,
    eglBaseContext: EglBase.Context,
    attachRemoteSink: (VideoSink?) -> Unit,
    onTap: (Float, Float) -> Unit,
    onLongPress: (Float, Float, Long) -> Unit,
    onSwipe: (Float, Float, Float, Float, Long) -> Unit,
    onNav: (String) -> Unit,
    onSendText: (String) -> Unit,
    onSendKey: (String) -> Unit,
    onVolume: (String) -> Unit,
    onPushClipboard: () -> Unit,
    onPullClipboard: () -> Unit,
    onToggleAudioMute: () -> Unit,
    onHangup: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val touchSlop = remember { ViewConfiguration.get(context).scaledTouchSlop }
    var videoBoxSize by remember { mutableStateOf(IntSize.Zero) }
    var measuredVideoAspect by remember { mutableFloatStateOf(state.remoteVideoAspect) }
    var toolbarExpanded by rememberSaveable { mutableStateOf(true) }
    var activePanel by rememberSaveable { mutableStateOf(ToolPanel.NONE) }
    var textDraft by rememberSaveable { mutableStateOf("") }

    var downX by remember { mutableStateOf(0f) }
    var downY by remember { mutableStateOf(0f) }
    var downTime by remember { mutableStateOf(0L) }

    // Controller chrome is always dark regardless of app theme, so keep system bar icons light.
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevStatus = controller?.isAppearanceLightStatusBars
        val prevNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (prevStatus != null) controller?.isAppearanceLightStatusBars = prevStatus
            if (prevNav != null) controller?.isAppearanceLightNavigationBars = prevNav
        }
    }

    val rendererEvents = remember {
        object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {}
            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                if (videoWidth <= 0 || videoHeight <= 0) return
                val isRotated = rotation == 90 || rotation == 270
                val w = (if (isRotated) videoHeight else videoWidth).toFloat()
                val h = (if (isRotated) videoWidth else videoHeight).toFloat()
                val aspect = w / h
                if (aspect in 0.2f..5f) {
                    view.post { measuredVideoAspect = aspect }
                }
            }
        }
    }

    val renderer = remember {
        SurfaceViewRenderer(context).apply {
            init(eglBaseContext, rendererEvents)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setEnableHardwareScaler(false)
            setMirror(false)
        }
    }

    DisposableEffect(renderer) {
        attachRemoteSink(renderer)
        onDispose {
            attachRemoteSink(null)
            renderer.release()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D10))
            .systemBarsPadding()
            .imePadding(),
    ) {
        // Minimal session status bar so remote content dominates.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF13191F))
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.peerName ?: formatDeviceId(state.peerId.orEmpty()),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFFF1F5F9),
                    maxLines = 1,
                )
                val meta = when (state.sessionPhase) {
                    SessionPhase.OUTGOING_CALL -> "Menunggu persetujuan Host"
                    SessionPhase.CONNECTING_MEDIA -> "Menyiapkan video layar"
                    SessionPhase.ACTIVE -> buildString {
                        append(state.connectionType ?: "Terhubung")
                        state.rttMs?.let { append(" ($it ms)") }
                    }
                    else -> "Memproses"
                }
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8),
                    maxLines = 1,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onToggleAudioMute,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = if (state.remoteAudioMuted) {
                            Icons.AutoMirrored.Outlined.VolumeOff
                        } else {
                            Icons.AutoMirrored.Outlined.VolumeUp
                        },
                        contentDescription = if (state.remoteAudioMuted) {
                            "Aktifkan suara Host"
                        } else {
                            "Bisukan suara Host"
                        },
                        tint = Color(0xFFF1F5F9),
                    )
                }
                IconButton(
                    onClick = { toolbarExpanded = !toolbarExpanded },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = if (toolbarExpanded) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess,
                        contentDescription = if (toolbarExpanded) "Sembunyikan kontrol" else "Tampilkan kontrol",
                        tint = Color(0xFFF1F5F9),
                    )
                }
                IconButton(
                    onClick = onHangup,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CallEnd,
                        contentDescription = "Putuskan sesi",
                        tint = DangerRedDark,
                    )
                }
            }
        }

        // Full-bleed container holding an aspect-fitted video surface so remote pixels are never cropped.
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF0A0D10)),
            contentAlignment = Alignment.Center,
        ) {
            val effectiveAspect = if (measuredVideoAspect in 0.2f..5f) {
                measuredVideoAspect
            } else {
                state.remoteVideoAspect
            }
            val containerW = maxWidth
            val containerH = maxHeight
            val containerAspect = if (containerH.value > 0f) containerW.value / containerH.value else 1f
            val fitW = if (containerAspect > effectiveAspect) containerH * effectiveAspect else containerW
            val fitH = if (containerAspect > effectiveAspect) containerH else containerW / effectiveAspect

            Box(
                modifier = Modifier
                    .size(width = fitW, height = fitH)
                    .onSizeChanged { videoBoxSize = it }
                    .pointerInteropFilter { event ->
                        if (state.sessionPhase != SessionPhase.ACTIVE) return@pointerInteropFilter false
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = event.x
                                downY = event.y
                                downTime = event.eventTime
                                true
                            }
                            MotionEvent.ACTION_UP -> {
                                val w = videoBoxSize.width.toFloat()
                                val h = videoBoxSize.height.toFloat()
                                if (w > 0f && h > 0f) {
                                    val sx = (downX / w).coerceIn(0f, 1f)
                                    val sy = (downY / h).coerceIn(0f, 1f)
                                    val ex = (event.x / w).coerceIn(0f, 1f)
                                    val ey = (event.y / h).coerceIn(0f, 1f)
                                    val dist = hypot(event.x - downX, event.y - downY)
                                    val elapsed = (event.eventTime - downTime).coerceAtLeast(1L)
                                    when {
                                        dist > touchSlop -> onSwipe(sx, sy, ex, ey, elapsed.coerceIn(100L, 1_500L))
                                        elapsed >= 500L -> onLongPress(sx, sy, elapsed)
                                        else -> onTap(sx, sy)
                                    }
                                }
                                true
                            }
                            else -> true
                        }
                    },
            ) {
                AndroidView(
                    factory = { renderer },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (state.sessionPhase != SessionPhase.ACTIVE) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xCC13191F),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(color = SignalTealDark, strokeWidth = 3.dp)
                        Text(
                            text = when (state.sessionPhase) {
                                SessionPhase.OUTGOING_CALL -> "Menunggu perangkat Host menerima..."
                                else -> "Menghubungkan tampilan layar..."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFF1F5F9),
                        )
                    }
                }
            }
        }

        if (toolbarExpanded) {
            Surface(
                color = Color(0xFF13191F),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (activePanel) {
                        ToolPanel.KEYBOARD -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = textDraft,
                                    onValueChange = { textDraft = it },
                                    placeholder = { Text("Ketik teks untuk Host", color = Color(0xFF94A3B8)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        onSendText(textDraft)
                                        textDraft = ""
                                    },
                                    enabled = textDraft.isNotEmpty(),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Kirim")
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SmallDarkButton("Enter") { onSendKey("enter") }
                                SmallDarkButton("Hapus") { onSendKey("backspace") }
                                SmallDarkButton("Pilih Semua") { onSendKey("select_all") }
                                SmallDarkButton("Kosongkan") { onSendKey("clear") }
                                SmallDarkButton("Salin") { onSendKey("copy") }
                                SmallDarkButton("Tempel") { onSendKey("paste") }
                            }
                        }
                        ToolPanel.CLIPBOARD -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onPushClipboard,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Kirim ke Host", color = Color(0xFFF1F5F9))
                                }
                                OutlinedButton(
                                    onClick = onPullClipboard,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Ambil dari Host", color = Color(0xFFF1F5F9))
                                }
                            }
                            if (!state.remoteClipboard.isNullOrEmpty()) {
                                Text(
                                    text = "Clipboard Host disalin: ${state.remoteClipboard.take(80)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8),
                                    maxLines = 2,
                                )
                            }
                        }
                        ToolPanel.VOLUME -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onVolume("down") },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Vol -", color = Color(0xFFF1F5F9))
                                }
                                OutlinedButton(
                                    onClick = { onVolume("mute") },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Bisu", color = Color(0xFFF1F5F9))
                                }
                                OutlinedButton(
                                    onClick = { onVolume("up") },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Vol +", color = Color(0xFFF1F5F9))
                                }
                            }
                        }
                        ToolPanel.NONE -> {}
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ToolbarAction(Icons.AutoMirrored.Outlined.ArrowBack, "Back") { onNav("back") }
                        ToolbarAction(Icons.Outlined.Home, "Home") { onNav("home") }
                        ToolbarAction(Icons.Outlined.ViewCarousel, "Recent") { onNav("recents") }
                        ToolbarAction(Icons.Outlined.Notifications, "Notif") { onNav("notifications") }
                        ToolbarAction(
                            Icons.Outlined.Keyboard,
                            "Teks",
                            selected = activePanel == ToolPanel.KEYBOARD,
                        ) {
                            activePanel = if (activePanel == ToolPanel.KEYBOARD) ToolPanel.NONE else ToolPanel.KEYBOARD
                        }
                        ToolbarAction(
                            Icons.Outlined.ContentPaste,
                            "Clip",
                            selected = activePanel == ToolPanel.CLIPBOARD,
                        ) {
                            activePanel = if (activePanel == ToolPanel.CLIPBOARD) ToolPanel.NONE else ToolPanel.CLIPBOARD
                        }
                        ToolbarAction(
                            Icons.AutoMirrored.Outlined.VolumeUp,
                            "Volume",
                            selected = activePanel == ToolPanel.VOLUME,
                        ) {
                            activePanel = if (activePanel == ToolPanel.VOLUME) ToolPanel.NONE else ToolPanel.VOLUME
                        }
                        ToolbarAction(Icons.Outlined.Lock, "Kunci") { onNav("lock") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolbarAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = if (selected) SignalTeal else Color.Transparent
    val fg = if (selected) Color.White else Color(0xFFE2E8F0)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = bg,
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(imageVector = icon, contentDescription = label, tint = fg, modifier = Modifier.size(20.dp))
            Spacer(Modifier.height(2.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = fg)
        }
    }
}

@Composable
private fun SmallDarkButton(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.heightIn(min = 44.dp),
    ) {
        Text(text = label, color = Color(0xFFF1F5F9))
    }
}
