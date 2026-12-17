package app.conduit.android.launch

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.view.View
import android.widget.LinearLayout
import android.widget.RemoteViews
import app.conduit.android.R
import app.conduit.android.MainActivity
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotProfile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], application = Application::class)
class AgentDockTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = DockScope("dashboard", "sign-in", "profile")
    private val alpha = DockBot("alpha", "chat-alpha")
    private val beta = DockBot("beta", null)
    private val selection = DockSelection(scope, UUID.randomUUID().toString(), listOf(beta, alpha))

    private fun bind(id: Int, provider: Class<*> = AgentDockWidget::class.java) {
        shadowOf(AppWidgetManager.getInstance(app)).addBoundWidget(id, AppWidgetProviderInfo().apply {
            this.provider = ComponentName(app, provider)
        })
    }

    @Test fun orderAndSettingsAreIndependentAndProviderOwned() {
        bind(1)
        bind(2)
        bind(3, LauncherWidget::class.java)
        val privateDark = WidgetSettings(WidgetAppearance.DARK, true)
        assertTrue(WidgetSettingsStore.saveDock(app, 1, privateDark, selection))
        assertTrue(WidgetSettingsStore.saveDock(app, 2, WidgetSettings(), selection.copy(bots = listOf(alpha))))
        assertFalse(WidgetSettingsStore.saveDock(app, 3, privateDark, selection))
        assertFalse(WidgetSettingsStore.save(app, 1, privateDark))
        assertEquals(privateDark to selection, WidgetSettingsStore.loadDock(app, 1))
        assertEquals(listOf(alpha), WidgetSettingsStore.loadDock(app, 2).second?.bots)
    }

    @Test fun dockSettingsSurviveResaveAndStayApartFromLauncherSettings() {
        bind(1)
        val settings = WidgetSettings(WidgetAppearance.LIGHT, false)
        assertTrue(WidgetSettingsStore.saveDock(app, 1, settings, selection))
        assertEquals(WidgetSettings(), WidgetSettingsStore.load(app, 1))
        val (saved, initial) = WidgetSettingsStore.loadDock(app, 1)
        assertTrue(WidgetSettingsStore.saveDock(app, 1, saved.copy(appearance = WidgetAppearance.DARK), initial))
        assertEquals(WidgetAppearance.DARK to selection, WidgetSettingsStore.loadDock(app, 1).let { it.first.appearance to it.second })
    }

    @Test fun overlappingRestoreRetainsAppearanceAndDropsAuthorizationAndTargets() {
        bind(1)
        bind(2)
        val settings = WidgetSettings(WidgetAppearance.DARK, true)
        assertTrue(WidgetSettingsStore.saveDock(app, 1, settings, selection))
        assertTrue(WidgetSettingsStore.saveDock(app, 2, WidgetSettings(), selection))
        // The old dock ID can now belong to the launcher provider.
        bind(1, LauncherWidget::class.java)
        assertTrue(WidgetSettingsStore.save(app, 1, settings))
        AgentDockWidget().onRestored(app, intArrayOf(1, 2), intArrayOf(2, 3))
        assertEquals(WidgetSettings() to null, WidgetSettingsStore.loadDock(app, 1))
        assertEquals(settings, WidgetSettingsStore.load(app, 1))
        assertEquals(settings.copy(showPrivateContent = false) to null, WidgetSettingsStore.loadDock(app, 2))
        assertEquals(WidgetSettings() to null, WidgetSettingsStore.loadDock(app, 3))
    }

    @Test fun tapRejectsMissingSessionAndEveryScopeMismatch() {
        val tap = DockTap(1, selection.token, 1)
        assertEquals(alpha, selection.target(tap, scope))
        assertNull(selection.target(tap, null)) // locked or signed out
        assertNull(selection.target(tap, scope.copy(dashboard = "other")))
        assertNull(selection.target(tap, scope.copy(signIn = "other")))
        assertNull(selection.target(tap, scope.copy(profile = "other")))
        assertNull(selection.target(tap.copy(token = UUID.randomUUID().toString()), scope))
        assertNull(selection.target(tap.copy(slot = 5), scope))
    }

    @Test fun pendingIntentsAreExplicitImmutableAndDistinct() {
        val tap = DockTap(1, selection.token, 0)
        val pending = AgentDockWidget.pending(app, tap)
        assertEquals(tap, DockTap.parse(tap.uri()))
        assertEquals(ComponentName(app, MainActivity::class.java), shadowOf(pending).savedIntent.component)
        assertTrue(shadowOf(pending).isImmutable)
        assertNotEquals(pending, AgentDockWidget.pending(app, tap.copy(slot = 1)))
        assertNotEquals(pending, AgentDockWidget.pending(app, tap.copy(widget = 2)))
        assertNotEquals(pending, AgentDockWidget.pending(app, tap.copy(token = UUID.randomUUID().toString())))
    }

    @Test fun redrawClearsOldRowsAndShowsTheEmptyMessage() {
        val manager = AppWidgetManager.getInstance(app)
        val host = shadowOf(manager)
        val id = host.createWidget(AgentDockWidget::class.java, R.layout.widget_agent_dock)
        manager.updateAppWidget(id, RemoteViews(app.packageName, R.layout.widget_agent_dock).apply {
            setViewVisibility(R.id.dock_message, View.GONE)
            addView(R.id.dock_rows, RemoteViews(app.packageName, R.layout.widget_agent_dock_row))
        })
        assertEquals(1, host.getViewFor(id).findViewById<LinearLayout>(R.id.dock_rows).childCount)
        AgentDockWidget().onUpdate(app, manager, intArrayOf(id))
        val widget = host.getViewFor(id)
        assertEquals(0, widget.findViewById<LinearLayout>(R.id.dock_rows).childCount)
        assertEquals(View.VISIBLE, widget.findViewById<View>(R.id.dock_message).visibility)
        assertNotNull(widget.findViewById<View>(R.id.dock_settings))
    }

    @Test fun revokedRenamedOrReplacedBotsAndWrongChatsCannotOpen() {
        val bot = BotProfile("alpha", canonicalSession = BotCanonicalSession("chat-alpha", null, null, null))
        assertTrue(alpha.matches(bot))
        assertFalse(alpha.matches(bot.copy(isHiddenByMeta = true)))
        assertFalse(alpha.matches(bot.copy(name = "new-alpha", previousNames = listOf("alpha"))))
        assertFalse(alpha.matches(bot.copy(canonicalSession = null)))
        assertFalse(alpha.matches(bot.copy(canonicalSession = BotCanonicalSession("chat-new", null, null, null))))
        // A bot selected before it had a canonical chat must not follow one created later.
        assertTrue(beta.matches(BotProfile("beta")))
        assertFalse(beta.matches(BotProfile("beta", canonicalSession = BotCanonicalSession("chat-new", null, null, null))))
        val wrong = BotChatLookupRow("other", title = "Bot Chat")
        val right = BotChatLookupRow("chat-alpha", resolvedId = "tip", title = "Bot Chat")
        assertNull(dockChat(bot, listOf(wrong)))
        assertEquals("tip", dockChat(bot, listOf(wrong, right)))
        assertNull(dockChat(BotProfile("alpha"), listOf(wrong, right)))
        // Exactly one Bot Chat row still cannot open without a canonical session.
        assertNull(dockChat(BotProfile("alpha"), listOf(right)))
        assertNull(dockChat(BotProfile("alpha", canonicalSession = BotCanonicalSession(" ", null, null, null)), listOf(right)))
        assertNull(dockChat(bot, listOf(right.copy(title = "Other"))))
    }

    private val alphaBot = BotProfile("alpha", canonicalSession = BotCanonicalSession("chat-alpha", null, null, null), hasAvatar = true)
    private val bitmap get() = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)

    @Test fun labelsFollowOnlyThePrivacyChoice() {
        assertEquals(alphaBot.displayLabel, dockLabel(true, alphaBot, 0))
        assertNotEquals(alphaBot.displayLabel, dockLabel(false, alphaBot, 0))
        assertFalse(WidgetSettings().showPrivateContent)
    }

    @Test fun cacheSurvivesFailedRefreshesButNotScopeOrRevocationChanges() {
        val cache = DockCache()
        assertTrue(cache.update(scope, listOf(alphaBot)))
        cache.putAvatar("alpha", bitmap)
        assertEquals(listOf(alphaBot), cache.bots(scope))
        assertNotNull(cache.picture(alphaBot))
        // Another account, profile, locked or signed out reads nothing.
        assertNull(cache.bots(scope.copy(signIn = "other")))
        assertNull(cache.bots(scope.copy(profile = "other")))
        assertNull(cache.bots(null))
        // The same roster again changes nothing; a new canonical chat drops the old picture.
        assertFalse(cache.update(scope, listOf(alphaBot)))
        val replaced = alphaBot.copy(canonicalSession = BotCanonicalSession("chat-new", null, null, null))
        assertTrue(cache.update(scope, listOf(replaced)))
        assertNull(cache.picture(replaced))
        // A loaded roster without the agent (revoked or hidden) removes it.
        assertTrue(cache.update(scope, listOf(replaced.copy(isHiddenByMeta = true))))
        assertEquals(emptyList<BotProfile>(), cache.bots(scope))
        // Locking or losing the scope clears everything.
        cache.update(scope, listOf(alphaBot))
        cache.putAvatar("alpha", bitmap)
        assertTrue(cache.update(null, listOf(alphaBot)))
        assertNull(cache.bots(scope))
        assertNull(cache.picture(alphaBot))
        cache.update(scope, listOf(alphaBot))
        cache.clear()
        assertNull(cache.bots(scope))
    }

    @Test fun cachedDataNeverGrantsAccessWithoutAFreshMatch() {
        val cached = listOf(alphaBot)
        assertTrue(cachedMatches(alpha, alphaBot, cached))
        assertFalse(cachedMatches(alpha, alphaBot, null)) // locked, signed out or cleared
        assertFalse(cachedMatches(alpha, alphaBot, emptyList()))
        // Cache from before the agent's chat was replaced disagrees with the fresh roster.
        val fresh = alphaBot.copy(canonicalSession = BotCanonicalSession("chat-new", null, null, null))
        assertFalse(cachedMatches(alpha, fresh, cached))
        // And a fresh roster that no longer matches the selection cannot be authorized by the cache.
        assertFalse(alpha.matches(fresh))
        assertNull(dockChat(fresh, listOf(BotChatLookupRow("chat-alpha", title = "Bot Chat"))))
    }

    @Test fun storedPicturesFillTheCacheOnlyForTheCurrentScopeAndMissingPictures() {
        val cache = DockCache()
        val plain = BotProfile("beta")
        cache.update(scope, listOf(alphaBot, plain))
        val reads = mutableListOf<String>()
        val read = { name: String -> reads += name; bitmap }
        assertFalse(cache.hydrate(scope.copy(signIn = "other"), read))
        assertFalse(cache.hydrate(null, read))
        assertTrue(reads.isEmpty())
        assertTrue(cache.hydrate(scope, read))
        assertEquals(listOf("alpha"), reads) // beta has no picture to read
        assertNotNull(cache.picture(alphaBot))
        assertFalse(cache.hydrate(scope, read)) // already shown: no second read
        assertEquals(1, reads.size)
        // A picture missing from the store leaves the fallback showing.
        cache.clear()
        cache.update(scope, listOf(alphaBot))
        assertFalse(cache.hydrate(scope) { null })
        assertNull(cache.picture(alphaBot))
    }

    @Test fun initialsFallbackIsNeutralAndAlwaysDrawable() {
        assertEquals("AT", dockInitials("atlas team"))
        assertEquals("N", dockInitials("nova"))
        assertEquals("AB", dockInitials("alpha-beta_gamma"))
        assertEquals("?", dockInitials("  "))
        val face = initialsAvatar("atlas")
        assertEquals(96, face.width)
        assertEquals(96, face.height)
    }
}
