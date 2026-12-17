package app.conduit.android.launch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.DisplayMetrics
import androidx.core.graphics.ColorUtils
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Runs [block] with drawing clipped to [path]. */
private inline fun Canvas.clipped(path: Path, block: Canvas.() -> Unit) {
    save()
    clipPath(path)
    block()
    restore()
}

/**
 * Draws the parts of a widget that RemoteViews cannot style: the themed panel
 * behind it and each framed picture. Sizes are in dp and drawn at a bounded
 * pixel scale, so a widget's bitmaps stay small whatever the screen density.
 * Text and tap targets stay real views.
 */
internal object WidgetArt {
    private const val MAX_PANEL_PX = 720f
    private const val MAX_TILE_PX = 320f

    /** Where decorations go on the panel, in dp from its top left corner. */
    class PanelSpec(
        val cells: List<RectF> = emptyList(),
        val dividerY: Float? = null,
        val buttons: List<RectF> = emptyList(),
    )

    /** Pixels per dp: the screen's density, lowered so the longer side stays within [maxPx]. */
    fun scale(density: Float, widthDp: Float, heightDp: Float, maxPx: Float) = min(density, maxPx / max(widthDp, heightDp))
    fun panelScale(density: Float, widthDp: Int, heightDp: Int) = scale(density, widthDp.toFloat(), heightDp.toFloat(), MAX_PANEL_PX)
    fun tileScale(density: Float, widthDp: Float, heightDp: Float) = scale(density, widthDp, heightDp, MAX_TILE_PX)

    private fun paint(color: Int, stroke: Float? = null) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        if (stroke != null) {
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
    }

    private fun alpha(color: Int, a: Float) = ColorUtils.setAlphaComponent(color, (a * 255).roundToInt().coerceIn(0, 255))

    private fun canvasFor(widthDp: Float, heightDp: Float, scale: Float): Pair<Bitmap, Canvas> {
        val bitmap = Bitmap.createBitmap(max(1, (widthDp * scale).roundToInt()), max(1, (heightDp * scale).roundToInt()), Bitmap.Config.ARGB_8888)
        // The density makes wrap_content views show the bitmap at exactly its dp size.
        bitmap.density = (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt()
        return bitmap to Canvas(bitmap).apply { scale(scale, scale) }
    }

    private fun outline(theme: WidgetTheme, w: Float, h: Float): Path {
        val r = RectF(1f, 1f, w - 1f, h - 1f)
        return Path().apply {
            if (theme == WidgetTheme.JARVIS) {
                val cut = 12f
                moveTo(r.left + cut, r.top); lineTo(r.right - cut, r.top); lineTo(r.right, r.top + cut)
                lineTo(r.right, r.bottom - cut); lineTo(r.right - cut, r.bottom); lineTo(r.left + cut, r.bottom)
                lineTo(r.left, r.bottom - cut); lineTo(r.left, r.top + cut); close()
            } else {
                val radius = when (theme) {
                    WidgetTheme.TERMINAL -> 4f
                    WidgetTheme.AMOLED -> 26f
                    else -> 28f
                }
                val corner = min(radius, min(w, h) / 2)
                addRoundRect(r, corner, corner, Path.Direction.CW)
            }
        }
    }

    /** The widget's background, with the theme's border, separators and button shapes. */
    fun panel(p: WidgetPalette, s: WidgetSettings, widthDp: Int, heightDp: Int, scale: Float, spec: PanelSpec): Bitmap {
        val w = widthDp.toFloat()
        val h = heightDp.toFloat()
        val (bitmap, canvas) = canvasFor(w, h, scale)
        val shape = outline(s.theme, w, h)
        canvas.drawPath(shape, paint(alpha(p.background, s.opacity / 100f)))
        canvas.clipped(shape) {
            when (s.theme) {
                WidgetTheme.JARVIS -> jarvis(this, p, w, h, spec)
                WidgetTheme.TERMINAL -> terminal(this, p, w, h, spec)
                WidgetTheme.AMOLED -> amoled(this, p, s, w, h, spec)
                WidgetTheme.MATERIAL_YOU -> material(this, p, s, spec)
            }
        }
        if (s.showBorder) {
            val color = when (s.theme) {
                WidgetTheme.JARVIS -> p.border
                WidgetTheme.TERMINAL -> alpha(p.accent, 0.8f)
                WidgetTheme.AMOLED -> p.border
                WidgetTheme.MATERIAL_YOU -> alpha(p.border, 0.5f)
            }
            canvas.drawPath(shape, paint(color, 1.2f))
            if (s.theme == WidgetTheme.JARVIS) brackets(canvas, p.accent, w, h)
        }
        return bitmap
    }

    /** Corner brackets in the accent, set inside the chamfered corners. */
    private fun brackets(canvas: Canvas, color: Int, w: Float, h: Float) {
        val line = paint(color, 1.6f)
        val inset = 6f
        val arm = 18f
        for (sx in listOf(1f, -1f)) for (sy in listOf(1f, -1f)) {
            val x = if (sx > 0) inset else w - inset
            val y = if (sy > 0) inset else h - inset
            canvas.drawLine(x, y + sy * 2f, x, y + sy * arm, line)
            canvas.drawLine(x + sx * 2f, y, x + sx * arm, y, line)
        }
    }

    /** Thin lines between neighbouring cells, inset from the panel edge so they float. */
    private fun separators(canvas: Canvas, spec: PanelSpec, line: Paint, w: Float, h: Float) {
        val edge = WIDGET_PADDING_DP + 1f
        for (cell in spec.cells) {
            if (cell.right < w - edge) canvas.drawLine(cell.right, cell.top + 12f, cell.right, cell.bottom - 12f, line)
            if (cell.bottom < h - edge) canvas.drawLine(cell.left + 12f, cell.bottom, cell.right - 12f, cell.bottom, line)
        }
    }

    private fun jarvis(canvas: Canvas, p: WidgetPalette, w: Float, h: Float, spec: PanelSpec) {
        separators(canvas, spec, paint(alpha(p.border, 0.9f), 1f), w, h)
        spec.dividerY?.let { y ->
            canvas.drawLine(WIDGET_PADDING_DP + 4f, y, w - WIDGET_PADDING_DP - 4f, y, paint(alpha(p.accent, 0.45f), 1f))
            canvas.drawLine(WIDGET_PADDING_DP + 4f, y, WIDGET_PADDING_DP + 30f, y, paint(p.accent, 2.2f))
        }
        for (b in spec.buttons) {
            canvas.drawRect(b, paint(alpha(p.surface, 0.75f)))
            canvas.drawLine(b.left, b.bottom - 1f, b.right, b.bottom - 1f, paint(p.accent, 2f))
            canvas.drawLine(b.left + 1f, b.top, b.left + 1f, b.top + 10f, paint(p.accent, 2f))
        }
    }

    private fun terminal(canvas: Canvas, p: WidgetPalette, w: Float, h: Float, spec: PanelSpec) {
        val cell = paint(alpha(p.surface, 0.7f))
        val edge = paint(p.border, 1f)
        for (c in spec.cells + spec.buttons) {
            val r = RectF(c.left + 2f, c.top + 2f, c.right - 2f, c.bottom - 2f)
            canvas.drawRect(r, cell)
            canvas.drawRect(r, edge)
        }
        spec.dividerY?.let { y ->
            val dashed = paint(alpha(p.accent, 0.7f), 1f).apply { pathEffect = DashPathEffect(floatArrayOf(4f, 3f), 0f) }
            canvas.drawLine(WIDGET_PADDING_DP.toFloat(), y, w - WIDGET_PADDING_DP, y, dashed)
        }
        // Static scanlines, drawn last so they sit over the whole panel.
        val scan = paint(0x1A000000)
        var y = 0f
        while (y < h) {
            canvas.drawRect(0f, y, w, y + 1f, scan)
            y += 3f
        }
    }

    private fun amoled(canvas: Canvas, p: WidgetPalette, s: WidgetSettings, w: Float, h: Float, spec: PanelSpec) {
        val line = paint(p.border, 1f)
        separators(canvas, spec, line, w, h)
        spec.dividerY?.let { canvas.drawLine(WIDGET_PADDING_DP + 4f, it, w - WIDGET_PADDING_DP - 4f, it, line) }
        for (b in spec.buttons) {
            val r = RectF(b.left + 1f, b.top + 1f, b.right - 1f, b.bottom - 1f)
            val radius = r.height() / 2
            if (s.showBorder) canvas.drawRoundRect(r, radius, radius, line) else canvas.drawRoundRect(r, radius, radius, paint(p.surface))
        }
    }

    private fun material(canvas: Canvas, p: WidgetPalette, s: WidgetSettings, spec: PanelSpec) {
        for (c in spec.cells) {
            val r = RectF(c.left + 2f, c.top + 2f, c.right - 2f, c.bottom - 2f)
            canvas.drawRoundRect(r, 22f, 22f, paint(alpha(p.surface, s.opacity / 100f)))
        }
        for (b in spec.buttons) canvas.drawRoundRect(b, b.height() / 2, b.height() / 2, paint(p.accentContainer))
    }

    /**
     * A picture in the theme's frame, centre-cropped and masked, on a transparent
     * [widthDp] by [heightDp] canvas so the avatar keeps its size whatever the
     * view around it does.
     */
    fun avatar(p: WidgetPalette, s: WidgetSettings, photo: Bitmap, widthDp: Float, heightDp: Float, diameterDp: Float, scale: Float): Bitmap {
        val (bitmap, canvas) = canvasFor(widthDp, heightDp, scale)
        val cx = widthDp / 2
        val cy = heightDp / 2
        val radius = diameterDp / 2
        val circle = s.avatarShape == AvatarShape.CIRCLE
        val corner = if (s.theme == WidgetTheme.TERMINAL) 3f else diameterDp * 0.22f

        fun shape(inset: Float) = Path().apply {
            val r = radius - inset
            if (circle) addCircle(cx, cy, r, Path.Direction.CW)
            else addRoundRect(RectF(cx - r, cy - r, cx + r, cy + r), max(0f, corner - inset), max(0f, corner - inset), Path.Direction.CW)
        }

        val gap = (diameterDp * 0.09f).coerceIn(3f, 7f)
        val photoInset = when (s.theme) {
            WidgetTheme.JARVIS -> gap + 1.5f
            WidgetTheme.TERMINAL -> 4f
            WidgetTheme.AMOLED -> 2.5f
            WidgetTheme.MATERIAL_YOU -> 4.5f
        }
        val frame = shape(photoInset)
        canvas.clipped(frame) {
            val side = min(photo.width, photo.height)
            val src = Rect((photo.width - side) / 2, (photo.height - side) / 2, (photo.width + side) / 2, (photo.height + side) / 2)
            val half = radius - photoInset
            drawBitmap(photo, src, RectF(cx - half, cy - half, cx + half, cy + half), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        when (s.theme) {
            WidgetTheme.JARVIS -> {
                canvas.drawPath(shape(gap * 0.5f + 2.2f), paint(alpha(p.accent, 0.55f), 1f))
                if (circle) {
                    // Four arcs with gaps at the compass points: a static HUD ring.
                    val rect = RectF(cx - radius + 1f, cy - radius + 1f, cx + radius - 1f, cy + radius - 1f)
                    val ring = paint(p.accent, 1.8f)
                    for (start in intArrayOf(10, 100, 190, 280)) canvas.drawArc(rect, start.toFloat(), 70f, false, ring)
                } else canvas.drawPath(shape(1f), paint(p.accent, 1.8f))
            }
            WidgetTheme.TERMINAL -> {
                canvas.drawPath(shape(1f), paint(p.accent, 1.6f))
                canvas.drawPath(shape(2.8f), paint(p.border, 0.8f))
            }
            WidgetTheme.AMOLED -> canvas.drawPath(shape(1f), paint(ColorUtils.blendARGB(p.border, p.accent, 0.35f), 1.2f))
            WidgetTheme.MATERIAL_YOU -> canvas.drawPath(shape(1.5f), paint(p.accent, 2.5f))
        }
        return bitmap
    }
}
