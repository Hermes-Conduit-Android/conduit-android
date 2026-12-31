package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import app.conduit.android.data.MiniAppLogic

/**
 * Home-screen shortcuts shared by mini apps and Live Pages: the icon drawn
 * for them, pinning one with the launcher, and redrawing one already placed
 * after its name or icon changed.
 */
object LauncherShortcuts {
    const val ICON_PX = 216

    /** How much of a title a shortcut's short label takes, as mini apps do. */
    const val SHORT_LABEL_MAX = 25

    /** How much of a title a shortcut can carry (the launcher trims it further on its own). */
    const val LONG_LABEL_MAX = 120

    /**
     * An adaptive icon: [color] with [glyph] (an emoji or a letter) sized to
     * stay inside the launcher's mask, the middle two thirds.
     */
    fun icon(color: Int, glyph: String, px: Int = ICON_PX): Bitmap {
        val bitmap = createBitmap(px, px)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = MiniAppLogic.glyphColor(color)
            textAlign = Paint.Align.CENTER
            textSize = px * 0.32f
        }
        val y = px / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(glyph, px / 2f, y, paint)
        return bitmap
    }

    /** A shortcut named [shortLabel] (and [longLabel] where there is room) that opens [intent]. */
    fun shortcut(
        context: Context,
        id: String,
        shortLabel: String,
        longLabel: String,
        icon: Bitmap,
        intent: Intent,
    ): ShortcutInfoCompat = ShortcutInfoCompat.Builder(context, id)
        .setShortLabel(shortLabel)
        .setLongLabel(longLabel)
        .setIcon(IconCompat.createWithAdaptiveBitmap(icon))
        .setIntent(intent)
        .build()

    /**
     * Asks the launcher to place the shortcut; false when it can't. A
     * removed item's icon was disabled, so it's enabled again first, or the
     * launcher would refuse to pin the same id.
     */
    fun pin(context: Context, shortcut: ShortcutInfoCompat): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
        runCatching { ShortcutManagerCompat.enableShortcuts(context, listOf(shortcut)) }
        return runCatching { ShortcutManagerCompat.requestPinShortcut(context, shortcut, null) }
            .getOrDefault(false)
    }

    /** Redraws a shortcut already on the home screen after its name or icon changed. */
    fun refresh(context: Context, shortcut: ShortcutInfoCompat) {
        runCatching { ShortcutManagerCompat.updateShortcuts(context, listOf(shortcut)) }
    }
}
