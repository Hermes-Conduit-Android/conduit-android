package app.conduit.android.ui

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AttachmentStaging
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ReplyFileCardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val folder = AttachmentStaging.replyFilesDirectory(app)
    private var downloads = 0
    private val saved = mutableListOf<File>()

    @Before
    fun clean() {
        folder.deleteRecursively()
        // FileProvider remembers its folders for the process, but each Robolectric test has its own cache folder.
        val roots = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (roots.get(null) as MutableMap<*, *>).clear()
    }

    private fun files(gate: CompletableDeferred<Boolean> = CompletableDeferred(true)) = ReplyFiles(
        download = { _, destination ->
            downloads++
            destination.parentFile!!.mkdirs()
            destination.writeText("partial")
            gate.await()
        },
        save = { saved += it },
    )

    private fun show(path: String, files: ReplyFiles) = composeRule.setContent { ReplyFileCard(path, files) }

    private fun tap(name: String) {
        composeRule.onNodeWithText(name).performClick()
        composeRule.waitForIdle()
    }

    private fun opened(): Intent? = shadowOf(app).nextStartedActivity

    // --- names ---

    @Test
    fun aHostileNameStaysInItsFolderAndKeepsItsRealExtension() {
        for ((path, name) in mapOf(
            "/tmp/report?draft.pdf" to "report?draft.pdf",
            "../../x" to "x",
            "a\\..\\b.apk" to "b.apk",
            "/tmp/.." to "file",
            "" to "file",
            "/tmp/\u0000\u0007" to "file",
            "/tmp/in\nvoice.pdf" to "invoice.pdf",
            // Drawn right to left this reads "invoice_kpa.pdf".
            "/tmp/invoice_\u202Efdp.apk" to "invoice_fdp.apk",
            "/tmp/a\u2066b\u200F.apk" to "ab.apk",
            "/tmp/.env" to ".env",
        )) assertEquals(path, name, replyFileName(path))
        for (letter in listOf("x", "é", "😀")) {
            val long = replyFileName("/tmp/" + letter.repeat(300) + ".apk")
            assertTrue(long.toByteArray().size <= 200 && long.endsWith(".apk"))
            assertFalse(long.dropLast(4).last().isHighSurrogate())
        }
    }

    // --- opening ---

    @Test
    fun nothingIsFetchedUntilATapWhichOpensTheFileReadOnly() {
        show("/secret/place/app-debug.apk", files())
        composeRule.waitForIdle()
        assertEquals(0, downloads)
        composeRule.onNodeWithText("place", substring = true).assertDoesNotExist()

        tap("app-debug.apk")
        val intent = opened()!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        assertTrue(intent.data.toString().contains("/reply-files/"))

        // The bot may have written the file again since.
        tap("app-debug.apk")
        assertEquals(2, downloads)
        assertEquals("the first copy may still be read", 2, folder.listFiles()!!.size)
    }

    @Test
    fun aSecondTapWhileDownloadingIsIgnored() {
        val gate = CompletableDeferred<Boolean>()
        show("/a.pdf", files(gate))
        tap("a.pdf")
        tap("a.pdf")
        gate.complete(true)
        composeRule.waitForIdle()
        assertEquals(1, downloads)
        assertTrue(opened() != null && opened() == null)
    }

    @Test
    fun aFailureLeavesNoFileAndATapTriesAgain() {
        var gate = CompletableDeferred(false)
        val files = ReplyFiles({ path, file -> files(gate).download(path, file) }, {})
        show("/a.pdf", files)
        tap("a.pdf")
        composeRule.onNodeWithText("Couldn't open this file").assertIsDisplayed()
        assertEquals(0, folder.listFiles()!!.size)
        gate = CompletableDeferred(true)
        tap("a.pdf")
        assertTrue(opened() != null)
    }

    @Test
    fun leavingTheScreenOpensNothingAndLeavesNoFile() {
        val gate = CompletableDeferred<Boolean>()
        val files = files(gate)
        var shown by mutableStateOf(true)
        composeRule.setContent { if (shown) ReplyFileCard("/a.pdf", files) }
        tap("a.pdf")
        shown = false
        composeRule.waitForIdle()
        gate.complete(true)
        composeRule.waitForIdle()
        assertNull(opened())
        assertEquals(0, folder.listFiles()!!.size)
    }

    @Test
    fun aDownloadThatEndsInTheBackgroundOpensOnTheNextTapWithoutAnother() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        val files = files()
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) { ReplyFileCard("/a.pdf", files) }
        }
        tap("a.pdf")
        assertNull(opened())
        composeRule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        tap("a.pdf")
        assertTrue(opened() != null)
        assertEquals(1, downloads)
        tap("a.pdf")
        assertEquals(2, downloads)
    }

    @Test
    fun withNoAppForTheTypeTheCardOffersToSave() {
        shadowOf(app).checkActivities(true)
        show("/a.weird", files())
        tap("a.weird")
        composeRule.onNodeWithText("No app can open this file").assertIsDisplayed()
        tap("Save to Files")
        assertEquals(listOf("a.weird"), saved.map { it.name })
    }

    @Test
    fun aLongPressOpensOnlyTheCardsMenu() {
        var messageMenu = false
        val files = files()
        composeRule.setContent {
            Box(Modifier.combinedClickable(onClick = {}, onLongClick = { messageMenu = true })) { ReplyFileCard("/a.pdf", files) }
        }
        composeRule.onNodeWithText("a.pdf").performTouchInput { longClick() }
        composeRule.onNodeWithText("Open").assertIsDisplayed()
        composeRule.onNodeWithText("Save to Files").assertIsDisplayed()
        assertFalse(messageMenu)
        assertEquals(0, downloads)
    }

    // --- where cards are drawn ---

    @Test
    fun onlyAnAgentsReplyDrawsCards() {
        val files = files()
        var agent by mutableStateOf(false)
        composeRule.setContent {
            CompositionLocalProvider(LocalReplyFiles provides files) {
                MarkdownContent("![bill.pdf](MEDIA:/x.pdf)", allowFileCards = agent)
            }
        }
        composeRule.onNodeWithText("bill.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("File").assertDoesNotExist()
        agent = true
        composeRule.onNodeWithText("x.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("bill.pdf").assertDoesNotExist()
    }

    @Test
    fun aQuotedTagIsNotACard() {
        val files = files()
        composeRule.setContent {
            CompositionLocalProvider(LocalReplyFiles provides files) {
                MarkdownContent("> ![bill.pdf](MEDIA:/x.pdf)", allowFileCards = true)
            }
        }
        composeRule.onNodeWithText("bill.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("File").assertDoesNotExist()
    }

    // --- saving ---

    private fun document(content: String = ""): Pair<File, Uri> {
        Robolectric.setupContentProvider(Documents::class.java, "docs.test")
        val file = File(app.cacheDir, "picked").apply { writeText(content) }
        return file to Uri.parse("content://docs.test/document/picked")
    }

    @Test
    fun theSavePickersAnswerIsKeptAcrossARecreatedScreen() {
        val (picked, uri) = document()
        val source = File(folder, "id/a.pdf").apply { parentFile!!.mkdirs(); writeText("whole file") }
        var requestCode = -1
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(code: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                requestCode = code
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        var files: ReplyFiles? = null
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                files = rememberReplyFiles(Unit) { _, _ -> false }
            }
        }
        composeRule.runOnIdle { files!!.save(source) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { registry.dispatchResult(requestCode, android.app.Activity.RESULT_OK, Intent().setData(uri)) }
        composeRule.waitUntil(5_000) { picked.readText() == "whole file" }
    }

    @Test
    fun aMissingSourceLeavesNoEmptyDocumentButKeepsAnExistingOne() = runBlocking {
        val (empty, uri) = document()
        assertFalse(saveReplyFile(app, null, uri))
        assertFalse(empty.exists())
        empty.writeText("the reader's own")
        assertFalse(saveReplyFile(app, File(folder, "gone"), uri))
        assertEquals("the reader's own", empty.readText())
    }

    /** One document, `picked`, as the system's file picker would hand over. */
    class Documents : ContentProvider() {
        private val file get() = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "picked")
        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            if (method == "android:deleteDocument") file.delete()
            return Bundle()
        }
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    }
}
