package app.conduit.android.launch

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.RectF
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.TypefaceSpan
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.AccentChoice
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ConduitColors
import androidx.compose.ui.graphics.toArgb

/*
 * The shared widget appearance system (docs/FEATURES.md). Everything here
 * is pure choice and arithmetic: the widgets, the bitmaps in WidgetArt and the
 * configuration preview all read the same plans, so what the preview shows is
 * what the home screen draws. Future widgets reuse it by calling [widgetPalette]
 * and a plan function.
 */

enum class WidgetLayout(val key: String) {
    AUTO("auto"), HORIZONTAL("horizontal"), GRID("grid"), LIST("list");

    val title: String get() = when (this) {
        AUTO -> tr("Automatic")
        HORIZONTAL -> tr("Horizontal")
        GRID -> tr("Grid")
        LIST -> tr("List")
    }

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class AvatarSize(val key: String) {
    AUTO("auto"), SMALL("small"), MEDIUM("medium"), LARGE("large");

    val title: String get() = when (this) {
        AUTO -> tr("Automatic")
        SMALL -> tr("Small")
        MEDIUM -> tr("Medium")
        LARGE -> tr("Large")
    }

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class AvatarShape(val key: String) {
    CIRCLE("circle"), ROUNDED("rounded");

    val title: String get() = if (this == CIRCLE) tr("Circle") else tr("Rounded square")

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: CIRCLE
    }
}

/** Dimensions the preview can show; the contract's compact, standard and expanded targets. */
enum class PreviewSize(val widthDp: Int, val heightDp: Int) {
    COMPACT(240, 110), STANDARD(340, 180), EXPANDED(340, 300);

    val title: String get() = when (this) {
        COMPACT -> tr("Compact")
        STANDARD -> tr("Standard")
        EXPANDED -> tr("Expanded")
    }
}

internal const val MIN_OPACITY = 30
internal const val WIDGET_PADDING_DP = 10
internal const val DOCK_HEADER_DP = 48
private const val MIN_TILE_DP = 56
internal const val LABEL_DP = 18

/** Names grow with the system font up to this much; past it the picture keeps its room. */
internal const val MAX_LABEL_SCALE = 1.3f
internal const val MIN_ACCENT_CONTRAST = 3.0
private const val UNKNOWN_WIDTH_DP = 180
private const val UNKNOWN_HEIGHT_DP = 110

/** Colours of one widget, all opaque. The panel's opacity is applied when it is drawn. */
internal data class WidgetPalette(
    val background: Int,
    val surface: Int,
    val accent: Int,
    val text: Int,
    val secondary: Int,
    val border: Int,
) {
    /** A soft fill in the accent, for tonal buttons. */
    val accentContainer: Int get() = ColorUtils.blendARGB(surface, accent, 0.28f)
}

internal fun systemDark(context: Context) =
    context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** Moves [color] toward white or black until it reads at [ratio]:1 on [background]. */
internal fun ensureContrast(color: Int, background: Int, ratio: Double): Int {
    val target = if (ColorUtils.calculateLuminance(background) < 0.5) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
    var fixed = color or 0xFF000000.toInt()
    var step = 0
    while (ColorUtils.calculateContrast(fixed, background) < ratio && step++ < 10) {
        fixed = ColorUtils.blendARGB(fixed, target, 0.15f)
    }
    return fixed
}

/**
 * The palette a widget draws with: Conduit's light or dark tokens from
 * [ConduitColors] plus an accent from the app's own [AccentChoice] presets or
 * the app's accent (preset or custom). The accent is nudged until it has 3:1
 * contrast on the background.
 */
internal fun widgetPalette(context: Context, settings: WidgetSettings): WidgetPalette {
    val dark = settings.isDark(AppearanceSettings.preference, systemDark(context))
    val background = ConduitColors.background(dark).toArgb()
    val accentChoice = settings.accent?.let { key -> AccentChoice.entries.firstOrNull { it.key == key } }
        ?: AppearanceSettings.accent
    val accent = ensureContrast(accentChoice.color(dark).toArgb(), background, MIN_ACCENT_CONTRAST)
    return WidgetPalette(
        background = background,
        surface = ConduitColors.surface(dark).toArgb(),
        accent = accent,
        text = ConduitColors.textPrimary(dark).toArgb(),
        secondary = ConduitColors.textSecondary(dark).toArgb(),
        border = ConduitColors.surfaceVariant(dark).toArgb(),
    )
}

/** What the dock draws at a given size: layout, grid, header and picture size. All in dp. */
internal data class DockPlan(
    val layout: WidgetLayout,
    val columns: Int,
    val rows: Int,
    val shown: Int,
    val header: Boolean,
    val names: Boolean,
    val avatarDp: Int,
    val widthDp: Int,
    val heightDp: Int,
    val labelDp: Int = LABEL_DP,
) {
    val areaTop get() = WIDGET_PADDING_DP + if (header) DOCK_HEADER_DP else 0
    val cellW get() = (widthDp - 2 * WIDGET_PADDING_DP) / columns.toFloat()
    val cellH get() = (heightDp - areaTop - WIDGET_PADDING_DP) / rows.toFloat()
}

/**
 * Plans the dock from its real size in dp, never from launcher cells. Unknown
 * sizes (0) read as a compact widget. [forceHeader] keeps the settings shortcut
 * reachable when there is nothing else to show. [fontScale] is the system font
 * scale: the name slot grows with it (up to [MAX_LABEL_SCALE]) so the pictures give up
 * only the room the larger names need.
 */
internal fun planDock(settings: WidgetSettings, widthDp: Int, heightDp: Int, count: Int, forceHeader: Boolean = false, fontScale: Float = 1f): DockPlan {
    val w = widthDp.takeIf { it > 0 } ?: UNKNOWN_WIDTH_DP
    val h = heightDp.takeIf { it > 0 } ?: UNKNOWN_HEIGHT_DP
    val agents = count.coerceIn(1, DOCK_LIMIT)
    val header = forceHeader || (settings.showHeader && h >= 150)
    val areaW = w - 2 * WIDGET_PADDING_DP
    val areaH = h - 2 * WIDGET_PADDING_DP - if (header) DOCK_HEADER_DP else 0
    val layout = when {
        settings.layout != WidgetLayout.AUTO -> settings.layout
        h < 150 -> WidgetLayout.HORIZONTAL
        w < 220 || h > w * 1.15 -> WidgetLayout.LIST
        else -> WidgetLayout.GRID
    }
    val fitColumns = (areaW / MIN_TILE_DP).coerceAtLeast(1)
    val (columns, rows) = when (layout) {
        WidgetLayout.LIST -> 1 to minOf(agents, (areaH / MIN_TILE_DP).coerceAtLeast(1))
        WidgetLayout.GRID -> {
            val rows = if (agents <= 3 || areaH < 2 * MIN_TILE_DP) 1 else 2
            minOf((agents + rows - 1) / rows, fitColumns) to rows
        }
        else -> minOf(agents, fitColumns) to 1
    }
    val cell = DockPlan(layout, columns, rows, 0, header, settings.showNames, 0, w, h)
    val labelDp = Math.round(LABEL_DP * fontScale.coerceIn(1f, MAX_LABEL_SCALE))
    val label = if (settings.showNames && layout != WidgetLayout.LIST) labelDp else 0
    val fit = if (layout == WidgetLayout.LIST) minOf(cell.cellH - 8, cell.cellW * 0.4f) else minOf(cell.cellW - 8, cell.cellH - label - 6)
    val capped = fit.coerceIn(28f, 120f)
    val avatar = when (settings.avatarSize) {
        AvatarSize.SMALL -> capped * 0.6f
        AvatarSize.MEDIUM -> capped * 0.8f
        AvatarSize.LARGE -> capped
        AvatarSize.AUTO -> minOf(capped, if (h < 140) 56f else if (h < 220) 88f else 120f) // compact, standard, expanded
    }
    return DockPlan(layout, columns, rows, minOf(agents, columns * rows), header, settings.showNames,
        avatar.toInt().coerceAtLeast(24), w, h, labelDp)
}

/** The launcher widget at a given size: expanded adds a title row above the buttons. */
internal data class LauncherPlan(val expanded: Boolean, val markDp: Int, val padX: Int, val padY: Int, val widthDp: Int, val heightDp: Int) {
    /** The tap targets the panel draws button shapes behind, in dp. */
    fun buttons(): List<RectF> {
        val inner = widthDp - 2f * padX
        return if (expanded) {
            val top = heightDp - padY - ACTION_DP
            val each = (inner - ACTION_GAP_DP) / 2
            listOf(RectF(padX.toFloat(), top, padX + each, top + ACTION_DP), RectF(padX + each + ACTION_GAP_DP, top, padX + inner, top + ACTION_DP))
        } else {
            val each = (inner - markDp - 2 * COMPACT_GAP_DP) / 2
            val top = (heightDp - ACTION_DP) / 2f
            val first = padX + markDp + COMPACT_GAP_DP
            listOf(RectF(first, top, first + each, top + ACTION_DP), RectF(first + each + COMPACT_GAP_DP, top, first + 2 * each + COMPACT_GAP_DP, top + ACTION_DP))
        }
    }
}

private const val ACTION_DP = 48f
private const val ACTION_GAP_DP = 8f
private const val COMPACT_GAP_DP = 6f

internal fun planLauncher(widthDp: Int, heightDp: Int): LauncherPlan {
    val w = widthDp.takeIf { it > 0 } ?: UNKNOWN_WIDTH_DP
    return if (heightDp >= 110) LauncherPlan(true, (heightDp - 2 * 6 - ACTION_DP.toInt() - 4).coerceIn(32, 64), WIDGET_PADDING_DP, 6, w, heightDp)
    else LauncherPlan(false, 48, 4, 4, w, heightDp.coerceAtLeast(56))
}

/** Sets [text] on a widget TextView; when [mono] is on, a span carries the monospace font across RemoteViews. */
internal fun RemoteViews.setThemedText(id: Int, mono: Boolean, text: CharSequence, color: Int, sizeSp: Float, visibility: Int = View.VISIBLE) {
    setViewVisibility(id, visibility)
    setTextViewText(id, if (!mono) text else SpannableString(text).apply { setSpan(TypefaceSpan("monospace"), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) })
    setTextColor(id, color)
    setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, sizeSp)
}

/**
 * A widget's size in dp from its host options: the portrait width and
 * height range, or the landscape one, whichever is current. Missing values
 * fall back to the other bound, and 0 stays "unknown".
 */
internal fun widgetSizeDp(context: Context, options: Bundle): Pair<Int, Int> {
    val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
    val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
    val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
    val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
    return if (landscape) (maxW.takeIf { it > 0 } ?: minW) to minH else minW to (maxH.takeIf { it > 0 } ?: minH)
}
