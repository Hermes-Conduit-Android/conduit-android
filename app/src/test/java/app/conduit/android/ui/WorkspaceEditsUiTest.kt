package app.conduit.android.ui

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import app.conduit.android.data.Credentials
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.net.AuthMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The Folder screen's changes as a person makes them, against an in-memory host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h1400dp")
class WorkspaceEditsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temp = TemporaryFolder()

    private val host = FakeWorkspaceHost()
    private val connection = FakeConnection().apply {
        saved = Credentials("http://home", AuthMode.Token("t"))
        workspaceApiResult = host.api
    }

    @After fun tearDown() = host.close()

    private val cache by lazy { WorkspaceTextCache(temp.root) }

    private fun show(waitFor: String = "a.txt", root: String = "/w") {
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    MaterialTheme { WorkspaceScreen(connection, "default", root, onBack = {}, cache = cache) }
                }
            }
        }
        waitForText(waitFor)
    }

    /** The system's picker: [finishPicking] answers it. */
    private val picker = object : ActivityResultRegistryOwner {
        var code = 0
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                assertTrue(contract is ActivityResultContracts.OpenMultipleDocuments)
                code = requestCode
            }
        }
    }

    private fun pickFiles() {
        compose.onNodeWithContentDescription("Add to Folder").performClick()
        compose.onNodeWithText("Upload Files").performClick()
        compose.waitForIdle()
    }

    private fun finishPicking(vararg names: String) = compose.runOnUiThread {
        Robolectric.setupContentProvider(Documents::class.java, "documents")
        picker.activityResultRegistry.dispatchResult(picker.code, names.map { Uri.parse("content://documents/$it") })
    }

    /** Files that hold their own name, under a size that is wrong. */
    class Documents : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/plain"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) =
            MatrixCursor(projection!!).apply { addRow(arrayOf<Any?>(uri.lastPathSegment, 1L)) }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = File.createTempFile("document", null, context!!.cacheDir).apply { writeText(uri.lastPathSegment!!) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Test
    fun `picked files go to the folder shown, through a rotation and Back, and it is read once`() {
        host.folders += "/w/src"
        host.put("/w/a.txt", "one")
        show()
        compose.onNodeWithText("src").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("src").fetchSemanticsNodes().size == 2 }
        pickFiles()
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> release.await(10, TimeUnit.SECONDS); apply() }
        finishPicking("b.txt", "c.txt")
        compose.waitUntil(10_000) { compose.waitForIdle(); host.posts.size == 1 }
        compose.onNodeWithText("1 of 2").assertExists()
        val before = host.gets.count { it == "recent" }
        compose.activityRule.scenario.recreate()
        show(waitFor = "Uploading files…")
        // The new screen reads the folder too. Wait for that, so it isn't counted as the upload's read.
        compose.waitUntil(10_000) { compose.waitForIdle(); host.gets.count { it == "recent" } > before }
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Stop").assertExists()
        val reads = host.gets.count { it == "recent" }
        release.countDown()
        waitForNo("Uploading files…")
        compose.waitUntil(10_000) { compose.waitForIdle(); host.gets.count { it == "recent" } > reads }
        compose.waitForIdle()
        assertEquals(reads + 1, host.gets.count { it == "recent" })
        assertEquals(listOf("b.txt", "c.txt"), listOf("b.txt", "c.txt").map { host.files["/w/src/$it"]?.text })
        compose.onNodeWithText("OK").assertDoesNotExist()
    }

    @Test
    fun `Stop ends an upload and says what became of each file`() {
        host.put("/w/a.txt", "one")
        show()
        pickFiles()
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> release.await(10, TimeUnit.SECONDS); apply() }
        finishPicking("b.txt", "c.txt")
        compose.waitUntil(10_000) { compose.waitForIdle(); host.posts.size == 1 }
        compose.onNodeWithText("Stop").performClick()
        waitForText("Uploaded 0 of 2")
        release.countDown()
        waitForText("Not uploaded: c.txt")
        assertEquals(1, host.posts.size)
    }

    private fun waitForText(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun menu(name: String, action: String) {
        compose.onNodeWithContentDescription("More, $name").performClick()
        compose.onNodeWithText(action).performClick()
    }

    /** The editor's text; the search behind it is a field too. */
    private val editor = hasSetTextAction() and hasContentDescription("a.txt")

    private fun openEditor() {
        compose.onNodeWithText("a.txt").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Edit").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Edit").performClick()
        waitForText("Save")
    }

    @Test
    fun `a delete sends nothing until it is confirmed`() {
        host.put("/w/a.txt", "one")
        show()
        menu("a.txt", "Delete")
        waitForText("Delete a.txt?")
        assertTrue(host.posts.isEmpty())
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("a.txt").fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("delete"), host.actions())
    }

    @Test
    fun `deleting a folder warns about what isn't listed`() {
        host.folders += "/w/src"
        show(waitFor = "src")
        menu("src", "Delete")
        waitForText("The folder and everything in it are deleted")
        waitForText("anything Conduit doesn't list")
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `back with changes asks before it leaves`() {
        host.put("/w/a.txt", "one")
        show()
        openEditor()
        compose.onNode(editor).performTextInput("new ")
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        waitForText("Discard unsaved changes?")
        compose.onNodeWithText("Keep Editing").performClick()
        compose.onNodeWithText("Save").assertExists()
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `a host without the plugin offers no changes`() {
        host.plugin = false
        host.put("/w/a.txt", "one")
        show()
        compose.onNodeWithContentDescription("Add to Folder").assertDoesNotExist()
        compose.onNodeWithContentDescription("More, a.txt").assertDoesNotExist()
        compose.onNodeWithText("a.txt").performClick()
        waitForText("one")
        compose.onNodeWithContentDescription("Edit").assertDoesNotExist()
    }

    @Test
    fun `a name with a space at its end offers no changes`() {
        host.put("/w/a.txt", "one")
        host.put("/w/b.txt ", "two")
        show()
        compose.onNodeWithContentDescription("More, a.txt").assertExists()
        compose.onNodeWithContentDescription("More, b.txt ").assertDoesNotExist()
    }

    @Test
    fun `the move sheet walks the folders without the one that moves`() {
        host.links["/alias"] = "/w"
        host.folders += listOf("/w/src", "/w/out", "/w/out/deep", "/w/bad ")
        show(waitFor = "src", root = "/alias")
        menu("src", "Move")
        waitForText("Move src")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("out").fetchSemanticsNodes().size == 2 }
        // The sheet's own rows: neither the folder that moves nor one the host would read as another.
        compose.onAllNodesWithText("src").assertCountEquals(1)
        compose.onAllNodesWithText("bad ").assertCountEquals(1)
        compose.onNodeWithText("Up One Folder").assertDoesNotExist()
        compose.onNodeWithText("Move Here").assertIsNotEnabled()
        compose.onAllNodesWithText("out").onLast().performClick()
        waitForText("deep")
        compose.activityRule.scenario.recreate()
        show(waitFor = "deep", root = "/alias")
        compose.onNodeWithText("Up One Folder").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("out").fetchSemanticsNodes().size == 2 }
        compose.onNodeWithText("Up One Folder").assertDoesNotExist()
        compose.onAllNodesWithText("out").onLast().performClick()
        waitForText("deep")
        compose.onNodeWithText("Move Here").performClick()
        waitForNo("Move Here")
        assertEquals(listOf("move"), host.actions())
        assertTrue("/w/out/src" in host.folders)
    }

    @Test
    fun `a late listing doesn't replace the folder the sheet shows`() {
        host.folders += listOf("/w/slow", "/w/slow/late", "/w/out")
        host.put("/w/a.txt", "one")
        show()
        menu("a.txt", "Move")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("slow").fetchSemanticsNodes().size == 2 }
        val release = CountDownLatch(1)
        val answered = CountDownLatch(1)
        val held = AtomicBoolean(true)
        host.afterGet = {
            if (it == "list" && held.getAndSet(false)) {
                release.await(10, TimeUnit.SECONDS)
                answered.countDown()
            }
        }
        compose.onAllNodesWithText("slow").onLast().performClick()
        compose.waitUntil(10_000) { !held.get() }
        compose.onNodeWithText("Move Here").assertIsNotEnabled()
        compose.onNodeWithText("Up One Folder").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("out").fetchSemanticsNodes().size == 2 }
        release.countDown()
        assertTrue(answered.await(10, TimeUnit.SECONDS))
        compose.waitForIdle()
        compose.onNodeWithText("late").assertDoesNotExist()
        compose.onAllNodesWithText("out").assertCountEquals(2)
    }

    @Test
    fun `no other change is offered while a copy is being made`() {
        host.put("/w/a.txt", "one")
        show()
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> release.await(10, TimeUnit.SECONDS); apply() }
        menu("a.txt", "Duplicate")
        compose.waitUntil(10_000) { compose.waitForIdle(); host.posts.size == 1 }
        compose.onNodeWithContentDescription("More, a.txt").performClick()
        listOf("Rename", "Move", "Duplicate", "Delete").forEach { compose.onNodeWithText(it).assertIsNotEnabled() }
        compose.onNodeWithContentDescription("Add to Folder").performClick()
        listOf("New Folder", "New File").forEach { compose.onNodeWithText(it).assertIsNotEnabled() }
        release.countDown()
        waitForText("a copy.txt")
        assertEquals(listOf("duplicate"), host.actions())
    }

    @Test
    fun `a plugin turned off under the move sheet takes Move Here away`() {
        host.folders += "/w/out"
        host.put("/w/a.txt", "one")
        show()
        host.plugin = false
        menu("a.txt", "Move")
        waitForNo("Move Here")
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `a name starting with a space offers a rename but no move or copy`() {
        pluginPastes()
        host.put("/w/ b", "one")
        show(waitFor = " b")
        compose.onNodeWithContentDescription("More,  b").performClick()
        compose.onNodeWithText("Rename").assertExists()
        listOf("Move", "Duplicate", "Copy").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }

    private fun pluginPastes() {
        connection.pluginCapabilities.value =
            NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_WORKSPACE_COPY))
    }

    @Test
    fun `a copied file pastes into another folder and beside itself`() {
        pluginPastes()
        host.folders += "/w/out"
        host.put("/w/a.txt", "one")
        show()
        menu("a.txt", "Copy")
        menu("out", "Paste a.txt")
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            "/w/out/a.txt" in host.files.keys && host.gets.count { it == "recent" } == 2
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Add to Folder").performClick()
        compose.onNodeWithText("Paste a.txt").performClick()
        waitForText("a copy.txt")
        assertEquals(listOf("duplicate", "duplicate"), host.actions())
    }

    @Test
    fun `a plugin that can't paste still duplicates`() {
        host.put("/w/a.txt", "one")
        show()
        compose.onNodeWithContentDescription("More, a.txt").performClick()
        compose.onNodeWithText("Copy").assertDoesNotExist()
        compose.onNodeWithText("Duplicate").performClick()
        waitForText("a copy.txt")
        assertTrue("to" !in host.posts.single().second)
    }

    /** Recent is read last: once when the folder opens, then once for each refresh. */
    private fun waitForRefreshes(count: Int) = compose.waitUntil(10_000) { host.gets.count { it == "recent" } == count + 1 }

    private fun waitForNo(text: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }

    @Test
    fun `a refresh asked for before a delete doesn't bring the row back`() {
        host.put("/w/a.txt", "one")
        host.put("/w/b.txt", "two")
        show()
        // The first refresh is held with the old rows until the delete's own refresh is done.
        val release = CountDownLatch(1)
        val held = AtomicBoolean(true)
        host.afterGet = { if (it == "list" && held.getAndSet(false)) release.await(10, TimeUnit.SECONDS) }
        compose.onNodeWithContentDescription("Refresh").performClick()
        compose.waitUntil(10_000) { !held.get() }
        menu("a.txt", "Delete")
        compose.onNodeWithText("Delete").performClick()
        waitForNo("a.txt")
        waitForRefreshes(1)
        release.countDown()
        waitForRefreshes(2)
        compose.waitForIdle()
        compose.onNodeWithText("a.txt").assertDoesNotExist()
    }

    @Test
    fun `a closed folder is read again after a refresh`() {
        host.folders += "/w/src"
        host.put("/w/src/old.txt", "one")
        show(waitFor = "src")
        compose.onNodeWithText("src").performClick()
        waitForText("old.txt")
        compose.onAllNodesWithText("src").onLast().performClick()
        waitForNo("old.txt")
        host.files.clear()
        host.put("/w/src/new.txt", "two")
        compose.onNodeWithContentDescription("Refresh").performClick()
        waitForRefreshes(1)
        compose.waitForIdle()
        compose.onAllNodesWithText("src").onLast().performClick()
        waitForText("new.txt")
        compose.onNodeWithText("old.txt").assertDoesNotExist()
    }

    @Test
    fun `a link back to its own folder opens once`() {
        host.links["/w/loop"] = "/w"
        host.put("/w/a.txt", "one")
        show()
        compose.onNodeWithText("loop").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("a.txt").fetchSemanticsNodes().size == 2 }
    }

    @Test
    fun `under a linked root the breadcrumb follows the open folder`() {
        host.links["/alias"] = "/w"
        host.folders += "/w/src"
        host.put("/w/src/a.txt", "one")
        show(waitFor = "src", root = "/alias")
        compose.onNodeWithText("src").performClick()
        waitForText("a.txt")
        // The row and the breadcrumb's end, which is where + makes things.
        compose.onAllNodesWithText("src").assertCountEquals(2)
    }

    /** The viewer and the row behind it both say [size]. */
    private fun waitForSize(size: String) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(size, substring = true).fetchSemanticsNodes().size == 2 }

    @Test
    fun `discarding after a conflict shows the host's text in the viewer and the list`() {
        host.put("/w/a.txt", "hello")
        show()
        openEditor()
        compose.onNode(editor).performTextInput("mine ")
        host.put("/w/a.txt", "hello\nfrom the host")
        compose.onNodeWithText("Save").performClick()
        waitForText("Replace It")
        compose.onNodeWithText("Keep Editing").performClick()
        compose.onNodeWithText("Cancel").performClick()
        waitForText("Discard Draft")
        compose.onNodeWithText("Discard Draft").performClick()
        waitForText("from the host")
        waitForSize("19 B")
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `leaving the editor unchanged shows the text it read`() {
        host.put("/w/a.txt", "hello")
        show()
        compose.onNodeWithText("a.txt").performClick()
        waitForText("hello")
        host.put("/w/a.txt", "hello\nfrom the host")
        compose.onNodeWithContentDescription("Edit").performClick()
        waitForText("Save")
        compose.onNodeWithText("Cancel").performClick()
        waitForText("from the host")
        waitForSize("19 B")
    }

    @Test
    fun `a draft survives the activity being made again`() {
        host.put("/w/a.txt", "one")
        show()
        openEditor()
        compose.onNode(editor).performTextInput("draft ")
        compose.activityRule.scenario.recreate()
        show(waitFor = "draft ")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            host.files["/w/a.txt"]!!.text.contains("draft ")
        }
    }
}
