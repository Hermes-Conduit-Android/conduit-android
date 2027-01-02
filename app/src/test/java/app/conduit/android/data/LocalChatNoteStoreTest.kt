package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesNotice
import app.conduit.android.proto.Role
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalChatNoteStoreTest {

    private lateinit var root: File
    private lateinit var store: LocalChatNoteStore

    @Before fun setUp() {
        root = Files.createTempDirectory("local-chat-notes-test").toFile()
        store = LocalChatNoteStore(root)
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun note(
        id: String,
        content: String,
        timestamp: Double,
        sessionId: String = "chat-1",
        profile: String = "default",
        displayKind: String? = "conduit.notice.info",
        detail: String? = null,
    ) = LocalChatNote(
        id = id,
        profile = profile,
        sessionId = sessionId,
        timestamp = timestamp,
        content = content,
        displayKind = displayKind,
        detail = detail,
    )

    @Test
    fun `keyed notice upsert updates content detail and level in place keeping timestamp`() {
        val id = HermesNotice.rowId("credits.usage", "chat-1")
        store.upsert("https://dash.example", note(id, "Old", timestamp = 10.0, displayKind = "conduit.notice.info"))
        store.upsert(
            "https://dash.example",
            note(
                id,
                "New text",
                timestamp = 20.0,
                displayKind = "conduit.notice.warn",
                detail = "Longer detail",
            ),
        )

        val records = store.load("https://dash.example")
        assertEquals(1, records.size)
        val saved = records.single()
        assertEquals(id, saved.id)
        assertEquals("New text", saved.content)
        assertEquals("Longer detail", saved.detail)
        assertEquals("conduit.notice.warn", saved.displayKind)
        assertEquals(10.0, saved.timestamp, 0.0)
    }

    @Test
    fun `clear removes per-chat keyed notice and everyChat removes across chats`() {
        val dashboard = "https://dash.example"
        val key = "credits.usage"
        val chat1 = HermesNotice.rowId(key, "chat-1")
        val chat2 = HermesNotice.rowId(key, "chat-2")
        val other = HermesNotice.rowId("other.key", "chat-1")
        val oneOff = "slash-notice-one-off"
        store.upsert(dashboard, note(chat1, "Chat 1", 1.0, sessionId = "chat-1"))
        store.upsert(dashboard, note(chat2, "Chat 2", 2.0, sessionId = "chat-2"))
        store.upsert(dashboard, note(other, "Other", 3.0, sessionId = "chat-1"))
        store.upsert(dashboard, note(oneOff, "One off", 4.0, displayKind = null))

        store.removeByKey(dashboard, key, setOf("chat-1"), everyChat = false)
        assertEquals(listOf(chat2, other, oneOff).toSet(), store.load(dashboard).map { it.id }.toSet())

        store.upsert(dashboard, note(chat1, "Chat 1 again", 5.0, sessionId = "chat-1"))
        store.removeByKey(dashboard, key, chatIds = null, everyChat = true)
        assertEquals(listOf(other, oneOff).toSet(), store.load(dashboard).map { it.id }.toSet())
        // Another dashboard keeps its own notes.
        store.upsert("https://other.example", note(chat1, "Other dashboard", 6.0))
        assertEquals(1, store.load("https://other.example").size)
    }

    @Test
    fun `mergeInto places notices chronologically without reordering or duplicating`() {
        val dashboard = "https://dash.example"
        val own = setOf("chat-1")
        store.upsert(dashboard, note("slash-notice-chat-1-a", "Between", 15.0))
        store.upsert(dashboard, note("slash-notice-chat-1-b", "Before 30", 25.0))
        store.upsert(dashboard, note("slash-notice-chat-1-c", "Latest", 35.0))
        store.upsert(dashboard, note("h1", "Same id", 5.0))
        store.upsert(dashboard, note("slash-notice-chat-1-d", "Already there", 18.0))
        store.upsert(dashboard, note("slash-notice-chat-1-e", "Other profile", 19.0, profile = "work"))
        store.upsert(dashboard, note("slash-notice-chat-1-f", "Other session", 21.0, sessionId = "chat-2"))

        val history = listOf(
            ChatMessage("h1", Role.User, "first", timestamp = 10.0),
            ChatMessage("h2", Role.User, "second", timestamp = 20.0),
            ChatMessage("h3", Role.Assistant, "untimed", timestamp = null),
            ChatMessage("h4", Role.System, "Already there", timestamp = 30.0),
            ChatMessage("h5", Role.Assistant, "end", timestamp = 40.0),
        )

        val merged = store.mergeInto(dashboard, "default", own, history)
        assertEquals(
            listOf("first", "Between", "second", "untimed", "Before 30", "Already there", "Latest", "end"),
            merged.map { it.text },
        )
        // History rows keep their own relative order.
        assertEquals(
            listOf("h1", "h2", "h3", "h4", "h5"),
            merged.filter { it.id in setOf("h1", "h2", "h3", "h4", "h5") }.map { it.id },
        )
        val between = merged.first { it.id == "slash-notice-chat-1-a" }
        assertEquals(Role.System, between.role)
        assertEquals("conduit.notice.info", between.displayKind)
    }

    @Test
    fun `null or non-positive history timestamps never anchor placement`() {
        val dashboard = "https://dash.example"
        store.upsert(dashboard, note("slash-notice-chat-1-a", "After", 5.0))
        val history = listOf(
            ChatMessage("h0", Role.User, "zero", timestamp = 0.0),
            ChatMessage("h1", Role.User, "negative", timestamp = -1.0),
            ChatMessage("h2", Role.Assistant, "null", timestamp = null),
            ChatMessage("h3", Role.Assistant, "timed", timestamp = 10.0),
        )
        val merged = store.mergeInto(dashboard, "default", setOf("chat-1"), history)
        assertEquals(listOf("zero", "negative", "null", "After", "timed"), merged.map { it.text })
    }

    @Test
    fun `wipe on dashboard removal and sign out clears stored notes`() {
        val one = "https://one.example"
        val two = "https://two.example"
        store.upsert(one, note("slash-notice-chat-1-a", "One", 1.0))
        store.upsert(two, note("slash-notice-chat-2-b", "Two", 2.0))

        store.wipeDashboard(one)
        assertTrue(store.load(one).isEmpty())
        assertEquals(1, store.load(two).size)

        store.upsert(one, note("slash-notice-chat-1-a", "One again", 3.0))
        store.wipeAll()
        assertTrue(store.load(one).isEmpty())
        assertTrue(store.load(two).isEmpty())
    }

    @Test
    fun `ChatCache wipes local notes with its dashboard and sign out`() {
        val cache = ChatCache(root)
        val dashboard = "https://one.example"
        cache.localNotes.upsert(dashboard, note("slash-notice-chat-1-a", "One", 1.0))
        cache.wipeDashboard(dashboard)
        assertTrue(cache.localNotes.load(dashboard).isEmpty())

        cache.localNotes.upsert(dashboard, note("slash-notice-chat-1-a", "One", 1.0))
        cache.wipeAll()
        assertTrue(cache.localNotes.load(dashboard).isEmpty())
    }

    @Test
    fun `corrupt json recovers cleanly and unknown keys are ignored`() {
        val dashboard = "https://corrupt.example"
        val dir = File(root, ChatCache.scopeKey(dashboard)).apply { mkdirs() }
        val file = File(dir, "local-notes.json")
        file.writeText("{not valid json")
        assertTrue(store.load(dashboard).isEmpty())
        assertFalse(file.exists())

        file.parentFile?.mkdirs()
        file.writeText("""[{"id":"slash-notice-c-k","profile":"default","sessionId":"c","timestamp":5.0,"content":"Hi","futureField":42}]""")
        val loaded = store.load(dashboard)
        assertEquals(1, loaded.size)
        assertEquals("Hi", loaded.single().content)

        store.remove(dashboard, "slash-notice-c-k")
        assertFalse(file.exists())
        assertFalse(dir.exists())
    }

    @Test
    fun `a dashboard keeps hundreds of notes, long ones too`() {
        val dashboard = "https://many.example"
        repeat(400) { store.upsert(dashboard, note("slash-notice-chat-1-$it", "x".repeat(1_000), it.toDouble())) }
        assertEquals(400, store.load(dashboard).size)
    }

    @Test
    fun `enforces maxNotes and maxBytes on encoded json while keeping newest note`() {
        val dashboard = "https://cap.example"
        val file = File(File(root, ChatCache.scopeKey(dashboard)), "local-notes.json")
        // Measure two encoded notes on disk so maxBytes fits exactly two records and drops a third.
        val probe = LocalChatNoteStore(root, maxNotes = 10, maxBytes = LocalChatNoteStore.MAX_BYTES)
        val first = note("slash-notice-chat-1-a", "1234567890", 1.0)
        val second = note("slash-notice-chat-1-b", "abcdefghij", 2.0)
        val third = note("slash-notice-chat-1-c", "klmnopqrst", 3.0)
        probe.upsert(dashboard, first)
        probe.upsert(dashboard, second)
        val twoNoteBytes = file.length().toInt()
        probe.wipeDashboard(dashboard)

        val small = LocalChatNoteStore(root, maxNotes = 3, maxBytes = twoNoteBytes)
        small.upsert(dashboard, first)
        small.upsert(dashboard, second)
        small.upsert(dashboard, third)
        assertEquals(listOf("slash-notice-chat-1-b", "slash-notice-chat-1-c"), small.load(dashboard).map { it.id })
        assertTrue(file.length() <= twoNoteBytes)

        // Even a single note larger than maxBytes is retained as the newest entry.
        small.upsert(dashboard, note("slash-notice-chat-1-huge", "x".repeat(twoNoteBytes), 4.0))
        assertEquals(listOf("slash-notice-chat-1-huge"), small.load(dashboard).map { it.id })
    }

    @Test
    fun `notes an older build filed under the address as typed move to the normalized folder`() {
        val typed = "https://Dash.Example/"
        val normalized = "https://dash.example"
        val old = File(root, ChatCache.scopeKey(typed)).apply { mkdirs() }
        File(old, "local-notes.json").writeText(
            """[{"id":"old","profile":"default","sessionId":"chat-1","timestamp":1.0,"content":"old note"}]""",
        )

        store.upsert(typed, note("new", "new note", timestamp = 2.0))
        assertEquals(listOf("old", "new"), store.load(normalized).map { it.id })
        assertFalse(File(old, "local-notes.json").exists())
    }
}
