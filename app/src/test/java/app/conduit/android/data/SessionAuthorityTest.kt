package app.conduit.android.data

import app.conduit.android.net.RpcError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session-authority rename fallback's pure parts (iOS `authorityMutation` :2904). */
class SessionAuthorityTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun frame(text: String) = json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject

    private fun error(code: Int, message: String, data: String? = null) =
        RpcError(code, message, data?.let { json.parseToJsonElement(it) })

    // --- gateway.ready ---

    @Test
    fun `a ready payload naming the session authority is the authority`() {
        val ready = frame("""{"type":"gateway.ready","payload":{"session_authority":true}}""")
        assertTrue(SessionAuthority.isSessionAuthorityReady(ready))
    }

    @Test
    fun `a ready without the authority flag is the dashboard shape`() {
        assertFalse(SessionAuthority.isSessionAuthorityReady(frame("""{"type":"gateway.ready"}""")))
        assertFalse(
            SessionAuthority.isSessionAuthorityReady(
                frame("""{"type":"gateway.ready","payload":{"session_authority":false}}"""),
            ),
        )
        assertFalse(
            SessionAuthority.isSessionAuthorityReady(
                frame("""{"type":"gateway.ready","payload":{"session_authority":"yes"}}"""),
            ),
        )
    }

    // --- exact integers ---

    @Test
    fun `exactLong takes whole JSON numbers only`() {
        assertEquals(3L, SessionAuthority.exactLong(json.parseToJsonElement("3")))
        assertEquals(3L, SessionAuthority.exactLong(json.parseToJsonElement("3.0")))
        assertNull(SessionAuthority.exactLong(json.parseToJsonElement("3.5")))
        assertNull(SessionAuthority.exactLong(json.parseToJsonElement("\"3\"")))
        assertNull(SessionAuthority.exactLong(json.parseToJsonElement("true")))
        assertNull(SessionAuthority.exactLong(json.parseToJsonElement("null")))
        assertNull(SessionAuthority.exactLong(null))
    }

    // --- error classification ---

    @Test
    fun `an unknown method is recognised by code and by message`() {
        assertTrue(SessionAuthority.isUnknownMethod(error(-32601, "anything")))
        assertTrue(
            SessionAuthority.isUnknownMethod(
                error(-1, "unknown method: session.title — not available on this Hermes backend"),
            ),
        )
        assertTrue(SessionAuthority.isUnknownMethod(error(-1, "Method Not Found")))
        assertFalse(SessionAuthority.isUnknownMethod(error(-32000, "session not found")))
    }

    @Test
    fun `shape refusals are the contract checks and the missing verb`() {
        val contract = error(4001, "invalid_params", """{"reason":"invalid_params","fields":["title"]}""")
        assertTrue(SessionAuthority.refusesShape(contract))
        assertTrue(SessionAuthority.refusesShape(error(-32601, "unknown method: session.title")))
        assertTrue(SessionAuthority.refusesShape(error(4000, "invalid params for session.title: title: bad")))
        assertFalse(SessionAuthority.refusesShape(error(4001, "busy", """{"reason":"busy"}""")))
        assertFalse(SessionAuthority.refusesShape(error(-32000, "boom")))
    }

    @Test
    fun `a rename falls back on an unknown method, or a shape refusal on an authority socket`() {
        val unknown = error(-1, "unknown method: session.title")
        assertTrue(SessionAuthority.renameViaAuthority(unknown, speaksAuthority = false))
        assertTrue(SessionAuthority.renameViaAuthority(unknown, speaksAuthority = true))

        val shapeOnly = error(4001, "invalid_params", """{"reason":"invalid_params"}""")
        assertFalse(SessionAuthority.renameViaAuthority(shapeOnly, speaksAuthority = false))
        assertTrue(SessionAuthority.renameViaAuthority(shapeOnly, speaksAuthority = true))

        assertFalse(
            SessionAuthority.renameViaAuthority(error(-32000, "session not found"), speaksAuthority = true),
        )
    }

    @Test
    fun `model switch falls back to authority on use_session_mutation_model or shape refusal`() {
        assertTrue(SessionAuthority.modelViaAuthority(error(4001, "refused", """{"reason":"use_session_mutation_model"}""")))
        assertTrue(SessionAuthority.modelViaAuthority(error(-32000, "use_session_mutation_model: use session.mutate")))
        assertTrue(SessionAuthority.modelViaAuthority(error(-32601, "unknown method: config.set")))
        assertTrue(SessionAuthority.modelViaAuthority(error(4001, "invalid_params", """{"reason":"invalid_params"}""")))
        assertFalse(SessionAuthority.modelViaAuthority(error(-32000, "session not found")))
        assertFalse(SessionAuthority.modelViaAuthority(error(4001, "busy", """{"reason":"busy"}""")))
    }

    @Test
    fun `a revision retry needs its reason and a carried fence`() {
        val conflict = error(
            4090, "revision_conflict",
            """{"reason":"revision_conflict","revision":7}""",
        )
        assertEquals("revision_conflict", SessionAuthority.reason(conflict))
        assertEquals(7L, SessionAuthority.errorRevision(conflict))
        assertNull(SessionAuthority.errorExecutionGeneration(conflict))
        assertTrue(SessionAuthority.isRevisionRetry(conflict))

        val generationOnly = error(
            4090, "stale_generation",
            """{"reason":"stale_generation","execution_generation":2}""",
        )
        assertEquals(2L, SessionAuthority.errorExecutionGeneration(generationOnly))
        assertTrue(SessionAuthority.isRevisionRetry(generationOnly))

        assertFalse(
            SessionAuthority.isRevisionRetry(error(4090, "revision_conflict", """{"reason":"revision_conflict"}""")),
        )
        assertFalse(
            SessionAuthority.isRevisionRetry(error(4090, "boom", """{"reason":"busy","revision":7}""")),
        )
        assertFalse(SessionAuthority.isRevisionRetry(error(4090, "boom")))
    }

    // --- the tracked fences ---

    @Test
    fun `an unknown session expects revision zero`() {
        assertEquals(0L, SessionRevisions().expected("chat-1"))
    }

    @Test
    fun `a fence only moves forward`() {
        val revisions = SessionRevisions()
        revisions.note("chat-1", 5L)
        revisions.note("chat-1", 3L)
        assertEquals(5L, revisions.expected("chat-1"))
        revisions.note("chat-1", 9L)
        assertEquals(9L, revisions.expected("chat-1"))
        revisions.note("", 12L)
        revisions.note(null, 12L)
        revisions.note("chat-1", null)
        assertEquals(9L, revisions.expected("chat-1"))
    }

    @Test
    fun `a snapshot notes its revision under the ids it names and the ids given`() {
        val revisions = SessionRevisions()
        revisions.noteFromResult(
            json.parseToJsonElement("""{"session_id":"live-1","stored_session_id":"stored-1","revision":4}"""),
            "stored-1",
        )
        assertEquals(4L, revisions.expected("live-1"))
        assertEquals(4L, revisions.expected("stored-1"))
        assertEquals(0L, revisions.expected("other"))
    }

    @Test
    fun `a result without a whole revision notes nothing`() {
        val revisions = SessionRevisions()
        revisions.noteFromResult(json.parseToJsonElement("""{"session_id":"live-1"}"""), "live-1")
        revisions.noteFromResult(json.parseToJsonElement("""{"session_id":"live-1","revision":2.5}"""), "live-1")
        revisions.noteFromResult(null, "live-1")
        assertEquals(0L, revisions.expected("live-1"))
    }

    @Test
    fun `clearing forgets every fence`() {
        val revisions = SessionRevisions()
        revisions.noteFromResult(
            buildJsonObject {
                put("session_id", "live-1")
                put("revision", 4L)
            },
            "live-1",
        )
        assertEquals(4L, revisions.expected("live-1"))
        revisions.clear()
        assertEquals(0L, revisions.expected("live-1"))
    }

    // --- execution generation (#136) ---

    @Test
    fun `a stale generation is told apart by its reason and by its message`() {
        val byData = error(4001, "stale_generation", """{"reason":"stale_generation","execution_generation":9}""")
        assertTrue(SessionAuthority.isStaleGeneration(byData))
        assertTrue(SessionAuthority.isStaleGeneration(error(4001, "Stale_Generation")))
        assertFalse(SessionAuthority.isStaleGeneration(error(4001, "invalid_params", """{"reason":"invalid_params"}""")))
        assertFalse(SessionAuthority.isStaleGeneration(error(4000, "invalid params")))
        assertFalse(SessionAuthority.isStaleGeneration(error(-32000, "boom")))
    }

    @Test
    fun `a subscription refusal matches only permission_denied tagged for resume`() {
        assertTrue(
            SessionAuthority.isSubscriptionRequired(
                error(
                    4030,
                    "permission_denied",
                    """{"reason":"permission_denied","field":"subscription","detail":"resume required"}""",
                ),
            ),
        )
        assertFalse(
            SessionAuthority.isSubscriptionRequired(
                error(4030, "permission_denied", """{"reason":"permission_denied"}"""),
            ),
        )
        assertFalse(
            SessionAuthority.isSubscriptionRequired(
                error(
                    4030,
                    "permission_denied",
                    """{"reason":"permission_denied","field":"profile","detail":"resume required"}""",
                ),
            ),
        )
        assertFalse(
            SessionAuthority.isSubscriptionRequired(
                error(
                    4030,
                    "permission_denied",
                    """{"reason":"permission_denied","field":"subscription","detail":"other"}""",
                ),
            ),
        )
        assertFalse(
            SessionAuthority.isSubscriptionRequired(
                error(
                    4030,
                    "other",
                    """{"reason":"other","field":"subscription","detail":"resume required"}""",
                ),
            ),
        )
        assertFalse(SessionAuthority.isSubscriptionRequired(error(4030, "permission_denied")))
    }

    @Test
    fun `a result generation reads top level then info, whole numbers only`() {
        assertEquals(
            7L,
            SessionAuthority.executionGenerationOf(json.parseToJsonElement("""{"execution_generation":7}""")),
        )
        assertEquals(
            8L,
            SessionAuthority.executionGenerationOf(
                json.parseToJsonElement("""{"info":{"execution_generation":8}}"""),
            ),
        )
        assertNull(SessionAuthority.executionGenerationOf(json.parseToJsonElement("""{"execution_generation":"7"}""")))
        assertNull(SessionAuthority.executionGenerationOf(json.parseToJsonElement("""{"execution_generation":7.5}""")))
        assertNull(SessionAuthority.executionGenerationOf(json.parseToJsonElement("""{}""")))
        assertNull(SessionAuthority.executionGenerationOf(null))
    }

    @Test
    fun `an event generation reads the frame first then its payload`() {
        assertEquals(
            11L,
            SessionAuthority.eventExecutionGeneration(
                frame("""{"session_id":"s1","payload":{"execution_generation":11}}"""),
            ),
        )
        assertEquals(
            12L,
            SessionAuthority.eventExecutionGeneration(
                frame("""{"session_id":"s1","execution_generation":12,"payload":{"execution_generation":11}}"""),
            ),
        )
        assertNull(
            SessionAuthority.eventExecutionGeneration(frame("""{"session_id":"s1","payload":{}}""")),
        )
    }

    @Test
    fun `a generation only moves forward and unknown sessions know none`() {
        val generations = SessionGenerations()
        assertNull(generations.known("chat-1"))
        generations.note("chat-1", 5L)
        generations.note("chat-1", 3L)
        assertEquals(5L, generations.known("chat-1"))
        generations.note("", 12L)
        generations.note(null, 12L)
        generations.note("chat-1", null)
        generations.note("chat-1", -1L)
        assertEquals(5L, generations.known("chat-1"))
    }

    @Test
    fun `a snapshot notes its generation under the ids it names and the ids given`() {
        val generations = SessionGenerations()
        generations.noteFromResult(
            json.parseToJsonElement("""{"session_id":"live-1","stored_session_id":"stored-1","execution_generation":4}"""),
            "stored-1",
        )
        assertEquals(4L, generations.known("live-1"))
        assertEquals(4L, generations.known("stored-1"))
        assertNull(generations.known("other"))
        generations.clear()
        assertNull(generations.known("live-1"))
    }
}
