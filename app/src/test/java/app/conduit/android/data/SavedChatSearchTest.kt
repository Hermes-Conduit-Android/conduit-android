package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import app.conduit.android.proto.ToolStep
import java.io.File
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Finding what was said in the chats saved on this phone. Every code and name here is made up. */
class SavedChatSearchTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var cache: ChatCache
    private val home = "https://one.example"
    private val scope = ChatScope(home, "default")

    @Before fun setUp() {
        cache = ChatCache(folder.newFolder("chat-cache"), key = TestChatKey(), clock = { 9_000_000L })
    }

    private fun said(id: String, text: String, at: Double = 100.0, role: Role = Role.User) =
        ChatMessage(id = id, role = role, text = text, timestamp = at)

    private fun save(chat: String, vararg messages: ChatMessage, profile: String = "default", dashboard: String = home) =
        assertTrue(cache.saveTranscript(dashboard, profile, chat, messages.toList()))

    private fun search(query: String, vararg scopes: ChatScope = arrayOf(scope)) = SavedChatSearch.search(cache, scopes.toList(), query)!!
    private fun found(query: String) = search(query).hits.map { it.messageId }
    private fun marked(text: String, query: String) = SavedChatSearch.lines(text, SavedChatSearch.words(query))
        .map { line -> line.marks.map { line.text.substring(it) } }

    @Test
    fun `a code said in the middle of an old chat is found with its chat, date and line`() {
        save(
            "old",
            said("1", "Hello"),
            said("2", "Things to remember:\nThe front door code is **4812**.\nBins go out on Monday.", at = 200.0),
            said("3", "Got it", at = 300.0, role = Role.Assistant),
        )
        save("new", said("9", "What is the weather?", at = 900.0))
        cache.saveList(home, "default", listOf(SessionSummary("old", "Moving in", null, 300.0, "default", false)))

        val results = search("door code")

        val hit = results.hits.single()
        assertEquals("old", hit.sessionId)
        assertEquals("Moving in", hit.title)
        assertEquals("2", hit.messageId)
        assertEquals(200_000L, hit.saidAt)
        assertEquals(9_000_000L, hit.savedAt)
        assertEquals(listOf(MatchLine("The front door code is 4812.", listOf(10..13, 15..18))), hit.lines)
        assertEquals(2, results.chats)
        assertEquals(9_000_000L, results.newestCopy)
    }

    @Test
    fun `no match says so and still says how many chats were searched`() {
        save("a", said("1", "The front door code is 4812"))
        val results = search("garage code")
        assertEquals(emptyList<SavedChatHit>(), results.hits)
        assertEquals(1, results.chats)
        assertFalse(results.hasMore)
    }

    @Test
    fun `a search with no words is no search`() {
        assertNull(SavedChatSearch.search(cache, listOf(scope), "  \u3000 "))
    }

    @Test
    fun `Japanese is found inside a sentence`() {
        save("jp", said("1", "マンションの入口の暗証番号は４８１２です。忘れないでね。"))
        for (query in listOf("暗証番号", "入口", "4812", "番号は4812", "暗証番号　入口")) assertEquals(query, listOf("1"), found(query))
        assertEquals(emptyList<String>(), found("駐車場"))
    }

    @Test
    fun `Chinese, Korean and Thai are found inside a sentence`() {
        save("x", said("1", "大門密碼是4812"), said("2", "현관 비밀번호는 4812예요", at = 101.0), said("3", "รหัสประตูคือ 4812", at = 102.0))
        assertEquals(listOf("1"), found("密碼"))
        assertEquals(listOf("2"), found("비밀번호"))
        assertEquals(listOf("3"), found("ประตู"))
        // A Thai vowel is part of the word, not an accent to ignore.
        assertEquals(emptyList<String>(), found("ประต"  + "ี"))
    }

    @Test
    fun `case, width, accents and curly apostrophes don't matter`() {
        save("a", said("1", "The Café’s Ｗｉ－Ｆｉ is ＧＵＥＳＴ, ask at the ｶﾞﾚｰｼﾞ"))
        for (query in listOf("café's", "CAFE'S", "cafe’s", "guest", "ＧＵＥＳＴ", "ガレージ", "ｶﾞﾚｰｼﾞ", "Cafe\u0301")) {
            assertEquals(query, listOf("1"), found(query))
        }
    }

    @Test
    fun `kana with and without a voicing mark stay different words`() {
        save("a", said("1", "バスのカード"))
        assertEquals(listOf("1"), found("ハ\u3099ス"))
        assertEquals(emptyList<String>(), found("ハス"))
        assertEquals(emptyList<String>(), found("パス"))
    }

    @Test
    fun `every word has to be in the same message, in any order`() {
        save("a", said("1", "The code is 4812"), said("2", "The door is green", at = 101.0), said("3", "A code for the door", at = 102.0))
        assertEquals(listOf("3"), found("door code"))
    }

    @Test
    fun `tool steps, reasoning and notices are not what was said`() {
        save(
            "a",
            ChatMessage("1", Role.Assistant, "Done", reasoning = "secretword", timestamp = 1.0, tools = listOf(ToolStep("t", "secretword", "secretword", "secretword", true))),
            ChatMessage("2", Role.System, "secretword", timestamp = 2.0),
        )
        assertEquals(emptyList<String>(), found("secretword"))
        assertEquals(listOf("1"), found("done"))
    }

    @Test
    fun `only the bots asked for are searched, newest message first`() {
        save("a", said("1", "code one", at = 100.0))
        save("b", said("2", "code two", at = 300.0), profile = "atlas")
        save("c", said("3", "code three", at = 200.0), dashboard = "https://two.example")
        assertEquals(listOf("1"), found("code"))
        val all = search("code", scope, ChatScope(home, "atlas"), ChatScope("https://two.example", "default"))
        assertEquals(listOf("2", "3", "1"), all.hits.map { it.messageId })
        assertEquals(listOf("atlas", "default", "default"), all.hits.map { it.scope.profile })
    }

    @Test
    fun `one long chat shows its newest messages and leaves room for others`() {
        save("long", *Array(20) { said("l$it", "code $it", at = 1_000.0 + it) })
        save("short", said("s", "code", at = 1.0))
        val results = search("code")
        assertEquals(listOf("l19", "l18", "l17", "s"), results.hits.map { it.messageId })
        assertTrue(results.hasMore)
    }

    @Test
    fun `an older build's plain copy is searched before it is sealed`() {
        val root = folder.newFolder("plain")
        ChatCache(root).saveTranscript(home, "default", "a", listOf(said("1", "The door code is 4812")))
        assertEquals("1", SavedChatSearch.search(ChatCache(root, key = TestChatKey()), listOf(scope), "4812")!!.hits.single().messageId)
    }

    @Test
    fun `a search nobody waits for stops`() {
        save("a", said("1", "code"))
        assertThrows(CancellationException::class.java) {
            SavedChatSearch.search(cache, listOf(scope), "code") { throw CancellationException() }
        }
    }

    @Test
    fun `a long line is cut to what is around the word`() {
        val line = SavedChatSearch.lines("あ".repeat(500) + "暗証番号は4812" + "い".repeat(500), listOf("暗証番号")).single()
        assertTrue(line.text.startsWith("…") && line.text.endsWith("…"))
        assertTrue(line.text.length < 130)
        assertEquals("暗証番号", line.text.substring(line.marks.single()))
    }

    @Test
    fun `a cut never splits an emoji`() {
        for (lead in 40..43) {
            val text = "x".repeat(lead) + "😀".repeat(200) + "code" + "😀".repeat(200)
            val shown = SavedChatSearch.lines(text, listOf("code")).single().text.removePrefix("…").removeSuffix("…")
            assertFalse(shown.first().isLowSurrogate())
            assertFalse(shown.last().isHighSurrogate())
        }
    }

    @Test
    fun `marks cover the letters as they were written`() {
        assertEquals(listOf(listOf("Cafe\u0301")), marked("The Cafe\u0301 opens", "café"))
        assertEquals(listOf(listOf("ｶﾞﾚｰｼﾞ")), marked("鍵はｶﾞﾚｰｼﾞにある", "ガレージ"))
        assertEquals(listOf(listOf("㍻")), marked("㍻生まれ", "平成"))
        // Two words over the same letters are one mark.
        assertEquals(listOf(listOf("doorway")), marked("the doorway", "door doorway"))
    }

    @Test
    fun `a word only in a link's address still shows its line`() {
        assertEquals(listOf(listOf("booking")), marked("See [here](https://example.com/booking)", "booking"))
    }

    @Test
    fun `a sealed copy gives back every message as it was said`() {
        val sealed = ChatCache(File(folder.root, "sealed-chats"), key = TestChatKey())
        val said = listOf(
            ChatMessage("1", Role.User, "first line\nsecond\tline", timestamp = 1_700_000_000.5),
            ChatMessage("2", Role.Assistant, "\u001Fodd\u001E marks 🗝️ 暗証番号", timestamp = null),
            ChatMessage("3", Role.Assistant, "last"),
        )
        sealed.saveTranscript("https://one.example", "default", "s", said)
        val read = sealed.lookThrough("https://one.example", "default") { chat, words -> chat.sessionId to words }.single()
        assertEquals("s", read.first)
        assertEquals(listOf("1", "2", "3"), read.second.map { it.messageId })
        assertEquals(listOf(Role.User, Role.Assistant, Role.Assistant), read.second.map { it.role })
        assertEquals(listOf(1_700_000_000.5, null, null), read.second.map { it.timestamp })
        assertEquals(listOf("first line\nsecond\tline", "\u001Fodd  marks 🗝️ 暗証番号", "last"), read.second.map { it.text })
    }

    @Test
    fun `a search nobody waits for also stops among an older build's files`() {
        val plain = ChatCache(File(folder.root, "plain"))
        plain.saveTranscript(home, "default", "s", listOf(ChatMessage("1", Role.User, "code", timestamp = 1.0)))
        assertThrows(CancellationException::class.java) {
            SavedChatSearch.search(plain, listOf(ChatScope(home, "default")), "code") { throw CancellationException() }
        }
    }

    @Test
    fun `a Greek word is found in capitals`() {
        assertTrue(SavedChatSearch.matches("ο κωδικός είναι 4812", SavedChatSearch.words("ΚΩΔΙΚΟΣ")))
    }
}
