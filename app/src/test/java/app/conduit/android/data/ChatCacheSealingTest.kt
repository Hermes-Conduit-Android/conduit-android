package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import app.conduit.android.proto.ToolStep
import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A key in memory, in place of the Keystore's. */
internal class TestChatKey : ChatKey {
    var available = true
    private var key: SecretKey? = null
    override fun get(): SecretKey? = if (!available) null else key ?: SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES").also { key = it }
    override fun forget() { key = null }
}

/** The offline copy on disk: sealed, moved over from plain text without a loss, and gone after a wipe. */
class ChatCacheSealingTest {
    @get:Rule val folder = TemporaryFolder()
    private val root by lazy { File(folder.root, "chat-cache") }
    private val key = TestChatKey()
    private val home = "https://one.example"

    private fun sealed() = ChatCache(root, key = key)
    private fun message(id: String, text: String, at: Double = 1.0) = ChatMessage(
        id = id, role = Role.Assistant, text = text, timestamp = at, reasoning = "Thinking of $text",
        tools = listOf(ToolStep("t", "terminal", "ls", "file", true)),
    )
    private fun row(id: String) = SessionSummary(id, "Title $id", "preview", 100.0, "default", false)
    private fun files() = root.walkTopDown().filter { it.isFile }.toList()
    private fun onDisk() = files().joinToString("\n") { it.readText(Charsets.ISO_8859_1) }

    private fun fill(cache: ChatCache) {
        cache.saveList(home, "default", listOf(row("s1")))
        assertTrue(cache.saveTranscript(home, "default", "s1", listOf(message("a1", "The made-up door code is 4812"))))
        cache.localNotes.upsert(home, LocalChatNote("n1", "default", "s1", 1.0, "A made-up note"))
        cache.vaults.save(home, "default", VaultSnapshot(emptyList(), emptyList()), cache.vaults.mark())
    }

    private fun assertFull(cache: ChatCache) {
        assertEquals(listOf(row("s1")), cache.loadList(home, "default")!!.sessions)
        assertEquals(listOf(message("a1", "The made-up door code is 4812")), cache.loadTranscript(home, "default", "s1")!!.messages)
        assertEquals("A made-up note", cache.localNotes.load(home).single().content)
        assertEquals(VaultSnapshot(emptyList(), emptyList()), cache.vaults.load(home, "default"))
        assertEquals("The made-up door code is 4812", cache.latestSnippet(home, "default", "s1"))
    }

    @Test
    fun `nothing saved can be read on disk, and all of it reads back`() {
        fill(sealed())
        assertEquals(4, files().size)
        for (word in listOf("4812", "door", "Title", "note", "session_id", "terminal")) assertFalse(word, word in onDisk())
        assertFull(sealed())
    }

    @Test
    fun `an older build's plain files read at once and are sealed without a loss`() {
        fill(ChatCache(root))
        files().forEach { it.setLastModified(1_000_000L) }
        assertTrue("4812" in onDisk())

        assertFull(sealed())
        val cache = sealed()
        cache.sealOldFiles()

        assertFalse("4812" in onDisk())
        assertTrue(files().all { SealedFiles(key).isSealed(it) })
        // Their age decides which chats go first when there is no more room.
        assertTrue(files().all { it.lastModified() == 1_000_000L })
        assertFull(cache)
        assertFull(sealed())
    }

    @Test
    fun `with no key the old files stay as they are, and nothing new is saved readable`() {
        fill(ChatCache(root))
        val before = onDisk()
        key.available = false
        val cache = sealed()
        cache.sealOldFiles()
        assertEquals(before, onDisk())
        assertFull(cache)

        assertFalse(cache.saveTranscript(home, "default", "s2", listOf(message("b1", "A second secret"))))
        assertEquals(before, onDisk())

        key.available = true
        cache.sealOldFiles()
        assertFull(cache)
        assertFalse("4812" in onDisk())
    }

    @Test
    fun `a sealed file outlives a moment without its key`() {
        fill(sealed())
        key.available = false
        assertNull(sealed().loadTranscript(home, "default", "s1"))
        assertEquals(emptyList<LocalChatNote>(), sealed().localNotes.load(home))
        key.available = true
        assertFull(sealed())
    }

    @Test
    fun `a write cut off half way leaves no readable leftover`() {
        fill(ChatCache(root))
        val leftover = File(root, "chat-x.json.tmp").apply { writeText("The made-up door code is 4812") }
        sealed().sealOldFiles()
        assertFalse(leftover.exists())
    }

    @Test
    fun `a sealed file that was changed or put in another's place is no copy`() {
        val cache = sealed()
        cache.saveTranscript(home, "default", "s1", listOf(message("a1", "one")))
        cache.saveTranscript(home, "default", "s2", listOf(message("b1", "two")))
        val (first, second) = files().sortedBy { it.name }
        second.copyTo(first, overwrite = true)
        val bytes = second.readBytes()
        bytes[bytes.lastIndex - 20] = (bytes[bytes.lastIndex - 20] + 1).toByte()
        second.writeBytes(bytes)

        assertNull(sealed().loadTranscript(home, "default", "s1"))
        assertNull(sealed().loadTranscript(home, "default", "s2"))
        assertEquals(emptyList<File>(), files())
    }

    @Test
    fun `sign out and Delete Saved Chats leave no file and no key`() {
        val cache = sealed()
        fill(cache)
        cache.setOfflineChats(home, OfflineChats(bots = mapOf("default" to OfflineBot(30))))
        val copy = files().first { it.name.startsWith("chat-") }.let { it.name to it.readBytes() }
        val before = key.get()

        cache.wipeAll()

        assertEquals(emptyList<File>(), files())
        assertEquals(OfflineChats(), cache.offlineChats(home))
        assertNotEquals(before, key.get())
        // A block the storage kept can't be opened any more.
        root.mkdirs()
        val kept = File(root, copy.first).apply { writeBytes(copy.second) }
        assertTrue(runCatching { SealedFiles(key).read(kept) }.exceptionOrNull() is SealedFiles.Unreadable)
    }

    @Test
    fun `removing a dashboard turns its offline chats off and leaves another's`() {
        val cache = sealed()
        val on = OfflineChats(bots = mapOf("default" to OfflineBot(30)))
        cache.setOfflineChats(home, on)
        cache.setOfflineChats("https://two.example", on)
        cache.saveFetched(home, "default", row("s1"), shared = false, listOf(message("a1", "one")))

        cache.wipeDashboard(home)

        assertEquals(OfflineChats(), cache.offlineChats(home))
        assertEquals(on, cache.offlineChats("https://two.example"))
        assertEquals(emptyList<Any>(), cache.savedChats(home, "default"))
    }
}
