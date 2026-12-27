package app.conduit.android.ui

import app.conduit.android.data.*
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.ui.theme.V2Tab.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacesTest {
    @Test fun onlyNeighboursWithNothingToShowShareACard() {
        val all = availablePlaces(NotifierPluginCapabilities(), emptySet())
        assertEquals(listOf(PULSE, ARTIFACTS, INBOX, PAGES), all)
        assertEquals(listOf(all), placeGroups(all, emptySet()))
        assertEquals(listOf(listOf(PULSE), listOf(ARTIFACTS), listOf(INBOX, PAGES)), placeGroups(all, setOf(ARTIFACTS)))
        val caps = NotifierPluginCapabilities(NotifierPluginCapabilities.State.Reported("1", setOf("artifacts")))
        assertEquals(listOf(ARTIFACTS), availablePlaces(caps, setOf(INBOX, PAGES)))
    }

    @Test fun openCardsIncludeTheBriefButSkipHeldAndDone() {
        val cards = listOf(
            PulseCard(1, kind = "brief", brief = "morning"),
            PulseCard(2, brief = "morning", createdAt = 12),
            PulseCard(3, doneAt = 20, createdAt = 19),
            PulseCard(4, level = "brief", createdAt = 18),
            PulseCard(5, createdAt = 9),
            PulseCard(6, createdAt = 16),
        )
        assertEquals(listOf(6, 2), previewCards(cards).map { it.id })
        assertEquals("A brief that brought no cards is its own summary", listOf(1), previewCards(cards.take(1)).map { it.id })
    }

    @Test fun picturesThenFilesAndOnlyTheTwoMostRecentReports() {
        fun item(id: Int, kind: ArtifactKind) = ArtifactItem(kind, ArtifactSource.Written, "item$id",
            "/item$id", null, null, true, null, "chat", "", id, id.toDouble())
        val items = (1..6).map { item(it, if (it <= 2) ArtifactKind.Image else ArtifactKind.File) }
        assertEquals(listOf(2, 1, 6, 5), previewArtifacts(items + items).map { it.messageId })
        val reports = listOf(1, 3, 2).map { HermesInboxItem("$it", "", "", it.toDouble(), "", it == 2, false) }
        assertEquals(listOf(reports[1], reports[2]), previewReports(reports, FeedsState()).map { (it as PreviewReport.Scheduled).item })
    }

    private val source = FeedSource("garden")
    private val first = FeedRow(source, Feed("first", "First", latestTitle = "Rain", latestAt = 5.0))
    private val second = FeedRow(source, Feed("second", "Second", latestTitle = "Sun", latestAt = 2.0))
    private val feeds = FeedsState("home", supported = true, sources = listOf(source), rows = listOf(second, first))

    @Test fun feedsAloneShowOneLatestReportEachWithoutMutedOrEmptyFeeds() {
        val muted = FeedRow(source, Feed("muted", "Muted", muted = true, latestTitle = "Wind", latestAt = 8.0))
        val empty = FeedRow(source, Feed("empty", "Empty"))
        val reports = previewReports(emptyList(), feeds.copy(rows = feeds.rows + muted + empty))
        assertEquals(listOf(PreviewReport.Latest(first, 5.0), PreviewReport.Latest(second, 2.0)), reports)
    }

    @Test fun scheduledAndFeedReportsShareTwoSlotsByTime() {
        val run = HermesInboxItem("a", "", "Digest", 4.0, "", false, false)
        val earlier = run.copy(sessionId = "b", deliveredAtSeconds = 3.0)
        val latest = PreviewReport.Latest(first, 5.0)
        assertEquals(listOf(latest, PreviewReport.Scheduled(run)), previewReports(listOf(earlier, run), feeds))
        val newer = run.copy(deliveredAtSeconds = 6.0)
        assertEquals(listOf(PreviewReport.Scheduled(newer), latest), previewReports(listOf(newer, earlier), feeds))
    }

    @Test fun dashboardSwitchDropsThePreviousFeedsAndTheirDot() = runTest {
        var dashboard = "home"
        val store = FeedsStore(this, { dashboard }, { null }, { true }, { listOf(source) }, { false })
        val snapshot = feeds.copy(rows = listOf(first.copy(feed = first.feed.copy(unread = 2, criticalUnread = 1))))
        assertEquals(snapshot, snapshot.forSignedInDashboard(store))
        dashboard = "other"
        val scoped = snapshot.forSignedInDashboard(store)
        assertTrue(previewReports(emptyList(), scoped).isEmpty())
        assertEquals(0, scoped.dotUnread(emptySet()))
        assertFalse(scoped.hasCriticalUnread)
    }

    @Test fun caughtUpWaitsForScheduledRunsAndEveryFeedSource() {
        val inbox = HermesInboxState(loaded = true)
        val pending = feeds.copy(rows = emptyList(), sources = listOf(source, FeedSource("other")), answered = setOf("garden"))
        val complete = pending.copy(answered = setOf("garden", "other"))
        assertFalse(inboxCaughtUp(inbox, FeedsState()))
        assertFalse(inboxCaughtUp(inbox, pending))
        assertFalse(inboxCaughtUp(HermesInboxState(), complete))
        assertFalse(inboxCaughtUp(inbox, complete.copy(failed = mapOf("other" to "offline"))))
        assertTrue(inboxCaughtUp(inbox, complete))
        assertTrue(inboxCaughtUp(inbox, FeedsState(), noFeeds = true))
        assertFalse(inboxCaughtUp(HermesInboxState(), FeedsState(), noFeeds = true))
    }

    @Test fun pagesKeepTheNewestThreeOnFailureAndClearOnAnEmptyAnswer() = runBlocking {
        MockWebServer().use { server ->
            val api = PagesApi(DashboardHttp(server.url("/").toString(), AuthMode.Token("t"), OkHttpClient())) { emptyList() }
            val connection = object : ConduitConnection by FakeConnection() {
                override fun pagesApi(profile: String) = api
            }
            val state = PlacesState()
            val rows = listOf(2, 4, 1, 3).joinToString { """{"id":"page-00000$it","title":"Page $it","updated_at":$it,"current":1}""" }
            server.enqueue(MockResponse().setBody("""{"pages":[$rows]}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"pages":[]}"""))
            repeat(2) {
                state.reload(connection, "default", listOf(PAGES), null)
                assertEquals(listOf("Page 4", "Page 3", "Page 2"), state.pages?.map { it.page.title })
            }
            state.reload(connection, "default", listOf(PAGES), null)
            assertEquals(emptyList<ListedPage>(), state.pages)
        }
    }
}
