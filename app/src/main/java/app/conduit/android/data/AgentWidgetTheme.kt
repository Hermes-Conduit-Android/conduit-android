package app.conduit.android.data

import java.util.Locale
import kotlin.math.roundToInt

/** Visual style overrides for an agent-built widget (presets plus per-token KWGT-style overrides). */
data class AgentWidgetStyle(
    val theme: String? = null,
    val background: String? = null,
    val backgroundOpacity: Float? = null,
    val gradient: List<String>? = null,
    val gradientAngle: Int? = null,
    val textColor: String? = null,
    val mutedColor: String? = null,
    val accentColor: String? = null,
    val surfaceColor: String? = null,
    val borderColor: String? = null,
    val borderWidth: Float? = null,
    val cornerRadius: Int? = null,
    val padding: Int? = null,
    val font: String? = null,
    val textShadow: Boolean? = null,
    val showHeader: Boolean? = null,
    val showFooter: Boolean? = null,
)

/** Resolved ARGB tokens shared by the RemoteViews renderer and Compose previews. */
data class ResolvedWidgetTheme(
    val backgroundColor: Int = 0xFF1C1B22.toInt(),
    val gradientColors: List<Int> = emptyList(),
    val gradientAngle: Int = 135,
    val textColor: Int = 0xFFF5F5F7.toInt(),
    val mutedColor: Int = 0x99FFFFFF.toInt(),
    val accentColor: Int = 0xFFE0AA47.toInt(),
    val surfaceColor: Int = 0x33FFFFFF,
    val borderColor: Int = 0x1FFFFFFF,
    val borderWidthDp: Float = 0.5f,
    val cornerRadiusDp: Int = 22,
    val paddingDp: Int = 14,
    val font: String = AgentWidgetTheme.FONT_SANS,
    val textShadow: Boolean = false,
    val showHeader: Boolean = true,
    val showFooter: Boolean = true,
) {
    val isTransparentBackground: Boolean
        get() = gradientColors.isEmpty() && ((backgroundColor ushr 24) and 0xFF) == 0
}

object AgentWidgetTheme {
    const val FONT_SANS = "sans"
    const val FONT_SERIF = "serif"
    const val FONT_MONO = "mono"

    val PRESETS = listOf("dark", "clear", "glass", "bw", "bw_light", "light", "terminal", "minimal")

    private val NAMED_COLORS = mapOf(
        "transparent" to 0x00000000, "clear" to 0x00000000, "none" to 0x00000000,
        "white" to 0xFFFFFFFF.toInt(), "black" to 0xFF000000.toInt(),
        "red" to 0xFFFF453A.toInt(), "green" to 0xFF61CD80.toInt(),
        "amber" to 0xFFF5A63D.toInt(), "yellow" to 0xFFF5A63D.toInt(), "orange" to 0xFFF5A63D.toInt(),
        "blue" to 0xFF5494FA.toInt(), "purple" to 0xFF9E7AF5.toInt(),
        "teal" to 0xFF38B3BF.toInt(), "cyan" to 0xFF38B3BF.toInt(),
        "pink" to 0xFFED6BA3.toInt(), "gray" to 0xFF8E8E93.toInt(), "grey" to 0xFF8E8E93.toInt(),
    )

    private val TEXT_SIZES = mapOf(
        "xs" to 11f, "sm" to 12f, "md" to 14f, "lg" to 18f,
        "xl" to 26f, "2xl" to 36f, "hero" to 36f, "3xl" to 46f, "display" to 46f,
    )

    fun resolve(style: AgentWidgetStyle?): ResolvedWidgetTheme {
        val base = preset(style?.theme)
        style ?: return base
        val parsedBg = parseColor(style.background)
        val parsedGrad = style.gradient?.mapNotNull(::parseColor)?.takeIf { it.size >= 2 }
        val opacity = style.backgroundOpacity?.coerceIn(0f, 1f)
        val bg = when {
            parsedBg != null -> opacity?.let { withAlpha(parsedBg, it) } ?: parsedBg
            opacity != null -> withAlpha(base.backgroundColor, opacity)
            else -> base.backgroundColor
        }
        val grad = when {
            parsedGrad != null -> opacity?.let { a -> parsedGrad.map { withAlpha(it, a) } } ?: parsedGrad
            parsedBg != null -> emptyList()
            opacity != null && base.gradientColors.isNotEmpty() -> base.gradientColors.map { withAlpha(it, opacity) }
            else -> base.gradientColors
        }
        val effectiveAlpha = if (grad.isNotEmpty()) grad.maxOf { (it ushr 24) and 0xFF } else (bg ushr 24) and 0xFF
        val text = parseColor(style.textColor) ?: base.textColor
        val border = parseColor(style.borderColor) ?: base.borderColor
        return ResolvedWidgetTheme(
            backgroundColor = bg,
            gradientColors = grad,
            gradientAngle = ((style.gradientAngle ?: base.gradientAngle) % 360 + 360) % 360,
            textColor = text,
            mutedColor = parseColor(style.mutedColor) ?: if (style.textColor != null) withAlpha(text, 0.65f) else base.mutedColor,
            accentColor = parseColor(style.accentColor) ?: base.accentColor,
            surfaceColor = parseColor(style.surfaceColor) ?: base.surfaceColor,
            borderColor = border,
            borderWidthDp = style.borderWidth?.coerceIn(0f, 4f) ?: if (style.borderColor != null && base.borderWidthDp == 0f) 1f else base.borderWidthDp,
            cornerRadiusDp = (style.cornerRadius ?: base.cornerRadiusDp).coerceIn(0, 36),
            paddingDp = (style.padding ?: base.paddingDp).coerceIn(0, 24),
            font = normalizeFont(style.font) ?: base.font,
            textShadow = style.textShadow ?: (base.textShadow || effectiveAlpha < 96),
            showHeader = style.showHeader ?: base.showHeader,
            showFooter = style.showFooter ?: base.showFooter,
        )
    }

    fun preset(name: String?): ResolvedWidgetTheme {
        val dark = ResolvedWidgetTheme()
        return when (name?.trim()?.lowercase(Locale.US)?.replace('-', '_')) {
            "clear", "transparent" -> dark.copy(
                backgroundColor = 0, textColor = 0xFFFFFFFF.toInt(), mutedColor = 0xCCFFFFFF.toInt(),
                accentColor = 0xFFFFFFFF.toInt(), surfaceColor = 0x33000000, borderColor = 0,
                borderWidthDp = 0f, paddingDp = 12, textShadow = true, showFooter = false,
            )
            "clear_dark", "transparent_dark" -> dark.copy(
                backgroundColor = 0, textColor = 0xFF111318.toInt(), mutedColor = 0xB3111318.toInt(),
                accentColor = 0xFF111318.toInt(), surfaceColor = 0x22FFFFFF, borderColor = 0,
                borderWidthDp = 0f, paddingDp = 12, showFooter = false,
            )
            "glass", "frosted", "semi_transparent", "translucent" -> dark.copy(
                backgroundColor = 0x7A141720, gradientColors = listOf(0x881C202E.toInt(), 0x6610131C),
                gradientAngle = 145, mutedColor = 0xB3F5F7FA.toInt(), surfaceColor = 0x2EFFFFFF,
                borderColor = 0x40FFFFFF, borderWidthDp = 1f, cornerRadiusDp = 24, textShadow = true,
            )
            "glass_light", "frosted_light" -> dark.copy(
                backgroundColor = 0x99FFFFFF.toInt(), gradientColors = listOf(0xB8FFFFFF.toInt(), 0x80EEF2F9.toInt()),
                gradientAngle = 145, textColor = 0xFF111318.toInt(), mutedColor = 0x99111318.toInt(),
                accentColor = 0xFF8C5E21.toInt(), surfaceColor = 0x1A000000, borderColor = 0x55FFFFFF,
                borderWidthDp = 1f, cornerRadiusDp = 24,
            )
            "bw", "monochrome", "black_and_white", "noir", "obsidian" -> dark.copy(
                backgroundColor = 0xFF000000.toInt(), textColor = 0xFFFFFFFF.toInt(),
                accentColor = 0xFFFFFFFF.toInt(), surfaceColor = 0x24FFFFFF,
                borderColor = 0x38FFFFFF, borderWidthDp = 1f, cornerRadiusDp = 18,
            )
            "bw_light", "monochrome_light", "paper" -> dark.copy(
                backgroundColor = 0xFFFFFFFF.toInt(), textColor = 0xFF000000.toInt(), mutedColor = 0x99000000.toInt(),
                accentColor = 0xFF000000.toInt(), surfaceColor = 0x12000000,
                borderColor = 0x26000000, borderWidthDp = 1f, cornerRadiusDp = 18,
            )
            "light" -> dark.copy(
                backgroundColor = 0xFFF4F6FA.toInt(), textColor = 0xFF111318.toInt(), mutedColor = 0xFF5D6270.toInt(),
                accentColor = 0xFF8C5E21.toInt(), surfaceColor = 0x12000000, borderColor = 0x1A000000, borderWidthDp = 0.75f,
            )
            "terminal", "hacker", "console" -> dark.copy(
                backgroundColor = 0xF0090E0B.toInt(), textColor = 0xFFD9F9E6.toInt(), mutedColor = 0x994ADE80.toInt(),
                accentColor = 0xFF4ADE80.toInt(), surfaceColor = 0x1F4ADE80, borderColor = 0x4D4ADE80,
                borderWidthDp = 1f, cornerRadiusDp = 14, font = FONT_MONO,
            )
            "minimal" -> dark.copy(
                backgroundColor = 0x590B0D12, mutedColor = 0xB3F5F5F7.toInt(), accentColor = 0xFFF5F5F7.toInt(),
                surfaceColor = 0x26FFFFFF, borderColor = 0, borderWidthDp = 0f, cornerRadiusDp = 20,
                paddingDp = 12, textShadow = true, showHeader = false, showFooter = false,
            )
            else -> dark
        }
    }

    /** Parses `#RGB`, `#ARGB`, `#RRGGBB`, `#AARRGGBB`, or common color keywords. */
    fun parseColor(raw: String?): Int? {
        val s = raw?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        NAMED_COLORS[s]?.let { return it }
        if (!s.startsWith("#")) return null
        val h = s.substring(1)
        val expanded = when (h.length) {
            3 -> "ff${h[0]}${h[0]}${h[1]}${h[1]}${h[2]}${h[2]}"
            4 -> "${h[0]}${h[0]}${h[1]}${h[1]}${h[2]}${h[2]}${h[3]}${h[3]}"
            6 -> "ff$h"
            8 -> h
            else -> return null
        }
        return expanded.toLongOrNull(16)?.toInt()
    }

    fun withAlpha(argb: Int, alpha: Float): Int =
        (((alpha.coerceIn(0f, 1f) * 255f).roundToInt() and 0xFF) shl 24) or (argb and 0x00FFFFFF)

    /** Readable foreground (black or white) on top of [bgArgb], using WCAG relative luminance contrast. */
    fun contrastOn(bgArgb: Int): Int {
        fun linear(c: Int): Double {
            val s = (c and 0xFF) / 255.0
            return if (s <= 0.04045) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val lum = 0.2126 * linear(bgArgb shr 16) + 0.7152 * linear(bgArgb shr 8) + 0.0722 * linear(bgArgb)
        val onBlack = (lum + 0.05) / 0.05
        val onWhite = 1.05 / (lum + 0.05)
        return if (onBlack >= onWhite) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }

    fun statusColor(level: String?, theme: ResolvedWidgetTheme): Int = when (level?.trim()?.lowercase(Locale.US)) {
        "ok", "healthy", "up", "online", "success", "green" -> 0xFF61CD80.toInt()
        "warn", "warning", "degraded", "amber", "yellow" -> 0xFFF5A63D.toInt()
        "error", "down", "offline", "critical", "fail", "red" -> 0xFFFF453A.toInt()
        "info", "active", "blue" -> 0xFF5494FA.toInt()
        else -> parseColor(level) ?: theme.mutedColor
    }

    fun statusLabel(level: String?): String = when (level?.trim()?.lowercase(Locale.US)) {
        "ok", "healthy", "up", "online", "success", "green" -> tr("OK")
        "warn", "warning", "degraded", "amber", "yellow" -> tr("Warning")
        "error", "down", "offline", "critical", "fail", "red" -> tr("Error")
        "info", "active", "blue" -> tr("Info")
        else -> tr("Status")
    }

    fun textSizeSp(size: String?, defaultSp: Float): Float {
        val s = size?.trim()?.lowercase(Locale.US) ?: return defaultSp
        return s.removeSuffix("sp").toFloatOrNull()?.coerceIn(10f, 64f) ?: TEXT_SIZES[s] ?: defaultSp
    }

    fun normalizeFont(font: String?): String? = when (font?.trim()?.lowercase(Locale.US)) {
        "sans", "default", "system" -> FONT_SANS
        "serif" -> FONT_SERIF
        "mono", "monospace", "code" -> FONT_MONO
        else -> null
    }
}
