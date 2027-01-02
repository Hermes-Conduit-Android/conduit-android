package app.conduit.android.assistant

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.graphics.PathParser
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import app.conduit.android.data.tr
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.LiquidOrbPresets
import app.conduit.android.ui.theme.isMotionAllowed
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Ring and badge tokens for the assistant window, in dp. */
internal enum class BubbleLook(val ring: Long, val width: Float, val badge: Long, val opacity: Float = 1f) {
    Ready(0, 0f, 0),
    Starting(0xFFA9C4FF, 3f, 0xFF9DB6EA, 0.75f),
    Listening(0xFF6194FA, 5f, 0xFF3F6FD8),
    Thinking(0xFFA57BF7, 3.5f, 0xFF7A4BDC),
    Speaking(0xFFF6C24E, 3.5f, 0xFFF6C24E),
    Paused(0xFFF6C24E, 3f, 0xFFE9CB85, 0.6f),
    /** Paused by a tap, with the microphone open in case the person wants to talk. */
    PausedListening(0xFFF6C24E, 3f, 0xFFE9CB85, 0.6f),
    NeedsYou(0xFFF2682A, 4f, 0xFFD9501A),
    AnswerReady(0xFF35B871, 3f, 0xFF1E8E50),
    Error(0xFFE5484D, 3.5f, 0xFFC62F33);

    val opens get() = this == NeedsYou || this == AnswerReady || this == Error
    val label get() = when (this) {
        Ready -> tr("Ready")
        Starting -> tr("Starting microphone…")
        Listening -> tr("Listening")
        Thinking -> tr("Thinking")
        Speaking -> tr("Speaking")
        Paused -> tr("Paused")
        PausedListening -> "${tr("Paused")} · ${tr("Listening")}"
        NeedsYou -> tr("Needs you")
        AnswerReady -> tr("Answer ready")
        Error -> tr("Something went wrong.")
    }
}

/**
 * The bot's picture floating over other apps while the assistant is minimized, for those who turned it
 * on and allowed Android's "Display over other apps". A tap talks from here, a hold opens the chat again;
 * dragged to the bottom it goes away and takes the reply with it. The picture is drawn once: only the
 * ring around it moves, including two pulses when the bot needs the person.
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

    fun show(name: String, look: BubbleLook, tap: String) {
        val shown = view ?: BubbleView().also { fresh ->
            fresh.setFace(picture() ?: monogram(name) ?: appIcon())
            place(fresh)
            runCatching { windows.addView(fresh, fresh.params) }
                .onFailure { Log.w("Conduit", "no assistant bubble: ${it.javaClass.simpleName}"); return }
            view = fresh
        }
        shown.show(name, look, tap)
    }

    fun setHearing(hearing: Boolean) { view?.setHearing(hearing) }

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
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var name = ""
        private var tap = ""
        private var look: BubbleLook? = null
        private var needsPulse = false
        private var motion: ValueAnimator? = null
        @VisibleForTesting internal val isMoving: Boolean get() = motion != null
        private var slide: ValueAnimator? = null
        private var screenOn = context.getSystemService(PowerManager::class.java).isInteractive
        private var density = context.resources.displayMetrics.densityDpi
        private var downX = 0f; private var downY = 0f
        private var fromX = 0; private var fromY = 0
        private var dragging = false
        private var held = false
        private val hold = Runnable { held = performLongClick() }

        init {
            addView(face, LayoutParams(dp(FACE), dp(FACE), Gravity.CENTER))
            addView(ring, LayoutParams(dp(SIZE), dp(SIZE), Gravity.CENTER))
            isClickable = true
            setOnClickListener { Haptics.tap(this); if (look?.opens == true) onOpen() else onTap() }
            setOnLongClickListener { onOpen(); true }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        fun setFace(bitmap: Bitmap) = face.setImageBitmap(bitmap)

        fun show(name: String, next: BubbleLook, tap: String) {
            val action = if (next.opens) tr("Open") else tap
            if (name == this.name && next == look && action == this.tap) return
            this.name = name
            this.tap = action
            contentDescription = if (next == BubbleLook.Ready) name else "$name · ${next.label}"
            ViewCompat.setStateDescription(this, next.label.takeIf { next == BubbleLook.Ready })
            if (look == next) return
            look = next
            ring.look = next
            if (next != BubbleLook.Listening) ring.hearing = false
            needsPulse = next == BubbleLook.NeedsYou
            settle()
        }

        private fun settle() {
            val now = look ?: return
            val allowed = screenOn && isMotionAllowed(context)
            if (!allowed && slide?.isRunning == true) slide?.end()
            val twice = now == BubbleLook.NeedsYou
            if (allowed && twice && !needsPulse) return
            if (screenOn) needsPulse = false
            motion?.cancel(); motion = null
            ring.pulse = null
            val hearing = now == BubbleLook.Listening && ring.hearing
            if (!allowed || !twice && !hearing && now != BubbleLook.Thinking && now != BubbleLook.Speaking) return
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (twice) 500 else 1_000
                repeatMode = ValueAnimator.REVERSE
                repeatCount = if (twice) 3 else ValueAnimator.INFINITE
                addUpdateListener { ring.pulse = it.animatedValue as Float }
                if (twice) doOnEnd { motion = null; ring.pulse = null }
            }
            motion = animator
            animator.start()
        }

        fun setHearing(hearing: Boolean) {
            if (look != BubbleLook.Starting && look != BubbleLook.Listening || ring.hearing == hearing) return
            ring.hearing = hearing
            if (look == BubbleLook.Listening) settle()
        }

        fun still() { motion?.cancel(); motion = null; slide?.cancel(); slide = null }

        private val scale = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = settle()
        }
        private val powerSave = object : BroadcastReceiver() { override fun onReceive(context: Context?, intent: Intent?) = settle() }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, scale)
            ContextCompat.registerReceiver(context, powerSave, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        override fun onDetachedFromWindow() {
            still()
            context.contentResolver.unregisterContentObserver(scale)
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
                if (density != context.resources.displayMetrics.densityDpi) {
                    val now = look ?: return@post
                    hide()
                    this@AssistantBubble.show(name, now, tap)
                    this@AssistantBubble.setHearing(ring.hearing)
                } else { slide?.cancel(); place(this); move(this) }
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
                    if (!dragging && hypot(dx, dy) > slop) { dragging = true; removeCallbacks(hold); showTarget() }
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

        private fun drop() { dragging = false; hideTarget() }

        /** To the nearest side, remembered with the height as a share of the screen. */
        private fun snap() {
            val room = room()
            prefs.bubbleOnLeft = params.x + width / 2 < room.x / 2
            prefs.bubbleHeight = params.y / (room.y - dp(STRIP) - height).coerceAtLeast(1).toFloat()
            val from = params.x
            place(this)
            val to = params.x
            if (abs(from - to) < 2 || !screenOn || !isMotionAllowed(context)) { move(this); return }
            slide = ValueAnimator.ofInt(from, to).apply {
                duration = 180
                addUpdateListener { params.x = it.animatedValue as Int; move(this@BubbleView) }
                start()
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
            info.addAction(AccessibilityAction(AccessibilityAction.ACTION_CLICK.id, tap))
            info.addAction(AccessibilityAction(AccessibilityAction.ACTION_LONG_CLICK.id, tr("Open")))
            info.addAction(AccessibilityAction(AccessibilityAction.ACTION_DISMISS.id, tr("Dismiss")))
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action == AccessibilityAction.ACTION_DISMISS.id) { onDismiss(); return true }
            return super.performAccessibilityAction(action, arguments)
        }
    }

    private class RingView(context: Context, private val density: Float) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val question = PathParser.createPathFromPathData("M-2.9,-2.9 A2.9,2.9 0 1,1 1.5,-0.4 C0.5,0.2 0,0.7 0,1.7")
        private val play = PathParser.createPathFromPathData("M-3.3,-5 L5,0 L-3.3,5 Z")
        private val tick = PathParser.createPathFromPathData("M-4.2,0.3 L-1.4,3.2 L4.3,-3")
        var look = BubbleLook.Ready
            set(value) { field = value; invalidate() }
        var pulse: Float? = null
            set(value) { field = value; invalidate() }
        var hearing = false

        override fun onDraw(canvas: Canvas) {
            if (look == BubbleLook.Ready) return
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(density, density)
            val stroke = when (look) {
                BubbleLook.Listening -> if (hearing) look.width + 2f * (1f - (pulse ?: 0f)) else 2.5f
                BubbleLook.Thinking -> pulse?.let { 3f + 2f * it } ?: look.width
                BubbleLook.NeedsYou -> look.width + 2.5f * (pulse ?: 0f)
                else -> look.width
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = look.ring.toInt()
            val opacity = when (look) {
                BubbleLook.Thinking -> pulse?.let { 0.45f + 0.55f * it }
                BubbleLook.Listening, BubbleLook.Speaking -> pulse?.let { 1f - 0.4f * it }
                else -> null
            }
            paint.alpha = (255 * (opacity ?: look.opacity)).roundToInt()
            val gap = if (look == BubbleLook.Listening) 1 else 2
            canvas.drawCircle(0f, 0f, FACE / 2 + gap + stroke / 2, paint)

            canvas.translate(21f, 21f)
            paint.style = Paint.Style.FILL
            paint.color = look.badge.toInt()
            canvas.drawCircle(0f, 0f, 11f, paint)
            paint.style = Paint.Style.STROKE
            paint.color = Color.WHITE
            paint.strokeWidth = 1.2f
            canvas.drawCircle(0f, 0f, 11f, paint)
            if (look == BubbleLook.Speaking || look == BubbleLook.Paused || look == BubbleLook.PausedListening) paint.color = DARK_INK
            fun bar(x: Float, h: Float) = canvas.drawLine(x, -h, x, h, paint)
            fun dot(x: Float, y: Float, r: Float) {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x, y, r, paint)
            }
            when (look) {
                BubbleLook.Starting, BubbleLook.Listening -> microphone(canvas)
                BubbleLook.Thinking -> for (i in -1..1) dot(i * 4.3f, 0f, 1.6f)
                BubbleLook.Speaking -> {
                    paint.strokeWidth = 1.8f
                    bar(-4.8f, 2f); bar(-1.6f, 5f); bar(1.6f, 3.2f); bar(4.8f, 1.6f)
                }
                BubbleLook.Paused, BubbleLook.PausedListening -> {
                    paint.style = Paint.Style.FILL
                    canvas.drawPath(play, paint)
                    if (look == BubbleLook.PausedListening) smallMicrophone(canvas)
                }
                BubbleLook.NeedsYou -> { paint.strokeWidth = 1.9f; canvas.drawPath(question, paint); dot(0f, 4.9f, 1.2f) }
                BubbleLook.AnswerReady -> { paint.strokeWidth = 2.1f; canvas.drawPath(tick, paint) }
                BubbleLook.Error -> { paint.strokeWidth = 2.2f; canvas.drawLine(0f, -5f, 0f, 1f, paint); dot(0f, 4.7f, 1.35f) }
                BubbleLook.Ready -> Unit
            }
        }

        private fun microphone(canvas: Canvas) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            canvas.drawArc(-4.6f, -5.4f, 4.6f, 3.8f, 0f, 180f, false, paint)
            canvas.drawLine(0f, 3.8f, 0f, 6.2f, paint)
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(-2.4f, -6f, 2.4f, 1.6f, 2.4f, 2.4f, paint)
        }

        /** On the other side from the play symbol, for as long as the microphone is open. */
        private fun smallMicrophone(canvas: Canvas) {
            canvas.translate(-42f, 0f)
            canvas.scale(0.8f, 0.8f)
            paint.color = BubbleLook.Listening.badge.toInt()
            canvas.drawCircle(0f, 0f, 11f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.2f
            paint.color = Color.WHITE
            canvas.drawCircle(0f, 0f, 11f, paint)
            microphone(canvas)
        }
    }

    companion object {
        private val DARK_INK = 0xFF2A2008.toInt()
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
