package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #150: the session list's second line and its source chain. */
class SessionSubtitleTest {

    private fun session(
        preview: String? = "first prompt",
        lastMessagePreview: String? = null,
        model: String? = "model-x",
    ) = SessionSummary(
        id = "s1",
        title = "Chat",
        preview = preview,
        updatedAt = 1.0,
        profile = "default",
        archived = false,
        model = model,
        lastMessagePreview = lastMessagePreview,
    )

    private fun message(
        id: String,
        role: Role,
        text: String,
        pending: Boolean = false,
        displayKind: String? = null,
    ) = ChatMessage(id = id, role = role, text = text, pending = pending, displayKind = displayKind)

    // --- the chain: server newest > saved copy > listing preview > model ---

    @Test
    fun `the server newest-message field wins over every other source`() {
        assertEquals(
            "from the host",
            SessionSubtitle.derive(
                session(lastMessagePreview = "from the host"),
                cachedSnippet = "from the saved copy",
            ),
        )
    }

    @Test
    fun `the saved copy's newest message beats the weeks-old first prompt`() {
        assertEquals(
            "latest reply",
            SessionSubtitle.derive(session(), cachedSnippet = "latest reply"),
        )
    }

    @Test
    fun `an unopened chat falls back to the listing preview, then the model`() {
        assertEquals("first prompt", SessionSubtitle.derive(session()))
        assertEquals("first prompt", SessionSubtitle.derive(session(), cachedSnippet = "  "))
        assertEquals("model-x", SessionSubtitle.derive(session(preview = null)))
        assertNull(SessionSubtitle.derive(session(preview = null, model = null)))
    }

    @Test
    fun `blank server fields fall through instead of blanking the row`() {
        assertEquals(
            "first prompt",
            SessionSubtitle.derive(session(lastMessagePreview = "   "), cachedSnippet = ""),
        )
    }

    @Test
    fun `turning previews off omits the line whatever the sources`() {
        assertNull(
            SessionSubtitle.derive(
                session(lastMessagePreview = "from the host"),
                cachedSnippet = "from the saved copy",
                showPreview = false,
            ),
        )
    }

    // --- picking the newest shown message out of a transcript ---

    @Test
    fun `a page reads as a page and a board's line is dropped, even cut short`() {
        val page = """::page{id="test-habits-67839c"}"""
        val board = """::conduit-board{id="b1"}"""
        assertEquals("Here: 🗂 Page Done", SessionSubtitle.snippet("Here:\n\n$page\n$board\nDone"))
        assertEquals("🗂 Page", SessionSubtitle.snippet("""::preview{html="<p>{a}</p>"} $board"""))
        assertEquals("Here: 🗂 Page", SessionSubtitle.snippet("Here: ${page.dropLast(9)}"))
        assertNull(SessionSubtitle.snippet(board))
        assertEquals("the ::page{} line", SessionSubtitle.snippet("the ::page{} line"))
    }

    @Test
    fun `the newest non-empty user or assistant row is the snippet`() {
        val messages = listOf(
            message("u1", Role.User, "the opening prompt"),
            message("a1", Role.Assistant, "an early reply"),
            message("u2", Role.User, "the latest question"),
        )
        assertEquals("the latest question", SessionSubtitle.fromMessages(messages))
    }

    @Test
    fun `system rows, blanks, held sends and scaffolds at the tail are skipped`() {
        val messages = listOf(
            message("u1", Role.User, "the opening prompt"),
            message("a1", Role.Assistant, "the real latest words"),
            message("a2", Role.Assistant, "   "),
            message("s1", Role.System, "Cron job finished."),
            message("u3", Role.User, "a held send", pending = true),
            message("h1", Role.User, "hidden scaffold", displayKind = "hidden"),
            message("c1", Role.Assistant, "job prompt", displayKind = "cron_job"),
        )
        assertEquals("the real latest words", SessionSubtitle.fromMessages(messages))
    }

    @Test
    fun `a transcript with nothing to show has no snippet`() {
        assertNull(SessionSubtitle.fromMessages(emptyList()))
        assertNull(
            SessionSubtitle.fromMessages(
                listOf(message("s1", Role.System, "only a notice")),
            ),
        )
    }

    // --- shaping ---

    @Test
    fun `whitespace folds to one line and the length is bounded`() {
        assertEquals("one two three", SessionSubtitle.snippet("  one\n two\t\nthree  "))
        val long = SessionSubtitle.snippet("word ".repeat(200))!!
        assertTrue(long.length <= SessionSubtitle.MAX_CHARS + 3)
        assertTrue(long.endsWith("..."))
    }

    @Test
    fun `three hundred characters are kept and the next one is not`() {
        assertEquals("x".repeat(300), SessionSubtitle.snippet("x".repeat(300)))
        assertEquals("x".repeat(300) + "...", SessionSubtitle.snippet("x".repeat(301)))
    }
}
