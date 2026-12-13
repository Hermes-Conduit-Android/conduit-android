package app.conduit.android.ui.theme

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.conduit.android.data.ConnectionStatus
import app.conduit.android.proto.ProjectSummary
import app.conduit.android.ui.connectionDotColor
import app.conduit.android.ui.markColor
import app.conduit.android.ui.projectColor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings > Appearance: theme and accent, after iOS Theme.swift. */
class AppearanceTest {

    @After
    fun reset() {
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.AMBER)
        AppearanceSettings.systemDark = true
    }

    @Test
    fun `unknown or missing keys fall back to dark amber`() {
        assertEquals(ThemePreference.DARK, ThemePreference.fromKey(null))
        assertEquals(ThemePreference.DARK, ThemePreference.fromKey("sepia"))
        assertEquals(AccentChoice.AMBER, AccentChoice.fromKey(null))
        assertEquals(AccentChoice.AMBER, AccentChoice.fromKey("#E0604F"))
        assertEquals(ThemePreference.SYSTEM, ThemePreference.fromKey("system"))
        assertEquals(AccentChoice.PINK, AccentChoice.fromKey("pink"))
    }

    @Test
    fun `chat preview in the session list defaults on, as today's rows do`() {
        // No stored pick (an install from before the pick existed) reads on.
        assertTrue(AppearanceSettings.chatPreviewFromStored(null))
        assertTrue(AppearanceSettings.chatPreviewFromStored(true))
        assertEquals(false, AppearanceSettings.chatPreviewFromStored(false))
        // And the in-memory pick starts on until load() says otherwise.
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.AMBER)
        assertTrue(AppearanceSettings.showChatPreview)
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.AMBER, chatPreview = false)
        assertEquals(false, AppearanceSettings.showChatPreview)
    }

    @Test
    fun `the default look is the original dark amber one`() {
        assertEquals(Color(0xFF0B0D12), ConduitColors.Background)
        assertEquals(Color(0xFFE0AA47), ConduitColors.Accent)
        assertEquals(Color(0xFFFACF7A), ConduitColors.AccentSoft)
        assertEquals(Color(0xFFF5F5F7), ConduitColors.TextPrimary)
        assertEquals(Color(0xFF8E8E93), ConduitColors.TextSecondary)
    }

    @Test
    fun `light theme swaps the backgrounds, text and status colors`() {
        val repo = ProjectSummary(id = "repo-1", title = "Conduit")
        assertEquals(ConduitColors.Attention, projectColor(repo))
        AppearanceSettings.apply(ThemePreference.LIGHT, AccentChoice.AMBER)
        assertEquals(Color(0xFFF0F2FA), ConduitColors.Background)
        assertEquals(Color(0xFFF2F2F7), ConduitColors.Surface)
        assertEquals(Color(0xFF000000), ConduitColors.TextPrimary)
        assertEquals(Color(0xFF8C5E21), ConduitColors.Accent)
        assertEquals(Color(0xFFD70015), ConduitColors.Destructive)
        assertNotEquals(Color(0xFF61CD80), ConduitColors.Success)
        assertEquals(Color(0xFFBD6B0A), projectColor(repo))
        assertEquals(ConduitColors.Success, connectionDotColor(ConnectionStatus(connected = true)))
        assertEquals(ConduitColors.Attention, connectionDotColor(ConnectionStatus(recovering = true)))
    }

    @Test
    fun `system theme follows the device`() {
        AppearanceSettings.apply(ThemePreference.SYSTEM, AccentChoice.AMBER)
        AppearanceSettings.systemDark = true
        assertEquals(Color(0xFF0B0D12), ConduitColors.Background)
        AppearanceSettings.systemDark = false
        assertEquals(Color(0xFFF0F2FA), ConduitColors.Background)
    }

    @Test
    fun `the accent pick recolors highlights and the sent bubble`() {
        AppearanceSettings.apply(ThemePreference.DARK, AccentChoice.BLUE)
        assertEquals(Color(0xFF5494FA), ConduitColors.Accent)
        // The bubble carries white text, so it takes the light-mode accent in dark mode too.
        assertEquals(Color(0xFF1F5CCC), ConduitColors.UserBubble)
        val shade = ConduitColors.UserBubbleShade
        assertEquals(ConduitColors.UserBubble.red * 0.8f, shade.red, 0.001f)
        assertEquals(1f, shade.alpha, 0f)
    }

    @Test
    fun `overlay is white on dark and black on light`() {
        assertEquals(Color.White.copy(alpha = 0.05f), ConduitColors.overlay(0.05f))
        assertEquals(Color(0xFFFF453A), ConduitColors.Destructive)
        AppearanceSettings.apply(ThemePreference.LIGHT, AccentChoice.AMBER)
        assertEquals(Color.Black.copy(alpha = 0.05f), ConduitColors.overlay(0.05f))
        assertEquals(Color(0xFFD70015), ConduitColors.Destructive)
    }

    @Test
    fun `backdrop drift loops smoothly over 26 seconds`() {
        assertEquals(0f, backdropDriftProgress(0L), 0.0001f)
        assertEquals(0.5f, backdropDriftProgress(6_500L), 0.001f)
        assertEquals(1f, backdropDriftProgress(13_000L), 0.0001f)
        assertEquals(0.5f, backdropDriftProgress(19_500L), 0.001f)
        assertEquals(0f, backdropDriftProgress(26_000L), 0.0001f)
    }

    @Test
    fun `every sent bubble keeps white text readable`() {
        // iOS AccentContrastTests: the bubble accent against white holds WCAG AA (4.5:1).
        for (choice in AccentChoice.entries) {
            val l = relativeLuminance(choice.color(false))
            assertEquals("${choice.title} bubble contrast", true, 1.05 / (l + 0.05) >= 4.5)
        }
    }

    @Test
    fun `the mark on a swatch is black or white, whichever contrasts more`() {
        assertEquals(Color.Black, markColor(Color(0xFFFACF7A)))
        assertEquals(Color.White, markColor(Color(0xFF1F5CCC)))
    }

    @Test
    fun `squircle botFaceShape scales corner radius proportionally with avatar size`() {
        val shape = botFaceShape(BotFaceStyle.SQUIRCLE)
        val density = Density(density = 3f, fontScale = 1f)

        // 112dp portrait at 3x density = 336px; old CornerSize(28.57f) returned 28.57px instead of ~96px.
        val largeOutline = shape.createOutline(Size(336f, 336f), LayoutDirection.Ltr, density)
        assertTrue(largeOutline is Outline.Rounded)
        val largeRoundRect = (largeOutline as Outline.Rounded).roundRect
        assertEquals(336f * BotFaceStyle.SQUIRCLE.cornerRatio, largeRoundRect.topLeftCornerRadius.x, 0.01f)
        assertEquals(336f * BotFaceStyle.SQUIRCLE.cornerRatio, largeRoundRect.bottomRightCornerRadius.y, 0.01f)

        // 44dp list avatar at 2x density = 88px.
        val smallOutline = shape.createOutline(Size(88f, 88f), LayoutDirection.Ltr, Density(2f))
        assertTrue(smallOutline is Outline.Rounded)
        val smallRoundRect = (smallOutline as Outline.Rounded).roundRect
        assertEquals(88f * BotFaceStyle.SQUIRCLE.cornerRatio, smallRoundRect.topLeftCornerRadius.x, 0.01f)
    }

    @Test
    fun `circle botFaceShape produces full half-side radius at any size`() {
        val shape = botFaceShape(BotFaceStyle.CIRCLE)
        val density = Density(density = 3f, fontScale = 1f)

        val outline = shape.createOutline(Size(372f, 372f), LayoutDirection.Ltr, density)
        assertTrue(outline is Outline.Rounded)
        val roundRect = (outline as Outline.Rounded).roundRect
        assertEquals(186f, roundRect.topLeftCornerRadius.x, 0.01f)
        assertEquals(186f, roundRect.topLeftCornerRadius.y, 0.01f)
        assertEquals(186f, roundRect.bottomRightCornerRadius.x, 0.01f)
    }

    @Test
    fun `botFaceShape defaults to AppearanceSettings faceStyle`() {
        val expected = botFaceShape(AppearanceSettings.faceStyle)
        assertEquals(expected, botFaceShape())
    }

    private fun relativeLuminance(c: Color): Double {
        fun lin(v: Float): Double = if (v <= 0.03928f) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
        return 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
    }
}
