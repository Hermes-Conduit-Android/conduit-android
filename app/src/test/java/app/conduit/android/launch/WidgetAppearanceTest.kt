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
import app.conduit.android.ui.theme.AccentChoice
import app.conduit.android.ui.theme.ConduitColors
import androidx.compose.ui.graphics.toArgb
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

/** Persistence, theme resolution and privacy of the redesigned widgets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], application = Application::class)
class WidgetAppearanceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("conduit_widget_settings", 0)
    private val custom = WidgetSettings(
        WidgetAppearance.DARK, true, WidgetLayout.GRID, "teal", 55,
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
        val other = WidgetSettings(WidgetAppearance.LIGHT, opacity = 100)
        assertTrue(WidgetSettingsStore.save(app, 1, custom))
        assertTrue(WidgetSettingsStore.save(app, 2, other))
        assertTrue(WidgetSettingsStore.saveDock(app, 3, custom.copy(accent = null), null))
        assertEquals(custom, WidgetSettingsStore.load(app, 1))
        assertEquals(other, WidgetSettingsStore.load(app, 2))
        assertEquals(custom.copy(accent = null), WidgetSettingsStore.loadDock(app, 3).first)
        assertEquals(custom, WidgetSettingsStore.decode(WidgetSettingsStore.encode(custom)))
    }

    @Test fun savedWidgetsAreRememberedAndDocksKeepTheirSelection() {
        bind(1, LauncherWidget::class.java)
        bind(2, AgentDockWidget::class.java)
        assertTrue(WidgetSettingsStore.save(app, 1, custom))
        assertEquals(custom, WidgetSettingsStore.load(app, 1))
        prefs.edit().putString("dock.2", """{"v":1,"appearance":"light","private":true,"dock":{"dashboard":"d","signIn":"s","profile":"p","token":"t","bots":[{"id":"alpha","chat":"c"}]}}""").commit()
        val (settings, selection) = WidgetSettingsStore.loadDock(app, 2)
        assertEquals(WidgetSettings(WidgetAppearance.LIGHT, true), settings)
        assertEquals(listOf(DockBot("alpha", "c")), selection?.bots)
    }

    @Test fun damagedLookValuesFallBackAndOpacityIsClamped() {
        prefs.edit().putString("widget.1", """{"v":1,"theme":"neon","layout":"x","avatarSize":"huge","avatarShape":"star","opacity":5,"private":true}""")
            .putString("widget.2", """{"v":1,"opacity":500,"accent":-16711681}""").commit()
        val first = WidgetSettingsStore.load(app, 1)
        assertEquals(WidgetSettings(showPrivateContent = true, opacity = MIN_OPACITY), first)
        val second = WidgetSettingsStore.load(app, 2)
        assertEquals(100, second.opacity)
        // A legacy raw-ARGB accent from the old swatch list is ignored, not kept as a colour.
        assertNull(second.accent)
    }

    @Test fun accentIsStoredAsAnAccentChoiceKey() {
        val saved = WidgetSettings(accent = "purple")
        assertEquals(saved, WidgetSettingsStore.decode(WidgetSettingsStore.encode(saved)))
        prefs.edit().putString("widget.2", """{"v":1,"accent":"blue"}""").commit()
        assertEquals("blue", WidgetSettingsStore.load(app, 2).accent)
    }

    @Test fun legacyThemeFieldStillDecodes() {
        val legacy = """{"v":1,"theme":"jarvis","appearance":"dark","layout":"grid","opacity":92,"avatarShape":"circle"}"""
        assertEquals(WidgetSettings(WidgetAppearance.DARK, layout = WidgetLayout.GRID, opacity = 92), WidgetSettingsStore.decode(legacy))
    }

    @Test fun resetKeepsOnlyAppearanceAndPrivacy() {
        val reset = WidgetSettings(appearance = custom.appearance, showPrivateContent = custom.showPrivateContent)
        assertEquals(WidgetSettings(WidgetAppearance.DARK, true), reset)
        assertNull(reset.accent)
    }

    @Test fun restoreKeepsTheLookButClearsPrivacy() {
        bind(1, LauncherWidget::class.java)
        assertTrue(WidgetSettingsStore.save(app, 1, custom))
        LauncherWidget().onRestored(app, intArrayOf(1), intArrayOf(5))
        assertEquals(custom.copy(showPrivateContent = false), WidgetSettingsStore.load(app, 5))
    }

    @Test fun paletteFollowsConduitTokensInLightAndDark() {
        for ((appearance, dark) in listOf(WidgetAppearance.LIGHT to false, WidgetAppearance.DARK to true)) {
            val p = widgetPalette(app, WidgetSettings(appearance = appearance))
            assertEquals(ConduitColors.background(dark).toArgb(), p.background)
            assertEquals(ConduitColors.surface(dark).toArgb(), p.surface)
            assertEquals(ConduitColors.textPrimary(dark).toArgb(), p.text)
            assertEquals(ConduitColors.textSecondary(dark).toArgb(), p.secondary)
            assertEquals(ConduitColors.surfaceVariant(dark).toArgb(), p.border)
            assertTrue("$appearance text", ColorUtils.calculateContrast(p.text, p.background) >= 4.5)
            assertTrue("$appearance accent", ColorUtils.calculateContrast(p.accent, p.background) >= 3.0)
        }
        val light = widgetPalette(app, WidgetSettings(appearance = WidgetAppearance.LIGHT))
        val dark = widgetPalette(app, WidgetSettings(appearance = WidgetAppearance.DARK))
        assertTrue(ColorUtils.calculateLuminance(light.background) > ColorUtils.calculateLuminance(dark.background))
    }

    @Test fun presetAccentReplacesOnlyTheAccentAndStaysReadable() {
        val base = widgetPalette(app, WidgetSettings(appearance = WidgetAppearance.DARK))
        val tinted = widgetPalette(app, WidgetSettings(appearance = WidgetAppearance.DARK, accent = "teal"))
        assertEquals(base.copy(accent = tinted.accent), tinted)
        assertEquals(
            ensureContrast(AccentChoice.TEAL.color(true).toArgb(), base.background, MIN_ACCENT_CONTRAST),
            tinted.accent,
        )
        assertTrue(ColorUtils.calculateContrast(tinted.accent, tinted.background) >= 3.0)
    }

    // The densest screen makes the bitmap budget the hardest to meet.
    @Config(sdk = [35], qualifiers = "xxxhdpi")
    @Test fun dockDrawsEveryLayoutAndSizeWithinBounds() {
        val tiles = dockTiles(true, bots.mapIndexed { slot, bot -> slot to bot }) { face }
        for (layout in WidgetLayout.entries) {
            for ((w, h) in listOf(240 to 110, 340 to 180, 340 to 300, 180 to 300, 0 to 0)) {
                val settings = WidgetSettings(layout = layout)
                val view = inflate(buildDock(app, settings, w, h, tiles, null, null, null, null))
                val plan = planDock(settings, w, h, tiles.size)
                val label = "$layout ${w}x$h"
                assertEquals(label, plan.shown, view.all().count { it.id == R.id.dock_tile })
                val bytes = view.all().filterIsInstance<ImageView>().sumOf { ((it.drawable as? BitmapDrawable)?.bitmap?.byteCount ?: 0) }
                assertTrue("$label uses $bytes bytes of bitmaps", bytes < 2_000_000)
            }
        }
    }

    @Test fun privateOffShowsNeitherNamesNorPictures() {
        val hidden = dockTiles(false, bots.mapIndexed { slot, bot -> slot to bot }) { face }
        assertTrue(hidden.all { it.picture == null && it.label.startsWith("Agent") })
        val view = inflate(buildDock(app, WidgetSettings(), 340, 300, hidden, null, null, null, null))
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
        val settings = WidgetSettings()
        val locked = inflate(buildDock(app, settings, 240, 110, emptyList(), "Open Conduit to unlock or sign in", null, tap, tap, locked = true))
        assertEquals(View.VISIBLE, locked.all().first { it.id == R.id.dock_message_icon }.visibility)
        assertTrue(locked.all().first { it.id == R.id.dock_message }.hasOnClickListeners())
        // Even this short, the settings shortcut stays reachable.
        assertEquals(View.VISIBLE, locked.all().first { it.id == R.id.dock_settings }.visibility)
        val plain = inflate(buildDock(app, settings, 240, 110, emptyList(), "Disconnected", null, tap, tap))
        assertEquals(View.GONE, plain.all().first { it.id == R.id.dock_message_icon }.visibility)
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

    @Test fun launcherDrawsEveryHeightAndKeepsItsActions() {
        for (height in listOf(56, 110, 160)) {
            val view = inflate(LauncherWidget.build(app, 240, height, WidgetSettings()))
            for (id in listOf(R.id.widget_open, R.id.widget_new_chat, R.id.widget_talk)) {
                assertTrue("$height", view.findViewById<View>(id).hasOnClickListeners())
            }
            assertEquals(height >= 110, view.findViewById<View>(R.id.widget_title) != null)
            for (id in listOf(R.id.widget_open, R.id.widget_new_chat, R.id.widget_talk)) {
                assertFalse("$height", view.findViewById<View>(id).contentDescription.isNullOrBlank())
            }
        }
        val compact = inflate(LauncherWidget.build(app, 240, 110, WidgetSettings()))
        assertEquals("New Chat", compact.findViewById<android.widget.TextView>(R.id.widget_new_chat_text).text.toString())
        assertEquals("Talk", compact.findViewById<android.widget.TextView>(R.id.widget_talk_text).text.toString())
        val expanded = inflate(LauncherWidget.build(app, 240, 160, WidgetSettings()))
        assertEquals("Open Conduit", expanded.findViewById<android.widget.TextView>(R.id.widget_title).text.toString())
    }
}
