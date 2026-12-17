package app.conduit.android.ui.orbs

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbPresetsAndFramesTest {

    @Test
    fun allStateAndSizePairsProduceValidFiniteFrames() {
        val times = listOf(0.0, OrbSpec.REDUCED_MOTION_T, 12.34, -3.5)
        for (state in OrbState.entries) {
            for (size in OrbSize.entries) {
                val preset = resolvePreset(state, size)
                assertEquals(state.mode, preset.mode)
                assertTrue("speed must be positive for $state/$size", preset.speed > 0.0)

                for (t in times) {
                    val frame = orbFrame(preset, size.value, t * preset.speed)
                    assertTrue("dots empty for $state/$size at t=$t", frame.dots.isNotEmpty())
                    var prevZ = Double.NEGATIVE_INFINITY
                    for (d in frame.dots) {
                        assertTrue("x finite for $state/$size", d.x.isFinite())
                        assertTrue("y finite for $state/$size", d.y.isFinite())
                        assertTrue("z finite for $state/$size", d.z.isFinite())
                        assertTrue("r positive & finite for $state/$size", d.r.isFinite() && d.r > 0.0)
                        assertTrue("a finite and >= 0.02 for $state/$size: ${d.a}", d.a.isFinite() && d.a in 0.02..1.05)
                        assertTrue("painted alpha clamped to [0, 1]", orbInk(d.white, d.a, null, isDark = false).alpha in 0f..1f)
                        assertTrue("z must be sorted far->near for $state/$size", d.z >= prevZ)
                        prevZ = d.z
                    }
                    for (l in frame.lines) {
                        assertTrue("line finite for $state/$size", l.x1.isFinite() && l.y1.isFinite() && l.x2.isFinite() && l.y2.isFinite())
                        assertTrue("line width > 0 for $state/$size", l.w.isFinite() && l.w > 0.0)
                        assertTrue("line alpha in [0.02, 1]", l.a in 0.02..1.0001)
                    }
                }
            }
        }
    }

    @Test
    fun connectingWebEmitsEdgesAndNodes() {
        val frame = orbFrame(OrbState.Connecting, OrbSize.Px64, OrbSpec.REDUCED_MOTION_T)
        assertTrue(frame.dots.isNotEmpty())
        assertTrue(frame.lines.isNotEmpty())
    }

    @Test
    fun breathingRingNeverResurrectsZeroGhostSphere() {
        for (size in OrbSize.entries) {
            val preset = resolvePreset(OrbState.Breathing, size)
            assertEquals(0.0, preset.opts["ghostN"] ?: -1.0, 0.0)
            assertEquals(1.0, preset.opts["faceOn"] ?: 0.0, 0.0)
        }
    }

    @Test
    fun resolvePresetCachesIdenticalInstancePerPair() {
        for (state in OrbState.entries) {
            for (size in OrbSize.entries) {
                val first = resolvePreset(state, size)
                val second = resolvePreset(state, size)
                assertSame(first, second)
            }
        }
    }

    @Test
    fun roundAwayFromZeroMatchesSwiftSemantics() {
        assertEquals(3.0, roundAwayFromZero(2.5), 0.0)
        assertEquals(2.0, roundAwayFromZero(1.5), 0.0)
        assertEquals(-3.0, roundAwayFromZero(-2.5), 0.0)
        assertEquals(0.0, roundAwayFromZero(0.49), 0.0)
    }

    @Test
    fun inkQuantizationMatchesIosReferenceValues() {
        val darkBlue = Color(0xFF0A84FF) // RGB(10, 132, 255)
        val lightBlue = Color(0xFF007AFF) // RGB(0, 122, 255)

        // Dark tinted: white=0 keeps exact tint, white=1 ramps to black, white=0.5 halves with half-away rounding.
        assertEquals(Color(10, 132, 255, 255), orbInk(0.0, 1.0, darkBlue, isDark = true))
        assertEquals(Color(0, 0, 0, 255), orbInk(1.0, 1.0, darkBlue, isDark = true))
        // 10 * 0.5 = 5, 132 * 0.5 = 66, 255 * 0.5 = 127.5 -> 128
        assertEquals(Color(5, 66, 128, 255), orbInk(0.5, 1.0, darkBlue, isDark = true))

        // Light tinted: white=0 keeps exact tint, white=1 ramps to white, white=0.5 midpoints with half-away rounding.
        assertEquals(Color(0, 122, 255, 255), orbInk(0.0, 1.0, lightBlue, isDark = false))
        assertEquals(Color(255, 255, 255, 255), orbInk(1.0, 1.0, lightBlue, isDark = false))
        // 0 + 127.5 -> 128, 122 + 66.5 = 188.5 -> 189, 255 + 0 = 255
        assertEquals(Color(128, 189, 255, 255), orbInk(0.5, 1.0, lightBlue, isDark = false))

        // Untinted grey: dark flips white, light uses white directly, clamped outside [0, 1].
        assertEquals(Color(255, 255, 255, 255), orbInk(-0.4, 1.0, null, isDark = true))
        assertEquals(Color(0, 0, 0, 255), orbInk(1.5, 1.0, null, isDark = true))
        assertEquals(Color(0, 0, 0, 255), orbInk(0.0, 1.0, null, isDark = false))
        assertEquals(Color(128, 128, 128, 255), orbInk(0.5, 1.0, null, isDark = false))

        // Alpha is quantized cleanly into sRGB and clamped to [0, 1].
        assertEquals(Color(10, 132, 255, 128), orbInk(0.0, 0.5, darkBlue, isDark = true))
        assertEquals(1f, orbInk(0.0, 1.5, darkBlue, isDark = true).alpha, 1e-6f)
        assertEquals(0f, orbInk(0.0, -0.2, darkBlue, isDark = true).alpha, 1e-6f)
    }

    @Test
    fun finalizeFrameFiltersInvisibleClampsRadiusAndPreservesTieOrder() {
        val dots = listOf(
            OrbDot(1.0, 0.0, 0.0, r = 0.1, white = 0.2, a = 0.5),
            OrbDot(2.0, 0.0, 0.0, r = 0.8, white = 0.2, a = 0.01), // dropped
            OrbDot(3.0, 0.0, 0.0, r = 0.8, white = 0.2, a = 0.5),
            OrbDot(4.0, 0.0, -1.0, r = 0.5, white = 0.2, a = 0.5),
        )
        val lines = listOf(
            OrbLine(0.0, 0.0, 1.0, 1.0, white = 0.4, a = 0.01, w = 1.0), // dropped
            OrbLine(0.0, 0.0, 2.0, 2.0, white = 0.4, a = 0.5, w = 1.0),
        )
        val frame = finalizeFrame(dots, lines, rMin = 0.3)
        assertEquals(listOf(4.0, 1.0, 3.0), frame.dots.map { it.x })
        assertEquals(0.3, frame.dots[1].r, 0.0)
        assertEquals(1, frame.lines.size)
        assertEquals(2.0, frame.lines[0].x2, 0.0)
    }

    @Test
    fun reusedScratchProducesIdenticalFramesAcrossAllModes() {
        val shared = OrbScratch()
        for (state in OrbState.entries) {
            for (size in OrbSize.entries) {
                val preset = resolvePreset(state, size)
                val t = 3.21 * preset.speed
                val reused = orbFrame(preset, size.value, t, shared)
                val fresh = orbFrame(preset, size.value, t)
                assertEquals("dots mismatch for $state/$size", fresh.dots, reused.dots)
                assertEquals("lines mismatch for $state/$size", fresh.lines, reused.lines)
            }
        }
    }

    @Test
    fun orbClockStartsAtZeroAndIsMonotonic() {
        val base = 10_000_000_000L
        val t0 = OrbClock.elapsedSeconds(base)
        val t1 = OrbClock.elapsedSeconds(base + 500_000_000L)
        val tBefore = OrbClock.elapsedSeconds(0L)
        assertTrue(t0 >= 0.0)
        assertEquals(0.5, t1 - t0, 1e-9)
        assertEquals(0.0, tBefore, 0.0)
    }
}
