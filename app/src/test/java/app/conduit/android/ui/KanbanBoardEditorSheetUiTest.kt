package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import app.conduit.android.data.AppStrings
import app.conduit.android.data.KanbanApi
import app.conduit.android.data.KanbanBoardInfo
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Semantic Compose UI tests for the Kanban board editor on Robolectric at a fixed phone viewport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class KanbanBoardEditorSheetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        AppStrings.resolver = null
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        AppStrings.resolver = null
        runCatching { server.shutdown() }
    }

    private fun api() = KanbanApi(
        DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), OkHttpClient()),
    )

    private fun json(body: String, code: Int = 200) = MockResponse()
        .setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    /** Routes Kanban requests by method and path so tests never depend on request ordering. */
    private fun route(projects: String = """{"projects":[]}""", created: String? = null, patched: String? = null) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path?.substringBefore('?').orEmpty()
                return when {
                    request.method == "GET" && path.startsWith("/api/plugins/kanban/projects") -> json(projects)
                    request.method == "POST" && path == "/api/plugins/kanban/boards" ->
                        created?.let { json(it) } ?: json("{}", 404)
                    request.method == "PATCH" && path.startsWith("/api/plugins/kanban/boards/") ->
                        patched?.let { json(it) } ?: json("{}", 404)
                    else -> json("{}", 404)
                }
            }
        }
    }

    private fun mount(
        api: KanbanApi,
        target: KanbanBoardEditorTarget,
        onDismiss: () -> Unit = {},
        onSaved: (String?) -> Unit = {},
    ) = composeRule.setContent {
        MaterialTheme(typography = ConduitTypography) {
            KanbanBoardEditorSheet(api, target, onDismiss, onSaved)
        }
    }

    private fun waitForText(text: String) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun takeRequest() = server.takeRequest(5, TimeUnit.SECONDS) ?: error("Expected a recorded request")

    private fun assertRequest(request: RecordedRequest, method: String, path: String, body: JsonObject? = null) {
        assertEquals(method, request.method)
        assertEquals(path, request.path?.substringBefore('?'))
        if (body != null) assertEquals(body, Json.parseToJsonElement(request.body.readUtf8()))
    }

    private fun assertNextRequest(method: String, path: String, body: JsonObject? = null) =
        assertRequest(takeRequest(), method, path, body)

    private fun nameField() = composeRule.onNode(hasSetTextAction() and hasText("Name"))

    private fun descriptionField() = composeRule.onNode(hasSetTextAction() and hasText("Board description"))

    @Test
    fun `create a new board posts slug, name and switch false, then reports the created slug`() {
        route(created = """{"board":{"slug":"beta","name":"Beta"}}""")
        val api = api()
        var saved: String? = null
        mount(api, KanbanBoardEditorTarget.New, onSaved = { saved = it })

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasSetTextAction() and hasText("Name")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Create").assertIsNotEnabled()
        nameField().performTextInput("Beta")
        composeRule.onNodeWithText("Slug: beta").assertExists()
        composeRule.onNodeWithText("Create").assertIsEnabled().performClick()
        composeRule.waitUntil(10_000) { saved != null }
        assertEquals("beta", saved)

        val requests = List(2) { takeRequest() }
        assertEquals(2, server.requestCount)
        assertRequest(requests.single { it.method == "GET" }, "GET", "/api/plugins/kanban/projects")
        assertRequest(
            requests.single { it.method == "POST" }, "POST", "/api/plugins/kanban/boards",
            buildJsonObject { put("slug", "beta"); put("name", "Beta"); put("switch", false) },
        )
    }

    @Test
    fun `saving board settings patches only the changed field and shows the saved notice`() {
        route(
            projects = """{"projects":[{"id":"p1","slug":"shop","name":"Shop","primary_path":"/repos/shop"}]}""",
            patched = """{"board":{"slug":"alpha","name":"Alpha","description":"Updated words","project_id":"p1","default_workdir":"/repos/shop"}}""",
        )
        val board = KanbanBoardInfo(
            slug = "alpha", name = "Alpha", total = null, isCurrent = false, archived = false,
            description = "", defaultWorkdir = "/repos/shop", projectId = "p1",
        )
        val savedCalls = mutableListOf<String?>()
        var dismissed = false
        val api = api()
        mount(
            api, KanbanBoardEditorTarget.Settings(board),
            onDismiss = { dismissed = true }, onSaved = { savedCalls += it },
        )

        waitForText("Shop")
        composeRule.onNodeWithText("Project Default").assertExists()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        descriptionField().performTextInput("Updated words")
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()
        waitForText("Board settings saved.")

        assertEquals(listOf<String?>(null), savedCalls)
        assertFalse(dismissed)
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        assertEquals(2, server.requestCount)
        assertNextRequest("GET", "/api/plugins/kanban/projects")
        assertNextRequest(
            "PATCH", "/api/plugins/kanban/boards/alpha",
            buildJsonObject { put("description", "Updated words") },
        )
    }

    @Test
    fun `editing the draft turns Save on and restoring the baseline turns it off`() {
        route()
        val board = KanbanBoardInfo(
            slug = "gamma", name = "Gamma", total = null, isCurrent = false, archived = false,
            description = "", defaultWorkdir = null, projectId = null,
        )
        val api = api()
        mount(api, KanbanBoardEditorTarget.Settings(board))

        waitForText("Save")
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithText("No Project").assertExists()
        composeRule.waitUntil(10_000) {
            runCatching { descriptionField().assertIsEnabled(); true }.getOrDefault(false)
        }
        descriptionField().performTextInput("Hello")
        composeRule.onNodeWithText("Save").assertIsEnabled()
        composeRule.onNode(hasSetTextAction() and hasText("Hello")).performTextClearance()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        assertEquals(1, server.requestCount)
        assertNextRequest("GET", "/api/plugins/kanban/projects")
    }
}
