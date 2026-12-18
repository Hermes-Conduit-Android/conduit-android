package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.conduit.android.data.AppStrings
import app.conduit.android.data.KanbanApi
import app.conduit.android.data.KanbanBoardInfo
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    @Test
    fun `create a new board posts slug, name and switch false, then reports the created slug`() {
        server.enqueue(MockResponse().setBody("""{"projects":[]}"""))
        server.enqueue(MockResponse().setBody("""{"board":{"slug":"beta","name":"Beta"}}"""))
        var saved: String? = null
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                KanbanBoardEditorSheet(
                    api = api(),
                    target = KanbanBoardEditorTarget.New,
                    onDismiss = { },
                    onSaved = { saved = it },
                )
            }
        }

        composeRule.onNodeWithText("Create").assertIsNotEnabled()
        composeRule.onAllNodes(hasSetTextAction())[0].performTextInput("Beta")
        composeRule.onNodeWithText("Slug: beta").assertExists()
        composeRule.onNodeWithText("Create").assertIsEnabled().performClick()

        composeRule.waitUntil(10_000) { saved != null }
        assertEquals("beta", saved)

        assertEquals(2, server.requestCount)
        val projects = server.takeRequest()
        assertEquals("GET", projects.method)
        assertEquals("/api/plugins/kanban/projects", projects.path)
        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/api/plugins/kanban/boards", create.path)
        val body = create.body.readUtf8()
        assertTrue(body, body.contains("\"slug\":\"beta\""))
        assertTrue(body, body.contains("\"name\":\"Beta\""))
        assertTrue(body, body.contains("\"switch\":false"))
        assertFalse(body, body.contains("default_workdir"))
        assertFalse(body, body.contains("project_id"))
    }

    @Test
    fun `saving board settings patches only the changed field and shows the saved notice`() {
        server.enqueue(
            MockResponse().setBody(
                """{"projects":[{"id":"p1","slug":"shop","name":"Shop","primary_path":"/repos/shop"}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"board":{"slug":"alpha","name":"Alpha","description":"Updated words","project_id":"p1","default_workdir":"/repos/shop"}}""",
            ),
        )
        val board = KanbanBoardInfo(
            slug = "alpha",
            name = "Alpha",
            total = null,
            isCurrent = false,
            archived = false,
            description = "",
            defaultWorkdir = "/repos/shop",
            projectId = "p1",
        )
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                KanbanBoardEditorSheet(
                    api = api(),
                    target = KanbanBoardEditorTarget.Settings(board),
                    onDismiss = { },
                    onSaved = { },
                )
            }
        }

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("Save").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithText("Slug").assertExists()
        composeRule.onAllNodes(hasSetTextAction())[1].performTextInput("Updated words")
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()

        composeRule.waitUntil(10_000) { server.requestCount >= 2 }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("Board settings saved.").fetchSemanticsNodes().isNotEmpty()
        }

        val projects = server.takeRequest()
        assertEquals("GET", projects.method)
        assertEquals("/api/plugins/kanban/projects", projects.path)
        val patch = server.takeRequest()
        assertEquals("PATCH", patch.method)
        assertEquals("/api/plugins/kanban/boards/alpha", patch.path)
        val body = patch.body.readUtf8()
        assertTrue(body, body.contains("\"description\":\"Updated words\""))
        assertFalse(body, body.contains("\"name\""))
        assertFalse(body, body.contains("default_workdir"))
        assertFalse(body, body.contains("project_id"))
    }

    @Test
    fun `edit mode keeps Save disabled until the draft changes`() {
        server.enqueue(
            MockResponse().setBody(
                """{"projects":[{"id":"p1","slug":"shop","name":"Shop","primary_path":"/repos/shop"}]}""",
            ),
        )
        val board = KanbanBoardInfo(
            slug = "scratch",
            name = "Scratch",
            total = null,
            isCurrent = false,
            archived = false,
            description = "",
            defaultWorkdir = null,
            projectId = null,
        )
        composeRule.setContent {
            MaterialTheme(typography = ConduitTypography) {
                KanbanBoardEditorSheet(
                    api = api(),
                    target = KanbanBoardEditorTarget.Settings(board),
                    onDismiss = { },
                    onSaved = { },
                )
            }
        }

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("Save").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        composeRule.onNodeWithText("No Project").assertExists()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
    }
}
