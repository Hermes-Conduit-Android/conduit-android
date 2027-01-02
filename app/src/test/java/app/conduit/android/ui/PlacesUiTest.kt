package app.conduit.android.ui

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.conduit.android.data.*
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.ui.theme.V2Tab
import coil3.ImageLoader
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h900dp", fontScale = 2f)
class PlacesUiTest {
    @get:Rule val compose = createComposeRule()

    @Before fun clean() {
        // FileProvider remembers its folders for the process, but each Robolectric test has its own cache folder.
        val roots = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (roots.get(null) as MutableMap<*, *>).clear()
    }

    @Test fun headingsAndPreviewsOpenTheirOwnTargets() {
        val state = PlacesState()
        val report = HermesInboxItem("id", "job", "Summary", 1.0, "A report", true, false)
        var opened: HermesInboxItem? = null
        state.cards = listOf(PulseCard(7, title = "Reminder"))
        val file = ArtifactItem(ArtifactKind.File, ArtifactSource.Written, "Notes.txt", "/notes.txt",
            null, null, true, null, "", "", 4, 1.0)
        state.artifacts = listOf(file)
        val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).build()
        compose.setContent {
            ConduitTheme {
                PlacesContent(state, V2Tab.optional, HermesInboxState(items = listOf(report)), 1, loader, { opened = it },
                    FeedsState(), emptySet(), {}) {}
            }
        }
        for (tab in V2Tab.optional) {
            compose.onNodeWithText(tab.title).performScrollTo().performClick()
            assertEquals(PlaceOpening(tab), state.opening)
        }
        compose.onNodeWithText("Reminder").performScrollTo().performClick()
        assertEquals(PlaceOpening(V2Tab.PULSE, cardId = 7), state.opening)
        compose.onNodeWithContentDescription("Notes.txt").performScrollTo().performClick()
        assertEquals(PlaceOpening(V2Tab.ARTIFACTS, artifact = file), state.opening)
        compose.onNodeWithContentDescription("Unread").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Summary").performClick()
        assertEquals(report, opened)
        loader.shutdown()
    }

    @Test fun feedDotFollowsCriticalOnlyAndTapOpensThatProfilesFeed() {
        val state = PlacesState()
        val row = FeedRow(FeedSource("garden bot"), Feed("f_123456789abc", "Weather", latestTitle = "Rain tonight",
            latestAt = 2.0, unread = 3))
        val feeds = mutableStateOf(FeedsState("home", supported = true, rows = listOf(row)))
        val criticalOnly = mutableStateOf(emptySet<String>())
        var route: String? = null
        val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).build()
        compose.setContent {
            ConduitTheme {
                PlacesContent(
                    state, listOf(V2Tab.INBOX), HermesInboxState(), feeds.value.dotUnread(criticalOnly.value),
                    loader, {}, feeds.value, criticalOnly.value, { route = it },
                ) {}
            }
        }
        compose.onNodeWithText("Weather").assertIsDisplayed()
        compose.onNodeWithContentDescription("Unread").assertIsDisplayed()
        criticalOnly.value = setOf(feeds.value.dotKey(row))
        compose.onNodeWithContentDescription("Unread").assertDoesNotExist()
        compose.onNodeWithText("Rain tonight").assertIsDisplayed()
        feeds.value = feeds.value.copy(rows = listOf(row.copy(feed = row.feed.copy(criticalUnread = 1))))
        compose.onNodeWithContentDescription("critical report unread").assertIsDisplayed()
        // Kept off the Inbox dot, a feed gets none here either.
        val critical = feeds.value
        feeds.value = critical.copy(rows = critical.rows.map { it.copy(feed = it.feed.copy(inboxDot = FeedDot.NEVER)) })
        compose.onNodeWithContentDescription("critical report unread").assertDoesNotExist()
        compose.onNodeWithContentDescription("Unread").assertDoesNotExist()
        feeds.value = critical
        compose.onNodeWithText("Rain tonight").performClick()
        assertEquals("inbox/reports?dashboard=home&profile=garden%20bot&feed=f_123456789abc", route)
        assertEquals(null, state.opening)
        loader.shutdown()
    }

    @Test fun oneLivePageFillsTheRowAndSeveralKeepTheirScrollingWidth() {
        val api = PagesApi(DashboardHttp("https://example.invalid", AuthMode.Token("t"), OkHttpClient())) { emptyList() }
        val store = PageStore(api)
        val description = "Open\nPlant\nWater\nClose"
        val first = ListedPage(store, ConduitPage("first", "Planner", description, 1, 1))
        val second = ListedPage(store, ConduitPage("second", "Journal", null, 1, 1))
        val state = PlacesState().apply { pages = listOf(first) }
        val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).build()
        compose.setContent {
            ConduitTheme {
                PlacesContent(state, listOf(V2Tab.PAGES), HermesInboxState(), 0, loader, {}, FeedsState(), emptySet(), {}) {}
            }
        }
        fun descriptionLines(): Int {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(description, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().lineCount
        }
        compose.onNodeWithText("Live Pages").assertHeightIsAtLeast(54.dp).assertWidthIsEqualTo(288.dp)
        assertEquals(4, descriptionLines())
        compose.onNodeWithText("Planner").assertWidthIsEqualTo(288.dp).performClick()
        assertEquals(PlaceOpening(V2Tab.PAGES, page = first), state.opening)
        compose.runOnIdle { state.pages = listOf(first, second) }
        assertEquals(2, descriptionLines())
        compose.onNodeWithText("Planner").assertWidthIsEqualTo(170.dp)
        compose.onNodeWithText("Journal").performScrollTo().assertIsDisplayed()
        loader.shutdown()
    }

    @Test fun livePagesAsATabHasNoBackButton() {
        compose.setContent { ConduitTheme { PagesScreen(stores = { emptyList() }, onBack = null) } }
        compose.onNodeWithText("Live Pages").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
    }

    @Test fun livePagesHeadingPushesTheListAndBackReturnsToPlaces() {
        MockWebServer().use { server ->
            val api = PagesApi(DashboardHttp(server.url("/").toString(), AuthMode.Token("t"), OkHttpClient())) { emptyList() }
            val stores = suspend { listOf(PageStore(api)) }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                    when (request.requestUrl?.pathSegments?.last()) {
                        "demo-123456" -> """{"page":{"id":"demo-123456","title":"Planner","current":1}}"""
                        "html" -> "<h1>Planner</h1>"
                        else -> """{"pages":[]}"""
                    },
                )
            }
            val state = PlacesState()
            val row = ListedPage(PageStore(api), ConduitPage("demo-123456", "Planner", null, 1, 1))
            state.pages = listOf(row)
            val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).build()
            compose.setContent {
                ConduitTheme {
                    if (state.opening?.tab == V2Tab.PAGES) {
                        PagesScreen(stores, state::close, state.opening?.page)
                    } else {
                        PlacesContent(state, listOf(V2Tab.PAGES), HermesInboxState(), 0, loader, {}, FeedsState(), emptySet(), {}) {}
                    }
                }
            }
            compose.onNodeWithText("Live Pages").performClick()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Places").assertIsDisplayed()
            compose.onNodeWithText("Planner").performClick()
            assertEquals(PlaceOpening(V2Tab.PAGES, page = row), state.opening)
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Done").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Places").assertIsDisplayed()
            loader.shutdown()
        }
    }

    @Test fun closingAnArtifactOpenedFromPlacesReturnsToPlaces() {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.queryParameter("path") ?: return MockResponse().setBody("""{"ok":true,"items":[]}""")
                    if (path == "/gone.zip") return MockResponse().setResponseCode(404)
                    return MockResponse().setBody("""{"dataUrl":"data:text/plain;base64,SGVsbG8="}""")
                }
            }
            val api = ArtifactsApi(DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("t"), OkHttpClient()))
            val connection = object : ConduitConnection by FakeConnection() { override fun artifactsApi() = api }
            fun item(kind: ArtifactKind, name: String, url: String? = null) = ArtifactItem(kind, ArtifactSource.Written, name,
                "/$name".takeIf { url == null }, url, null, true, null, "", "", 4, 1.0)
            val state = PlacesState()
            val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).build()
            compose.setContent {
                ConduitTheme {
                    if (state.opening?.tab == V2Tab.ARTIFACTS) {
                        ArtifactsScreen(connection, "default", emptyList(), null, state::close, {}, chatScoped = false,
                            initialArtifact = state.opening?.artifact)
                    } else {
                        PlacesContent(state, listOf(V2Tab.ARTIFACTS), HermesInboxState(), 0, loader, {}, FeedsState(), emptySet(), {}) {}
                    }
                }
            }
            fun open(item: ArtifactItem) {
                compose.runOnIdle { state.artifacts = listOf(item) }
                compose.onNodeWithContentDescription(item.name).performScrollTo().performClick()
            }
            fun closeWith(button: String) {
                compose.waitUntil(10_000) { compose.onAllNodesWithText(button).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(V2Tab.ARTIFACTS, state.opening?.tab)
                compose.onNodeWithText(button).performClick()
                compose.onNodeWithText("Places").assertIsDisplayed()
            }
            for (item in listOf(item(ArtifactKind.Image, "a.png"), item(ArtifactKind.Page, "b.html"), item(ArtifactKind.File, "c.txt"))) {
                open(item)
                closeWith("Done")
            }
            open(item(ArtifactKind.File, "gone.zip"))
            closeWith("OK")
            // Another app shows these, over Places.
            val app = shadowOf(RuntimeEnvironment.getApplication())
            for (item in listOf(item(ArtifactKind.File, "d.zip"), item(ArtifactKind.Link, "Site", "https://example.invalid"))) {
                open(item)
                compose.waitUntil(10_000) { state.opening == null }
                assertNotNull(item.name, app.nextStartedActivity)
                compose.onNodeWithText("Places").assertIsDisplayed()
            }
            // Its heading opens the list.
            compose.onNodeWithText("Artifacts").performClick()
            compose.onNodeWithText("Places").assertDoesNotExist()
            loader.shutdown()
        }
    }
}
