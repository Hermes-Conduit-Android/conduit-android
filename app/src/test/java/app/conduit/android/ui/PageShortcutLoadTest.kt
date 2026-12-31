package app.conduit.android.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.Credentials
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.PagesApi
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.launch.PageLink
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.SocketState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opening a Live Page from its home-screen shortcut: what it opens, and what it says when it can't. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PageShortcutLoadTest {
    private val server = MockWebServer()
    private lateinit var api: PagesApi
    private val dashboard = "5e3e8b6c-2a1f-4a36-9c0a-8a52f1b1d5c2"
    private val link = PageLink.create("habit-1a2b3c", dashboard, "ada")!!
    private val meta = """{"id":"habit-1a2b3c","title":"Habit tracker","updated_at":1,"current":2}"""

    @Before fun setUp() {
        server.start()
        api = PagesApi(DashboardHttp(server.url("/").toString(), AuthMode.Token("t"), OkHttpClient()), "ada") {
            listOf("profile" to "ada")
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun saved(id: String = dashboard, signedIn: Boolean = true) = SavedDashboardEntry(
        id = id, baseUrl = "https://hermes.example", profile = "ada", signedIn = signedIn, modeType = "token", token = "t",
    )

    private fun connection(
        pages: PagesApi? = api,
        capabilities: NotifierPluginCapabilities = NotifierPluginCapabilities(
            state = NotifierPluginCapabilities.State.Reported("0.300.0", setOf("pages", "dashboard-profiles")),
        ),
        refresh: (FakeConnection) -> Unit = {},
    ): ConduitConnection {
        val base = FakeConnection()
        base.state.value = SocketState.Open
        base.pluginCapabilities.value = capabilities
        return object : ConduitConnection by base {
            override fun pagesApi(profile: String): PagesApi? = pages
            override suspend fun refreshPluginCapabilities(): NotifierPluginCapabilities {
                refresh(base)
                return base.pluginCapabilities.value
            }
        }
    }

    private fun load(
        dashboardEntry: SavedDashboardEntry? = saved(),
        active: () -> String? = { dashboard },
        hasCall: Boolean = false,
        onSwitch: suspend (Credentials) -> Unit = {},
        conn: ConduitConnection = connection(),
        foreground: () -> Unit = {},
        onActive: () -> Unit = {},
    ): PageShortcutLoad = runBlocking {
        loadPageShortcut(link, dashboardEntry, active, hasCall, onSwitch, conn, foreground, onActive)
    }

    private fun failure(result: PageShortcutLoad): PageShortcutLoad.Failed = result as PageShortcutLoad.Failed

    @Test fun `a page opens at its newest version for its own profile`() {
        server.enqueue(MockResponse().setBody("""{"page":$meta,"versions":[{"n":2,"created_at":2,"size":10}]}"""))
        server.enqueue(MockResponse().setBody("<h1>Hello</h1>"))
        val result = load()
        assertTrue(result.toString(), result is PageShortcutLoad.Ready)
        val ready = result as PageShortcutLoad.Ready
        assertEquals("Habit tracker", ready.page.title)
        assertEquals("<h1>Hello</h1>", ready.page.html)
        // The page's profile rides on the request, so two profiles with the same page id open their own.
        assertEquals("ada", server.takeRequest().requestUrl!!.queryParameter("profile"))
        assertEquals("ada", server.takeRequest().requestUrl!!.queryParameter("profile"))
    }

    @Test fun `a dashboard removed from Conduit says so and opens nothing`() {
        var switched = false
        val result = load(dashboardEntry = null, onSwitch = { switched = true })
        val failed = failure(result)
        assertEquals("This page's dashboard is no longer in Conduit. Add it again to open this page.", failed.message)
        assertFalse(failed.canRetry)
        assertFalse(switched)
        assertEquals(0, server.requestCount)
    }

    @Test fun `a dashboard signed out says so and opens nothing`() {
        val result = load(dashboardEntry = saved(signedIn = false))
        val failed = failure(result)
        assertEquals("This page's dashboard is signed out. Sign in to it to open this page.", failed.message)
        assertFalse(failed.canRetry)
        assertEquals(0, server.requestCount)
    }

    @Test fun `another dashboard waits for a call to end first`() {
        var switched = false
        val result = load(active = { "other-dashboard" }, hasCall = true, onSwitch = { switched = true })
        val failed = failure(result)
        assertEquals("Finish the call before opening this page.", failed.message)
        assertFalse(failed.canRetry)
        assertFalse(switched)
    }

    @Test fun `another dashboard is switched to before the page is read`() {
        var active = "other-dashboard"
        val switched = mutableListOf<Credentials>()
        var foregrounds = 0
        server.enqueue(MockResponse().setBody("""{"page":$meta}"""))
        server.enqueue(MockResponse().setBody("<h1>There</h1>"))
        val result = load(
            active = { active },
            onSwitch = { credentials -> switched += credentials; active = dashboard },
            foreground = { foregrounds++ },
        )
        assertTrue(result.toString(), result is PageShortcutLoad.Ready)
        assertEquals(listOf("https://hermes.example"), switched.map { it.baseUrl })
        assertEquals(1, foregrounds)
    }

    @Test fun `a dashboard that doesn't come up can be tried again`() {
        server.enqueue(MockResponse().setBody("""{"page":$meta}"""))
        // The switch didn't make this page's dashboard the active one, so the wait gives up.
        val result = load(active = { "other-dashboard" }, onSwitch = {})
        val failed = failure(result)
        assertEquals("Couldn't reach this page's dashboard. Check this device's network connection, then try again.", failed.message)
        assertTrue(failed.canRetry)
        assertEquals(0, server.requestCount)
    }

    @Test fun `a page gone from the host says so and offers no retry`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"No page"}"""))
        val failed = failure(load())
        assertEquals("Page no longer on the host", failed.message)
        assertFalse(failed.canRetry)
    }

    @Test fun `a server problem keeps the page retryable`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"boom"}"""))
        val failed = failure(load())
        assertEquals("Hermes ran into a problem: boom. Check the Hermes logs, then try again.", failed.message)
        assertTrue(failed.canRetry)
    }

    @Test fun `a page is not read before the plugin says how it takes a profile`() {
        val result = load(conn = connection(capabilities = NotifierPluginCapabilities()))
        val failed = failure(result)
        assertEquals("Couldn't open this page. Check this device's network connection, then try again.", failed.message)
        assertTrue(failed.canRetry)
        assertEquals(0, server.requestCount)
    }

    @Test fun `a page is read once the plugin answers its capabilities`() {
        server.enqueue(MockResponse().setBody("""{"page":$meta}"""))
        server.enqueue(MockResponse().setBody("<h1>There</h1>"))
        val result = load(
            conn = connection(capabilities = NotifierPluginCapabilities()) { base ->
                base.pluginCapabilities.value = NotifierPluginCapabilities(
                    state = NotifierPluginCapabilities.State.Reported("0.300.0", setOf("pages", "dashboard-profiles")),
                )
            },
        )
        assertTrue(result.toString(), result is PageShortcutLoad.Ready)
    }

    @Test fun `a switch during the capability wait does not read another dashboard's page`() {
        var active = dashboard
        val result = load(
            active = { active },
            conn = connection(capabilities = NotifierPluginCapabilities()) { base ->
                active = "other-dashboard"
                base.pluginCapabilities.value = NotifierPluginCapabilities(
                    state = NotifierPluginCapabilities.State.Reported("0.300.0", setOf("pages", "dashboard-profiles")),
                )
            },
        )
        val failed = failure(result)
        assertEquals("Couldn't reach this page's dashboard. Check this device's network connection, then try again.", failed.message)
        assertTrue(failed.canRetry)
        assertEquals(0, server.requestCount)
    }

    @Test fun `the page's dashboard is active before it waits on it`() {
        var active = "other-dashboard"
        val events = mutableListOf<String>()
        server.enqueue(MockResponse().setBody("""{"page":$meta}"""))
        server.enqueue(MockResponse().setBody("<h1>There</h1>"))
        val result = load(
            active = { active },
            onSwitch = { active = dashboard },
            onActive = { events += "active=$active" },
        )
        assertTrue(result.toString(), result is PageShortcutLoad.Ready)
        assertEquals(listOf("active=$dashboard"), events)
    }

    @Test fun `a dashboard switch while the page is being read closes instead of showing it`() {
        var active = dashboard
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/html") -> {
                        active = "other-dashboard"
                        MockResponse().setBody("<h1>There</h1>")
                    }
                    else -> MockResponse().setBody("""{"page":$meta}""")
                }
            }
        }
        val result = load(active = { active })
        assertEquals(PageShortcutLoad.Stale, result)
    }

    @Test fun `a locked dashboard is unlocked first, unless a call is on`() {
        val locked = Credentials("https://hermes.example", AuthMode.Token("t"), "ada", requireBiometric = true)
        assertTrue(pageShortcutWaitsForUnlock("b", "a", locked, hasCall = false, needsUnlock = { true }))
        // A call keeps its screen: the loader answers "Finish the call" without switching.
        assertFalse(pageShortcutWaitsForUnlock("b", "a", locked, hasCall = true, needsUnlock = { true }))
        assertFalse(pageShortcutWaitsForUnlock("a", "a", locked, hasCall = false, needsUnlock = { true }))
        assertFalse(pageShortcutWaitsForUnlock("b", "a", locked, hasCall = false, needsUnlock = { false }))
        assertFalse(pageShortcutWaitsForUnlock("b", "a", null, hasCall = false, needsUnlock = { true }))
    }

    @Test fun `a shortcut closes once its dashboard is no longer the one on screen`() {
        assertFalse(shortcutLeftItsDashboard(readOn = null, active = "other", dashboardSignedIn = true))
        assertFalse(shortcutLeftItsDashboard(readOn = dashboard, active = dashboard, dashboardSignedIn = true))
        assertTrue(shortcutLeftItsDashboard(readOn = dashboard, active = "other", dashboardSignedIn = true))
        assertTrue(shortcutLeftItsDashboard(readOn = dashboard, active = dashboard, dashboardSignedIn = false))
        assertTrue(shortcutLeftItsDashboard(readOn = dashboard, active = null, dashboardSignedIn = true))
    }

    @Test fun `no signed-in pages says to sign in again`() {
        val failed = failure(load(conn = connection(pages = null)))
        assertEquals("Sign in to this page's dashboard again, then try again.", failed.message)
        assertTrue(failed.canRetry)
    }
}
