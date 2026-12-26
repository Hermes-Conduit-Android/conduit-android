package app.conduit.android.ui

import android.app.Application
import android.os.CancellationSignal
import android.os.Looper
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModelStore
import app.conduit.android.data.PickedFile
import app.conduit.android.data.WorkspaceApi
import app.conduit.android.data.WorkspaceDocument
import app.conduit.android.data.WorkspaceFilePreview
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.proto.WorkspaceEntry
import app.conduit.android.ui.FakeWorkspaceHost.Companion.answer
import app.conduit.android.ui.FakeWorkspaceHost.Companion.refuse
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the Folder screen does with each answer to a change, against an in-memory host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkspaceEditsTest {
    @get:Rule val temp = TemporaryFolder()

    private val host = FakeWorkspaceHost()
    private var dashboard = "home"
    private val cache by lazy { WorkspaceTextCache(temp.root) }
    private val edits by lazy { WorkspaceEditsViewModel(cache) { dashboard } }
    private val target = WorkspaceTarget(host.api, "home", "default", "/w")
    private val note = WorkspaceEntry("a.txt", "/w/a.txt", isDirectory = false)
    private val preview = WorkspaceFilePreview(null, false, 1, "text", "text/plain", "old", false)

    @After fun tearDown() = host.close()

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue("timed out: $what", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun open(text: String = "one"): WorkspaceEditor {
        host.put(note.path, text)
        edits.view(note, target)
        edits.edit()
        waitUntil("the editor opens") { !edits.preparing }
        return edits.editor!!
    }

    private fun WorkspaceEditor.type(value: String) = text.setTextAndPlaceCursorAtEnd(value)

    private fun save(editor: WorkspaceEditor, replacing: Boolean = false) {
        edits.save(replacing)
        waitUntil("the save settles") { !editor.saving }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun confirm(question: WorkspaceDialog, name: String = "") {
        edits.ask(question)
        edits.confirm(name)
        waitUntil("the change settles") { !edits.busy }
    }

    private fun hosted() = host.files[note.path]?.text

    @Test
    fun `a save sends the opened date and returns to the viewer`() {
        val editor = open()
        val opened = host.files[note.path]!!.modified
        assertFalse(editor.hasChanges)
        editor.type("two")
        cache.store("default", note.path, preview)
        save(editor)
        waitUntil("the editor closes") { edits.editor == null }
        assertEquals("two", hosted())
        assertEquals(opened, host.posts.single().second["expected_mtime"]!!.jsonPrimitive.double, 0.0)
        assertEquals(host.files[note.path]!!.modified, edits.viewing!!.entry.modified!!, 0.0)
        assertNull(cache.loadAny("default", note.path))
    }

    @Test
    fun `a file that can't be edited opens no editor`() {
        listOf("a\u0000b", "a\r\nb\n", "x".repeat(WorkspaceDocument.MAX_BYTES + 1)).forEach { text ->
            host.put(note.path, text)
            edits.view(note, target)
            edits.edit()
            waitUntil("the refusal") { !edits.preparing }
            assertNull(edits.editor)
            assertNotNull(edits.notice)
            edits.dismissNotice()
        }
    }

    @Test
    fun `another version asks, and a third one asks again`() {
        val editor = open()
        editor.type("mine")
        host.put(note.path, "theirs")
        save(editor)
        assertNotNull(editor.conflict)
        assertEquals("theirs", hosted())
        assertEquals("mine", editor.text.text.toString())

        host.put(note.path, "third")
        save(editor, replacing = true)
        assertNotNull(editor.conflict)
        assertEquals("third", hosted())

        save(editor, replacing = true)
        assertEquals("mine", hosted())
        assertTrue(host.posts.all { "expected_mtime" in it.second })
    }

    @Test
    fun `keep editing leaves the old date, so the next save asks again`() {
        val editor = open()
        editor.type("mine")
        host.put(note.path, "theirs")
        save(editor)
        editor.keepEditing()
        editor.type("mine too")
        save(editor)
        assertNotNull(editor.conflict)
        assertEquals("theirs", hosted())
    }

    @Test
    fun `a new date on the same text isn't a conflict`() {
        val editor = open()
        editor.type("two")
        host.put(note.path, "one")
        host.onPost = { _, apply -> host.put(note.path, "one"); apply() }
        save(editor)
        assertNull(editor.conflict)
        assertEquals("Couldn't save the file. Try again.", editor.error)
        host.onPost = null
        save(editor)
        assertEquals("two", hosted())
    }

    @Test
    fun `other text under the same date is a conflict and sends nothing`() {
        val editor = open()
        editor.type("mine")
        host.files[note.path] = FakeWorkspaceHost.HostedFile("two", host.files[note.path]!!.modified)
        save(editor)
        assertNotNull(editor.conflict)
        assertTrue(host.posts.isEmpty())
    }

    /** The copy the viewer would show for its row, without asking the host. */
    private fun shownCopy() = edits.viewing!!.entry.let { cache.load("default", it.path, it.size, it.modified)?.text }

    @Test
    fun `a version found by the editor dates the viewer and keeps the old copy for offline`() {
        val editor = open("old")
        val first = host.files[note.path]!!
        assertEquals(first.modified, edits.viewing!!.entry.modified!!, 0.0)
        cache.store("default", note.path, preview, 3, first.modified)
        assertEquals("old", shownCopy())
        editor.type("mine")
        host.put(note.path, "theirs")
        save(editor)
        assertNotNull(editor.conflict)
        assertEquals(6L, edits.viewing!!.entry.size)
        assertEquals(host.files[note.path]!!.modified, edits.viewing!!.entry.modified!!, 0.0)
        assertEquals("/w", edits.change!!.root)
        assertNull(shownCopy())
        assertEquals("old", cache.loadAny("default", note.path)!!.text)
    }

    @Test
    fun `a failed read after a save doesn't take the viewer back`() {
        val editor = open()
        editor.type("two")
        host.onPost = { _, apply -> apply().also { editor.type("three") } }
        save(editor)
        waitUntil("the viewer has the saved file") { edits.viewing!!.entry.modified == host.files[note.path]!!.modified }
        val saved = edits.viewing!!.entry
        host.readsFail = true
        save(editor)
        assertNotNull(editor.error)
        assertEquals(saved, edits.viewing!!.entry)
    }

    @Test
    fun `an old copy under the same size and date is dropped, a true one is kept`() {
        open("new")
        val file = host.files[note.path]!!
        val row = edits.viewing!!.entry
        edits.closeEditor()
        fun reopen() {
            edits.view(row, target)
            edits.edit()
            waitUntil("the editor opens") { edits.editor != null && !edits.preparing }
            edits.closeEditor()
        }
        cache.store("default", note.path, preview.copy(text = "new", byteSize = 3), 3, file.modified)
        reopen()
        assertEquals("new", shownCopy())
        cache.store("default", note.path, preview.copy(byteSize = 3), 3, file.modified)
        reopen()
        assertNull(shownCopy())
    }

    @Test
    fun `a file is dated before its bytes are read`() {
        open()
        assertEquals(listOf("list", "read-data-url"), host.gets)
    }

    @Test
    fun `a size that doesn't match the bytes opens no editor`() {
        host.put(note.path, "one")
        host.afterGet = { if (it == "list") host.put(note.path, "longer") }
        edits.view(note, target)
        edits.edit()
        waitUntil("the refusal") { !edits.preparing }
        assertNull(edits.editor)
        assertNotNull(edits.notice)
    }

    @Test
    fun `a yes for another size or for nothing at all isn't taken as saved`() {
        val row = """{"ok":true,"entry":{"name":"a.txt","path":"/w/a.txt","size":99,"mtime":1.0}}"""
        listOf(row, "<html>").forEach { body ->
            host.posts.clear()
            val editor = open()
            editor.type("two")
            host.onPost = { _, _ -> answer(body) }
            save(editor)
            assertEquals("Hermes didn't confirm the save. Your text is still here.", editor.error)
            assertTrue(editor.hasChanges)
            assertEquals(1, host.posts.size)
            edits.closeEditor(discarding = true)
        }
    }

    @Test
    fun `a draft saves to the host it was opened from`() {
        val editor = open()
        editor.type("two")
        dashboard = "office"
        val office = FakeWorkspaceHost()
        try {
            office.put(note.path, "one")
            edits.view(note, WorkspaceTarget(office.api, "office", "default", "/w"))
            save(editor)
            assertEquals("two", hosted())
            assertTrue(office.posts.isEmpty())
        } finally {
            office.close()
        }
    }

    @Test
    fun `a link, a decoded name and an unanswered check change nothing`() {
        host.folders += "/w/src"
        host.put("/w/a b.txt", "other")
        host.put(note.path, "one")
        host.links["/w/dir-link"] = "/w/src"
        host.links["/w/file-link"] = note.path
        fun refused(entry: WorkspaceEntry) {
            confirm(WorkspaceDialog.Delete(target, entry))
            assertEquals("Couldn't do that", edits.notice!!.title)
            confirm(WorkspaceDialog.Rename(target, entry), "new")
            assertNotNull(edits.dialogError)
            assertTrue(host.posts.isEmpty())
            edits.dismissDialog()
            edits.dismissNotice()
        }
        refused(WorkspaceEntry("dir-link", "/w/dir-link", isDirectory = true))
        refused(WorkspaceEntry("file-link", "/w/file-link", isDirectory = false))
        refused(WorkspaceEntry("a%20b.txt", "/w/a%20b.txt", isDirectory = false))
        host.readsFail = true
        refused(note)
        refused(WorkspaceEntry("src", "/w/src", isDirectory = true))
    }

    /** Every way to take [entry] into [folder], each of which must be refused with nothing sent. */
    private fun carryRefused(entry: WorkspaceEntry, folder: String) {
        move(entry, folder)
        assertNotNull("$entry into $folder", edits.dialogError)
        edits.dismissDialog()
        // A copy beside the entry has no folder to refuse.
        val copies = if (folder == "/w/out") listOf(folder, null) else listOf(folder)
        copies.forEach {
            duplicate(entry, it)
            assertEquals("Couldn't do that", edits.notice!!.title)
            edits.dismissNotice()
        }
        assertTrue("$entry into $folder", host.posts.isEmpty())
    }

    private fun move(entry: WorkspaceEntry, folder: String) {
        edits.ask(WorkspaceDialog.Move(target, entry))
        edits.browse(folder)
        edits.confirm()
        waitUntil("the move settles") { !edits.busy }
    }

    private fun duplicate(entry: WorkspaceEntry, folder: String? = null) {
        edits.duplicate(target, entry, folder)
        waitUntil("the copy settles") { !edits.busy }
    }

    private fun folder(path: String) = WorkspaceEntry(path.substringAfterLast('/'), path, isDirectory = true)

    @Test
    fun `nothing is carried from or into a path the host reads as another`() {
        host.folders += listOf("/w/src", "/w/out", "/w/a", "/w/a/b")
        host.put("/w/a b.txt", "other")
        host.put(note.path, "one")
        host.links["/w/file-link"] = note.path
        host.links["/w/dir-link"] = "/w/src"
        // A link to a folder above itself stays inside whatever root it is asked with.
        host.links["/w/a/b/up"] = "/w"
        listOf(false, true).forEach { ssh ->
            host.ssh = ssh
            listOf("/w/dir-link", "/w/a/b/up").forEach {
                carryRefused(folder(it), "/w/out")
                carryRefused(note, it)
            }
            carryRefused(WorkspaceEntry("file-link", "/w/file-link", isDirectory = false), "/w/out")
        }
        host.ssh = false
        carryRefused(WorkspaceEntry("a%20b.txt", "/w/a%20b.txt", isDirectory = false), "/w/out")
        carryRefused(note, "/w/out ")
        carryRefused(WorkspaceEntry("a.txt ", "/w/a.txt ", isDirectory = false), "/w/out")
        host.readsFail = true
        carryRefused(note, "/w/out")
        carryRefused(folder("/w/src"), "/w/out")
    }

    @Test
    fun `a name the host would strip can be renamed but not moved`() {
        val spaced = WorkspaceEntry(" b", "/w/ b", isDirectory = false)
        host.folders += "/w/out"
        host.put(spaced.path, "one")
        assertTrue(target.canChange(spaced))
        assertFalse(target.canCarry(spaced))
        move(spaced, "/w/out")
        assertNotNull(edits.dialogError)
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `a move takes the folder's contents, closes its viewer and drops its copies`() {
        host.folders += listOf("/w/src", "/w/src/sub", "/w/out")
        host.put("/w/src/sub/a.txt", "one")
        cache.store("default", "/w/src/sub/a.txt", preview)
        edits.view(WorkspaceEntry("a.txt", "/w/src/sub/a.txt", isDirectory = false), target)
        move(folder("/w/src"), "/w/out")
        assertNull(edits.dialog)
        assertNull(edits.viewing)
        assertTrue(edits.change!!.succeeded)
        assertEquals(setOf("/w/out/src/sub/a.txt"), host.files.keys.toSet())
        assertEquals(setOf("/w/out", "/w/out/src", "/w/out/src/sub"), host.folders.toSet())
        waitUntil("the copies go") { cache.loadAny("default", "/w/src/sub/a.txt") == null }
    }

    @Test
    fun `a move onto a taken name says so and replaces nothing`() {
        host.folders += "/w/out"
        host.put(note.path, "one")
        host.put("/w/out/a.txt", "other")
        edits.view(note, target)
        move(note, "/w/out")
        assertEquals("Something with that name is already there", edits.dialogError)
        assertEquals("one", hosted())
        assertEquals("other", host.files["/w/out/a.txt"]!!.text)
        assertNotNull(edits.viewing)
        edits.browse("/w")
        assertNull(edits.dialogError)
    }

    @Test
    fun `a move where it is or into itself is never sent`() {
        host.folders += listOf("/w/src", "/w/src/sub")
        listOf("/w", "/w/src", "/w/src/sub").forEach { move(folder("/w/src"), it) }
        assertTrue(host.posts.isEmpty())
        assertTrue(host.gets.isEmpty())
    }

    @Test
    fun `a move without an answer is sent once and said`() {
        host.folders += "/w/out"
        host.put(note.path, "one")
        host.onPost = { _, apply -> apply(); refuse(504, "may still finish") }
        move(note, "/w/out")
        assertEquals(listOf("move"), host.actions())
        assertNull(edits.dialog)
        assertEquals("Hermes didn't confirm this", edits.notice!!.title)
        assertFalse(edits.change!!.succeeded)
    }

    @Test
    fun `copies take a free name and replace nothing`() {
        host.folders += listOf("/w/src", "/w/out")
        host.put(note.path, "one")
        host.put("/w/src/b.txt", "bee")
        repeat(2) { duplicate(note) }
        repeat(2) { duplicate(note, "/w/out") }
        duplicate(folder("/w/src"), "/w/out")
        assertEquals(
            setOf(
                "/w/a.txt", "/w/a copy.txt", "/w/a copy 2.txt", "/w/out/a.txt", "/w/out/a copy.txt",
                "/w/src/b.txt", "/w/out/src/b.txt",
            ),
            host.files.keys.toSet(),
        )
        assertTrue(edits.change!!.succeeded)
        assertNull(edits.notice)
    }

    @Test
    fun `a copy without an answer is sent once and said`() {
        host.put(note.path, "one")
        host.onPost = { _, apply -> apply(); refuse(504, "may still finish") }
        duplicate(note)
        assertEquals(listOf("duplicate"), host.actions())
        assertEquals("Hermes didn't confirm this", edits.notice!!.title)
        assertFalse(edits.change!!.succeeded)
    }

    private fun picked(name: String?, text: String = "new", size: Long? = null, open: (CancellationSignal) -> InputStream? = { text.byteInputStream() }) =
        { _: CancellationSignal -> PickedFile(name, size, open) }

    private fun startUpload(vararg files: (CancellationSignal) -> PickedFile, folder: String = "/w") {
        edits.pickFor(target, folder)
        edits.upload(files.toList(), copies)
    }

    private fun upload(vararg files: (CancellationSignal) -> PickedFile, folder: String = "/w") {
        startUpload(*files, folder = folder)
        waitUntil("the upload settles") { !edits.busy }
        assertNull(edits.upload)
        assertTrue("copies are left", copies.list().orEmpty().isEmpty())
    }

    private fun stop() {
        edits.stopUpload()
        waitUntil("the upload stops") { !edits.busy }
    }

    private val copies by lazy { temp.newFolder("copies") }
    private val unconfirmed = "Hermes didn't confirm this. It may have been done. Check the folder before you try again."

    @Test
    fun `files go up one after another and leave nothing behind`() {
        File(copies, "left").writeText("from an upload Android ended")
        upload(picked("b.txt", "bee"), picked("empty", ""), picked(".hidden", "h"))
        assertEquals(mapOf("/w/b.txt" to "bee", "/w/empty" to "", "/w/.hidden" to "h"), host.files.mapValues { it.value.text })
        assertNull(edits.notice)
        assertTrue(edits.change!!.succeeded)
    }

    @Test
    fun `a taken name is said, replaces nothing and the rest still go`() {
        host.put(note.path, "one")
        upload(picked("a.txt"), picked("b.txt", "first"), picked("b.txt", "second"), picked("c.txt"))
        assertEquals("one", hosted())
        assertEquals("first", host.files["/w/b.txt"]!!.text)
        assertNotNull(host.files["/w/c.txt"])
        assertTrue(host.posts.all { !it.second.getValue("overwrite").jsonPrimitive.boolean })
        assertEquals("Uploaded 2 of 4", edits.notice!!.title)
        val taken = "Something with that name is already there"
        assertEquals("a.txt: $taken\n\nb.txt: $taken", edits.notice!!.message)
        assertFalse(edits.change!!.succeeded)
    }

    @Test
    fun `a file that is too large, unreadable or badly named is never sent`() {
        val big = WorkspaceApi.MAX_UPLOAD_BYTES + 1
        val zeros = { _: CancellationSignal -> object : InputStream() {
            var left = big
            override fun read() = error("one byte at a time")
            override fun read(into: ByteArray) = minOf(left, into.size.toLong()).toInt().let { left -= it; if (it == 0) -1 else it }
        } }
        upload(
            picked("declared", size = big) { error("opened") },
            picked("unknown", open = zeros),
            picked("false", size = 3, open = zeros),
            picked("gone") { null },
            picked("cut short", "half", size = 5),
            picked(null), picked(""), picked(" a"), picked("a "), picked(".."), picked("a/b"), picked("a\\b"),
        )
        assertTrue(host.posts.isEmpty())
        assertNull("nothing was sent, so nothing is read again", edits.change)
        assertEquals("Uploaded 0 of 12", edits.notice!!.title)
        val lines = edits.notice!!.message.split("\n\n")
        assertEquals(
            listOf("declared", "unknown", "false").map { "$it is too large to upload. Files up to 25 MB can be uploaded." } +
                listOf("gone: This file couldn't be opened.", "cut short: This file couldn't be opened.", "This file couldn't be opened."),
            lines.take(6),
        )
        assertEquals(listOf("“”", "“ a”", "“a ”", "“..”", "“a/b”", "“a\\b”"), lines.drop(6).map { it.substringBefore(" can't be used") })
    }

    @Test
    fun `nothing goes up into a folder the host reads as another`() {
        host.folders += listOf("/w/src", "/w/a", "/w/a/b")
        host.links["/w/dir-link"] = "/w/src"
        host.links["/w/a/b/up"] = "/w"
        fun refused(folder: String) {
            upload(picked("a.txt"), picked("b.txt"), folder = folder)
            assertTrue(folder, host.posts.isEmpty())
            assertNull(edits.change)
            assertTrue(edits.notice!!.message.startsWith("a.txt: "))
            assertTrue(edits.notice!!.message.endsWith("\n\nNot uploaded: b.txt"))
        }
        listOf(false, true).forEach { ssh ->
            host.ssh = ssh
            listOf("/w/dir-link", "/w/a/b/up", "/w/src ", "/w/gone").forEach(::refused)
        }
        host.readsFail = true
        refused("/w/src")
    }

    @Test
    fun `an upload without an answer is sent once, said and ends there`() {
        host.onPost = { _, apply -> apply(); refuse(504, "may still finish") }
        upload(picked("a.txt"), picked("b.txt"), picked("c.txt"))
        assertEquals(listOf("upload"), host.actions())
        assertEquals("Uploaded 0 of 3", edits.notice!!.title)
        assertEquals("a.txt: $unconfirmed\n\nNot uploaded: b.txt, c.txt", edits.notice!!.message)
        assertFalse(edits.change!!.succeeded)
    }

    @Test
    fun `a file the host won't have lets the next one go, a sign-in that ended doesn't`() {
        val answers = ArrayDeque(listOf(refuse(403, "Holds keys"), refuse(413, "<html>"), refuse(401, "")))
        host.onPost = { _, _ -> answers.removeFirst() }
        upload(picked(".env"), picked("big"), picked("c"), picked("d"))
        val lines = edits.notice!!.message.split("\n\n")
        assertEquals(3, host.posts.size)
        assertEquals(".env: Holds keys", lines[0])
        assertTrue(lines[1].startsWith("big is larger than your server takes"))
        assertEquals("Not uploaded: d", lines[3])
    }

    @Test
    fun `stopping before a file is sent leaves it as not uploaded`() {
        // While the folder is checked.
        val release = CountDownLatch(1)
        host.afterGet = { release.await(10, TimeUnit.SECONDS) }
        startUpload(picked("a.txt"), picked("b.txt"))
        waitUntil("the check starts") { host.gets.isNotEmpty() }
        stop()
        release.countDown()
        assertEquals("Uploaded 0 of 2", edits.notice!!.title)
        assertEquals("Not uploaded: a.txt, b.txt", edits.notice!!.message)
        // While a slow provider is read: closing its file ends the wait.
        host.gets.clear()
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var closedOnMain = false
        startUpload(picked("a.txt") {
            object : InputStream() {
                override fun read(): Int {
                    reading.countDown()
                    closed.await(10, TimeUnit.SECONDS)
                    throw IOException("closed")
                }
                override fun close() {
                    closedOnMain = closedOnMain || Looper.getMainLooper().isCurrentThread
                    closed.countDown()
                }
            }
        })
        waitUntil("the read starts") { reading.count == 0L }
        stop()
        assertTrue(closed.await(10, TimeUnit.SECONDS))
        assertFalse("closed on the main thread", closedOnMain)
        assertEquals("Not uploaded: a.txt", edits.notice!!.message)
        assertTrue(host.gets.isEmpty())
        assertTrue(host.posts.isEmpty())
        assertNull(edits.change)
    }

    @Test
    fun `Stop frees the next upload from a provider that never answers`() {
        val told = CountDownLatch(2)
        val stuck = CountDownLatch(1)
        val asked = AtomicInteger()
        fun hang(signal: CancellationSignal): Nothing {
            signal.setOnCancelListener { told.countDown() }
            asked.incrementAndGet()
            stuck.await(20, TimeUnit.SECONDS)
            error("too late")
        }
        try {
            // While it is asked for the names, and while it opens the file.
            startUpload(::hang, picked("b.txt"))
            waitUntil("it is asked") { asked.get() == 1 }
            stop()
            assertEquals("Uploaded 0 of 2", edits.notice!!.title)
            assertEquals("Stopped", edits.notice!!.message)
            startUpload(picked("a.txt", open = ::hang), picked("b.txt"))
            waitUntil("it opens") { asked.get() == 2 }
            // Another screen's upload waits for its turn, and can be stopped there.
            val other = WorkspaceEditsViewModel(null) { dashboard }
            other.pickFor(target, "/w")
            other.upload(listOf(picked("c.txt")), copies)
            shadowOf(Looper.getMainLooper()).idle()
            other.stopUpload()
            waitUntil("the other stops") { !other.busy }
            assertEquals("Stopped", other.notice!!.message)
            stop()
            assertEquals("Not uploaded: a.txt, b.txt", edits.notice!!.message)
            assertTrue(host.posts.isEmpty())
            upload(picked("d.txt"))
            assertNull(edits.notice)
            assertTrue("the provider isn't told", told.await(10, TimeUnit.SECONDS))
        } finally {
            stuck.countDown()
        }
    }

    @Test
    fun `stopping while a file is sent leaves it unconfirmed`() {
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> if (host.posts.size == 2) release.await(10, TimeUnit.SECONDS); apply() }
        startUpload(picked("a.txt"), picked("b.txt"), picked("c.txt"))
        waitUntil("the second file is sent") { host.posts.size == 2 }
        assertEquals(2, edits.upload!!.current)
        stop()
        release.countDown()
        assertEquals("Uploaded 1 of 3", edits.notice!!.title)
        assertEquals("b.txt: $unconfirmed\n\nNot uploaded: c.txt", edits.notice!!.message)
        assertEquals(2, host.posts.size)
        assertNotNull(edits.change)
    }

    @Test
    fun `another dashboard gets none of the files left`() {
        host.onPost = { _, apply -> dashboard = "office"; apply() }
        upload(picked("a.txt"), picked("b.txt"))
        assertEquals(setOf("/w/a.txt"), host.files.keys.toSet())
        assertEquals("Uploaded 1 of 2", edits.notice!!.title)
        assertEquals("The remaining files weren't uploaded, since the folder or connection changed.", edits.notice!!.message)
    }

    @Test
    fun `leaving the screen for good ends the upload`() {
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> release.await(10, TimeUnit.SECONDS); apply() }
        val store = ViewModelStore().apply { put("edits", edits) }
        startUpload(picked("a.txt"), picked("b.txt"))
        waitUntil("the first file is sent") { host.posts.size == 1 }
        store.clear()
        release.countDown()
        waitUntil("the upload ends") { !edits.busy }
        assertEquals(1, host.posts.size)
    }

    @Test
    fun `files picked for a screen Android ended go nowhere and that is said`() {
        edits.upload(emptyList(), copies)
        assertNull(edits.notice)
        edits.upload(listOf(picked("a.txt")), copies)
        assertFalse(edits.busy)
        assertEquals("The remaining files weren't uploaded, since the folder or connection changed.", edits.notice!!.message)
        assertTrue(host.gets.isEmpty())
    }

    @Test
    fun `a copied entry pastes only under its own root, and a folder never into itself`() {
        assertNull(edits.pasteable(target, "/w"))
        edits.copy(folder("/w/src"), target)
        assertNotNull(edits.pasteable(WorkspaceTarget(host.api, "home", "default", "/w"), "/w/src2"))
        listOf("/w/src", "/w/src/sub").forEach { assertNull(it, edits.pasteable(target, it)) }
        listOf(
            WorkspaceTarget(host.api, "office", "default", "/w"),
            WorkspaceTarget(host.api, "home", "work", "/w"),
            WorkspaceTarget(host.api, "home", "default", "/w/out"),
        ).forEach { assertNull(edits.pasteable(it, "/w/out")) }
    }

    @Test
    fun `what was copied is forgotten once it, or a folder around it, goes or may have gone`() {
        val inside = WorkspaceEntry("a.txt", "/w/src/a.txt", isDirectory = false)
        fun kept(change: () -> Unit): Boolean {
            host.files.clear()
            host.folders.clear()
            host.folders += listOf("/w/src", "/w/out")
            host.put(inside.path, "one")
            host.put(note.path, "two")
            edits.copy(inside, target)
            change()
            return edits.pasteable(target, "/w/out") != null
        }
        assertFalse(kept { confirm(WorkspaceDialog.Delete(target, inside)) })
        assertFalse(kept { confirm(WorkspaceDialog.Rename(target, folder("/w/src")), "lib") })
        assertFalse(kept { move(folder("/w/src"), "/w/out") })
        assertTrue(kept { duplicate(inside, "/w/out") })
        assertTrue(kept { confirm(WorkspaceDialog.Delete(target, note)) })
        host.onPost = { _, _ -> refuse(409, "taken") }
        assertTrue(kept { move(inside, "/w/out") })
        host.onPost = { _, _ -> refuse(504, "may still finish") }
        edits.dismissDialog()
        assertFalse(kept { move(inside, "/w/out") })
    }

    @Test
    fun `a plugin turned off under the screen isn't a delete`() {
        host.put(note.path, "one")
        host.onPost = { _, _ -> refuse(404, "Plugin not found") }
        confirm(WorkspaceDialog.Delete(target, note))
        assertEquals("Plugin not found", edits.notice!!.message)
        assertFalse(edits.change!!.succeeded)
    }

    @Test
    fun `nothing is made in a folder the host reads as another`() {
        host.folders += "/w/src"
        host.links["/w/link"] = "/w/src"
        confirm(WorkspaceDialog.Create(target, "/w/link", isDirectory = false), "b.txt")
        assertNotNull(edits.dialogError)
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `renaming a folder takes what is inside along`() {
        host.folders += "/w/src"
        host.put("/w/src/a.txt", "one")
        confirm(WorkspaceDialog.Rename(target, WorkspaceEntry("src", "/w/src", isDirectory = true)), "lib")
        assertEquals(setOf("/w/lib/a.txt"), host.files.keys.toSet())
    }

    @Test
    fun `a save that landed without an answer counts as saved and is sent once`() {
        val editor = open()
        editor.type("two")
        host.onPost = { _, apply -> apply(); refuse(504, "may still finish") }
        save(editor)
        waitUntil("the editor closes") { edits.editor == null }
        assertEquals(1, host.posts.size)
        assertEquals("two", hosted())
    }

    @Test
    fun `a save that lands late is asked about, never written over`() {
        val editor = open()
        editor.type("two")
        host.onPost = { _, _ -> refuse(504, "may still finish") }
        save(editor)
        assertNotNull(editor.error)
        assertEquals(1, host.posts.size)

        host.onPost = null
        host.put(note.path, "two")
        editor.type("three")
        save(editor)
        assertNotNull(editor.conflict)
        assertEquals("two", hosted())
    }

    @Test
    fun `an unreadable yes and one without a date are checked against the host`() {
        listOf("<html>", """{"ok":true}""").forEach { body ->
            host.posts.clear()
            val editor = open()
            editor.type("two")
            host.onPost = { _, apply -> apply(); answer(body) }
            save(editor)
            waitUntil("the editor closes") { edits.editor == null }
            assertEquals(1, host.posts.size)
        }
    }

    @Test
    fun `a host that went away keeps the text`() {
        val editor = open()
        editor.type("two")
        host.onPost = { _, _ -> host.readsFail = true; refuse(502, "down") }
        save(editor)
        assertNotNull(editor.error)
        assertTrue(editor.hasChanges)
        assertEquals("two", editor.text.text.toString())
        assertEquals(1, host.posts.size)
    }

    @Test
    fun `a file that is gone is said, not made again`() {
        val editor = open()
        editor.type("two")
        host.files.clear()
        save(editor)
        assertEquals("This file is no longer on your Hermes host.", editor.error)
        assertTrue(host.files.isEmpty())
        assertTrue(editor.hasChanges)
    }

    @Test
    fun `a refusal shows the host's words`() {
        val editor = open()
        editor.type("two")
        host.onPost = { _, _ -> refuse(403, "Hermes can't write this file") }
        save(editor)
        assertEquals("Hermes can't write this file", editor.error)
        assertEquals("two", editor.text.text.toString())
        assertEquals(1, host.posts.size)
    }

    @Test
    fun `words typed during a save stay open, a second save waits and nothing closes`() {
        val editor = open()
        editor.type("two")
        val release = CountDownLatch(1)
        host.onPost = { _, apply -> release.await(10, TimeUnit.SECONDS); apply() }
        edits.save()
        edits.save()
        assertTrue(editor.saving)
        edits.closeEditor()
        edits.closeEditor(discarding = true)
        assertNotNull(edits.editor)
        editor.type("two and more")
        release.countDown()
        waitUntil("the save settles") { !editor.saving }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, host.posts.size)
        assertEquals("two", hosted())
        assertNotNull(edits.editor)
        assertTrue(editor.hasChanges)
        host.onPost = null
        save(editor)
        assertEquals("two and more", hosted())
    }

    @Test
    fun `a save that finishes late leaves the next file and its draft open`() {
        val editor = open()
        host.put("/w/b.txt", "bee")
        val next = WorkspaceEntry("b.txt", "/w/b.txt", isDirectory = false, size = 3, modified = host.files["/w/b.txt"]!!.modified)
        editor.type("two")
        edits.changeSeen()
        // The cache is busy, so the save can't drop its old copy yet.
        synchronized(cache) {
            save(editor)
            edits.closeEditor()
            edits.closeViewer()
            edits.view(next, target)
            edits.edit()
            waitUntil("the next editor opens") { edits.editor != null }
            edits.editor!!.type("bee, drafted")
        }
        waitUntil("the save finishes") { edits.change != null && !edits.preparing }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("two", hosted())
        assertEquals("b.txt", edits.viewing!!.entry.name)
        assertEquals("b.txt", edits.editor!!.entry.name)
        assertEquals("bee, drafted", edits.editor!!.text.text.toString())
        assertTrue(edits.editor!!.hasChanges)
    }

    @Test
    fun `a new file opens even when the host doesn't describe it`() {
        host.onPost = { _, apply -> apply(); answer("""{"ok":true}""") }
        cache.store("default", "/w/new.md", preview)
        confirm(WorkspaceDialog.Create(target, "/w", isDirectory = false), "new.md")
        assertNull(cache.loadAny("default", "/w/new.md"))
        waitUntil("the editor opens") { edits.editor != null }
        assertEquals("/w/new.md", edits.editor!!.entry.path)
    }

    @Test
    fun `deleting a folder doesn't wait for its cached copies`() {
        host.folders += "/w/src"
        cache.store("default", "/w/src/a.txt", preview)
        // Another read holds the cache.
        synchronized(cache) {
            confirm(WorkspaceDialog.Delete(target, WorkspaceEntry("src", "/w/src", isDirectory = true)))
            assertNull(edits.dialog)
            assertTrue(edits.change!!.succeeded)
        }
        waitUntil("the copies go") { cache.loadAny("default", "/w/src/a.txt") == null }
    }

    @Test
    fun `leaving with changes asks and leaving without them doesn't`() {
        val editor = open()
        editor.type("two")
        edits.closeEditor()
        assertTrue(editor.confirmsDiscard)
        assertNotNull(edits.editor)
        edits.closeEditor(discarding = true)
        assertNull(edits.editor)
        edits.edit()
        waitUntil("the editor opens") { edits.editor != null }
        edits.closeEditor()
        assertNull(edits.editor)
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `a new file opens in the editor`() {
        confirm(WorkspaceDialog.Create(target, "/w", isDirectory = false), " new.md ")
        waitUntil("the editor opens") { edits.editor != null }
        assertEquals("/w/new.md", edits.editor!!.entry.path)
        assertEquals("", host.files["/w/new.md"]!!.text)
    }

    @Test
    fun `a taken name keeps the question open and replaces nothing`() {
        host.put(note.path, "one")
        host.put("/w/b.txt", "other")
        confirm(WorkspaceDialog.Rename(target, note), "b.txt")
        assertNotNull(edits.dialog)
        assertEquals("Something with that name is already there", edits.dialogError)
        assertEquals("other", host.files["/w/b.txt"]!!.text)
        assertNotNull(edits.change)
    }

    @Test
    fun `an unchanged or invalid name sends nothing`() {
        edits.ask(WorkspaceDialog.Rename(target, note))
        edits.confirm("a/b")
        assertNotNull(edits.dialog)
        edits.confirm(" a.txt ")
        assertNull(edits.dialog)
        assertTrue(host.posts.isEmpty())
    }

    @Test
    fun `a delete without an answer is sent once, said and read again`() {
        host.put(note.path, "one")
        host.onPost = { _, _ -> refuse(504, "may still finish") }
        confirm(WorkspaceDialog.Delete(target, note))
        assertEquals(listOf("delete"), host.actions())
        assertNull(edits.dialog)
        assertNotNull(edits.notice)
        assertEquals("/w", edits.change!!.root)
        assertFalse(edits.change!!.succeeded)
    }

    @Test
    fun `renaming or deleting the viewed file closes its viewer`() {
        host.put(note.path, "one")
        edits.view(note, target)
        confirm(WorkspaceDialog.Rename(target, note), "b.txt")
        assertNull(edits.viewing)
        val renamed = WorkspaceEntry("b.txt", "/w/b.txt", isDirectory = false)
        edits.view(renamed, target)
        confirm(WorkspaceDialog.Delete(target, WorkspaceEntry("w", "/w", isDirectory = true)))
        assertNull(edits.viewing)
    }

    @Test
    fun `another dashboard's cached copies are left alone`() {
        host.put(note.path, "one")
        cache.store("default", note.path, preview)
        dashboard = "office"
        confirm(WorkspaceDialog.Delete(target, note))
        assertEquals("old", cache.loadAny("default", note.path)?.text)
        assertTrue(host.files.isEmpty())
    }

    @Test
    fun `an entry whose path or folder the plugin would strip can't be changed`() {
        assertTrue(target.canChange(note))
        listOf("/w/a.txt ", "/w/dir /a.txt").forEach {
            assertFalse(it, target.canChange(WorkspaceEntry("a.txt", it, isDirectory = false)))
        }
        assertFalse(WorkspaceTarget(host.api, "home", "default", "/w ").canChange(note))
    }
}
