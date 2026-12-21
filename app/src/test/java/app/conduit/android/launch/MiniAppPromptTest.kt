package app.conduit.android.launch

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MiniAppPromptTest {
    private fun user(id: String, text: String) = ChatMessage(id = id, role = Role.User, text = text)
    private fun bot(id: String, text: String) = ChatMessage(id = id, role = Role.Assistant, text = text)

    @Test
    fun aNewChatTakesTheReplyToItsMessage() {
        assertNull(MiniAppPrompt.replyTo(emptyList(), "q", baseline = null))
        assertNull(MiniAppPrompt.replyTo(listOf(user("1", "q")), "q", baseline = null))
        assertEquals("hi", MiniAppPrompt.replyTo(listOf(user("1", " q "), bot("2", " hi ")), "q", baseline = null))
    }

    @Test
    fun aContinuedChatIgnoresEverythingFromBefore() {
        val before = listOf(user("1", "q"), bot("2", "old answer"))
        val baseline = MiniAppPrompt.Baseline(before.map { it.id }.toSet())
        assertNull(MiniAppPrompt.replyTo(before, "q", baseline))
        assertNull(MiniAppPrompt.replyTo(before + user("3", "q"), "q", baseline))
        assertEquals("new answer", MiniAppPrompt.replyTo(before + user("3", "q") + bot("4", "new answer"), "q", baseline))
    }

    @Test
    fun aLateReplyToATimedOutCallIsNotTheAnswer() {
        // "first" timed out; its reply landed before this call's message, so it never counts.
        val msgs = listOf(user("1", "first"), bot("2", "late"), user("3", "second"))
        assertNull(MiniAppPrompt.replyTo(msgs, "second", MiniAppPrompt.Baseline(setOf("1"))))
        assertEquals("ok", MiniAppPrompt.replyTo(msgs + bot("4", "ok"), "second", MiniAppPrompt.Baseline(setOf("1"))))
    }

    @Test
    fun anotherTurnTypedIntoTheChatIsNeverReturned() {
        val baseline = MiniAppPrompt.Baseline(emptySet())
        val msgs = listOf(user("1", "app q"), user("2", "typed in Conduit"), bot("3", "reply to typed"))
        assertNull(MiniAppPrompt.replyTo(msgs, "app q", baseline))
    }

    @Test
    fun withoutItsOwnMessageThereIsNoAnswer() {
        assertNull(MiniAppPrompt.replyTo(listOf(bot("1", "orphan")), "q", baseline = null))
    }

    @Test
    fun twoNewSubmissionsWithTheSameTextAreAmbiguous() {
        val msgs = listOf(user("1", "q"), bot("2", "first"), user("3", "q"), bot("4", "second"))
        assertNull(MiniAppPrompt.replyTo(msgs, "q", MiniAppPrompt.Baseline(emptySet())))
        // Only the new one counts when the earlier turn was in the baseline.
        assertEquals("second", MiniAppPrompt.replyTo(msgs, "q", MiniAppPrompt.Baseline(setOf("1", "2"))))
    }

    @Test
    fun pagedRawRowsMergeOldestFirstWithoutDuplicateIds() {
        fun row(id: String) = buildJsonObject {
            put("row_id", id)
            put("role", "user")
            put("content", "q")
        }
        val older = listOf(row("1"), row("2"))
        val newer = listOf(row("2"), row("3"))
        val ids = MiniAppPrompt.mergeRows(older, newer).map { (it as JsonObject)["row_id"]!!.jsonPrimitive.content }
        assertEquals(listOf("1", "2", "3"), ids)
    }
}
