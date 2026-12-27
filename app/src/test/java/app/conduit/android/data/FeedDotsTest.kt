package app.conduit.android.data

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which unread reports light the Inbox dot, and the choice kept on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FeedDotsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Before fun fresh() = FeedDots.init(app)

    private fun row(unread: Int, critical: Int = 0, muted: Boolean = false, id: String = "f", profile: String = "default") =
        FeedRow(FeedSource(profile), Feed(id = id, name = id, muted = muted, unread = unread, criticalUnread = critical))

    private fun state(vararg rows: FeedRow, dashboard: String = "home") =
        FeedsState(dashboardId = dashboard, rows = rows.toList())

    private fun FeedsState.quiet(vararg quiet: FeedRow) = dotUnread(quiet.map { dotKey(it) }.toSet())

    @Test fun aCriticalOnlyFeedLightsTheDotWithItsCriticalReportsAlone() {
        val news = row(unread = 3, id = "news")
        val alarms = row(unread = 10, critical = 1, id = "alarms")
        val noise = row(unread = 7, critical = 1, muted = true, id = "noise")
        assertEquals(13, state(news, alarms, noise).quiet())
        assertEquals(4, state(news, alarms, noise).quiet(alarms))
        assertEquals(1, state(news, alarms, noise).quiet(news, alarms))
        assertEquals(0, state(news).quiet(news))
        assertEquals(0, state(noise).quiet())
        // Read, the critical one leaves the ordinary ones unread and the dot dark.
        val read = row(unread = 9, id = "alarms")
        assertEquals(0, state(read).quiet(read))
        // All unread counts them still.
        assertEquals(12, state(news, read, noise).unread)
    }

    @Test fun scheduledRunsStillLightTheDot() {
        val news = row(unread = 3, id = "news")
        assertEquals(2, state(news).dotUnread(setOf(state(news).dotKey(news)), scheduled = 2))
        assertEquals(5, state(news).dotUnread(emptySet(), scheduled = 2))
    }

    @Test fun theChoiceIsOneDashboardsOneProfilesOneFeeds() {
        val here = row(unread = 1)
        val work = row(unread = 2, profile = "work")
        FeedDots.choose(app, state(here).dotKey(here), FeedDot.CRITICAL)
        assertEquals(2, state(here, work).dotUnread(FeedDots.criticalOnly.value))
        assertEquals(1, state(here, dashboard = "other").dotUnread(FeedDots.criticalOnly.value))
    }

    @Test fun aChoiceIsReadBackAndAnythingElseMeansAllReports() {
        val prefs = app.getSharedPreferences("conduit_device", Context.MODE_PRIVATE)
        fun saved(key: String) = prefs.getString("conduit.feedDot.$key", null)
        FeedDots.choose(app, "home|default|a", FeedDot.CRITICAL)
        FeedDots.choose(app, "home|default|b", FeedDot.CRITICAL)
        FeedDots.choose(app, "home|default|b", FeedDot.ALL)
        prefs.edit { putString("conduit.feedDot.home|default|c", "never") }
        assertEquals("critical", saved("home|default|a"))
        assertEquals("all", saved("home|default|b"))
        FeedDots.init(app)
        assertEquals(setOf("home|default|a"), FeedDots.criticalOnly.value)
        FeedDots.choose(app, "home|default|a", null)
        assertEquals(null, saved("home|default|a"))
        FeedDots.init(app)
        assertTrue(FeedDots.criticalOnly.value.isEmpty())
    }

    @Test fun carryOverBelongsToOneDashboardAndProfileAndNeverRetriesInThePoll() = runBlocking(Dispatchers.Default) {
        val home = FakeFeedsHost()
        val other = FakeFeedsHost()
        var dashboard = "home"
        val store = FeedsStore(
            this, { dashboard }, { id -> if (id == "home") home else other }, { true },
            { listOf(FeedSource("work")) }, { true }, dotContext = app,
        )
        val key = "home|work|${FakeFeedsHost.feedId(1)}"
        val otherKey = key.replaceFirst("home", "other")
        FeedDots.choose(app, key, FeedDot.CRITICAL)
        FeedDots.choose(app, otherKey, FeedDot.CRITICAL)
        for (host in listOf(home, other)) {
            host.feed(1, "Backups", "work") { it.copy(inboxDot = FeedDot.ALL) }
        }
        home.before = { if (it.method == "PATCH") throw java.io.IOException("offline") }
        repeat(2) { store.refresh() }
        assertEquals(1, home.calls.count { it.method == "PATCH" })
        assertEquals(setOf(key, otherKey), FeedDots.criticalOnly.value)
        assertTrue(store.state.value.failed.isEmpty())
        dashboard = "other"
        store.refresh()
        store.refresh()
        val patch = other.calls.single { it.method == "PATCH" }
        assertEquals("work", patch.profile)
        assertEquals("""{"inbox_dot":"critical"}""", patch.body.toString())
        assertEquals(FeedDot.CRITICAL, store.state.value.rows.single().feed.inboxDot)
        FeedDots.init(app)
        assertEquals(setOf(key), FeedDots.criticalOnly.value)
        dashboard = "home"
        home.before = {}
        store.refresh()
        assertEquals(2, home.calls.count { it.method == "PATCH" })
        assertTrue(FeedDots.criticalOnly.value.isEmpty())
    }

    @Test fun aHostsOwnChoiceWinsAndOlderOrDepartedHostsAreLeftAlone() = runBlocking(Dispatchers.Default) {
        val host = FakeFeedsHost()
        var dashboard = "home"
        val store = FeedsStore(
            this, { dashboard }, { host }, { true }, { listOf(FeedSource("default")) }, { true }, dotContext = app,
        )
        fun saved(n: Int) = "home|default|${FakeFeedsHost.feedId(n)}"
        for (n in 1..4) FeedDots.choose(app, saved(n), FeedDot.CRITICAL)
        host.feed(1, "Old")
        host.feed(2, "Quiet") { it.copy(inboxDot = FeedDot.NEVER) }
        host.feed(3, "Warnings") { it.copy(inboxDot = FeedDot.WARNING) }
        host.feed(4, "Critical") { it.copy(inboxDot = FeedDot.CRITICAL) }
        store.refresh()
        FeedDots.init(app)
        assertEquals(setOf(saved(1)), FeedDots.criticalOnly.value)
        host.feeds.getValue("default")[0] = host.feeds.getValue("default")[0].copy(inboxDot = FeedDot.ALL)
        host.before = { dashboard = "away" }
        store.refresh()
        assertTrue(host.calls.all { it.method == "GET" })
        assertTrue(FeedDots.hasChoice(app, saved(1)))
    }
}
