package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import app.conduit.android.proto.ToolStep
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import javax.crypto.SecretKey
import kotlin.concurrent.thread
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
    private val lately = System.currentTimeMillis() / 1000.0 - 60
    private fun row(id: String) = SessionSummary(id, "Title $id", "preview", lately, "default", false)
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

    @Test
    fun `while the key can't be had nothing is replaced, and note changes are made later`() {
        val cache = sealed()
        val note = LocalChatNote("n1", "default", "s1", 1.0, "first")
        cache.localNotes.upsert(home, note)
        cache.localNotes.upsert(home, note.copy(id = "n2", content = "second"))
        cache.saveTranscript(home, "default", "s1", listOf(message("a1", "newer").copy(timestamp = 9_000.0)))
        cache.setOfflineChats(home, OfflineChats(bots = mapOf("default" to OfflineBot(30))))

        key.available = false
        cache.localNotes.upsert(home, note.copy(id = "n3", content = "third"))
        cache.localNotes.remove(home, "n1")
        assertFalse(cache.saveTranscript(home, "default", "s1", listOf(message("a1", "older").copy(timestamp = 1_000.0))))
        assertNull(cache.offlineChatsOrNull(home))

        key.available = true
        assertEquals(listOf("second", "third"), cache.localNotes.load(home).map { it.content })
        assertEquals(listOf("newer"), cache.loadTranscript(home, "default", "s1")!!.messages.map { it.text })
        assertEquals(setOf("default"), cache.offlineChatsOrNull(home)!!.bots.keys)
    }

    @Test
    fun `note changes that waited for the key don't come back after a wipe`() {
        val cache = sealed()
        val note = LocalChatNote("n1", "default", "s1", 1.0, "first")
        cache.localNotes.upsert(home, note)
        key.available = false
        cache.localNotes.upsert(home, note.copy(id = "n2", content = "second"))
        cache.wipeAll()
        key.available = true
        assertEquals(emptyList<LocalChatNote>(), cache.localNotes.load(home))
        cache.localNotes.upsert(home, note.copy(id = "n3", content = "new"))
        assertEquals(listOf("new"), cache.localNotes.load(home).map { it.content })
    }

    @Test
    fun `a kept logins list that can't be changed is dropped, not left as it was`() {
        val cache = sealed()
        cache.vaults.save(home, "default", VaultSnapshot(emptyList(), emptyList()), cache.vaults.mark())
        assertNotNull(cache.vaults.load(home, "default"))
        key.available = false
        cache.vaults.change(home, "default") { it }
        key.available = true
        assertNull(cache.vaults.load(home, "default"))
    }

    @Test
    fun `note changes that waited for the key also wait for a disk that takes them`() {
        val cache = sealed()
        val note = LocalChatNote("n1", "default", "s1", 1.0, "first")
        cache.localNotes.upsert(home, note)
        key.available = false
        cache.localNotes.upsert(home, note.copy(id = "n2", content = "second"))
        key.available = true
        // A folder where the new file is written first: no write gets through.
        val file = files().single { it.name == "local-notes.json" }
        val inTheWay = File(file.path + ".tmp").apply { mkdirs() }
        File(inTheWay, "x").writeText("x")
        assertEquals(listOf("first"), cache.localNotes.load(home).map { it.content })
        // Made after the ones that wait: "n2" isn't in the file yet.
        cache.localNotes.remove(home, "n2")
        cache.localNotes.upsert(home, note.copy(id = "n3", content = "third"))
        inTheWay.deleteRecursively()
        assertEquals(listOf("first", "third"), cache.localNotes.load(home).map { it.content })
    }

    @Test
    fun `a change under way when everything is wiped leaves nothing behind`() {
        val cache = sealed()
        val note = LocalChatNote("n1", "default", "s1", 1.0, "first")
        repeat(40) { round ->
            repeat(20) { cache.localNotes.upsert(home, note.copy(id = "old$it")) }
            val start = CountDownLatch(1)
            val change = thread { start.await(); cache.localNotes.remove(home, "old3") }
            val wipe = thread { start.await(); cache.wipeAll() }
            start.countDown()
            change.join()
            wipe.join()
            assertEquals("round $round", emptyList<File>(), files())
        }
    }

    @Test
    fun `the first note of a dashboard also waits for the key, until that dashboard is wiped`() {
        val cache = sealed()
        val note = LocalChatNote("n1", "default", "s1", 1.0, "first")
        key.available = false
        cache.localNotes.upsert(home, note)
        cache.localNotes.upsert("https://two.example", note)
        cache.wipeDashboard("https://two.example")
        key.available = true
        assertEquals(listOf("first"), cache.localNotes.load(home).map { it.content })
        assertEquals(emptyList<LocalChatNote>(), cache.localNotes.load("https://two.example"))
    }
}
