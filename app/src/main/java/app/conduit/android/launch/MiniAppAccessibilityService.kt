package app.conduit.android.launch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.MiniAppParse
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lets a mini app the user allowed read what another app is showing on screen
 * and tap at one point, through Android's accessibility service.
 *
 * Android keeps it shut until the user turns Conduit's accessibility service
 * on in Settings > Accessibility; on Android 13 and newer a sideloaded app
 * also needs **Allow restricted settings** in App info first. Nothing is
 * kept: one call reads the screen once, or sends one tap.
 */
class MiniAppAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    /**
     * The screen now: `app` is the package in front, and `nodes` lists what it shows, in
     * reading order, each `{ text, desc, bounds, clickable, editable }` (`bounds` is
     * `[left, top, right, bottom]` in screen pixels). Null when Android has no window to read.
     */
    private fun readScreen(): JSONObject? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val nodes = JSONArray()
        collect(root, nodes, 0)
        return JSONObject()
            .put("app", root.packageName?.toString().orEmpty())
            .put("nodes", nodes)
    }

    private fun collect(node: AccessibilityNodeInfo, into: JSONArray, depth: Int) {
        if (into.length() >= MiniAppLimits.MAX_SCREEN_NODES || depth > MAX_SCREEN_DEPTH) return
        val text = node.text?.toString().orEmpty()
        val description = node.contentDescription?.toString().orEmpty()
        if (text.isNotEmpty() || description.isNotEmpty()) {
            val bounds = Rect()
            runCatching { node.getBoundsInScreen(bounds) }
            val item = JSONObject()
                .put("text", MiniAppParse.cut(text, MiniAppLimits.MAX_SCREEN_TEXT))
                .put("desc", MiniAppParse.cut(description, MiniAppLimits.MAX_SCREEN_TEXT))
                .put("bounds", JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
            if (node.isClickable) item.put("clickable", true)
            if (node.isEditable) item.put("editable", true)
            into.put(item)
        }
        for (index in 0 until node.childCount) {
            if (into.length() >= MiniAppLimits.MAX_SCREEN_NODES) return
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            collect(child, into, depth + 1)
        }
    }

    /** One tap at screen pixels ([x], [y]); [done] says whether Android did it. */
    private fun tapAt(x: Float, y: Float, done: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_MS))
            .build()
        val sent = runCatching {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = done(true)

                override fun onCancelled(gestureDescription: GestureDescription?) = done(false)
            }, null)
        }.getOrDefault(false)
        if (!sent) done(false)
    }

    companion object {
        private const val MAX_SCREEN_DEPTH = 40
        private const val TAP_MS = 60L

        @Volatile
        private var connected: MiniAppAccessibilityService? = null

        /** What is on screen now, or null when Android hasn't connected the service. Replaceable in tests. */
        @Volatile
        var screen: () -> JSONObject? = { connected?.readScreen() }

        /** Sends one tap at screen pixels ([x], [y]) and says whether Android did it. Replaceable in tests. */
        @Volatile
        var tap: (Float, Float, (Boolean) -> Unit) -> Unit = { x, y, done ->
            val service = connected
            if (service == null) done(false) else service.tapAt(x, y, done)
        }
    }
}
