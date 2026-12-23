package app.conduit.android.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.PagesApi
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class PagesUiTest {
    @get:Rule val composeRule = createComposeRule()

    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private val answers = mutableMapOf<String, MockResponse>()
    private lateinit var api: PagesApi

    private val meta = """{"id":"habit-1a2b3c","title":"Habit tracker","description":"Daily","updated_at":1,"current":2}"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val call = "${request.method} ${request.path!!.removePrefix(PagesApi.PATH)}"
                requests += call
                return answers[call] ?: MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        server.start()
        api = PagesApi(DashboardHttp(server.url("/").toString(), AuthMode.Token("t"), OkHttpClient())) { emptyList() }
    }

    @After fun tearDown() = server.shutdown()

    private fun waitFor(text: String) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun `a page is deleted only after a yes`() {
        answers["GET "] = MockResponse().setBody("""{"pages":[$meta]}""")
        answers["DELETE /habit-1a2b3c"] = MockResponse().setBody("{}")
        composeRule.setContent { PagesScreen(api, onBack = {}) }
        waitFor("Habit tracker")
        composeRule.onNodeWithContentDescription("Delete").performClick()
        waitFor("Hermes removes the page")
        assertTrue(requests.none { it.startsWith("DELETE") })
        composeRule.onNodeWithText("Delete").performClick()
        waitFor("No Live Pages Yet")
        assertTrue("DELETE /habit-1a2b3c" in requests)
    }

    @Test fun `an older version opens from the page's versions`() {
        answers["GET "] = MockResponse().setBody("""{"pages":[${meta.dropLast(1)},"version_count":2}]}""")
        answers["GET /habit-1a2b3c"] = MockResponse()
            .setBody("""{"page":${meta.dropLast(1)},"versions":[{"n":1,"created_at":1},{"n":2,"created_at":2}]}}""")
        answers["GET /habit-1a2b3c/html?v=1"] = MockResponse().setBody("<h1>Old</h1>")
        composeRule.setContent { PagesScreen(api, onBack = {}) }
        waitFor("Habit tracker")
        composeRule.onNodeWithContentDescription("Version").performClick()
        waitFor("Version 1")
        composeRule.onNodeWithText("Version 1", substring = true).performClick()
        waitFor("Version 1, read-only")
        assertTrue("GET /habit-1a2b3c/html?v=1" in requests)
    }

    @Test fun `a host without the route says to update the plugin`() {
        composeRule.setContent { PagesScreen(api, onBack = {}) }
        waitFor("need a newer Conduit plugin")
    }

    @Test fun `a reply draws its page, and a deleted one can be tried again`() {
        composeRule.setContent {
            CompositionLocalProvider(LocalPages provides api) { MarkdownContent("Here:\n\n::page{id=\"habit-1a2b3c\"}") }
        }
        waitFor("no longer on the host")
        answers["GET /habit-1a2b3c"] = MockResponse().setBody("""{"page":$meta}""")
        answers["GET /habit-1a2b3c/html?v=2"] = MockResponse().setBody("<h1>Hi</h1>")
        composeRule.onNodeWithText("no longer on the host", substring = true).performClick()
        waitFor("Habit tracker")
        composeRule.onNodeWithText("Open").assertExists()
    }
}
