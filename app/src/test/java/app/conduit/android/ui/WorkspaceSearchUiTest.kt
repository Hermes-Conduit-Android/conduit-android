package app.conduit.android.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import app.conduit.android.data.Credentials
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.net.AuthMode
import app.conduit.android.net.SocketState
import app.conduit.android.proto.ProjectSummary
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    private val field get() = compose.onNodeWithText("Search names and inside files")

    /** The field comes with the folder's listing, after the title. */
    private fun search(words: String) {
        waitFor("Search names and inside files")
        field.performTextReplacement(words)
    }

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
        waitFor("This folder is too big to search all of it.")
        compose.onNodeWithText("Nothing in this folder matches.").assertDoesNotExist()
        compose.onNodeWithText("Showing the first matches.", substring = true).assertDoesNotExist()
        search("one")
        waitFor("Inside Files")
        compose.onNodeWithText("This folder is too big to search all of it.", substring = true).assertExists()
        search("x".repeat(201))
        waitFor("Couldn't search this folder")
        compose.onNodeWithText("That search is too long").assertExists()
        host.onSearch = { _, _ -> FakeWorkspaceHost.answer("""{"ok":true,"names":[],"matches":[]}""") }
        compose.onNodeWithText("Try Again").performClick()
        waitFor("No Results")
    }

    @Test
    fun `more matches than the host lists asks for something more specific`() {
        repeat(200) { host.put("/w/hit $it.txt", "one") }
        host.truncated = true
        show("Files")
        search("one")
        waitFor("Inside Files")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Showing the first matches.", substring = true))
        compose.onNodeWithText("This folder is too big to search all of it.", substring = true).assertDoesNotExist()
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a line found is in sight past long lines, below the ones above it when they fit`() {
        host.put("/w/long.txt", List(3) { "word ".repeat(2_000) }.joinToString("\n") + "\nneedle one\n" + "end\n".repeat(100))
        host.put("/w/short.txt", "a\nb\nfirst above\nc\nd\nneedle two\n" + "end\n".repeat(100))
        show("long.txt")
        search("needle")
        waitFor("Inside Files")
        compose.onNodeWithContentDescription("Line 4: needle one").performClick()
        // The result behind the viewer has the same words.
        fun inViewer(text: String) = compose.onAllNodes(hasText(text) and hasAnyAncestor(isDialog()))
        compose.waitUntil(10_000) { (1..4).any { inViewer("$it").fetchSemanticsNodes().isNotEmpty() } }
        compose.waitForIdle()
        inViewer("needle one").onFirst().assertIsDisplayed()
        closeViewer()
        compose.onNodeWithContentDescription("Line 6: needle two").performClick()
        waitFor("first above")
        compose.waitForIdle()
        compose.onNodeWithText("first above").assertIsDisplayed()
        inViewer("needle two").onFirst().assertIsDisplayed()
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
        // The tree would take a copy without a date for current: the one with a date stays.
        assertEquals("old needle", cache.loadAny("default", "/w/needle.txt")?.text)
        host.files.clear()
        compose.onNodeWithContentDescription("Line 1: new needle").performClick()
        waitFor("That file is no longer there")
        closeViewer()
        compose.onAllNodesWithText("needle.txt").onFirst().performClick()
        waitFor("That file is no longer there")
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

    @Test
    fun `the field keeps its name next to what is typed`() {
        host.put("/w/a.txt", "one")
        show("a.txt")
        search("one")
        val node = field.fetchSemanticsNode().config
        assertEquals("one", node[SemanticsProperties.EditableText].text)
        assertEquals(listOf("Search names and inside files"), node[SemanticsProperties.Text].map { it.text })
        assertTrue("it would be read in place of the words", SemanticsProperties.ContentDescription !in node)
    }

    /** A tree and a Recently Changed longer than the screen, with "hit 20" in the middle of the tree. */
    private fun showLong(words: String) {
        host.folders += (10..40).map { "/w/hit $it" } + (10..40).flatMap { listOf("/w/a$it", "/w/z$it") }
        (10..21).forEach { host.put("/w/a10/r$it.txt", "one") }
        host.recent += (10..21).map { "/w/a10/r$it.txt" }
        show("Recently Changed")
        compose.onNodeWithText("Recently Changed").performClick()
        waitFor("r10.txt")
        search(words)
        waitFor("Names")
    }

    @Test
    @Config(qualifiers = "w400dp-h500dp")
    fun `the search and Recently Changed are in sight when they load after a long folder's first row`() {
        host.folders += (10..40).map { "/w/hit $it" }
        host.put("/w/hit 10/r.txt", "one")
        host.recent += "/w/hit 10/r.txt"
        val gates = mapOf("list" to CountDownLatch(1), "recent" to CountDownLatch(1))
        host.afterGet = { gates[it]?.await(10, TimeUnit.SECONDS) }
        show("Files")
        compose.waitForIdle()
        gates.getValue("list").countDown()
        waitFor("hit 10")
        compose.waitForIdle()
        field.assertIsDisplayed()
        gates.getValue("recent").countDown()
        waitFor("Recently Changed")
        compose.waitForIdle()
        field.assertIsDisplayed()
        compose.onNodeWithText("Recently Changed").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w400dp-h500dp")
    fun `a folder found scrolls into view past a long Recently Changed`() {
        showLong("hit 20")
        compose.onAllNodesWithText("hit 20").onLast().performClick()
        waitForNo("Names")
        compose.waitForIdle()
        // The first is the breadcrumb.
        compose.onAllNodesWithText("hit 20")[1].assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w400dp-h500dp")
    fun `Back from a folder found returns to the same place in the results`() {
        showLong("hit")
        compose.onNodeWithText("hit 20").performScrollTo()
        val before = compose.onNodeWithText("hit 20").getBoundsInRoot()
        compose.onNodeWithText("hit 20").performClick()
        // "Names" is out of sight here: the folder is open once the breadcrumb ends in it too.
        compose.waitUntil(10_000) { compose.onAllNodesWithText("hit 20").fetchSemanticsNodes().size == 2 }
        back()
        compose.onNodeWithText("hit 20").assertIsDisplayed()
        assertEquals(before, compose.onNodeWithText("hit 20").getBoundsInRoot())
    }

    @Test
    fun `a folder the tree can't list keeps the search and says so`() {
        host.folders += "/w/far"
        host.unlisted += "/w/far"
        host.put("/w/a.txt", "one")
        show("a.txt")
        search("far")
        waitFor("Names")
        compose.onAllNodesWithText("far").onLast().performClick()
        waitFor("This folder couldn't load")
        compose.onNodeWithText("Search finds the rest.", substring = true).assertExists()
        compose.onNodeWithText("Names").assertExists()
    }

    @Test
    fun `a second tap on a folder found opens it without a warning`() {
        host.folders += listOf("/w/src", "/w/src/deep")
        show("src")
        search("deep")
        waitFor("Names")
        // Each listing waits for a later one to be asked for, so that two taps' reads would overtake each other.
        val lists = AtomicInteger()
        val waits = mapOf(1 to 2, 2 to 5, 5 to 7, 7 to 9)
        host.afterGet = { action ->
            if (action == "list") {
                val later = waits[lists.incrementAndGet()] ?: 0
                val end = System.nanoTime() + 2_000_000_000
                while (lists.get() < later && System.nanoTime() < end) Thread.sleep(5)
            }
        }
        repeat(2) { compose.onAllNodesWithText("deep").onLast().performClick() }
        waitForNo("Names")
        compose.onNodeWithText("This folder couldn't load").assertDoesNotExist()
    }

    @Test
    fun `another project ends the opening of a folder found`() {
        connection.projectsResult = listOf(ProjectSummary("p", "Other", primaryPath = "/v"))
        host.folders += listOf("/v", "/w/src", "/w/src/deep")
        host.put("/v/v.txt", "one")
        show("src")
        waitFor("Other")
        search("deep")
        waitFor("Names")
        val lists = AtomicInteger()
        val release = CountDownLatch(1)
        host.afterGet = { action ->
            if (action == "list" && lists.incrementAndGet() == 1) release.await(10, TimeUnit.SECONDS)
        }
        compose.onAllNodesWithText("deep").onLast().performClick()
        compose.waitUntil(10_000) { lists.get() == 1 }
        compose.onNodeWithText("Other").performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); lists.get() == 2 }
        release.countDown()
        // Time for a read that shouldn't come: the found folder's, asked of the other project.
        repeat(10) { Thread.sleep(50); compose.waitForIdle() }
        assertEquals(2, lists.get())
    }

    @Test
    fun `the same words typed again don't open the folder tapped before`() {
        host.folders += listOf("/w/src", "/w/src/deep")
        show("src")
        search("deep")
        waitFor("Names")
        val lists = AtomicInteger()
        val release = CountDownLatch(1)
        host.afterGet = { action ->
            if (action == "list" && lists.incrementAndGet() == 1) release.await(10, TimeUnit.SECONDS)
        }
        compose.onAllNodesWithText("deep").onLast().performClick()
        compose.waitUntil(10_000) { lists.get() == 1 }
        back()
        search("deep")
        waitFor("Names")
        release.countDown()
        // Time for the folder to open, which it shouldn't.
        repeat(10) { Thread.sleep(50); compose.waitForIdle() }
        compose.onNodeWithText("Names").assertExists()
    }

    @Test
    fun `a folder made since the tree was read opens in it`() {
        host.put("/w/a.txt", "one")
        show("a.txt")
        host.folders += "/w/new"
        search("new")
        waitFor("Names")
        compose.onAllNodesWithText("new").onLast().performClick()
        waitForNo("Names")
        // The first is the breadcrumb.
        compose.onAllNodesWithText("new")[1].assertIsDisplayed()
        compose.onNodeWithText("a.txt").assertExists()
        back()
        compose.onNodeWithText("Names").assertExists()
        assertEquals("Back shows what was found", 1, host.searches.size)
    }

    private fun editsWithoutAnotherSearch() {
        host.put("/w/a.txt", "needle")
        show("a.txt")
        search("needle")
        waitFor("Inside Files")
        val reads = host.gets.count { it == "recent" }
        compose.onNodeWithContentDescription("Line 1: needle").performClick()
        waitForDescription("Edit")
        compose.onNodeWithContentDescription("Edit").performClick()
        waitFor("Save")
        compose.onNodeWithText("Cancel").performClick()
        waitFor("Done")
        closeViewer()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals(1, host.searches.size)
        assertEquals(reads, host.gets.count { it == "recent" })
    }

    @Test
    fun `Edit on a result doesn't search again`() = editsWithoutAnotherSearch()

    @Test
    fun `Edit on an SSH result, which has no date, doesn't search again`() {
        host.ssh = true
        editsWithoutAnotherSearch()
    }

    @Test
    fun `a save from a line comes back to it`() {
        host.put("/w/a.md", (1..400).joinToString("\n") { if (it == 300) "**needle**" else "line $it" })
        show("a.md")
        search("needle")
        waitFor("Inside Files")
        compose.onNodeWithContentDescription("Line 300: **needle**").performClick()
        waitForDescription("Edit")
        compose.onNodeWithContentDescription("Edit").performClick()
        waitFor("Save")
        compose.onNode(hasSetTextAction() and hasContentDescription("a.md")).performTextInput("new ")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("Cancel").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(listOf("save"), host.actions())
        waitFor("line 299")
        // In the viewer, and in the result behind it.
        compose.onAllNodesWithText("300").assertCountEquals(2)
    }

    @Test
    fun `a line is counted as the host's search counts it`() {
        host.put("/w/a.txt", "one\u000Ctwo\u2028three\nneedle")
        show("a.txt")
        search("needle")
        waitFor("Inside Files")
        compose.onNodeWithContentDescription("Line 4: needle").performClick()
        waitFor("three")
        compose.onAllNodesWithText("4").onLast().assertIsDisplayed()
        closeViewer()
        host.ssh = true
        compose.onNodeWithContentDescription("Refresh").performClick()
        waitForSearches(2)
        waitForDescription("Line 2: needle")
        compose.onNodeWithContentDescription("Line 2: needle").performClick()
        waitFor("three")
        compose.onNodeWithText("4").assertDoesNotExist()
        waitForDescription("Edit")
        compose.onNodeWithContentDescription("Edit").performClick()
        waitFor("Save")
        compose.onNode(hasSetTextAction() and hasContentDescription("a.txt")).performTextInput("new ")
        compose.onNodeWithText("Save").performClick()
        waitFor("new one")
        compose.onNodeWithText("4").assertDoesNotExist()
    }

    private fun waitForDescription(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(text).fetchSemanticsNodes().isNotEmpty() }
}
