package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The `approval` server request, its resume replay and `request.cancel` (approval fix). */
class ApprovalParseTest {

    private fun obj(json: String): JsonObject =
        Json.parseToJsonElement(json.trimIndent()) as JsonObject

    @Test
    fun `an approval server request keeps the queue id the command and its own request id`() {
        val approval = Parse.approval(
            params = obj(
                """
                {"session_id":"e7d5f071","request_id":"req-9","command":"rm -rf /tmp/x",
                 "description":"dangerous command","choices":["once","session","always","deny"]}
                """,
            ),
            sessionId = "e7d5f071",
            serverRequestId = "srq-0a1b2c",
        )!!

        assertEquals("e7d5f071", approval.sessionId)
        assertEquals("req-9", approval.requestId)
        assertEquals("rm -rf /tmp/x", approval.command)
        assertEquals("dangerous command", approval.description)
        assertEquals("srq-0a1b2c", approval.serverRequestId)
        assertEquals(ApprovalStatus.Pending, approval.status)
    }

    @Test
    fun `an approval request without a session is dropped, never shown`() {
        val approval = Parse.approval(
            params = obj("""{"request_id":"req-9","command":"rm -rf /"}"""),
            sessionId = "   ",
            serverRequestId = "srq-0a1b2c",
        )

        assertNull(approval)
    }

    @Test
    fun `a resume pending approval takes the server request open requests lists for it`() {
        val resumed = obj(
            """
            {"session_id":"e7d5f071","running":true,
             "pending_approval":{"request_id":"req-9","command":"rm -rf /tmp/x","description":"danger"},
             "open_requests":[
               {"id":"srq-other","method":"clarify","params":{"session_id":"e7d5f071"}},
               {"id":"srq-0a1b2c","method":"approval","params":{"session_id":"e7d5f071","request_id":"req-9"}}
             ]}
            """,
        )

        val approval = Parse.pendingApproval(resumed)!!

        assertEquals("e7d5f071", approval.sessionId)
        assertEquals("req-9", approval.requestId)
        assertEquals("rm -rf /tmp/x", approval.command)
        assertEquals("danger", approval.description)
        assertEquals("srq-0a1b2c", approval.serverRequestId)
    }

    @Test
    fun `a resume without a pending approval restores no card`() {
        assertNull(Parse.pendingApproval(obj("""{"session_id":"e7d5f071","messages":[]}""")))
    }

    @Test
    fun `request cancel for an approval is a withdrawal`() {
        val event = Parse.event(
            obj(
                """
                {"type":"request.cancel","session_id":"e7d5f071",
                 "payload":{"id":"srq-0a1b2c","method":"approval","reason":"resolved"}}
                """,
            ),
        )

        val withdrawn = event as StreamEvent.ApprovalWithdrawn
        assertEquals("srq-0a1b2c", withdrawn.requestId)
        assertEquals("resolved", withdrawn.reason)
    }

    @Test
    fun `request cancel for another method is not an approval withdrawal`() {
        val event = Parse.event(
            obj(
                """
                {"type":"request.cancel","session_id":"e7d5f071",
                 "payload":{"id":"srq-0a1b2c","method":"terminal.read","reason":"timeout"}}
                """,
            ),
        )

        assertNull(event)
    }

    // --- session authority prompts (#173) ---

    @Test
    fun `a canonical approval request keeps its generation and choices`() {
        val event = Parse.event(
            obj(
                """
                {"type":"approval.request","session_id":"20261212_101500_a1b2c3","payload":{
                  "kind":"approval","prompt_id":"appr-1","execution_generation":7,
                  "command":"rm scratch.txt","description":"delete","choices":["once","deny"]}}
                """,
            ),
        ) as StreamEvent.ApprovalRequest

        assertEquals("appr-1", event.approval.requestId)
        assertEquals(7L, event.approval.executionGeneration)
        assertEquals(listOf("once", "deny"), event.approval.choices)
        assertNull(event.approval.serverRequestId)
    }

    @Test
    fun `a canonical approval without its own generation takes the event frame's`() {
        val event = Parse.event(
            obj(
                """
                {"type":"approval.request","session_id":"20261212_101500_a1b2c3","execution_generation":9,
                 "payload":{"kind":"approval","prompt_id":"appr-1","command":"ls"}}
                """,
            ),
        ) as StreamEvent.ApprovalRequest

        assertEquals(9L, event.approval.executionGeneration)
        assertNull(event.approval.choices)
    }

    @Test
    fun `a tui gateway approval event carries no generation`() {
        val event = Parse.event(
            obj("""{"type":"approval.request","session_id":"e7d5f071","payload":{"request_id":"req-9","command":"ls"}}"""),
        ) as StreamEvent.ApprovalRequest

        assertNull(event.approval.executionGeneration)
    }

    @Test
    fun `approval settled withdraws the card by its prompt id`() {
        val event = Parse.event(
            obj(
                """
                {"type":"approval.settled","session_id":"20261212_101500_a1b2c3",
                 "payload":{"prompt_id":"appr-1","execution_generation":7}}
                """,
            ),
        )

        assertEquals(
            StreamEvent.ApprovalWithdrawn("20261212_101500_a1b2c3", "appr-1", reason = Parse.APPROVAL_SETTLED),
            event,
        )
    }

    @Test
    fun `a canonical resume restores the approval from prompts`() {
        val approval = Parse.pendingApproval(
            obj(
                """
                {"session_id":"20261212_101500_a1b2c3","stored_session_id":"20261212_101500_a1b2c3",
                 "execution_generation":7,"prompts":[
                   {"kind":"clarify","prompt_id":"clar-1","execution_generation":7,"question":"Which?"},
                   {"kind":"approval","prompt_id":"appr-1","execution_generation":7,
                    "command":"rm scratch.txt","description":"delete","choices":["once","session","deny"]}]}
                """,
            ),
        )!!

        assertEquals("20261212_101500_a1b2c3", approval.sessionId)
        assertEquals("appr-1", approval.requestId)
        assertEquals("rm scratch.txt", approval.command)
        assertEquals(7L, approval.executionGeneration)
        assertEquals(listOf("once", "session", "deny"), approval.choices)
    }

    @Test
    fun `a tui gateway resume still restores from pending approval`() {
        val approval = Parse.pendingApproval(
            obj(
                """
                {"session_id":"e7d5f071","pending_approval":{"request_id":"req-9","command":"ls"},"prompts":[]}
                """,
            ),
        )!!

        assertEquals("req-9", approval.requestId)
        assertNull(approval.executionGeneration)
    }
}
