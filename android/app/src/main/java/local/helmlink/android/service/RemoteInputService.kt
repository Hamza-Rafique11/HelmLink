package local.helmlink.android.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Clean AccessibilityService that injects touch gestures, navigation actions,
 * and text received from a cryptographically verified HelmLink peer.
 * Never reads or uploads screen content for any other purpose.
 */
class RemoteInputService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: RemoteInputService? = null
            private set

        fun screenSize(ctx: Context): Pair<Int, Int> {
            val wm = ctx.getSystemService(WINDOW_SERVICE) as WindowManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val m = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(m)
                m.widthPixels to m.heightPixels
            }
        }
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun handle(ev: JSONObject) {
        val (w, h) = screenSize(this)
        when (ev.optString("t")) {
            "tap" -> dispatchStroke(clamp01(ev.optDouble("x")) * w, clamp01(ev.optDouble("y")) * h, null, null, 60L)
            "long" -> dispatchStroke(clamp01(ev.optDouble("x")) * w, clamp01(ev.optDouble("y")) * h, null, null, 750L)
            "swipe" -> {
                val ms = ev.optLong("ms", 300L).coerceIn(40L, 3000L)
                dispatchStroke(
                    clamp01(ev.optDouble("x1")) * w,
                    clamp01(ev.optDouble("y1")) * h,
                    clamp01(ev.optDouble("x2")) * w,
                    clamp01(ev.optDouble("y2")) * h,
                    ms
                )
            }
            "nav" -> {
                val action = when (ev.optString("a")) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    else -> return
                }
                performGlobalAction(action)
            }
            "text" -> insertText(ev.optString("s").take(4000))
            "key" -> when (ev.optString("code")) {
                "Backspace" -> backspace()
                "Enter" -> enter()
            }
        }
    }

    private fun clamp01(v: Double): Float = (if (v.isNaN()) 0.0 else v).coerceIn(0.0, 1.0).toFloat()

    private fun dispatchStroke(x1: Float, y1: Float, x2: Float?, y2: Float?, ms: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            if (x2 != null && y2 != null) lineTo(x2, y2) else lineTo(x1 + 0.5f, y1 + 0.5f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, ms))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun focusedNode(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun currentText(node: AccessibilityNodeInfo): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) ""
        else node.text?.toString().orEmpty()

    private fun setText(node: AccessibilityNodeInfo, text: CharSequence, cursor: Int) {
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        )
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            }
        )
    }

    private fun insertText(s: String) {
        val node = focusedNode() ?: return
        val cur = currentText(node)
        val start = node.textSelectionStart.takeIf { it >= 0 } ?: cur.length
        val end = node.textSelectionEnd.takeIf { it >= 0 } ?: start
        val a = minOf(start, end).coerceIn(0, cur.length)
        val b = maxOf(start, end).coerceIn(0, cur.length)
        setText(node, cur.substring(0, a) + s + cur.substring(b), a + s.length)
    }

    private fun backspace() {
        val node = focusedNode() ?: return
        val cur = currentText(node)
        val start = (node.textSelectionStart.takeIf { it >= 0 } ?: cur.length).coerceIn(0, cur.length)
        val end = (node.textSelectionEnd.takeIf { it >= 0 } ?: start).coerceIn(0, cur.length)
        if (start != end) {
            val a = minOf(start, end)
            val b = maxOf(start, end)
            setText(node, cur.substring(0, a) + cur.substring(b), a)
        } else if (start > 0) {
            setText(node, cur.substring(0, start - 1) + cur.substring(start), start - 1)
        }
    }

    private fun enter() {
        val node = focusedNode() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else {
            insertText("\n")
        }
    }
}
