package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports iOS `BotWorkstreamsTests` coverage for `BotWorkCall`. */
class BotWorkCallTest {

    @Test
    fun workToolCallsDrawAsWorkCards() {
        val started = BotWorkCall.parse(
            toolName = "work_start",
            input = """{"title": "Login bug", "instructions": "Find out why"}""",
            output = """{"ok": true, "ref": "W3", "title": "Login bug", "link": "[Open W3](conduit://session/20261101_w3?profile=furina)"}""",
        )!!
        assertEquals(BotWorkCall.Tool.Start, started.tool)
        assertEquals("W3", started.ref)
        assertEquals("Login bug", started.title)
        assertEquals("Find out why", started.text)
        assertEquals("20261101_w3", started.sessionId)
        assertEquals("furina", started.profile)
        assertTrue(started.succeeded)
        assertEquals("Starting work…", started.title(running = true))
        assertEquals("Started W3: Login bug", started.title(running = false))

        // Behind Tool Search the model calls it through tool_call.
        val bridged = BotWorkCall.parse(
            toolName = "tool_call",
            input = """{"name": "work_send", "arguments": {"ref": "w1", "text": "Also the logs"}}""",
            output = null,
        )!!
        assertEquals(BotWorkCall.Tool.Send, bridged.tool)
        assertEquals("W1", bridged.ref)
        assertEquals("Also the logs", bridged.text)
        assertFalse(bridged.succeeded)
        assertNull(bridged.title(running = true))
        assertNull(bridged.title(running = false))

        // A refusal or unreadable/plain-text wrapped output keeps the step's own words.
        val refused = BotWorkCall.parse(
            toolName = "work_stop",
            input = """{"ref": "W9"}""",
            output = """{"ok": false, "error": "no_such_work"}""",
        )!!
        assertNull(refused.title(running = false))

        val unread = BotWorkCall.parse(
            toolName = "work_stop",
            input = """{"ref": "W3"}""",
            output = "Tool failed: bridge closed",
        )!!
        assertNull(unread.title(running = false))

        val wrapped = BotWorkCall.parse(
            toolName = "work_stop",
            input = """{"ref": "W3"}""",
            output = """{"output": "W3 is not running"}""",
        )!!
        assertNull(wrapped.title(running = false))

        // A note to another bot names the bot it told.
        val told = BotWorkCall.parse(
            toolName = "tool_call",
            input = """{"name": "work_tell", "arguments": {"bot": "Nahida", "text": "Built."}}""",
            output = """{"ok": true, "bot": "Nahida", "note": "Told Nahida. It needs no answer."}""",
        )!!
        assertEquals(BotWorkCall.Tool.Tell, told.tool)
        assertEquals("Nahida", told.otherBot)
        assertEquals("Told Nahida", told.title(running = false))
        assertEquals("Built.", told.text)

        assertNull(BotWorkCall.parse(toolName = "terminal", input = """{"command": "ls"}""", output = null))
        assertNull(BotWorkCall.parse(toolName = "tool_call", input = """{"name": "terminal"}""", output = null))
    }

    @Test
    fun workProposeAskedVsAnsweredAndRefused() {
        val asked = BotWorkCall.parse(
            toolName = "work_propose",
            input = """{"text": "Stop W1", "ref": "W1"}""",
            output = """{"ok": true, "id": "P3"}""",
        )!!
        assertEquals("Asked you", asked.title(running = false))
        assertFalse(asked.answered)

        val recorded = BotWorkCall.parse(
            toolName = "tool_call",
            input = """{"name": "work_propose", "arguments": {"id": "P3", "answer": "approved"}}""",
            output = """{"ok": true, "id": "P3", "status": "approved"}""",
        )!!
        assertEquals("Kept your answer", recorded.title(running = false))
        assertTrue(recorded.answered)

        val refused = BotWorkCall.parse(
            toolName = "work_propose",
            input = """{"text": "Stop W1", "ref": "W1"}""",
            output = """{"ok": false, "error": "already_asked"}""",
        )!!
        assertNull(refused.title(running = false))
    }

    @Test
    fun allTwelveToolsCopyAndWrappedArguments() {
        val ok = """{"ok": true}"""

        assertEquals(
            "Started W4",
            BotWorkCall.parse("work_start", """{"ref": "w4"}""", ok)!!.title(running = false),
        )
        assertEquals(
            "Sent to W3",
            BotWorkCall.parse("work_send", """{"ref": "W3"}""", ok)!!.title(running = false),
        )
        assertEquals(
            "Stopped W3",
            BotWorkCall.parse("work_stop", """{"ref": "W3"}""", ok)!!.title(running = false),
        )
        assertEquals(
            "Read W3",
            BotWorkCall.parse("work_read", """{"ref": "W3"}""", ok)!!.title(running = false),
        )
        assertEquals(
            "Closed W3",
            BotWorkCall.parse("work_close", """{"ref": "W3"}""", ok)!!.title(running = false),
        )

        val ask = BotWorkCall.parse("work_ask", """{"bot": "Nahida", "goal": "Check status"}""", ok)!!
        assertEquals("Asking Nahida…", ask.title(running = true))
        assertEquals("Asked Nahida", ask.title(running = false))
        assertEquals("Check status", ask.text)

        assertEquals(
            "Answered A1",
            BotWorkCall.parse("work_reply", """{"ref": "a1"}""", ok)!!.title(running = false),
        )
        assertNull(BotWorkCall.parse("work_list", "{}", ok)!!.title(running = false))
        assertNull(BotWorkCall.parse("work_note", """{"ref": "W1", "text": "hi"}""", ok)!!.title(running = false))
        assertNull(BotWorkCall.parse("work_progress", """{"ref": "W1"}""", ok)!!.title(running = false))

        // Stringified JSON inside tool_call.arguments and JSON string wrapped in answer.result.
        val stringified = BotWorkCall.parse(
            toolName = "tool_call",
            input = """{"name": "WORK_START", "arguments": "{\"title\": \"Deploy\", \"task\": \"Ship it\"}"}""",
            output = """{"result": "{\"ok\": true, \"ref\": \"W7\", \"link\": \"conduit://session/cron%3A123?x=1&profile=bot%3Aa\"}"}""",
        )
        assertNotNull(stringified)
        assertEquals("Started W7: Deploy", stringified!!.title(running = false))
        assertEquals("Ship it", stringified.text)
        assertEquals("cron:123", stringified.sessionId)
        assertEquals("bot:a", stringified.profile)

        // Oversized payloads beyond SCAN_LIMIT return null.
        val oversized = "a".repeat(BotWorkCall.SCAN_LIMIT + 1)
        assertNull(BotWorkCall.parse("work_start", oversized, ok))
        assertNull(BotWorkCall.parse("work_start", "{}", oversized))
    }

    @Test
    fun linkParsingEnforcesConduitSessionLinkTokensAndSupportsMultiParamUrls() {
        // Multi-parameter URL with &profile= after another query param, embedded in markdown or prose.
        val multiParam = "[Open W3](conduit://session/20261101_w3?dashboard=dash-1&profile=furina&x=2)"
        assertEquals("20261101_w3", BotWorkCall.sessionIdInLink(multiParam))
        assertEquals("furina", BotWorkCall.profileInLink(multiParam))

        val angleWrapped = "See <CONDUIT://Session/cron%3A42?foo=bar&profile=nahida-1> now."
        assertEquals("cron:42", BotWorkCall.sessionIdInLink(angleWrapped))
        assertEquals("nahida-1", BotWorkCall.profileInLink(angleWrapped))

        // Malicious, encoded-delimiter, traversal, fragment, space, and overlong tokens are rejected.
        val rejected = listOf(
            "conduit://session/foo%2Fbar",
            "conduit://session/..%2Fsignin",
            "conduit://session/..",
            "conduit://session/.",
            "conduit://session/foo%3Fbar",
            "conduit://session/foo%23bar",
            "conduit://session/20261101_w3#fragment",
            "conduit://session/a%20b",
            "conduit://session/20261101_w3?profile=bot%20a",
            "conduit://session/20261101_w3?profile=bad%2Fprof",
            "conduit://session/20261101_w3?profile=..",
            "conduit://session/${"a".repeat(129)}",
            "conduit://session/20261101_w3?profile=${"p".repeat(129)}",
        )
        for (bad in rejected) {
            assertNull("Expected null sessionId for $bad", BotWorkCall.sessionIdInLink(bad))
            assertNull("Expected null profile for $bad", BotWorkCall.profileInLink(bad))
            val parsed = BotWorkCall.parse(
                toolName = "work_start",
                input = """{"title": "Test"}""",
                output = """{"ok": true, "ref": "W1", "link": "$bad"}""",
            )!!
            assertNull("Expected null parsed sessionId for $bad", parsed.sessionId)
            assertNull("Expected null parsed profile for $bad", parsed.profile)
        }
    }
}
