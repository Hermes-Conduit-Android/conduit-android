package app.conduit.android.launch

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import app.conduit.android.R
import app.conduit.android.proto.BotProfile
import androidx.core.graphics.ColorUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Persistence, migration, theme resolution and privacy of the redesigned widgets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], application = Application::class)
class WidgetAppearanceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("conduit_widget_settings", 0)
    private val custom = WidgetSettings(
        WidgetAppearance.DARK, true, WidgetTheme.JARVIS, WidgetLayout.GRID, 0xFF112233.toInt(), 55,
        AvatarSize.LARGE, AvatarShape.ROUNDED, showHeader = false, showNames = false, showBorder = false,
    )

    private fun bind(id: Int, provider: Class<*>) {
        shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id, AppWidgetProviderInfo().apply {
            this.provider = ComponentName(app, provider)
        })
    }

    private fun View.all(): List<View> =
        listOf(this) + ((this as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { group.getChildAt(it).all() } } ?: emptyList())

    private fun inflate(views: android.widget.RemoteViews): View = views.apply(app, FrameLayout(app))

    private val face: Bitmap get() = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val bots = listOf(1, 2, 3, 4, 5, 6).map { BotProfile("agent$it", hasAvatar = true) }

    @Test fun everyLookSettingPersistsPerInstance() {
        bind(1, LauncherWidget::class.java)
        bind(2, LauncherWidget::class.java)
        bind(3, AgentDockWidget::class.java)
        val other = WidgetSettings(theme = WidgetTheme.AMOLED, opacity = 100)
        assertTrue(WidgetSettingsStore.save(app, 1, custom))
        assertTrue(WidgetSettingsStore.save(app, 2, other))
        assertTrue(WidgetSettingsStore.saveDock(app, 3, custom.copy(accent = null), null))
        assertEquals(custom, WidgetSettingsStore.load(app, 1))
        assertEquals(other, WidgetSettingsStore.load(app, 2))
        assertEquals(custom.copy(accent = null), WidgetSettingsStore.loadDock(app, 3).first)
        assertEquals(custom, WidgetSettingsStore.decode(WidgetSettingsStore.encode(custom)))
    }

    @Test fun widgetsSavedBeforeThemesKeepAppearancePrivacyAndSelection() {
        bind(1, LauncherWidget::class.java)
        bind(2, AgentDockWidget::class.java)
        prefs.edit().putString("widget.1", """{"v":1,"appearance":"dark","private":true}""")
            .putString("dock.2", """{"v":1,"appearance":"light","private":true,"dock":{"dashboard":"d","signIn":"s","profile":"p","token":"t","bots":[{"id":"alpha","chat":"c"}]}}""")
            .commit()
        assertEquals(WidgetSettings(WidgetAppearance.DARK, true), WidgetSettingsStore.load(app, 1))
        assertEquals(WidgetTheme.MATERIAL_YOU, WidgetSettingsStore.load(app, 1).theme)
        val (settings, selection) = WidgetSettingsStore.loadDock(app, 2)
        assertEquals(WidgetSettings(WidgetAppearance.LIGHT, true), settings)
        assertEquals(listOf(DockBot("alpha", "c")), selection?.bots)
        assertTrue(WidgetSettingsStore.isSaved(app, 1))
        assertFalse(WidgetSettingsStore.isSaved(app, 9))
        // Saving again upgrades the stored value in place.
        assertTrue(WidgetSettingsStore.save(app, 1, WidgetSettingsStore.load(app, 1)))
        assertTrue(prefs.getString("widget.1", "")!!.contains("\"v\":2"))
    }

    @Test fun damagedLookValuesFallBackAndOpacityIsClamped() {
        prefs.edit().putString("widget.1", """{"v":2,"theme":"neon","layout":"x","avatarSize":"huge","avatarShape":"star","opacity":5,"private":true}""")
            .putString("widget.2", """{"v":2,"opacity":500,"accent":-16711681}""").commit()
        val first = WidgetSettingsStore.load(app, 1)
        assertEquals(WidgetSettings(showPrivateContent = true, opacity = MIN_OPACITY), first)
        val second = WidgetSettingsStore.load(app, 2)
        assertEquals(100, second.opacity)
        assertEquals(-16711681, second.accent)
    }

    @Test fun themeDefaultsAndResetKeepOnlyAppearanceAndPrivacy() {
        val reset = custom.forTheme(WidgetTheme.TERMINAL)
        assertEquals(WidgetAppearance.DARK, reset.appearance)
        assertTrue(reset.showPrivateContent)
        assertEquals(WidgetSettings(WidgetAppearance.DARK, true, WidgetTheme.TERMINAL, opacity = 94, avatarShape = AvatarShape.ROUNDED), reset)
        assertNull(reset.accent)
    }

    @Test fun restoreKeepsTheLookButClearsPrivacy() {
        bind(1, LauncherWidget::class.java)
        assertTrue(WidgetSettingsStore.save(app, 1, custom))
        LauncherWidget().onRestored(app, intArrayOf(1), intArrayOf(5))
        assertEquals(custom.copy(showPrivateContent = false), WidgetSettingsStore.load(app, 5))
    }

    @Test fun fixedPalettesMatchTheDesignContract() {
        fun palette(theme: WidgetTheme) = widgetPalette(app, WidgetSettings(theme = theme))
        palette(WidgetTheme.JARVIS).let {
            assertEquals(listOf(0xFF07121C, 0xFF102838, 0xFF47DFFF, 0xFFE0F7FF, 0xFF7496A9, 0xFF28576C).map { c -> c.toInt() },
                listOf(it.background, it.surface, it.accent, it.text, it.secondary, it.border))
        }
        palette(WidgetTheme.TERMINAL).let {
            assertEquals(listOf(0xFF081208, 0xFF142713, 0xFF9BF66A, 0xFFB8F59B, 0xFF7CB65B, 0xFF456B32).map { c -> c.toInt() },
                listOf(it.background, it.surface, it.accent, it.text, it.secondary, it.border))
        }
        palette(WidgetTheme.AMOLED).let {
            assertEquals(listOf(0xFF000000, 0xFF101010, 0xFFFFFFFF, 0xFFF5F5F5, 0xFF929292, 0xFF292929).map { c -> c.toInt() },
                listOf(it.background, it.surface, it.accent, it.text, it.secondary, it.border))
        }
    }

    @Test fun customAccentReplacesOnlyTheAccentAndStaysReadable() {
        val jarvis = widgetPalette(app, WidgetSettings(theme = WidgetTheme.JARVIS))
        val tinted = widgetPalette(app, WidgetSettings(theme = WidgetTheme.JARVIS, accent = 0xFF0A1A24.toInt()))
        assertEquals(jarvis.copy(accent = tinted.accent), tinted)
        assertTrue(ColorUtils.calculateContrast(tinted.accent, tinted.background) >= 3.0)
    }

    @Test fun materialYouHasReadableLightAndDarkPalettes() {
        for (appearance in listOf(WidgetAppearance.LIGHT, WidgetAppearance.DARK)) {
            val p = widgetPalette(app, WidgetSettings(appearance = appearance))
            assertTrue("$appearance text", ColorUtils.calculateContrast(p.text, p.background) >= 4.5)
            assertTrue("$appearance accent", ColorUtils.calculateContrast(p.accent, p.background) >= 3.0)
        }
        val light = widgetPalette(app, WidgetSettings(appearance = WidgetAppearance.LIGHT))
        val dark = widgetPalette(app, WidgetSettings(appearance = WidgetAppearance.DARK))
        assertTrue(ColorUtils.calculateLuminance(light.background) > ColorUtils.calculateLuminance(dark.background))
    }

    // The densest screen makes the bitmap budget the hardest to meet.
    @Config(sdk = [35], qualifiers = "xxxhdpi")
    @Test fun dockDrawsEveryThemeLayoutAndSizeWithinBounds() {
        val tiles = dockTiles(true, bots.mapIndexed { slot, bot -> slot to bot }) { face }
        for (theme in WidgetTheme.entries) for (layout in WidgetLayout.entries) {
            for ((w, h) in listOf(240 to 110, 340 to 180, 340 to 300, 180 to 300, 0 to 0)) {
                val settings = WidgetSettings(theme = theme, layout = layout)
                val view = inflate(buildDock(app, settings, w, h, tiles, null, null, null, null))
                val plan = planDock(settings, w, h, tiles.size)
                val label = "$theme $layout ${w}x$h"
                assertEquals(label, plan.shown, view.all().count { it.id == R.id.dock_tile })
                val bytes = view.all().filterIsInstance<ImageView>().sumOf { ((it.drawable as? BitmapDrawable)?.bitmap?.byteCount ?: 0) }
                assertTrue("$label uses $bytes bytes of bitmaps", bytes < 2_000_000)
            }
        }
    }

    @Test fun privateOffShowsNeitherNamesNorPictures() {
        val hidden = dockTiles(false, bots.mapIndexed { slot, bot -> slot to bot }) { face }
        assertTrue(hidden.all { it.picture == null && it.label.startsWith("Agent") })
        val view = inflate(buildDock(app, WidgetSettings(theme = WidgetTheme.JARVIS), 340, 300, hidden, null, null, null, null))
        val text = view.all().mapNotNull { it.contentDescription?.toString() }.joinToString()
        assertFalse(text.contains("agent1"))
        assertTrue(view.all().filterIsInstance<android.widget.TextView>().none { it.text.contains("agent1") })
        // On, the same tiles carry the agents' own names and pictures.
        val shown = dockTiles(true, listOf(0 to bots[0])) { face }
        assertEquals(bots[0].displayLabel, shown[0].label)
        assertNotNull(shown[0].picture)
    }

    @Test fun previewHasNoTapTargetsButTheWidgetDoes() {
        val tiles = sampleTiles(3)
        val preview = inflate(buildDock(app, WidgetSettings(), 340, 180, tiles, null, null, null, null))
        assertTrue(preview.all().none { it.hasOnClickListeners() })
        val live = inflate(buildDock(app, WidgetSettings(), 340, 180, tiles, null, { slot -> AgentDockWidget.pending(app, DockTap(1, "token", slot)) }, null, null))
        assertEquals(3, live.all().count { it.id == R.id.dock_tile && it.hasOnClickListeners() })
        assertTrue(inflate(LauncherWidget.build(app, 240, 110, WidgetSettings(), interactive = false)).all().none { it.hasOnClickListeners() })
    }

    @Test fun lockedMessageShowsTheLockGlyphAndStaysTappable() {
        val tap = AgentDockWidget.pending(app, DockTap(1, "token", 0))
        for (theme in WidgetTheme.entries) {
            val settings = WidgetSettings(theme = theme)
            val locked = inflate(buildDock(app, settings, 240, 110, emptyList(), "Open Conduit to unlock or sign in", null, tap, tap, locked = true))
            assertEquals(View.VISIBLE, locked.all().first { it.id == R.id.dock_message_icon }.visibility)
            assertTrue(locked.all().first { it.id == R.id.dock_message }.hasOnClickListeners())
            // Even this short, the settings shortcut stays reachable.
            assertEquals(View.VISIBLE, locked.all().first { it.id == R.id.dock_settings }.visibility)
            val plain = inflate(buildDock(app, settings, 240, 110, emptyList(), "Disconnected", null, tap, tap))
            assertEquals(View.GONE, plain.all().first { it.id == R.id.dock_message_icon }.visibility)
        }
    }

    @Config(sdk = [35], qualifiers = "xxxhdpi")
    @Test fun largeSystemFontKeepsNamesInsideTheirSlot() {
        val config = app.resources.configuration
        val before = config.fontScale
        config.fontScale = 2f
        try {
            val tiles = sampleTiles(3)
            val view = inflate(buildDock(app, WidgetSettings(), 340, 180, tiles, null, null, null, null))
            val plan = planDock(WidgetSettings(), 340, 180, 3, fontScale = 2f)
            assertEquals(Math.round(LABEL_DP * MAX_LABEL_SCALE), plan.labelDp)
            assertEquals(3, view.all().count { it.id == R.id.dock_tile })
        } finally {
            config.fontScale = before
        }
    }

    @Test fun launcherDrawsEveryThemeAndKeepsItsActions() {
        for (theme in WidgetTheme.entries) for (height in listOf(56, 110, 160)) {
            val view = inflate(LauncherWidget.build(app, 240, height, WidgetSettings(theme = theme)))
            for (id in listOf(R.id.widget_open, R.id.widget_new_chat, R.id.widget_talk)) {
                assertTrue("$theme $height", view.findViewById<View>(id).hasOnClickListeners())
            }
            assertEquals(height >= 110, view.findViewById<View>(R.id.widget_title) != null)
            for (id in listOf(R.id.widget_open, R.id.widget_new_chat, R.id.widget_talk)) {
                assertFalse("$theme $height", view.findViewById<View>(id).contentDescription.isNullOrBlank())
            }
        }
        // Only the terminal sets its actions in monospace.
        fun talk(theme: WidgetTheme) =
            inflate(LauncherWidget.build(app, 240, 110, WidgetSettings(theme = theme))).findViewById<android.widget.TextView>(R.id.widget_talk_text).text
        fun monospaced(text: CharSequence) =
            (text as? android.text.Spanned)?.getSpans(0, text.length, android.text.style.TypefaceSpan::class.java)?.any { it.family == "monospace" } == true
        assertTrue(monospaced(talk(WidgetTheme.TERMINAL)))
        assertFalse(monospaced(talk(WidgetTheme.AMOLED)))
    }
}
