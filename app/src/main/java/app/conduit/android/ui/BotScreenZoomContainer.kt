package app.conduit.android.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Outline
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.webkit.WebView
import android.widget.FrameLayout
import app.conduit.android.data.BotScreenZoomState
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Zoomable frame around the Bot Screen [WebView] (iOS `BotScreenZoomView`).
 * Resizes the [WebView] layout frame rather than scaling a bitmap so noVNC redraws sharply
 * and pointer coordinates map accurately, and clips natively via [ViewOutlineProvider].
 */
@SuppressLint("ViewConstructor")
internal class BotScreenZoomContainer(
    context: Context,
    val webView: WebView,
) : FrameLayout(context) {

    val zoom = BotScreenZoomState()
    var oneFingerPans: Boolean = true
    var onZoomChanged: ((Boolean) -> Unit)? = null
    var onViewportResized: (() -> Unit)? = null

    private var lastReportedZoomed = false
    private var cornerRadiusPx = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var lastPointerCount = 0
    private var downX = 0f
    private var downY = 0f
    private var singleFingerPanning = false
    private var multiTouchActive = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoom.zoomTo(zoom.scale * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        },
    ).apply { isQuickScaleEnabled = false }

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!oneFingerPans) return false
                zoom.doubleTap(e.x, e.y)
                placeWebView()
                return true
            }
        },
    )

    init {
        val match = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        layoutParams = ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(webView, match)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
        updateClipping()
    }

    private fun updateClipping() {
        clipToOutline = cornerRadiusPx > 0f && width > 0 && height > 0
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        webView.onResume()
        webView.resumeTimers()
    }

    fun setCornerRadiusPx(radiusPx: Float) {
        if (cornerRadiusPx != radiusPx) {
            cornerRadiusPx = radiusPx
            updateClipping()
            invalidateOutline()
        }
    }

    fun zoomTo(scale: Float, focusX: Float, focusY: Float) {
        zoom.zoomTo(scale, focusX, focusY)
        placeWebView()
    }

    fun resetZoom() {
        zoom.reset()
        placeWebView()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(0)
        val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(0)
        setMeasuredDimension(w, h)
        if (w > 0 && h > 0 && (w.toFloat() != zoom.width || h.toFloat() != zoom.height)) {
            zoom.onSizeChanged(w.toFloat(), h.toFloat())
            notifyZoomIfChanged()
        }
        measureWebView(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) =
        layoutWebView(right - left, bottom - top)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateClipping()
        invalidateOutline()
        if (w > 0 && h > 0) {
            zoom.onSizeChanged(w.toFloat(), h.toFloat())
            placeWebView()
            onViewportResized?.invoke()
        }
    }

    private fun scaled(size: Int) = (size * zoom.scale).roundToInt().coerceAtLeast(size)

    private fun measureWebView(containerW: Int, containerH: Int) {
        if (containerW <= 0 || containerH <= 0) return
        webView.measure(
            MeasureSpec.makeMeasureSpec(scaled(containerW), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(scaled(containerH), MeasureSpec.EXACTLY),
        )
    }

    private fun layoutWebView(containerW: Int, containerH: Int) {
        if (containerW <= 0 || containerH <= 0) return
        val ox = zoom.offsetX.roundToInt()
        val oy = zoom.offsetY.roundToInt()
        webView.layout(ox, oy, ox + scaled(containerW), oy + scaled(containerH))
    }

    private fun placeWebView() {
        if (width > 0 && height > 0) {
            measureWebView(width, height)
            layoutWebView(width, height)
        }
        notifyZoomIfChanged()
    }

    private fun notifyZoomIfChanged() {
        val zoomed = zoom.isZoomed
        if (zoomed != lastReportedZoomed) {
            lastReportedZoomed = zoomed
            post { onZoomChanged?.invoke(zoomed) }
        }
    }

    private fun setFocus(fx: Float, fy: Float, count: Int) {
        lastFocusX = fx
        lastFocusY = fy
        lastPointerCount = count
    }

    private fun pan(fx: Float, fy: Float) {
        zoom.panBy(fx - lastFocusX, fy - lastFocusY)
        placeWebView()
        lastFocusX = fx
        lastFocusY = fy
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val count = ev.pointerCount
        val (fx, fy) = focalPoint(ev)
        if (oneFingerPans && count == 1 && !multiTouchActive) doubleTapDetector.onTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y
                setFocus(fx, fy, count)
                singleFingerPanning = false; multiTouchActive = false
                if (!oneFingerPans || zoom.isZoomed) parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!multiTouchActive) cancelChildTouch(ev)
                multiTouchActive = true
                setFocus(fx, fy, count)
                parent?.requestDisallowInterceptTouchEvent(true)
                scaleDetector.onTouchEvent(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (count >= 2) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (count == lastPointerCount) zoom.panBy(fx - lastFocusX, fy - lastFocusY)
                    scaleDetector.onTouchEvent(ev)
                    placeWebView()
                    setFocus(fx, fy, count)
                    return true
                }
                if (multiTouchActive) return true
                if (count != lastPointerCount) {
                    setFocus(fx, fy, count)
                } else if (oneFingerPans && zoom.isZoomed) {
                    if (!singleFingerPanning && hypot(ev.x - downX, ev.y - downY) > touchSlop) {
                        singleFingerPanning = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        cancelChildTouch(ev)
                    }
                    if (singleFingerPanning) {
                        pan(fx, fy)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                scaleDetector.onTouchEvent(ev)
                val (nextFx, nextFy) = focalPoint(ev, skipIndex = ev.actionIndex)
                setFocus(nextFx, nextFy, (count - 1).coerceAtLeast(0))
                if (multiTouchActive) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (scaleDetector.isInProgress) scaleDetector.onTouchEvent(ev)
                val consumed = singleFingerPanning || multiTouchActive
                singleFingerPanning = false; multiTouchActive = false; lastPointerCount = 0
                if (consumed) return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun cancelChildTouch(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
        try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
    }

    private fun focalPoint(ev: MotionEvent, skipIndex: Int = -1): Pair<Float, Float> {
        var sx = 0f; var sy = 0f; var count = 0
        for (i in 0 until ev.pointerCount) {
            if (i == skipIndex) continue
            sx += ev.getX(i); sy += ev.getY(i); count++
        }
        return if (count == 0) 0f to 0f else (sx / count) to (sy / count)
    }
}
