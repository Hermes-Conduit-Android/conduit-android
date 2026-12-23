package app.conduit.android.ui

import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentKind
import app.conduit.android.data.ChatIds
import app.conduit.android.data.Credentials
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.RpcError
import app.conduit.android.net.SocketState
import app.conduit.android.proto.Role
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Sending files from the composer (plan 2, task 2.3). */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentsTest {

    private val dispatcher = StandardTestDispatcher()
    private val live = "e7d5f071"
    private val stored = "20261201_102828_12a6b6"
    private val ids = ChatIds(live = live, stored = stored)

    @get:Rule val folder = TemporaryFolder()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        HeldSends.clear()
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun document(name: String, text: String = "hello"): Attachment {
        val file = folder.newFile(name)
        file.writeText(text)
        return Attachment(
            id = name,
            name = name,
            uri = file.toURI().toString(),
            mimeType = "text/plain",
            kind = AttachmentKind.Document,
            byteCount = file.length(),
        )
    }

    private fun sizedDocument(name: String, size: Long, byteCount: Long = size): Attachment {
        val file = folder.newFile(name)
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        return Attachment(
            id = name,
            name = name,
            uri = file.toURI().toString(),
            mimeType = "application/octet-stream",
            kind = AttachmentKind.Document,
            byteCount = byteCount,
        )
    }

    @Test
    fun `a document uploads with file attach and its reference leads the prompt`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = document("notes.txt")
        vm.addAttachment(attachment)
        assertEquals(1, vm.attachments.value.size)

        vm.send("look at this")
        advanceUntilIdle()

        val call = conn.attachFileCalls.single()
        assertEquals(live, call.id)
        assertEquals("notes.txt", call.name)
        assertTrue(call.dataUrl.startsWith("data:text/plain;base64,"))
        assertEquals(listOf(live to "@file:/staged/file.txt\n\nlook at this"), conn.sendCalls)
        assertEquals(0, vm.attachments.value.size)
        val row = vm.state.value.messages.last()
        assertEquals(Role.User, row.role)
        assertEquals(listOf(attachment), row.attachments)
    }

    @Test
    fun `an attachment alone can be sent with no words`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        vm.addAttachment(document("a.txt"))

        vm.send("")
        advanceUntilIdle()

        assertEquals(1, conn.attachFileCalls.size)
        assertEquals(listOf(live to "@file:/staged/file.txt"), conn.sendCalls)
    }

    @Test
    fun `a refused upload takes back the row and restores the draft and files`() = runTest {
        val conn = FakeConnection()
        conn.attachFileError = RpcError(5028, "write failed", null)
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = document("a.txt")
        vm.addAttachment(attachment)

        vm.send("look")
        advanceUntilIdle()

        assertEquals("look", vm.composer.value)
        assertEquals(listOf(attachment), vm.attachments.value)
        assertTrue(vm.state.value.messages.isEmpty())
        assertTrue(vm.state.value.error!!.startsWith("Attachment failed:"))
        assertTrue(conn.sendCalls.isEmpty())
    }

    @Test
    fun `offline keeps the words and files in the composer`() = runTest {
        val conn = FakeConnection()
        conn.state.value = SocketState.Closed
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = document("a.txt")
        vm.onComposerChange("look")
        vm.addAttachment(attachment)

        vm.send("look")
        advanceUntilIdle()

        assertEquals("look", vm.composer.value)
        assertEquals(listOf(attachment), vm.attachments.value)
        assertEquals("Attachment failed: Gateway connection is unavailable.", vm.state.value.error)
        assertTrue(conn.attachFileCalls.isEmpty())
        assertTrue(vm.state.value.messages.isEmpty())
    }

    @Test
    fun `a file over the limit is refused and nothing is sent`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = Attachment(
            id = "big",
            name = "clip.mp4",
            uri = File(folder.root, "clip.mp4").toURI().toString(),
            mimeType = "video/mp4",
            kind = AttachmentKind.Video,
            byteCount = 20L * 1024 * 1024,
        )
        vm.addAttachment(attachment)

        vm.send("watch")
        advanceUntilIdle()

        assertEquals(
            "clip.mp4 is larger than the 16 MB attachment limit. You can raise the limit in Settings › Chat.",
            vm.state.value.error,
        )
        assertTrue(conn.attachFileCalls.isEmpty())
        assertTrue(conn.attachImageCalls.isEmpty())
        assertTrue(conn.sendCalls.isEmpty())
        assertEquals("watch", vm.composer.value)
        assertEquals(listOf(attachment), vm.attachments.value)
    }

    @Test
    fun `a twelve megabyte file sends under the sixteen megabyte limit`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = sizedDocument("twelve.bin", 12L * 1024 * 1024)
        vm.addAttachment(attachment)

        vm.send("send it")
        advanceUntilIdle()

        val (id, file, name) = conn.uploadFileCalls.single()
        assertEquals(live, id)
        assertEquals(12L * 1024 * 1024, file.length())
        assertEquals("twelve.bin", name)
        assertTrue(conn.attachFileCalls.isEmpty())
        assertEquals(listOf(live to "@file:/staged/file.txt\n\nsend it"), conn.sendCalls)
        assertTrue(vm.attachments.value.isEmpty())
    }

    @Test
    fun `a file that fits one frame still goes in one`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        vm.addAttachment(sizedDocument("eleven.bin", 11L * 1024 * 1024))

        vm.send("send it")
        advanceUntilIdle()

        assertEquals("eleven.bin", conn.attachFileCalls.single().name)
        assertTrue(conn.uploadFileCalls.isEmpty())
    }

    @Test
    fun `a GIF too large for one frame is uploaded as a file`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        vm.addAttachment(
            sizedDocument("long.gif", 12L * 1024 * 1024).copy(mimeType = "image/gif", kind = AttachmentKind.Image),
        )

        vm.send("watch")
        advanceUntilIdle()

        assertEquals("long.gif", conn.uploadFileCalls.single().third)
        assertTrue(conn.attachImageCalls.isEmpty())
        assertEquals(1, conn.sendCalls.size)
    }

    @Test
    fun `a failed upload keeps what was typed and attached while it ran`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val sent = document("sent.txt")
        val added = document("added.txt")
        conn.attachFileError = RpcError(5028, "write failed", null)
        vm.addAttachment(sent)

        vm.send("first")
        vm.onComposerChange("second")
        vm.addAttachment(added)
        advanceUntilIdle()

        assertEquals("first\nsecond", vm.composer.value)
        assertEquals(listOf(sent, added), vm.attachments.value)
    }

    @Test
    fun `a folder Hermes keeps closed is not read as an expired sign-in`() = runTest {
        val conn = FakeConnection()
        conn.attachFileError = DashboardHttpException(403, "Path outside managed files root")
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        vm.addAttachment(sizedDocument("twelve.bin", 12L * 1024 * 1024))

        vm.send("send it")
        advanceUntilIdle()

        assertEquals("Attachment failed: Path outside managed files root", vm.state.value.error)
    }

    @Test
    fun `a proxy that refuses the size is named and the draft comes back`() = runTest {
        val conn = FakeConnection()
        conn.attachFileError = DashboardHttpException(413, "<html>413 Request Entity Too Large</html>")
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = sizedDocument("twelve.bin", 12L * 1024 * 1024)
        vm.addAttachment(attachment)

        vm.send("send it")
        advanceUntilIdle()

        assertEquals(
            "twelve.bin is larger than your server takes in one upload. " +
                "If Hermes is behind a proxy, raise the proxy's upload limit.",
            vm.state.value.error,
        )
        assertEquals("send it", vm.composer.value)
        assertEquals(listOf(attachment), vm.attachments.value)
        assertTrue(conn.sendCalls.isEmpty())
    }

    @Test
    fun `a file that grew past the limit is refused as too large to send`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = sizedDocument("grew.bin", 20L * 1024 * 1024, byteCount = 12L * 1024 * 1024)
        vm.addAttachment(attachment)

        vm.send("send it")
        advanceUntilIdle()

        assertEquals(
            "grew.bin is larger than the 16 MB attachment limit. You can raise the limit in Settings › Chat.",
            vm.state.value.error,
        )
        assertTrue(conn.attachFileCalls.isEmpty())
        assertTrue(conn.sendCalls.isEmpty())
    }

    @Test
    fun `a file within the limit that cannot be read still says so`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        advanceUntilIdle()
        val attachment = Attachment(
            id = "gone",
            name = "gone.txt",
            uri = File(folder.root, "gone.txt").toURI().toString(),
            mimeType = "text/plain",
            kind = AttachmentKind.Document,
            byteCount = 10,
        )
        vm.addAttachment(attachment)

        vm.send("look")
        advanceUntilIdle()

        assertEquals("Attachment failed: Could not read gone.txt.", vm.state.value.error)
        assertTrue(conn.attachFileCalls.isEmpty())
        assertTrue(conn.sendCalls.isEmpty())
    }

    @Test
    fun `removing a chip deletes its staged copy`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        val attachment = document("gone.txt")
        val file = File(java.net.URI(attachment.uri))
        assertTrue(file.exists())
        vm.addAttachment(attachment)

        vm.removeAttachment(attachment.id)

        assertTrue(vm.attachments.value.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun `a reply picture resolves against the signed-in dashboard`() = runTest {
        val conn = FakeConnection()
        conn.saved = Credentials("https://box:9443", AuthMode.Token("t"))
        val vm = ChatViewModel(conn, ids, ioDispatcher = dispatcher)
        assertEquals(
            "https://box:9443/api/fs/download?path=a.png",
            vm.pictureUrl("/api/fs/download?path=a.png"),
        )
        assertEquals("https://example.com/a.png", vm.pictureUrl("https://example.com/a.png"))
        assertNull(vm.pictureUrl("images/a.png"))
        assertNull(vm.pictureUrl(null))
    }
}
