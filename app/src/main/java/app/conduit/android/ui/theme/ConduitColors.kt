package app.conduit.android.ui.theme

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/**
 * Colors copied from Conduit/Theme.swift (iOS). Dark is the default;
 * the light values are iOS's light-mode ones. Each color reads
 * [AppearanceSettings] (Compose state), so a new theme or accent redraws
 * whatever read it while composing.
 */
object ConduitColors {
    private val dark: Boolean get() = AppearanceSettings.isDark

    // Backgrounds
    val Background: Color get() = if (dark) Color(0xFF0B0D12) else Color(0xFFF0F2FA)   // Theme.swift canvas base
    val Surface: Color get() = if (dark) Color(0xFF1C1C1E) else Color(0xFFF2F2F7)      // secondarySystemBackground
    val SurfaceVariant: Color get() = if (dark) Color(0xFF2C2C2E) else Color(0xFFE5E5EA)

    // Frosted glass & quiet tonal card tokens (layered surface hierarchy)
    val GlassFill: Color get() = if (dark) Color(0xC7161A25) else Color(0xCCFFFFFF)
    val GlassBarFill: Color get() = if (dark) Color(0xDB161A25) else Color(0xE0FFFFFF)
    val GlassBorder: Color get() = if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.09f)
    val GlassStrokeTop: Color get() = if (dark) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.85f)
    val GlassStrokeBottom: Color get() = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.10f)
    val CardFill: Color get() = if (dark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.05f)
    val CardStroke: Color get() = if (dark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.07f)
    val Divider: Color get() = TextPrimary.copy(alpha = 0.08f)
    val ComposerSurface: Color get() = if (dark) Color(0xFF12141B) else Color.White
    val ComposerStroke: Color get() = if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.09f)

    /** A quiet fill or hairline over the backdrop: white in dark mode, black in light (iOS `.white.opacity` on glass). */
    fun overlay(alpha: Float): Color = if (dark) Color.White.copy(alpha = alpha) else Color.Black.copy(alpha = alpha)

    /** Specular vertical rim for floating chrome: bright top catchlight tapering down. */
    fun glassBorderBrush(): Brush = Brush.verticalGradient(
        colors = listOf(GlassStrokeTop, GlassStrokeBottom),
    )

    /** Specular rim for prominent accent-filled pills and buttons. */
    fun prominentBorderBrush(): Brush = Brush.verticalGradient(
        colors = listOf(Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.10f)),
    )

    /** Black or white, whichever yields higher WCAG contrast on [fill]. */
    fun markColorOn(fill: Color): Color {
        val luminance = fill.luminance()
        val onBlack = (luminance + 0.05f) / 0.05f
        val onWhite = 1.05f / (luminance + 0.05f)
        return if (onBlack >= onWhite) Color.Black else Color.White
    }

    // Accent (amber by default; Settings > Appearance picks another)
    val Accent: Color get() = AppearanceSettings.accent.color(dark)
    val AccentSoft: Color get() = AppearanceSettings.accent.softColor(dark)
    val OnAccent: Color get() = markColorOn(Accent)
    val Aura = Color(0xFF6194FA)             // 0.38,0.58,0.98
    val AuraText: Color get() = if (dark) Aura else Color(0xFF2563EB)

    // Status
    val Attention: Color get() = if (dark) Color(0xFFF5A63D) else Color(0xFFBD6B0A)
    val Destructive: Color get() = if (dark) Color(0xFFFF453A) else Color(0xFFD70015)
    val Error: Color get() = Destructive
    val CallEndRed: Color = Color(0xFFDC2626)
    val CallActiveGreen: Color get() = if (dark) Color(0xFF22C55E) else Color(0xFF16A34A)
    val Success: Color get() = if (dark) Color(0xFF61CD80) else Color(0xFF218745)
    val Scheduled: Color get() = if (dark) Color(0xFFAB8FFA) else Color(0xFF7052CC)
    val Voice: Color get() = if (dark) Color(0xFFBD87FA) else Color(0xFF824FD1)
    /** Working blue for ThinkingOrbs and active bot work labels (iOS `ConduitOrb.workingBlue`). */
    val WorkingOrb: Color get() = if (dark) Color(0xFF0A84FF) else Color(0xFF007AFF)

    /** Keep the folder tile distinct from a teal accent, including custom shades. */
    fun folder(accent: Accent = AppearanceSettings.accent): Color {
        val teal = when (accent) {
            AccentChoice.TEAL -> true
            is CustomAccentColorPick -> {
                val (hue, saturation) = CustomAccentColor.hsl(accent.custom.picked)
                hue in 165.0..205.0 && saturation >= 0.2
            }
            else -> false
        }
        return feed(if (teal) 6 else 3)
    }

    /** One of the `FeedLooks.SHADES` colours that tell Inbox feeds apart; none is the red or amber of critical and warning. */
    fun feed(shade: Int): Color = when (shade) {
        0 -> AuraText
        1 -> Success
        2 -> Scheduled
        3 -> if (dark) Color(0xFF4FC3CF) else Color(0xFF0B7285)
        4 -> if (dark) Color(0xFFF08BC0) else Color(0xFFB0307A)
        5 -> if (dark) Color(0xFFA3BE5C) else Color(0xFF5B7311)
        6 -> if (dark) Color(0xFF8FA3C4) else Color(0xFF4A5F85)
        else -> if (dark) Color(0xFFC79F82) else Color(0xFF855333)
    }

    // Text
    val TextPrimary: Color get() = if (dark) Color(0xFFF5F5F7) else Color(0xFF000000)
    val TextSecondary: Color get() = if (dark) Color(0xFF8E8E93) else Color(0xFF6C6C70)
    val TextTertiary: Color
        get() = if (AppearanceSettings.highContrast) TextSecondary
        else if (dark) Color(0xFF48484A) else Color(0xFFC7C7CC)

    // User bubble gradient stops: the light-mode accent, in dark mode too
    // (Theme.swift bubbleColor; the shade is *0.8).
    val UserBubble: Color get() = AppearanceSettings.accent.color(false)
    val UserBubbleShade: Color
        get() {
            val c = UserBubble
            return Color(c.red * 0.8f, c.green * 0.8f, c.blue * 0.8f, 1f)
        }
    val OnUserBubble: Color = Color.White
    val SelectionOnBubble: Color get() = markColorOn(UserBubble)
}
