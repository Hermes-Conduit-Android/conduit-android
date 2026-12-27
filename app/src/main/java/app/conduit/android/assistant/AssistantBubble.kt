package app.conduit.android.assistant

import android.animation.Animator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.LiquidOrbPresets
import app.conduit.android.ui.theme.isMotionAllowed
import app.conduit.android.voice.ReplyState
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Whether the bubble listens. [Starting] is from the tap until the microphone hears. */
internal enum class BubbleMic { Off, Starting, On }

/** What the bubble shows. [answerReady] stays until the overlay is opened again. */
internal data class BubbleLook(
    val name: String, val state: ReplyState = ReplyState.None, val answerReady: Boolean = false,
    val mic: BubbleMic = BubbleMic.Off, /** What a tap does, for a screen reader. */ val tapLabel: String = tr("Talk"),
) {
    /** For a screen reader, and all the bubble ever says: never the reply's words. */
    val label: String get() = listOfNotNull(
        name,
        if (mic == BubbleMic.On) tr("Listening") else if (mic == BubbleMic.Starting) tr("Starting microphone…") else when (state) {
            ReplyState.Thinking, ReplyState.Preparing -> tr("Thinking")
            ReplyState.Playing -> tr("Speaking")
            ReplyState.Paused -> tr("Paused")
            ReplyState.NeedsYou -> tr("Needs you")
            ReplyState.None -> if (answerReady) tr("Answer ready") else null
        },
    ).joinToString(" · ")
    val moves: Boolean get() = mic == BubbleMic.Off && (state == ReplyState.Thinking || state.sounds)
}

/**
 * The bot's picture floating over other apps while the assistant is minimized, for those who turned it
 * on and allowed Android's "Display over other apps". A tap talks from here, a hold opens the chat again;
 * dragged to the bottom it goes away and takes the reply with it. The picture is drawn once: only the
 * ring around it moves, and only while the bot is thinking or speaking, or hears a voice.
 */
internal class AssistantBubble(
    context: Context, private val prefs: AssistantPrefs, private val picture: () -> Bitmap?,
    private val onTap: () -> Unit, private val onOpen: () -> Unit, private val onDismiss: () -> Unit,
) {
    private val context = overlayContext(context)
    private val windows = this.context.getSystemService(WindowManager::class.java)
    @VisibleForTesting internal var view: BubbleView? = null; private set
    private var target: TextView? = null

    val isShown: Boolean get() = view != null

    fun show(look: BubbleLook) {
        val shown = view ?: BubbleView().also { fresh ->
            fresh.setFace(picture() ?: monogram(look.name) ?: appIcon())
            place(fresh)
            runCatching { windows.addView(fresh, fresh.params) }
                .onFailure { Log.w("Conduit", "no assistant bubble: ${it.javaClass.simpleName}"); return }
            view = fresh
        }
        shown.show(look)
    }

    /** The voice it hears, from 0 to 1. */
    fun hear(level: Float) { view?.hear(level) }

    fun hide() {
        hideTarget()
        view?.let { it.still(); runCatching { windows.removeViewImmediate(it) } }
        view = null
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    /** The room between the system bars and cutouts, where Android also puts the window's own zero point. */
    private fun room(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val metrics = windows.currentWindowMetrics
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        Point(metrics.bounds.width() - bars.left - bars.right, metrics.bounds.height() - bars.top - bars.bottom)
    } else {
        @Suppress("DEPRECATION")
        Point().also { windows.defaultDisplay.getSize(it) }
    }

    /** At the side it was left on, as far down as it was, whatever shape the screen has now. */
    private fun place(bubble: BubbleView) {
        val room = room()
        bubble.params.x = if (prefs.bubbleOnLeft) 0 else room.x - bubble.params.width
        bubble.params.y = ((room.y - dp(STRIP) - bubble.params.height).coerceAtLeast(0) * prefs.bubbleHeight).roundToInt()
    }

    private fun move(bubble: BubbleView) { if (view === bubble) runCatching { windows.updateViewLayout(bubble, bubble.params) } }

    private fun showTarget() {
        if (target != null) return
        val label = TextView(context).apply {
            text = tr("Close"); setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(28).toFloat() }
        }
        target = label
        lightTarget(false)
        val params = overlayParams(dp(160), dp(56), WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.y = dp(24)
        runCatching { windows.addView(label, params) }
    }

    private fun lightTarget(on: Boolean) { (target?.background as? GradientDrawable)?.setColor(if (on) 0xFFD64545.toInt() else 0xD9202329.toInt()) }
    private fun hideTarget() { target?.let { runCatching { windows.removeViewImmediate(it) } }; target = null }

    private fun overlayParams(width: Int, height: Int, extraFlags: Int = 0) = WindowManager.LayoutParams(
        width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or extraFlags, PixelFormat.TRANSLUCENT,
    ).apply { title = "Conduit assistant" }

    /** The bot's first letter, for one without a picture; null when the name has none. */
    private fun monogram(name: String): Bitmap? {
        val letter = name.firstOrNull(Char::isLetterOrDigit)?.uppercase() ?: return null
        val size = dp(FACE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LiquidOrbPresets.LISTENING.colorD.toArgb() }
        return createBitmap(size, size).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
            paint.apply { color = Color.WHITE; textSize = size * 0.45f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
            canvas.drawText(letter, size / 2f, size / 2f - (paint.ascent() + paint.descent()) / 2f, paint)
        }
    }

    private fun appIcon(): Bitmap = context.applicationInfo.loadIcon(context.packageManager).toBitmap(dp(FACE), dp(FACE))

    @SuppressLint("ViewConstructor")
    internal inner class BubbleView : FrameLayout(context) {
        val params = overlayParams(dp(SIZE), dp(SIZE)).apply { gravity = Gravity.TOP or Gravity.LEFT }
        private val face = ImageView(context)
        private val ring = RingView(context, context.resources.displayMetrics.density)
        /** Tells listening apart without its color or movement. */
        private val mic = ImageView(context).apply {
            setImageResource(R.drawable.ic_assistant_mic); setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(LiquidOrbPresets.LISTENING.colorD.toArgb()); setStroke(dp(1), Color.WHITE) }
        }
        private val dot = View(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(LiquidOrbPresets.LISTENING.colorB.toArgb()); setStroke(dp(2), Color.WHITE) }
        }
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var look: BubbleLook? = null
        private var motion: Animator? = null
        @VisibleForTesting internal val isMoving: Boolean get() = motion != null
        private var slide: ValueAnimator? = null
        private var screenOn = true
        private var density = context.resources.displayMetrics.densityDpi
        private var downX = 0f; private var downY = 0f
        private var fromX = 0; private var fromY = 0
        private var dragging = false
        private var held = false
        private val hold = Runnable { held = performLongClick() }

        init {
            addView(face, LayoutParams(dp(FACE), dp(FACE), Gravity.CENTER))
            addView(ring, LayoutParams(dp(SIZE), dp(SIZE), Gravity.CENTER))
            addView(dot, LayoutParams(dp(14), dp(14), Gravity.TOP or Gravity.RIGHT).apply { topMargin = dp(4); rightMargin = dp(4) })
            addView(mic, LayoutParams(dp(22), dp(22), Gravity.BOTTOM or Gravity.RIGHT))
            isClickable = true
            setOnClickListener { Haptics.tap(this); onTap() }
            setOnLongClickListener { onOpen(); true }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        fun setFace(bitmap: Bitmap) = face.setImageBitmap(bitmap)

        fun show(next: BubbleLook) {
            if (next == look) return
            look = next
            contentDescription = next.label
            dot.visibility = if (next.answerReady && next.mic == BubbleMic.Off) VISIBLE else GONE
            mic.visibility = if (next.mic != BubbleMic.Off) VISIBLE else GONE
            ring.look(
                if (next.mic != BubbleMic.Off) LiquidOrbPresets.LISTENING.colorB.toArgb() else when (next.state) {
                    ReplyState.Thinking, ReplyState.Preparing -> LiquidOrbPresets.LISTENING.colorB
                    ReplyState.Playing, ReplyState.Paused -> LiquidOrbPresets.SPEAKING.colorA
                    ReplyState.NeedsYou -> LiquidOrbPresets.SPEAKING.colorD
                    ReplyState.None -> LiquidOrbPresets.IDLE.colorC
                }.toArgb(),
                whole = next.mic != BubbleMic.Off || next.state != ReplyState.Thinking && next.state != ReplyState.Preparing,
                listens = next.mic != BubbleMic.Off,
            )
            ring.alpha = if (next.mic != BubbleMic.Off) { if (next.mic == BubbleMic.On) 1f else 0.6f } else if (next.state == ReplyState.Paused || next.state == ReplyState.None) 0.5f else 1f
            settle()
        }

        /** Fades a little when nothing is happening, and moves the ring only while something is. */
        private fun settle() {
            val now = look ?: return
            alpha = if (now.state == ReplyState.None && now.mic == BubbleMic.Off && !now.answerReady && !dragging) 0.7f else 1f
            motion?.cancel(); motion = null
            ring.rotation = 0f
            val still = !screenOn || !isMotionAllowed(context)
            ring.voice = if (still || now.mic != BubbleMic.On) null else 0f
            if (!now.moves || still) return
            motion = if (now.state == ReplyState.Playing) {
                ObjectAnimator.ofFloat(ring, ALPHA, 1f, 0.45f).apply { duration = 900; repeatMode = ValueAnimator.REVERSE }
            } else {
                ObjectAnimator.ofFloat(ring, ROTATION, 0f, 360f).apply { duration = 1_600; interpolator = null }
            }.apply { repeatCount = ValueAnimator.INFINITE; start() }
        }

        fun hear(level: Float) { ring.voice = ring.voice?.let { maxOf(level.coerceIn(0f, 1f), it * 0.7f) } }

        fun still() { motion?.cancel(); motion = null; slide?.cancel(); slide = null }

        private val powerSave = object : BroadcastReceiver() { override fun onReceive(context: Context?, intent: Intent?) = settle() }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            ContextCompat.registerReceiver(context, powerSave, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            removeCallbacks(hold)
            runCatching { context.unregisterReceiver(powerSave) }
        }

        override fun onScreenStateChanged(screenState: Int) {
            super.onScreenStateChanged(screenState)
            screenOn = screenState != SCREEN_STATE_OFF
            settle()
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            // Posted, as folding reports the new shape before the window has it.
            post {
                if (view !== this) return@post
                if (density != context.resources.displayMetrics.densityDpi) { val now = look; hide(); now?.let(this@AssistantBubble::show) }
                else { slide?.cancel(); place(this); move(this) }
            }
        }

        override fun onInterceptTouchEvent(event: MotionEvent) = true

        @SuppressLint("ClickableViewAccessibility") // A tap ends in performClick, a hold in performLongClick.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val overTarget = params.y + height > room().y - dp(STRIP)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    slide?.cancel()
                    downX = event.rawX; downY = event.rawY; fromX = params.x; fromY = params.y
                    held = false; postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> if (!held) {
                    val dx = event.rawX - downX; val dy = event.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) { dragging = true; removeCallbacks(hold); settle(); showTarget() }
                    if (dragging) {
                        val room = room()
                        params.x = (fromX + dx.roundToInt()).coerceIn(0, (room.x - width).coerceAtLeast(0))
                        params.y = (fromY + dy.roundToInt()).coerceIn(0, (room.y - height).coerceAtLeast(0))
                        move(this)
                        lightTarget(params.y + height > room.y - dp(STRIP))
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(hold)
                    if (dragging) { drop(); if (overTarget) onDismiss() else snap() } else if (!held) performClick()
                }
                MotionEvent.ACTION_CANCEL -> { removeCallbacks(hold); if (dragging) { drop(); snap() } }
            }
            return true
        }

        private fun drop() { dragging = false; hideTarget(); settle() }

        /** To the nearest side, remembered with the height as a share of the screen. */
        private fun snap() {
            val room = room()
            prefs.bubbleOnLeft = params.x + width / 2 < room.x / 2
            prefs.bubbleHeight = params.y / (room.y - dp(STRIP) - height).coerceAtLeast(1).toFloat()
            val from = params.x
            place(this)
            val to = params.x
            if (abs(from - to) < 2 || !isMotionAllowed(context)) { move(this); return }
            slide = ValueAnimator.ofInt(from, to).apply {
                duration = 180
                addUpdateListener { params.x = it.animatedValue as Int; move(this@BubbleView) }
                start()
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
            info.addAction(AccessibilityAction(AccessibilityAction.ACTION_CLICK.id, look?.tapLabel ?: tr("Talk")))
            info.addAction(AccessibilityAction(AccessibilityAction.ACTION_LONG_CLICK.id, tr("Open")))
            info.addAction(AccessibilityAction(AccessibilityAction.ACTION_DISMISS.id, tr("Dismiss")))
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action == AccessibilityAction.ACTION_DISMISS.id) { onDismiss(); return true }
            return super.performAccessibilityAction(action, arguments)
        }
    }

    /** A thin circle, or three quarters of one that shows it turning. While listening it is thick, and swells with the voice. */
    private class RingView(context: Context, private val density: Float) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private var sweep = 360f
        private var listens = false
        /** From 0 to 1; null for a listening ring that keeps still. */
        var voice: Float? = null
            set(value) { if (field != value) { field = value; if (listens) invalidate() } }

        fun look(color: Int, whole: Boolean, listens: Boolean) { paint.color = color; sweep = if (whole) 360f else 270f; this.listens = listens; invalidate() }

        override fun onDraw(canvas: Canvas) {
            val stroke = (if (listens) voice?.let { 4.5f + 2.5f * it } ?: 6f else 3f) * density
            paint.strokeWidth = stroke
            // It grows outwards only, clear of the picture.
            val radius = (FACE / 2 + if (listens) 1 else 2) * density + stroke / 2
            canvas.drawArc(width / 2 - radius, height / 2 - radius, width / 2 + radius, height / 2 + radius, -90f, sweep, false, paint)
        }
    }

    companion object {
        private const val FACE = 48
        private const val SIZE = 64
        /** The bottom of the screen, where letting go closes it. */
        private const val STRIP = 104

        fun isAllowed(context: Context, prefs: AssistantPrefs): Boolean = prefs.bubble && Settings.canDrawOverlays(context)

        /** One that belongs to overlay windows, so it follows folding and rotation. */
        private fun overlayContext(context: Context): Context {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return context
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return context
            return context.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        }
    }
}
