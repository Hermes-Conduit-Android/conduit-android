package app.conduit.android.launch

import android.content.ComponentName
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.service.quicksettings.TileService
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.toArgb
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.ui.theme.ConduitColors

/**
 * What the phone shows of a mini app outside the app itself: the Quick
 * Settings tile the app fills, the live wallpaper and the screensaver. The
 * one app that set the tile is the one they show: its label and on/off state
 * go on the tile, and its colour, icon, title and label fill the wallpaper
 * and the screensaver. With none, they show Conduit.
 */
object MiniAppShowcase {
    /** What the wallpaper and the screensaver draw. */
    data class Shown(
        val background: Int,
        val glyph: String,
        val title: String,
        val label: String? = null,
        /** The app it shows, for opening it; null for Conduit itself. */
        val id: String? = null,
        val instance: String? = null,
    )

    /** Replaceable in tests: asks Android to have the tile read its label and state again. */
    @Volatile
    var requestTileUpdate: (Context) -> Unit = { context ->
        runCatching { TileService.requestListeningState(context, ComponentName(context, MiniAppTileService::class.java)) }
    }

    /**
     * The app whose tile is showing, or null when none is: the owner has to
     * be saved as that instance, allowed the tile, and still have one.
     */
    fun owned(context: Context): MiniAppRecord? {
        val app = context.applicationContext
        val owner = MiniAppStore.tileOwner(app) ?: return null
        val record = MiniAppStore.get(app, owner.id) ?: return null
        if (record.instance != owner.instance) return null
        if (record.permissions[MiniAppFeature.TILE.id] != true) return null
        return record.takeIf { it.tile != null }
    }

    /** What the live wallpaper and the screensaver draw now. */
    fun shown(context: Context): Shown = owned(context)?.let(::shownOf) ?: defaultShown()

    private fun shownOf(record: MiniAppRecord) = Shown(
        background = MiniAppActivity.iconColor(record),
        glyph = record.spec.icon ?: record.spec.title.trim().take(1).uppercase(),
        title = record.spec.title,
        label = record.tile?.label,
        id = record.id,
        instance = record.instance,
    )

    /** Conduit's own colours and name, while no mini app has set a tile. */
    private fun defaultShown(): Shown =
        Shown(background = ConduitColors.Accent.toArgb(), glyph = APP_NAME.take(1), title = APP_NAME)

    /** Draws [shown] filling [width] by [height], for the live wallpaper and the screensaver. */
    fun paint(canvas: Canvas, width: Int, height: Int, shown: Shown) {
        if (width <= 0 || height <= 0) return
        canvas.drawColor(shown.background)
        val smallest = minOf(width, height).toFloat()
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MiniAppLogic.glyphColor(shown.background)
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val middle = width / 2f
        ink.textSize = smallest * GLYPH_SIZE
        canvas.drawText(shown.glyph, middle, height * GLYPH_BASELINE, ink)
        val pen = TextPaint(ink)
        pen.textSize = smallest * TITLE_SIZE
        canvas.drawText(TextUtils.ellipsize(shown.title, pen, width * TEXT_ROOM, TextUtils.TruncateAt.END).toString(), middle, height * TITLE_BASELINE, pen)
        shown.label?.let {
            pen.textSize = smallest * LABEL_SIZE
            canvas.drawText(TextUtils.ellipsize(it, pen, width * TEXT_ROOM, TextUtils.TruncateAt.END).toString(), middle, height * LABEL_BASELINE, pen)
        }
    }

    private const val GLYPH_SIZE = 0.22f
    private const val TITLE_SIZE = 0.075f
    private const val LABEL_SIZE = 0.055f
    private const val GLYPH_BASELINE = 0.47f
    private const val TITLE_BASELINE = 0.60f
    private const val LABEL_BASELINE = 0.69f

    /** How much of the width the title and the label may take: room for a screen notch or a cut corner. */
    private const val TEXT_ROOM = 0.86f

    /** The app's name, as it is on every phone: a debug build's own name has no place on a wallpaper. */
    private const val APP_NAME = "Conduit"
}
