package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Bots Home's Last reply is the newest thing the bot itself said (issue #481). */
class BotLastReplyTest {
    private val answer = """{"role":"assistant","content":"**Booked** for 7:30.","timestamp":1000}"""

    private fun newest(vararg rows: String) =
        BotLastReply.newestIn(Json.parseToJsonElement(rows.joinToString(",", "[", "]")).jsonArray)

    @Test fun `a scheduled report and the person's own message are passed over`() {
        val report = """{"role":"user","content":"[Cron job \"Water\" report: shown in the chat, no reply asked for]\nAll fine.","timestamp":2000"""
        val reply = BotLastReply("Booked for 7:30.", 1000.0)
        assertEquals(reply, newest(answer, "$report,\"display_kind\":\"internal_notification\"}"))
        assertEquals(reply, newest(answer, "$report}"))
        assertEquals(reply, newest(answer, """{"role":"user","content":"Thanks","timestamp":3000}"""))
    }

    @Test fun `a turn that used tools shows its answer`() {
        val lead = """{"role":"assistant","content":"Let me check.","tool_calls":[{"id":"t1","function":{"name":"calendar","arguments":"{}"}}]}"""
        val tool = """{"role":"tool","tool_call_id":"t1","content":"free"}"""
        assertEquals("Booked for 7:30.", newest(lead, tool, answer)?.text)
        assertEquals("Let me check.", newest(lead, tool)?.text)
    }

    @Test fun `a reply that only draws a board gives way to the words before it`() {
        assertEquals("Booked for 7:30.", newest(answer, """{"role":"assistant","content":"::conduit-board{id=\"b1\"}"}""")?.text)
    }

    @Test fun `nothing said shows nothing`() {
        assertNull(newest())
        assertNull(newest("""{"role":"user","content":"Hello"}""", """{"role":"assistant","content":"hidden","display_kind":"hidden"}"""))
    }
}
