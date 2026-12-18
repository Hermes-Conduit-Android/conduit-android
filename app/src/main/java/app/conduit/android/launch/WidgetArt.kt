package app.conduit.android.launch

import android.graphics.Bitmap
import android.graphics.Canvas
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
    private const val MAX_PANEL_PX = 352f
    private const val MAX_TILE_PX = 112f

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

    private fun outline(w: Float, h: Float): Path {
        val r = RectF(1f, 1f, w - 1f, h - 1f)
        val corner = min(28f, min(w, h) / 2)
        return Path().apply { addRoundRect(r, corner, corner, Path.Direction.CW) }
    }

    /** The widget's background, with its border, cell tiles and button shapes. */
    fun panel(p: WidgetPalette, s: WidgetSettings, widthDp: Int, heightDp: Int, scale: Float, spec: PanelSpec): Bitmap {
        val w = widthDp.toFloat()
        val h = heightDp.toFloat()
        val (bitmap, canvas) = canvasFor(w, h, scale)
        val shape = outline(w, h)
        canvas.drawPath(shape, paint(alpha(p.background, s.opacity / 100f)))
        canvas.clipped(shape) { material(this, p, s, spec) }
        if (s.showBorder) canvas.drawPath(shape, paint(alpha(p.border, 0.5f), 1.2f))
        return bitmap
    }

    private fun material(canvas: Canvas, p: WidgetPalette, s: WidgetSettings, spec: PanelSpec) {
        for (c in spec.cells) {
            val r = RectF(c.left + 2f, c.top + 2f, c.right - 2f, c.bottom - 2f)
            canvas.drawRoundRect(r, 22f, 22f, paint(alpha(p.surface, s.opacity / 100f)))
        }
        for (b in spec.buttons) canvas.drawRoundRect(b, b.height() / 2, b.height() / 2, paint(p.accentContainer))
    }

    /**
     * A picture in the widget's frame, centre-cropped and masked, on a transparent
     * [widthDp] by [heightDp] canvas so the avatar keeps its size whatever the
     * view around it does.
     */
    fun avatar(p: WidgetPalette, s: WidgetSettings, photo: Bitmap, widthDp: Float, heightDp: Float, diameterDp: Float, scale: Float): Bitmap {
        val (bitmap, canvas) = canvasFor(widthDp, heightDp, scale)
        val cx = widthDp / 2
        val cy = heightDp / 2
        val radius = diameterDp / 2
        val circle = s.avatarShape == AvatarShape.CIRCLE
        val corner = diameterDp * 0.22f

        fun shape(inset: Float) = Path().apply {
            val r = radius - inset
            if (circle) addCircle(cx, cy, r, Path.Direction.CW)
            else addRoundRect(RectF(cx - r, cy - r, cx + r, cy + r), max(0f, corner - inset), max(0f, corner - inset), Path.Direction.CW)
        }

        val photoInset = 4.5f
        val frame = shape(photoInset)
        canvas.clipped(frame) {
            val side = min(photo.width, photo.height)
            val src = Rect((photo.width - side) / 2, (photo.height - side) / 2, (photo.width + side) / 2, (photo.height + side) / 2)
            val half = radius - photoInset
            drawBitmap(photo, src, RectF(cx - half, cy - half, cx + half, cy + half), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        canvas.drawPath(shape(1.5f), paint(p.accent, 2.5f))
        return bitmap
    }
}
