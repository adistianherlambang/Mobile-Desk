package id.mobiledesk.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class RemoteControlAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        onConnectionChanged?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Commands are driven explicitly by DataChannel messages.
    }

    override fun onInterrupt() {
        // Nothing to release mid-gesture.
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
            onConnectionChanged?.invoke(false)
        }
    }

    fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    fun performTap(normX: Float, normY: Float) {
        val (w, h) = screenSize()
        val x = (normX.coerceIn(0f, 1f) * w).coerceIn(1f, (w - 1).toFloat())
        val y = (normY.coerceIn(0f, 1f) * h).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 20L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performLongPress(normX: Float, normY: Float, durationMs: Long = 600L) {
        val (w, h) = screenSize()
        val x = (normX.coerceIn(0f, 1f) * w).coerceIn(1f, (w - 1).toFloat())
        val y = (normY.coerceIn(0f, 1f) * h).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply { moveTo(x, y) }
        val duration = durationMs.coerceIn(350L, 2_500L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performSwipe(normX1: Float, normY1: Float, normX2: Float, normY2: Float, durationMs: Long = 280L) {
        val (w, h) = screenSize()
        val x1 = (normX1.coerceIn(0f, 1f) * w).coerceIn(1f, (w - 1).toFloat())
        val y1 = (normY1.coerceIn(0f, 1f) * h).coerceIn(1f, (h - 1).toFloat())
        val x2 = (normX2.coerceIn(0f, 1f) * w).coerceIn(1f, (w - 1).toFloat())
        val y2 = (normY2.coerceIn(0f, 1f) * h).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val duration = durationMs.coerceIn(80L, 260L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performNav(action: String): Boolean {
        val globalAction = when (action) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            else -> return false
        }
        return performGlobalAction(globalAction)
    }

    fun inputText(text: String): Boolean {
        if (text.isEmpty()) return false
        val node = findFocusedEditableNode() ?: return false
        val currentText = node.text?.toString().orEmpty()
        // Ignore placeholder hint text returned by some apps when the field is empty.
        val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
        val base = if (isHint) "" else currentText
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, base + text)
        }
        val applied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (applied) return true

        // Fallback for custom web/compose inputs that reject ACTION_SET_TEXT.
        setClipboard(text)
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    fun performKey(action: String): Boolean {
        val node = findFocusedEditableNode()
        return when (action) {
            "enter" -> {
                if (node == null) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    inputText("\n")
                }
            }
            "backspace" -> {
                if (node == null) return false
                val text = node.text?.toString().orEmpty()
                val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
                if (isHint || text.isEmpty()) return false
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text.dropLast(1),
                    )
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            "delete", "clear" -> {
                if (node == null) return false
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            "select_all" -> {
                if (node == null) return false
                val len = node.text?.length ?: 0
                val args = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
            }
            "copy" -> node?.performAction(AccessibilityNodeInfo.ACTION_COPY) ?: false
            "paste" -> node?.performAction(AccessibilityNodeInfo.ACTION_PASTE) ?: false
            else -> false
        }
    }

    fun setClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Mobile Desk", text))
    }

    fun readClipboard(): String {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val item = clipboard.primaryClip?.getItemAt(0) ?: return ""
        return item.coerceToText(this)?.toString().orEmpty()
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val inputFocused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocused != null && inputFocused.isEditable) return inputFocused

        val root = rootInActiveWindow ?: return inputFocused
        return findFirstEditable(root) ?: inputFocused
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return if (node.isEditable) node else null
    }

    companion object {
        @Volatile
        var instance: RemoteControlAccessibilityService? = null

        var onConnectionChanged: ((Boolean) -> Unit)? = null

        fun disableNow() {
            instance?.disableSelf()
        }
    }
}
