package app.conduit.android.launch

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MiniAppPromptTest {
    private fun reply(id: String, text: String) = ChatMessage(id = id, role = Role.Assistant, text = text)

    @Test
    fun aNewChatTakesItsFirstReply() {
        assertNull(MiniAppPrompt.freshReply(emptyList(), baseline = null))
        assertEquals("hi", MiniAppPrompt.freshReply(listOf(reply("a", " hi ")), baseline = null))
    }

    @Test
    fun aContinuedChatWaitsForAReplyNewerThanTheBaseline() {
        val before = listOf(reply("a", "old answer"))
        val baseline = MiniAppPrompt.Baseline(count = 1, lastId = "a")
        assertNull(MiniAppPrompt.freshReply(before, baseline))
        assertEquals("new answer", MiniAppPrompt.freshReply(before + reply("b", "new answer"), baseline))
    }

    @Test
    fun aContinuedChatWithNoEarlierReplyTakesAny() {
        val baseline = MiniAppPrompt.Baseline(count = 0, lastId = null)
        assertEquals("first", MiniAppPrompt.freshReply(listOf(reply("a", "first")), baseline))
    }
}
