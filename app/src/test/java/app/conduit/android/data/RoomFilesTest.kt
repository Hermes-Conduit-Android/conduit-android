package app.conduit.android.data

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Room files, after iOS GroupRoomFilesTests. */
class RoomFilesTest {
    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject
    private fun file(name: String) = Attachment("id-$name", name, "file:///tmp/$name", "text/plain", AttachmentKind.Document)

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
        assertEquals(
            "a.zip is larger than the 16 MB attachment limit. You can raise the limit in Settings › Chat.",
            RoomFiles.tooLargeMessage(listOf("a.zip"), 256),
        )
        assertEquals(
            "These files are larger than the 16 MB a room with other people's agents can share with them: a, b.",
            RoomFiles.tooLargeMessage(listOf("a", "b"), 256, 16),
        )
    }

    @Test
    fun `timeout grows with the body`() {
        assertEquals(180_000, RoomFiles.timeoutMillis(10))
        assertEquals(1_000_000, RoomFiles.timeoutMillis(64_000_000))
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
        val client = RoomFilesClient(
            request = { path, body, _ ->
                assertEquals(RoomFiles.PATH, path)
                seen += (body["name"] as kotlinx.serialization.json.JsonPrimitive).content
                json("""{"ok":true,"ref_text":"@file:/h/${seen.size}"}""")
            },
            readBytes = { it.name.toByteArray() },
        )
        assertEquals(listOf("@file:/h/1", "@file:/h/2"), client.upload(listOf(file("a.txt"), file("b.txt"))))
        assertEquals(listOf("a.txt", "b.txt"), seen)
        assertEquals("@file:/h/3\n\nhello", client.messageText("  hello ", listOf(file("c.txt"))))
        assertEquals("hello", client.messageText("hello", emptyList()))
    }

    @Test
    fun `unreadable file stops the upload before anything is sent`() = runBlocking {
        var posts = 0
        val client = RoomFilesClient(request = { _, _, _ -> posts++; json("""{"ok":true,"path":"/x"}""") }, readBytes = { null })
        try { client.upload(listOf(file("gone.txt"))); fail() } catch (e: RoomFileFailure.Unreadable) {
            assertEquals("Could not prepare gone.txt for upload.", e.message)
        }
        assertEquals(0, posts)
    }
}
