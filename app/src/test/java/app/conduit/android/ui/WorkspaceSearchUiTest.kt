package app.conduit.android.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.conduit.android.data.Credentials
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.net.AuthMode
import app.conduit.android.net.SocketState
import app.conduit.android.proto.ProjectSummary
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Folder screen's search, against an in-memory host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h1400dp")
class WorkspaceSearchUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temp = TemporaryFolder()

    private val host = FakeWorkspaceHost()
    private val connection = FakeConnection().apply {
        saved = Credentials("http://home", AuthMode.Token("t"))
        workspaceApiResult = host.api
    }
    private val cache by lazy { WorkspaceTextCache(temp.root) }
    private var exits = 0

    @After fun tearDown() = host.close()

    private fun show(waitFor: String) {
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                BackHandler { exits++ }
                MaterialTheme { WorkspaceScreen(connection, "default", "/w", onBack = { exits++ }, cache = cache) }
            }
        }
        waitFor(waitFor)
    }

    private fun waitFor(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForNo(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    private val field get() = compose.onNodeWithContentDescription("Search names and inside files")

    private fun search(words: String) = field.performTextReplacement(words)

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun closeViewer() {
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    /** Holds the searches for [words] until the latch opens. */
    private fun hold(words: String) = CountDownLatch(1).also { release ->
        host.onSearch = { asked, find ->
            find().also { if (asked == words) release.await(10, TimeUnit.SECONDS) }
        }
    }

    private fun waitForSearches(count: Int) = compose.waitUntil(20_000) { compose.waitForIdle(); host.searches.size == count }

    @Test
    fun `typing asks once it settles, and the root is what is searched`() {
        host.folders += "/w/src"
        host.put("/w/src/Hello.kt", "one\nsay HELLO")
        show("src")
        compose.onNodeWithText("src").performClick()
        waitFor("Hello.kt")
        listOf("h", "he", " hello ").forEach(::search)
        waitFor("Inside Files")
        assertEquals(listOf("hello"), host.searches)
        compose.onNodeWithText("Names").assertExists()
        compose.onNodeWithContentDescription("Line 2: say HELLO").assertExists()
        // The breadcrumb is back at the root, which is where + makes things.
        compose.onNodeWithText("src").assertDoesNotExist()
        compose.onNodeWithContentDescription("Clear search").performClick()
        waitFor("Files")
        assertEquals(listOf("hello"), host.searches)
    }

    @Test
    fun `a late answer doesn't replace a newer search or show in another folder or dashboard`() {
        connection.projectsResult = listOf(ProjectSummary("p", "Other", primaryPath = "/v"))
        host.folders += "/v"
        host.put("/w/slow.txt", "one")
        host.put("/w/fast.txt", "one")
        host.put("/v/slow v.txt", "one")
        show("slow.txt")
        val first = hold("slow")
        search("slow")
        waitForSearches(1)
        search("fast")
        waitFor("fast.txt")
        first.countDown()
        compose.waitForIdle()
        compose.onNodeWithText("slow.txt").assertDoesNotExist()

        val second = hold("slow")
        search("slow")
        waitForSearches(3)
        host.onSearch = { _, find -> find() }
        compose.onNodeWithText("Other").performClick()
        waitFor("Names")
        second.countDown()
        compose.waitForIdle()
        compose.onNodeWithText("slow v.txt").assertExists()
        compose.onNodeWithText("slow.txt").assertDoesNotExist()

        val third = hold("one")
        search("one")
        waitForSearches(5)
        val other = FakeWorkspaceHost()
        try {
            other.put("/w/other.txt", "one")
            compose.runOnUiThread {
                connection.saved = Credentials("http://work", AuthMode.Token("t"))
                connection.workspaceApiResult = other.api
                connection.state.value = SocketState.Connecting
            }
            waitFor("other.txt")
            third.countDown()
            compose.waitForIdle()
            compose.onNodeWithText("Inside Files").assertDoesNotExist()
            assertTrue(other.searches.isEmpty())
        } finally {
            other.close()
        }
    }

    @Test
    fun `nothing found, a search cut short, and one that failed each say so`() {
        host.put("/w/a.txt", "one")
        show("a.txt")
        search("zzz")
        waitFor("Nothing in this folder matches.")
        host.truncated = true
        search("yyy")
        waitFor("Showing the first matches.")
        compose.onNodeWithText("Nothing in this folder matches.").assertDoesNotExist()
        search("one")
        waitFor("Inside Files")
        compose.onNodeWithText("Showing the first matches.", substring = true).assertExists()
        search("x".repeat(201))
        waitFor("Couldn't search this folder")
        compose.onNodeWithText("That search is too long").assertExists()
        host.onSearch = { _, _ -> FakeWorkspaceHost.answer("""{"ok":true,"names":[],"matches":[]}""") }
        compose.onNodeWithText("Try Again").performClick()
        waitFor("No Results")
    }

    @Test
    fun `a busy host is asked again while it says it searches, until the words go`() {
        host.put("/w/a.txt", "one")
        show("a.txt")
        host.onSearch = { _, find ->
            if (host.searches.size < 3) FakeWorkspaceHost.refuse(503, "Hermes is still searching; try again shortly") else find()
        }
        search("one")
        waitForSearches(2)
        compose.onNodeWithText("Loading…").assertExists()
        compose.onNodeWithText("Couldn't search this folder").assertDoesNotExist()
        waitFor("Inside Files")
        compose.onNodeWithText("Loading…").assertDoesNotExist()

        host.onSearch = { _, _ -> FakeWorkspaceHost.refuse(503, "Hermes is still searching; try again shortly") }
        search("on")
        waitForSearches(4)
        search("")
        compose.mainClock.advanceTimeBy(10_000)
        compose.waitForIdle()
        assertEquals(4, host.searches.size)

        search("on")
        waitFor("Couldn't search this folder")
        assertEquals(4 + 6, host.searches.size)

        search("o")
        waitForSearches(11)
        compose.runOnUiThread { compose.activity.setContent {} }
        compose.mainClock.advanceTimeBy(10_000)
        compose.waitForIdle()
        assertEquals("gone with the screen", 11, host.searches.size)
    }

    @Test
    fun `a host without the plugin has no search and says what brings it`() {
        host.plugin = false
        host.put("/w/a.txt", "one")
        connection.pluginCapabilities.value = NotifierPluginCapabilities.reported(emptySet())
        show("a.txt")
        waitFor("Update the Conduit plugin")
        field.assertDoesNotExist()
    }

    @Test
    fun `Back closes the file, then goes from a folder to its search, then clears it, then leaves`() {
        host.folders += listOf("/w/src", "/w/src/deep")
        host.put("/w/src/deep/deep.txt", "one")
        show("src")
        search("deep")
        waitFor("deep.txt")
        compose.onAllNodesWithText("deep").onLast().performClick()
        waitFor("Files")
        waitForNo("Names")
        // The tree is open down to it, and the row scrolled into view.
        compose.onAllNodesWithText("deep").onLast().assertIsDisplayed()
        compose.onNodeWithText("deep.txt").performClick()
        waitFor("Done")
        closeViewer()
        compose.onNodeWithText("Done").assertDoesNotExist()
        assertEquals(1, host.searches.size)

        back()
        compose.onNodeWithText("Names").assertExists()
        assertEquals("kept, not asked again", 1, host.searches.size)
        back()
        compose.onNodeWithText("Names").assertDoesNotExist()
        assertEquals(0, exits)
        back()
        assertEquals(1, exits)
    }

    @Test
    fun `a folder that can't be read leaves the search as it was`() {
        host.folders += "/w/src"
        show("src")
        search("src")
        waitFor("Names")
        host.readsFail = true
        compose.onAllNodesWithText("src").onLast().performClick()
        waitFor("This folder couldn't load")
        compose.onNodeWithText("Names").assertExists()
    }

    @Test
    fun `a line opens the file there, and closing it keeps the search`() {
        host.put("/w/a.md", (1..400).joinToString("\n") { if (it == 300) "**needle**" else "line $it" })
        show("a.md")
        search("needle")
        waitFor("Inside Files")
        compose.onNodeWithContentDescription("Line 300: **needle**").performClick()
        waitFor("line 299")
        // Its source, not drawn Markdown.
        compose.onAllNodesWithText("**needle**").onLast().assertIsDisplayed()
        compose.onNodeWithText("line 1").assertDoesNotExist()
        closeViewer()
        compose.onNodeWithText("Inside Files").assertExists()
        assertEquals(1, host.searches.size)
    }

    @Test
    fun `a result whose file changed or went shows the host's answer, not the kept copy`() {
        host.ssh = true
        host.put("/w/needle.txt", "old needle")
        show("needle.txt")
        compose.onNodeWithText("needle.txt").performClick()
        waitFor("old needle")
        closeViewer()
        host.put("/w/needle.txt", "new needle")
        search("needle")
        waitFor("Inside Files")
        compose.onNodeWithContentDescription("Line 1: new needle").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("new needle").fetchSemanticsNodes().size == 2 }
        closeViewer()
        host.files.clear()
        compose.onNodeWithContentDescription("Line 1: new needle").performClick()
        waitFor("That file is no longer there")
        closeViewer()
        compose.onAllNodesWithText("needle.txt").onFirst().performClick()
        waitFor("That file is no longer there")
        runBlocking { assertTrue(cache.loadAny("default", "/w/needle.txt") != null) }
    }

    @Test
    fun `a result has the tree's menu, and a change searches again`() {
        host.put("/w/a.txt", "one")
        host.put("/w/b.txt", "one")
        host.put("/w/c.txt ", "one")
        show("a.txt")
        search(".txt")
        waitFor("Names")
        compose.onNodeWithContentDescription("More, c.txt ").assertDoesNotExist()
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> release.await(10, TimeUnit.SECONDS); apply() }
        compose.onNodeWithContentDescription("More, b.txt").performClick()
        compose.onNodeWithText("Duplicate").performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); host.posts.size == 1 }
        compose.onNodeWithContentDescription("More, a.txt").performClick()
        listOf("Rename", "Move", "Duplicate", "Delete").forEach { compose.onNodeWithText(it).assertIsNotEnabled() }
        release.countDown()
        waitFor("b copy.txt")
        assertEquals(2, host.searches.size)
    }

    @Test
    fun `a rotation keeps the words and the folder they are for`() {
        connection.projectsResult = listOf(ProjectSummary("p", "Other", primaryPath = "/v"))
        host.folders += "/v"
        host.put("/w/a w.txt", "one")
        host.put("/v/a v.txt", "one")
        show("a w.txt")
        compose.onNodeWithText("Other").performClick()
        waitFor("a v.txt")
        search("a v")
        waitFor("Names")
        compose.activityRule.scenario.recreate()
        show("Names")
        compose.onNodeWithText("a v.txt").assertExists()
        compose.onNodeWithText("a w.txt").assertDoesNotExist()
    }

    @Test
    fun `a folder the host lists only in part says that search finds the rest`() {
        host.put("/w/a.txt", "one")
        host.truncated = true
        show("Search finds the rest.")
        compose.onNodeWithContentDescription("More, a.txt").performClick()
        compose.onNodeWithText("Move").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Search finds the rest.", substring = true).fetchSemanticsNodes().size == 2 }
    }
}
