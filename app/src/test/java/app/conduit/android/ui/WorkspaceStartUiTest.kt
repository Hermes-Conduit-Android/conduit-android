package app.conduit.android.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.Credentials
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.ProjectSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Which folder the Folder screen opens on, whatever order its answers come in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h1400dp")
class WorkspaceStartUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temp = TemporaryFolder()

    private val host = FakeWorkspaceHost().apply {
        folders += "/p"
        put("/w/chat.txt", "one")
        put("/p/project.txt", "one")
    }
    private val connection = FakeConnection().apply {
        saved = Credentials("http://home", AuthMode.Token("t"))
        workspaceApiResult = host.api
        projectsResult = listOf(ProjectSummary("p", "Other", primaryPath = "/p"))
    }
    private var chatFolder by mutableStateOf<String?>(null)
    private val cache by lazy { WorkspaceTextCache(temp.root) }

    @After fun tearDown() = host.close()

    private fun show(folder: String?) {
        chatFolder = folder
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                MaterialTheme { WorkspaceScreen(connection, "default", chatFolder, onBack = {}, cache = cache) }
            }
        }
        compose.waitForIdle()
    }

    private fun waitFor(text: String) = compose.waitUntil(10_000) {
        compose.waitForIdle()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun waitForSelected(root: String) = compose.waitUntil(10_000) {
        compose.waitForIdle()
        compose.onAllNodes(hasText(root) and isSelected()).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun `the chat's folder doesn't wait for the projects`() {
        connection.projectsGate = CompletableDeferred()
        show("/w")
        waitFor("chat.txt")
        connection.projectsGate?.complete(Unit)
        waitFor("Other")
        compose.onNodeWithText("chat.txt").assertExists()
    }

    @Test
    fun `the chat's folder opens when it is known only while a project loads`() {
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        host.afterGet = { if (it == "list" && asked.count > 0) { asked.countDown(); release.await(10, TimeUnit.SECONDS) } }
        show(null)
        compose.waitUntil(10_000) { compose.waitForIdle(); asked.count == 0L }
        compose.runOnUiThread { chatFolder = "/w" }
        compose.waitForIdle()
        release.countDown()
        waitFor("chat.txt")
        compose.onNodeWithText("project.txt").assertDoesNotExist()
    }

    @Test
    fun `a folder the person picked stays when the chat's comes later`() {
        host.folders += "/v"
        host.put("/v/picked.txt", "one")
        connection.projectsResult += ProjectSummary("v", "Picked", primaryPath = "/v")
        show(null)
        waitFor("project.txt")
        compose.onNodeWithText("Picked").performClick()
        waitFor("picked.txt")
        compose.runOnUiThread { chatFolder = "/w" }
        waitFor("This chat's folder")
        compose.onNodeWithText("picked.txt").assertExists()
    }

    @Test
    fun `a folder picked while the projects load again stays when they answer`() {
        show("/w")
        waitFor("Other")
        compose.onNodeWithText("Other").performClick()
        waitFor("project.txt")
        connection.projectsGate = CompletableDeferred()
        compose.activityRule.scenario.recreate()
        show("/w")
        compose.onNodeWithText("This chat's folder").performClick()
        waitFor("chat.txt")
        connection.projectsGate?.complete(Unit)
        waitFor("Other")
        compose.waitForIdle()
        compose.onNodeWithText("chat.txt").assertExists()
        compose.onNodeWithText("project.txt").assertDoesNotExist()
    }

    @Test
    fun `a project in the chat's folder is listed once the chat moves to another`() {
        show("/p")
        waitFor("project.txt")
        compose.onNodeWithText("Other").assertDoesNotExist()
        compose.runOnUiThread { chatFolder = "/w" }
        waitFor("chat.txt")
        waitFor("Other")
    }

    @Test
    fun `an open folder that is no longer one of the choices gives way to the chat's`() {
        host.folders += "/v"
        host.folders += "/v/sub"
        host.put("/v/sub/inner.txt", "one")
        show("/v")
        waitFor("sub")
        compose.onNodeWithText("sub").performClick()
        waitFor("inner.txt")
        compose.runOnUiThread { chatFolder = "/w" }
        waitFor("chat.txt")
        compose.onNodeWithText("inner.txt").assertDoesNotExist()
    }

    @Test
    fun `projects that failed leave the chat's folder open, and Refresh asks for them again`() {
        connection.projectsError = IOException("down")
        show("/w")
        waitFor("chat.txt")
        compose.onNodeWithText("Other").assertDoesNotExist()
        connection.projectsError = null
        compose.onNodeWithContentDescription("Refresh").performClick()
        waitFor("Other")
        compose.onNodeWithText("chat.txt").assertExists()
    }

    @Test
    fun `projects that failed with no chat folder can be tried again`() {
        connection.projectsError = IOException("down")
        show(null)
        waitFor("No Folder Yet")
        connection.projectsError = null
        compose.onNodeWithText("Try Again").performClick()
        waitFor("project.txt")
    }

    @Test
    fun `a picked folder stays as it is when the chat's is the same with a slash at the end`() {
        host.folders += "/p/sub"
        host.put("/p/sub/inner.txt", "one")
        show("/w")
        waitFor("Other")
        compose.onNodeWithText("Other").performClick()
        waitFor("sub")
        compose.onNodeWithText("sub").performClick()
        waitFor("inner.txt")
        compose.runOnUiThread { chatFolder = "/p/" }
        waitForSelected("This chat's folder")
        compose.onNodeWithText("inner.txt").assertExists()
        compose.onNode(hasText("This chat's folder") and isSelected()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("inner.txt").assertExists()
        compose.runOnUiThread { chatFolder = "/w" }
        waitForSelected("Other")
        compose.onNodeWithText("inner.txt").assertExists()
    }

    @Test
    fun `projects that answer after a refresh don't replace the ones it got`() {
        val late = CompletableDeferred<Unit>()
        connection.projectsGate = late
        show("/w")
        waitFor("chat.txt")
        connection.projectsGate = null
        compose.onNodeWithContentDescription("Refresh").performClick()
        waitFor("Other")
        connection.projectsResult = emptyList()
        late.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Other").assertExists()
    }

    /** What a Hermes call throws when no answer comes in time. */
    private fun timeout() = runCatching { runBlocking { withTimeout(1) { awaitCancellation() } } }.exceptionOrNull()!!

    @Test
    fun `projects that never answered with no chat folder can be tried again`() {
        connection.projectsError = timeout()
        show(null)
        waitFor("Hermes didn't answer.")
        connection.projectsError = null
        compose.onNodeWithText("Try Again").performClick()
        waitFor("project.txt")
    }

    @Test
    fun `projects that never answered don't stop the chat's folder from loading`() {
        val release = CountDownLatch(1)
        host.afterGet = { if (it == "list") release.await(10, TimeUnit.SECONDS) }
        connection.projectsError = timeout()
        show("/w")
        release.countDown()
        waitFor("chat.txt")
    }

    @Test
    fun `a folder that was picked earlier doesn't keep a later one from giving way`() {
        host.folders += "/v"
        host.put("/v/picked.txt", "one")
        show("/v")
        waitFor("Other")
        compose.onNodeWithText("Other").performClick()
        waitFor("project.txt")
        compose.onNodeWithText("This chat's folder").performClick()
        waitFor("picked.txt")
        compose.runOnUiThread { chatFolder = "/p" }
        waitFor("project.txt")
        compose.runOnUiThread { chatFolder = "/w" }
        waitFor("chat.txt")
    }

    @Test
    fun `it doesn't say there is no folder before the projects answer`() {
        connection.projectsGate = CompletableDeferred()
        connection.projectsResult = emptyList()
        show(null)
        compose.onNodeWithText("No Folder Yet").assertDoesNotExist()
        connection.projectsGate?.complete(Unit)
        waitFor("No Folder Yet")
    }
}
