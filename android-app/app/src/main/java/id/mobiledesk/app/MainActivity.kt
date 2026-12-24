package id.mobiledesk.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import id.mobiledesk.app.data.SessionPhase
import id.mobiledesk.app.service.HostCaptureService
import id.mobiledesk.app.ui.HomeScreen
import id.mobiledesk.app.ui.IncomingCallDialog
import id.mobiledesk.app.ui.MobileDeskTheme
import id.mobiledesk.app.ui.SessionScreen
import id.mobiledesk.app.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    private lateinit var sessionManager: RemoteSessionManager

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            HostCaptureService.start(this, result.resultCode, result.data!!)
        } else {
            sessionManager.onProjectionDenied()
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Permissions are optional for basic control; media/audio checks run before capture.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        sessionManager = (application as MobileDeskApp).sessionManager
        sessionManager.onRequestMediaProjection = {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }
        requestRuntimePermissions()

        setContent {
            val state by sessionManager.uiState.collectAsState()
            var showSettings by rememberSaveable { mutableStateOf(false) }

            // Keep screen awake during active control sessions.
            if (state.sessionPhase == SessionPhase.ACTIVE) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            MobileDeskTheme(themeMode = state.themeMode) {
                when {
                    state.sessionPhase != SessionPhase.IDLE -> {
                        SessionScreen(
                            state = state,
                            eglBaseContext = sessionManager.eglBaseContext,
                            attachRemoteSink = sessionManager::attachRemoteSink,
                            onTap = sessionManager::sendTap,
                            onLongPress = sessionManager::sendLongPress,
                            onSwipe = sessionManager::sendSwipe,
                            onNav = sessionManager::sendNav,
                            onSendText = sessionManager::sendText,
                            onSendKey = sessionManager::sendKey,
                            onVolume = sessionManager::sendVolume,
                            onPushClipboard = sessionManager::pushLocalClipboardToHost,
                            onPullClipboard = sessionManager::requestHostClipboard,
                            onToggleAudioMute = sessionManager::toggleRemoteAudioMute,
                            onHangup = { sessionManager.hangup("ended") },
                        )
                    }
                    showSettings -> {
                        SettingsScreen(
                            state = state,
                            onBack = { showSettings = false },
                            onSave = sessionManager::updateSettings,
                        )
                    }
                    else -> {
                        HomeScreen(
                            state = state,
                            onCopyId = sessionManager::copyDeviceId,
                            onConnectTarget = sessionManager::callDevice,
                            onRemoveRecent = sessionManager::removeRecentDevice,
                            onOpenSettings = { showSettings = true },
                            onOpenAccessibilitySettings = {
                                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                            onReconnect = sessionManager::connectSignaling,
                            onDismissNotice = sessionManager::clearNotices,
                        )
                    }
                }

                state.incomingCall?.let { call ->
                    IncomingCallDialog(
                        call = call,
                        accessibilityEnabled = state.accessibilityEnabled,
                        onAccept = sessionManager::acceptIncomingCall,
                        onReject = { sessionManager.rejectIncomingCall("declined") },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        sessionManager.refreshAccessibilityStatus()
    }

    override fun onDestroy() {
        sessionManager.onRequestMediaProjection = null
        super.onDestroy()
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }
}
