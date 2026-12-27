package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import okhttp3.RequestBody
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

/** Room files, after iOS GroupRoomFilesTests. */
class RoomFilesTest {
    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject
    @get:Rule val temp = TemporaryFolder()

    private fun attachment(file: File) = Attachment("id-${file.name}", file.name, file.toURI().toString(), "text/plain", AttachmentKind.Document)
    private fun file(name: String) = attachment(temp.newFile(name).apply { writeText("in $name") })
    private fun sent(body: RequestBody) = json(Buffer().also(body::writeTo).readUtf8())
        .mapValues { (it.value as JsonPrimitive).content }

    @Test
    fun `stored files are exactly room-files upload name`() {
        assertTrue(RoomFiles.isStoredFile("/home/x/.hermes/conduit/room-files/u1/pic.png"))
        assertFalse(RoomFiles.isStoredFile("/home/x/.hermes/conduit/room-files/u1/sub/pic.png"))
        assertFalse(RoomFiles.isStoredFile("/home/x/.hermes/conduit/room-files//pic.png"))
        assertFalse(RoomFiles.isStoredFile("/etc/passwd"))
        assertFalse(RoomFiles.isStoredFile("conduit/room-files/u1/pic.png"))
    }

    @Test
    fun `prompt text puts references above the words`() {
        assertEquals("hi", RoomFiles.promptText("hi", emptyList()))
        assertEquals("@file:a\n@file:b", RoomFiles.promptText("  ", listOf("@file:a", "@file:b")))
        assertEquals("@file:a\n\nlook", RoomFiles.promptText("look", listOf("@file:a")))
    }

    @Test
    fun `staging limit never passes the room cap`() {
        assertEquals(16, RoomFiles.stagingLimit(16))
        assertEquals(50, RoomFiles.stagingLimit(256))
        assertEquals(16, RoomFiles.stagingLimit(256, RoomFiles.capMegabytes(true)))
    }

    @Test
    fun `too large message names the binding cap`() {
        assertTrue(RoomFiles.tooLargeMessage(listOf("a.zip"), 16).contains("Settings"))
        assertEquals("a.zip is larger than the 50 MB a group room takes.", RoomFiles.tooLargeMessage(listOf("a.zip"), 256))
        assertEquals(
            "These files are larger than the 16 MB a room with other people's agents can share with them: a, b.",
            RoomFiles.tooLargeMessage(listOf("a", "b"), 256, 16),
        )
    }

    @Test
    fun `a file as large as the plugin takes goes out in small pieces and fits its body limit`() = runBlocking {
        val size = RoomFiles.MAXIMUM_MEGABYTES * 1024L * 1024
        val large = temp.newFile("large.bin").also { made -> RandomAccessFile(made, "rw").use { it.setLength(size) } }
        var total = 0L
        var largest = 0L
        val client = RoomFilesClient { _, body ->
            object : Sink {
                override fun write(source: Buffer, byteCount: Long) {
                    largest = maxOf(largest, source.size)
                    total += byteCount
                    source.skip(byteCount)
                }
                override fun flush() = Unit
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }.buffer().use(body::writeTo)
            assertEquals(total, body.contentLength())
            json("""{"ok":true,"ref_text":"@file:/h/large.bin"}""")
        }
        assertEquals(listOf("@file:/h/large.bin"), client.upload(listOf(attachment(large))))
        assertTrue("$largest bytes at once", largest <= 64 * 1024)
        // The plugin's ROOM_FILE_MAX_BODY_BYTES.
        assertTrue("$total bytes", total in size..size * 4 / 3 + 64 * 1024)
    }

    @Test
    fun `nothing is sent when a file is over the limit the room has by now`() = runBlocking {
        var posts = 0
        val client = RoomFilesClient { _, _ -> posts++; json("""{"ok":true,"path":"/x"}""") }
        val seventeen = temp.newFile("seventeen.bin").also { made -> RandomAccessFile(made, "rw").use { it.setLength(17L * 1024 * 1024) } }
        val files = listOf(file("small.txt"), attachment(seventeen))
        val refused = runCatching { client.messageText("look", files, RoomFiles.capMegabytes(hasPeerAgents = true)) }.exceptionOrNull()
        assertEquals("seventeen.bin is larger than the 16 MB a room with other people's agents can share with them.", refused?.message)
        assertEquals(0, posts)
        client.messageText("look", files)
        assertEquals(2, posts)
    }

    @Test
    fun `a proxy's limit is named, and another refusal stays as it is`() = runBlocking {
        suspend fun failure(status: Int): Throwable? = runCatching {
            RoomFilesClient { _, _ -> throw DashboardHttpException(status, "") }.upload(listOf(file("$status.zip")))
        }.exceptionOrNull()
        assertEquals(
            "413.zip is larger than your server takes in one upload. If Hermes is behind a proxy, raise the proxy's upload limit.",
            failure(413)?.message,
        )
        assertEquals(507, (failure(507) as DashboardHttpException).status)
    }

    @Test
    fun `reference prefers ref_text then builds from the path`() {
        assertEquals("@file:/h/a.txt", RoomFiles.reference(json("""{"ok":true,"ref_text":" @file:/h/a.txt "}""")))
        assertEquals("@file:/h/a b.txt".replace("/h/a b.txt", "`/h/a b.txt`"), RoomFiles.reference(json("""{"ok":true,"path":"/h/a b.txt"}""")))
        for (bad in listOf("""{"ok":false,"path":"/x"}""", """{"ok":true}""", """{"ok":true,"ref_text":"@file:"}""")) {
            try { RoomFiles.reference(json(bad)); fail(bad) } catch (_: RoomFileFailure.Malformed) {}
        }
    }

    @Test
    fun `upload sends each file in order and keeps the references`() = runBlocking {
        val seen = ArrayList<String>()
        val client = RoomFilesClient { path, body ->
            assertEquals(RoomFiles.PATH, path)
            val fields = sent(body)
            assertEquals(setOf("name", "data_base64"), fields.keys)
            seen += fields.getValue("name")
            assertEquals("in ${seen.last()}", String(Base64.getDecoder().decode(fields.getValue("data_base64"))))
            json("""{"ok":true,"ref_text":"@file:/h/${seen.size}"}""")
        }
        assertEquals(listOf("@file:/h/1", "@file:/h/2"), client.upload(listOf(file("a.txt"), file("b.txt"))))
        assertEquals(listOf("a.txt", "b.txt"), seen)
        assertEquals("@file:/h/3\n\nhello", client.messageText("  hello ", listOf(file("c.txt"))))
        assertEquals("hello", client.messageText("hello", emptyList()))
    }

    @Test
    fun `unreadable file stops the upload before anything is sent`() = runBlocking {
        var posts = 0
        val client = RoomFilesClient { _, _ -> posts++; json("""{"ok":true,"path":"/x"}""") }
        for (unreadable in listOf(File(temp.root, "gone.txt"), temp.newFile("empty.txt"))) {
            try { client.upload(listOf(attachment(unreadable))); fail() } catch (e: RoomFileFailure.Unreadable) {
                assertEquals("Could not prepare ${unreadable.name} for upload.", e.message)
            }
        }
        assertEquals(0, posts)
    }
}
