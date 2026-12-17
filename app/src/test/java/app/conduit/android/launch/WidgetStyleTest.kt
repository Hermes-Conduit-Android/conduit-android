package app.conduit.android.launch

import android.app.Application
import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Sizing and theme arithmetic. Robolectric only supplies android.graphics.Color for the contrast maths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WidgetStyleTest {
    private val base = WidgetSettings()

    @Test fun automaticLayoutFollowsRealDimensions() {
        // Compact: a short, wide widget is one row without a header.
        planDock(base, 240, 110, 3).let {
            assertEquals(WidgetLayout.HORIZONTAL, it.layout)
            assertEquals(1, it.rows)
            assertEquals(3, it.columns)
            assertTrue(!it.header)
        }
        // Standard: a grid with the header.
        planDock(base, 340, 180, 3).let {
            assertEquals(WidgetLayout.GRID, it.layout)
            assertTrue(it.header)
        }
        // Expanded: six agents take two rows of three.
        planDock(base, 340, 300, 6).let {
            assertEquals(WidgetLayout.GRID, it.layout)
            assertEquals(3, it.columns)
            assertEquals(2, it.rows)
            assertEquals(6, it.shown)
        }
        // Tall and narrow becomes a list.
        planDock(base, 180, 300, 4).let {
            assertEquals(WidgetLayout.LIST, it.layout)
            assertEquals(1, it.columns)
        }
    }

    @Test fun explicitLayoutOverridesAutomatic() {
        assertEquals(WidgetLayout.LIST, planDock(base.copy(layout = WidgetLayout.LIST), 340, 110, 3).layout)
        assertEquals(WidgetLayout.GRID, planDock(base.copy(layout = WidgetLayout.GRID), 240, 110, 3).layout)
        assertEquals(WidgetLayout.HORIZONTAL, planDock(base.copy(layout = WidgetLayout.HORIZONTAL), 340, 300, 3).layout)
    }

    @Test fun unknownEmptyAndOversizedInputsStayBounded() {
        planDock(base, 0, 0, 3).let {
            assertEquals(WidgetLayout.HORIZONTAL, it.layout) // unknown reads as compact
            assertEquals(2, it.shown) // 180 dp fits two 56 dp tiles
        }
        assertEquals(1, planDock(base, 180, 120, 0).shown)
        assertEquals(DOCK_LIMIT, planDock(base, 400, 360, 20).shown)
        // Thin widgets show only as many agents as fit.
        assertEquals(2, planDock(base, 180, 110, 6).shown)
    }

    @Test fun headerNeedsRoomOrAMessage() {
        assertTrue(!planDock(base, 340, 149, 3).header)
        assertTrue(planDock(base, 340, 150, 3).header)
        assertTrue(!planDock(base.copy(showHeader = false), 340, 300, 3).header)
        assertTrue(planDock(base.copy(showHeader = false), 340, 110, 0, forceHeader = true).header)
    }

    @Test fun avatarsScaleWithSizeClassAndChoice() {
        val compact = planDock(base, 240, 110, 3).avatarDp
        val standard = planDock(base, 340, 180, 3).avatarDp
        val expanded = planDock(base, 340, 300, 2).avatarDp
        assertTrue("compact $compact", compact in 40..56)
        assertTrue("standard $standard", standard in 56..88)
        assertTrue("expanded $expanded", expanded in 80..120)
        val small = planDock(base.copy(avatarSize = AvatarSize.SMALL), 340, 300, 2).avatarDp
        val medium = planDock(base.copy(avatarSize = AvatarSize.MEDIUM), 340, 300, 2).avatarDp
        val large = planDock(base.copy(avatarSize = AvatarSize.LARGE), 340, 300, 2).avatarDp
        assertTrue(small < medium && medium < large)
    }

    @Test fun cellsKeepFortyEightDpTouchTargets() {
        for ((w, h, n) in listOf(Triple(180, 80, 6), Triple(240, 110, 3), Triple(340, 180, 5), Triple(340, 300, 6), Triple(180, 300, 6))) {
            for (layout in WidgetLayout.entries) {
                val plan = planDock(base.copy(layout = layout), w, h, n)
                assertTrue("$layout ${w}x$h cellH ${plan.cellH}", plan.cellH >= 48f)
                assertTrue("$layout ${w}x$h cellW ${plan.cellW}", plan.cellW >= 48f || plan.columns == 1)
            }
        }
    }

    @Test fun launcherLayoutSwitchesAtOneHundredTenDp() {
        assertTrue(!planLauncher(180, 109).expanded)
        assertTrue(planLauncher(180, 110).expanded)
        assertTrue(!planLauncher(0, 0).expanded)
        for (h in listOf(56, 110, 160)) for (button in planLauncher(180, h).buttons()) {
            assertTrue(button.height() >= 48f)
            assertTrue(button.width() >= 48f)
        }
    }

    @Test fun customAccentIsNudgedToReadableContrast() {
        val dark = 0xFF000000.toInt()
        val fixed = ensureContrast(0xFF222222.toInt(), dark, 3.0)
        assertTrue(ColorUtils.calculateContrast(fixed, dark) >= 3.0)
        // A colour that already reads is kept as it is.
        assertEquals(0xFF47DFFF.toInt(), ensureContrast(0xFF47DFFF.toInt(), dark, 3.0))
        val light = 0xFFFFFFFF.toInt()
        assertTrue(ColorUtils.calculateContrast(ensureContrast(0xFFEEEEEE.toInt(), light, 3.0), light) >= 3.0)
    }

    @Test fun aNewDockHasItsHeaderAndBigPictures() {
        // The default placement (about three rows) is tall enough for the settings shortcut.
        planDock(base, 280, 160, 3).let {
            assertTrue(it.header)
            assertTrue(it.avatarDp >= 48)
        }
    }

    @Test fun nameSlotFollowsTheFontScaleWithACap() {
        val normal = planDock(base, 340, 180, 3)
        val large = planDock(base, 340, 180, 3, fontScale = 1.3f)
        val huge = planDock(base, 340, 180, 3, fontScale = 2f)
        assertEquals(LABEL_DP, normal.labelDp)
        assertEquals(Math.round(LABEL_DP * MAX_LABEL_SCALE), large.labelDp)
        assertEquals(large.labelDp, huge.labelDp)
        // Larger names cost the picture only a little, and never grow it.
        assertTrue(large.avatarDp <= normal.avatarDp)
        assertTrue(normal.avatarDp - large.avatarDp <= 8)
        // Without names the font scale changes nothing.
        val bare = base.copy(showNames = false)
        assertEquals(planDock(bare, 340, 180, 3).avatarDp, planDock(bare, 340, 180, 3, fontScale = 2f).avatarDp)
    }

    @Test fun themesSpeakInTheirOwnVoice() {
        assertEquals("AGENT DOCK", WidgetTheme.JARVIS.heading("Agent Dock"))
        assertEquals("> AGENT DOCK_", WidgetTheme.TERMINAL.heading("Agent Dock"))
        assertEquals("[ TALK ]", WidgetTheme.TERMINAL.action("Talk"))
        assertEquals("Talk", WidgetTheme.AMOLED.action("Talk"))
        assertEquals("Talk", WidgetTheme.MATERIAL_YOU.action("Talk"))
    }
}
