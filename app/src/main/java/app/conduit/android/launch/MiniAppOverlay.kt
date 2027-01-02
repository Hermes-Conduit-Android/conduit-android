package app.conduit.android.launch

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * A small text chip a page can leave over other apps. It is dragged around
 * the screen and removed when the page stops it or the app closes. Android's
 * "draw over other apps" switch is asked for the first time it is used.
 */
class MiniAppOverlay(private val context: Context) {
    private var view: View? = null

    /** Whether Android lets Conduit draw over other apps. */
    fun canShow(): Boolean = allowed(context)

    /** Shows [text] over other apps, replacing what was there. False when Android doesn't allow it. */
    fun show(text: String): Boolean {
        remove()
        if (!canShow()) return false
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(96)
        }
        val label = TextView(context).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xCC1F1F1F.toInt())
            }
            elevation = dp(4).toFloat()
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        label.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = layout.x
                    startY = layout.y
                }
                MotionEvent.ACTION_MOVE -> {
                    layout.x = startX - (event.rawX - downX).toInt()
                    layout.y = startY + (event.rawY - downY).toInt()
                    runCatching { context.getSystemService(WindowManager::class.java)?.updateViewLayout(label, layout) }
                }
            }
            true
        }
        if (!add(context, label, layout)) return false
        view = label
        return true
    }

    fun remove() {
        val label = view ?: return
        view = null
        remove(context, label)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    companion object {
        /** Whether Android lets Conduit draw over other apps. Replaceable in tests. */
        @Volatile
        var allowed: (Context) -> Boolean = { Settings.canDrawOverlays(it) }

        /** Adds the chip to the screen. Replaceable in tests: Robolectric has no overlay window. */
        @Volatile
        var add: (Context, View, WindowManager.LayoutParams) -> Boolean = { context, view, params ->
            runCatching { context.getSystemService(WindowManager::class.java)?.addView(view, params); true }.getOrDefault(false)
        }

        /** Takes the chip off the screen. Replaceable in tests. */
        @Volatile
        var remove: (Context, View) -> Unit = { context, view ->
            runCatching { context.getSystemService(WindowManager::class.java)?.removeView(view) }
        }
    }
}
