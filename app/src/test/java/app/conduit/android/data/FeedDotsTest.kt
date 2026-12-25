package app.conduit.android.data

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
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
}
