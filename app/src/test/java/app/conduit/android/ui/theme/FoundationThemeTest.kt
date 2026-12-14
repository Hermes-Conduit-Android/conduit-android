package app.conduit.android.ui.theme

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import app.conduit.android.ui.ConduitCodeTextStyle
import app.conduit.android.ui.ConduitTypography
import app.conduit.android.ui.tabularNumbers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

/** Pure-JVM unit tests for ConduitMotion, ProfileGlowColors, and ConduitTypography. */
class FoundationThemeTest {

    @Test
    fun `motion spring specs match iOS damping and stiffness and collapse under reduceMotion`() {
        val ease = ConduitMotion.easeSpec<Float>(reduceMotion = false) as SpringSpec<Float>
        assertEquals(0.90f, ease.dampingRatio, 0.0001f)
        assertEquals(220f, ease.stiffness, 0.0001f)

        val overshoot = ConduitMotion.overshootSpec<Float>(reduceMotion = false) as SpringSpec<Float>
        assertEquals(0.72f, overshoot.dampingRatio, 0.0001f)
        assertEquals(260f, overshoot.stiffness, 0.0001f)

        val response = ConduitMotion.responseSpec<Float>(reduceMotion = false) as SpringSpec<Float>
        assertEquals(0.82f, response.dampingRatio, 0.0001f)
        assertEquals(400f, response.stiffness, 0.0001f)

        for (spec in listOf(
            ConduitMotion.easeSpec<Float>(reduceMotion = true),
            ConduitMotion.overshootSpec<Float>(reduceMotion = true),
            ConduitMotion.responseSpec<Float>(reduceMotion = true),
        )) {
            val tween = spec as TweenSpec<Float>
            assertEquals(ConduitMotion.REDUCED_SETTLE_DURATION_MS, tween.durationMillis)
            assertEquals(ConduitMotion.SETTLE_DURATION_MS, tween.durationMillis)
            assertEquals(220, tween.durationMillis)
            assertEquals(LinearOutSlowInEasing, tween.easing)
        }
    }

    @Test
    fun `palette extractor bins 24 hues, ignores grey and transparent pixels, and lifts glow`() {
        val pixels = IntArray(32 * 32) { idx ->
            when {
                idx < 500 -> 0xFF803030.toInt() // muted dark red
                idx < 800 -> 0xFF287878.toInt() // muted cyan
                idx < 920 -> 0xFF707070.toInt() // neutral grey -> ignored
                else -> 0x20FF00FF // low alpha -> ignored
            }
        }
        val palette = ProfileGlowColors.extractPaletteFromArgb(pixels)
        assertEquals(2, palette.size)
        for (color in palette) {
            val (_, sat, brightness) = color.toHsb()
            assertTrue("Expected lifted saturation >= 0.45, got $sat", sat >= 0.449)
            assertTrue("Expected lifted brightness >= 0.75, got $brightness", brightness >= 0.749)
        }
        assertFalse(palette[0].looksLike(palette[1]))
        assertNotNull(ProfileGlowColors.extractAccentColorFromArgb(pixels))
    }

    @Test
    fun `palette extractor returns empty for greyscale or fully transparent images`() {
        val greys = IntArray(64) { 0xFF888888.toInt() }
        val transparent = IntArray(64) { 0x00FF0000 }
        assertTrue(ProfileGlowColors.extractPaletteFromArgb(greys).isEmpty())
        assertNull(ProfileGlowColors.extractAccentColorFromArgb(greys))
        assertTrue(ProfileGlowColors.extractPaletteFromArgb(transparent).isEmpty())
        assertNull(ProfileGlowColors.extractAccentColorFromArgb(transparent))
    }

    @Test
    fun `clampForGlowHsl keeps hue and clamps saturation and lightness into pleasant band`() {
        // Dark muddy red -> lifted into band
        val muddy = ProfileGlowRgb.fromHex("#502020")!!
        val muddyClamped = ProfileGlowColors.clampForGlowHsl(muddy)
        val (h1, s1, l1) = muddyClamped.toHsl()
        assertEquals(muddy.toHsl().first, h1, 1.0)
        assertTrue("Expected saturation in 0.45..0.85, got $s1", s1 in 0.449..0.851)
        assertTrue("Expected lightness in 0.48..0.68, got $l1", l1 in 0.479..0.681)

        // Harsh neon green -> softened to max saturation and clamped lightness
        val neon = ProfileGlowRgb.fromHex("#00FF00")!!
        val neonClamped = ProfileGlowColors.clampForGlowHsl(neon)
        val (h2, s2, l2) = neonClamped.toHsl()
        assertEquals(120.0, h2, 1.0)
        assertEquals(ProfileGlowColors.HSL_MAX_SATURATION, s2, 0.01)
        assertEquals(0.50, l2, 0.01)

        // Pale pastel blue -> darkened to max lightness
        val pastel = ProfileGlowRgb.fromHex("#C8DCFF")!!
        val pastelClamped = ProfileGlowColors.clampForGlowHsl(pastel)
        val (h3, s3, l3) = pastelClamped.toHsl()
        assertEquals(pastel.toHsl().first, h3, 1.0)
        assertTrue("Expected saturation in 0.45..0.85, got $s3", s3 in 0.449..0.851)
        assertEquals(ProfileGlowColors.HSL_MAX_LIGHTNESS, l3, 0.01)
    }

    @Test
    fun `hex and HSB round-trip preserve color accurately`() {
        val parsed = ProfileGlowRgb.fromHex("#e0aa47")
        assertNotNull(parsed)
        assertEquals("#e0aa47", parsed!!.hex)
        assertNull(ProfileGlowRgb.fromHex("not-a-color"))
        assertNull(ProfileGlowRgb.fromHex("#12345"))

        val (h, s, v) = parsed.toHsb()
        val roundTripped = ProfileGlowRgb.fromHsb(h, s, v)
        assertEquals(parsed.red, roundTripped.red, 0.005)
        assertEquals(parsed.green, roundTripped.green, 0.005)
        assertEquals(parsed.blue, roundTripped.blue, 0.005)
    }

    @Test
    fun `profile glow assignment keeps hues at least 30 degrees apart and honors priority`() {
        val red = ProfileGlowRgb.fromHsb(0.0, 0.8, 0.9)
        val nearRed = ProfileGlowRgb.fromHsb(12.0, 0.8, 0.9)
        val blue = ProfileGlowRgb.fromHsb(210.0, 0.8, 0.9)
        val green = ProfileGlowRgb.fromHsb(130.0, 0.8, 0.9)

        val assigned = ProfileGlowAssignment.assign(
            order = listOf("alpha", "beta", "gamma"),
            palettes = mapOf(
                "alpha" to listOf(red, blue),
                "beta" to listOf(nearRed, blue, green),
                "gamma" to listOf(red, blue, green),
            ),
        )
        assertEquals(red, assigned["alpha"])
        assertEquals(blue, assigned["beta"])
        assertEquals(green, assigned["gamma"])

        val hues = assigned.values.map { it.toHsb().first }
        for (i in hues.indices) {
            for (j in i + 1 until hues.size) {
                val dist = abs(hues[i] - hues[j])
                assertTrue(min(dist, 360.0 - dist) >= ProfileGlowColors.DISTINCT_HUE_DEGREES)
            }
        }

        val fallback = Color(0xFFE0AA47)
        assertEquals(
            ProfileGlowRgb.fromHex("#ff0000")!!.toColor(),
            ProfileGlowAssignment.resolveGlowColor("#ff0000", green, "#0000ff", fallback),
        )
        assertEquals(
            green.toColor(),
            ProfileGlowAssignment.resolveGlowColor(null, green, "#0000ff", fallback),
        )
        assertEquals(
            ProfileGlowRgb.fromHex("#0000ff")!!.toColor(),
            ProfileGlowAssignment.resolveGlowColor(null, null, "#0000ff", fallback),
        )
        assertEquals(
            fallback,
            ProfileGlowAssignment.resolveGlowColor(null, null, null, fallback),
        )
    }

    @Test
    fun `conduit typography matches iOS proportions and tabularNumbers sets tnum`() {
        assertEquals(28.sp, ConduitTypography.headlineMedium.fontSize)
        assertEquals(20.sp, ConduitTypography.titleLarge.fontSize)
        assertEquals(17.sp, ConduitTypography.titleMedium.fontSize)
        assertEquals(16.sp, ConduitTypography.bodyLarge.fontSize)
        assertEquals(15.sp, ConduitTypography.bodyMedium.fontSize)
        assertEquals(13.sp, ConduitTypography.labelLarge.fontSize)
        assertEquals(13.sp, ConduitCodeTextStyle.fontSize)
        assertEquals("tnum", ConduitTypography.labelMedium.tabularNumbers().fontFeatureSettings)
    }

    @Test
    fun `dropdownGlassFill provides high-contrast frosted glass in dark and light modes`() {
        val darkFill = dropdownGlassFill(isDark = true)
        val lightFill = dropdownGlassFill(isDark = false)

        assertTrue("Dark glass fill should be high-opacity for crisp readability", darkFill.alpha in 0.90f..0.98f)
        assertTrue("Light glass fill should be high-opacity for crisp readability", lightFill.alpha in 0.93f..0.99f)
        assertEquals(Color(0xEE161A25), darkFill)
        assertEquals(Color(0xF6FFFFFF), lightFill)
    }
}
