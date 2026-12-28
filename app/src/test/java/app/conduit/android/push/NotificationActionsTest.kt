package app.conduit.android.push

import com.google.crypto.tink.subtle.ChaCha20Poly1305
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notifier's rules, against sealed pushes made with the fixture key the
 * host's own crypto produced (`fixtures/e2e_vectors.json`), so the buttons and
 * the answers they send can't drift from iOS (`ApprovalNotifications.swift`,
 * `ChatReplyNotifications.swift`).
 */
class NotificationActionsTest {

    private val kid = "0123456789abcdef0123456789abcdef"
    private val secret = NotificationE2E.base64UrlDecoded("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")!!
    private val installationId = "11111111-2222-3333-4444-555555555555"
    private val gatewayId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    private val iat = 1_790_000_000L
    private val now = iat * 1000 + 1_000
    private val dashboardId = "11111111-1111-1111-1111-111111111111"
    private val requestId = "req-1"

    private val record = NotificationE2E.KeyRecord(
        kid = kid,
        secret = secret,
        installationId = installationId,
        gatewayId = gatewayId,
        dashboardId = dashboardId,
        profile = "default",
        createdAt = iat * 1000,
    )

    private val commandText = "deploy --env production"

    private fun decision(
        kind: String = "approval",
        pushAnswers: Boolean = true,
        sessionKey: String? = "sess-1",
        command: String? = commandText,
        sha: String? = NotificationActions.commandSHA(commandText),
        requestId: String? = this.requestId,
    ): JsonObject = buildJsonObject {
        put("kind", kind)
        put("push_answers", pushAnswers)
        sessionKey?.let { put("session_key", it) }
        command?.let { put("command", it) }
        sha?.let { put("command_sha", it) }
        requestId?.let { put("request_id", it) }
        put("description", "Deploy to production?")
    }

    private fun approvalContent(pushDecision: JsonObject = decision()): JsonObject = buildJsonObject {
        put("title_label", "approval.needed")
        put("title", "Approve the deploy")
        put("body", "Deploy to production?")
        put("profile", "work")
        put("profile_name", "Cortana")
        put("session_id", "s-456")
        put("stored_session_id", "durable-456")
        put("decision", pushDecision)
    }

    private fun sealedApproval(pushDecision: JsonObject = decision()): JsonObject =
        sealedPush(approvalContent(pushDecision))

    /** One sealed push, as the notifier's `e2e.py` writes it (z=0). */
    private fun sealedPush(content: JsonObject, type: String = "approval.needed"): JsonObject {
        val msg = "m-1"
        val tok = "0123456789abcdef"
        val aad = NotificationE2E.pushAad(
            kid = kid,
            installationId = installationId,
            gatewayId = gatewayId,
            msg = msg,
            type = type,
            iat = iat,
            tok = tok,
            z = 0,
            requestId = requestId,
        )
        val sealed = ChaCha20Poly1305(NotificationE2E.keys(secret).push)
            .encrypt(content.toString().toByteArray(Charsets.UTF_8), aad)
        val envelope = buildJsonObject {
            put("v", 1)
            put("kid", kid)
            put("msg", msg)
            put("iat", iat)
            put("tok", tok)
            put("z", 0)
            put("req", requestId)
            put("n", NotificationE2E.base64Url(sealed.copyOfRange(0, 12)))
            put("ct", NotificationE2E.base64Url(sealed.copyOfRange(12, sealed.size)))
        }
        return buildJsonObject {
            put("conduit", buildJsonObject { put("type", type) })
            put("conduit_e2e", envelope)
        }
    }

    private fun plaintextApproval(pushDecision: JsonObject = decision()): JsonObject = buildJsonObject {
        put(
            "conduit",
            buildJsonObject {
                put("type", "approval.needed")
                put("dashboard_id", dashboardId)
                put("profile", "work")
                put("stored_session_id", "durable-456")
                put("session_id", "s-456")
                put("decision", pushDecision)
            },
        )
    }

    // --- category ---

    @Test
    fun `an approval with the shown command offers approve only when verified and previewed`() {
        val answerable = decision()
        assertEquals(
            NotificationActions.approvalCategory,
            NotificationActions.category("approval.needed", answerable, verified = true, showsPreviews = true),
        )
        assertEquals(
            NotificationActions.rejectOnlyCategory,
            NotificationActions.category("approval.needed", answerable, verified = true, showsPreviews = false),
        )
        assertEquals(
            NotificationActions.rejectOnlyCategory,
            NotificationActions.category("approval.needed", answerable, verified = false, showsPreviews = true),
        )
    }

    @Test
    fun `no command, a sha mismatch, or too long is reject only`() {
        val none = decision(command = null, sha = null)
        val mismatch = decision(sha = NotificationActions.commandSHA("something else"))
        val tooLong = decision(command = "a".repeat(601), sha = NotificationActions.commandSHA("a".repeat(601)))
        listOf(none, mismatch, tooLong).forEach { pushDecision ->
            assertEquals(
                NotificationActions.rejectOnlyCategory,
                NotificationActions.category("approval.needed", pushDecision, verified = true, showsPreviews = true),
            )
        }
        assertEquals(
            NotificationActions.approvalCategory,
            NotificationActions.category(
                "approval.needed",
                decision(command = "a".repeat(600), sha = NotificationActions.commandSHA("a".repeat(600))),
                verified = true,
                showsPreviews = true,
            ),
        )
    }

    @Test
    fun `only an answerable approval push has a category`() {
        assertNull(NotificationActions.category("response.ready", decision(), true, true))
        assertNull(NotificationActions.category("approval.needed", decision(pushAnswers = false), true, true))
        assertNull(NotificationActions.category("approval.needed", decision(kind = "clarify"), true, true))
        assertNull(NotificationActions.category("approval.needed", null, true, true))
    }

    @Test
    fun `the body puts the command under the description`() {
        assertEquals(
            "Deploy to production?\n\ndeploy --env production",
            NotificationActions.body("Deploy to production?", commandText),
        )
        assertEquals(commandText, NotificationActions.body("  ", commandText))
    }

    // --- reply ---

    @Test
    fun `reply is offered for a chat's reply outside a room`() {
        assertTrue(NotificationActions.offersReply("response.ready", "s-1", null))
        assertTrue(NotificationActions.offersReply("response.ready", " s-1 ", "  "))
        assertFalse(NotificationActions.offersReply("response.ready", "s-1", "room-1"))
        assertFalse(NotificationActions.offersReply("response.ready", "  ", null))
        assertFalse(NotificationActions.offersReply("approval.needed", "s-1", null))
    }

    @Test
    fun `reply words are trimmed and blank means none`() {
        assertEquals("hello", NotificationActions.replyText("  hello \n"))
        assertNull(NotificationActions.replyText(" \n "))
        assertNull(NotificationActions.replyText(null))
    }

    @Test
    fun `a room id is read from the routing's room`() {
        val routing = buildJsonObject {
            put("room", buildJsonObject { put("id", "room-1") })
        }
        assertEquals("room-1", NotificationActions.roomId(routing))
        assertNull(NotificationActions.roomId(buildJsonObject { put("session_id", "s-1") }))
    }

    // --- the answer target ---

    @Test
    fun `a verified approval answers once with the session and command sha`() {
        val seen = MemorySeenStore()
        val target = NotificationActions.approvalAnswerTarget(
            payload = sealedApproval(),
            approve = true,
            records = listOf(record),
            knownGatewayIds = emptySet(),
            keysProvisioned = true,
            seen = seen,
            now = now,
        )
        assertNotNull(target)
        assertEquals("sess-1", target!!.sessionId)
        assertEquals(dashboardId, target.dashboardId)
        assertEquals(gatewayId, target.gatewayId)
        assertEquals("work", target.profile)
        assertEquals(NotificationActions.commandSHA(commandText), target.commandSha)

        val body = target.body(approve = true)
        assertEquals("sess-1", body.text("session_id"))
        assertEquals("once", body.text("choice"))
        assertEquals(NotificationActions.commandSHA(commandText), body.text("command_sha"))

        // The same sealed push never answers twice.
        assertNull(
            NotificationActions.approvalAnswerTarget(
                payload = sealedApproval(), approve = true, records = listOf(record),
                knownGatewayIds = emptySet(), keysProvisioned = true, seen = seen, now = now,
            ),
        )
    }

    @Test
    fun `reject answers a verified push that showed no command`() {
        val withoutCommand = decision(command = null, sha = null)
        assertNull(
            NotificationActions.approvalAnswerTarget(
                payload = sealedApproval(withoutCommand), approve = true, records = listOf(record),
                knownGatewayIds = emptySet(), keysProvisioned = true, seen = MemorySeenStore(), now = now,
            ),
        )
        val target = NotificationActions.approvalAnswerTarget(
            payload = sealedApproval(withoutCommand), approve = false, records = listOf(record),
            knownGatewayIds = emptySet(), keysProvisioned = true, seen = MemorySeenStore(), now = now,
        )
        assertNotNull(target)
        assertNull(target!!.commandSha)
        val body = target.body(approve = false)
        assertEquals("deny", body.text("choice"))
        assertNull(body["command_sha"])
    }

    @Test
    fun `a keyless plaintext approval answers reject only`() {
        val seen = MemorySeenStore()
        val reject = NotificationActions.approvalAnswerTarget(
            payload = plaintextApproval(),
            approve = false,
            records = emptyList(),
            knownGatewayIds = emptySet(),
            keysProvisioned = false,
            seen = seen,
            now = now,
        )
        assertNotNull(reject)
        assertEquals("sess-1", reject!!.sessionId)
        assertNull(reject.commandSha)
        assertNull(
            NotificationActions.approvalAnswerTarget(
                payload = plaintextApproval(), approve = true, records = emptyList(),
                knownGatewayIds = emptySet(), keysProvisioned = false, seen = seen, now = now,
            ),
        )
    }

    @Test
    fun `a push that does not verify answers nothing`() {
        assertNull(
            NotificationActions.approvalAnswerTarget(
                payload = sealedApproval(), approve = false, records = emptyList(),
                knownGatewayIds = emptySet(), keysProvisioned = true, seen = MemorySeenStore(), now = now,
            ),
        )
    }

    @Test
    fun `reject names the command too when the push showed one, and never when it didn't`() {
        val target = NotificationActions.approvalAnswerTarget(
            payload = sealedApproval(), approve = true, records = listOf(record),
            knownGatewayIds = emptySet(), keysProvisioned = true, seen = MemorySeenStore(), now = now,
        )!!
        assertEquals(NotificationActions.commandSHA(commandText), target.body(approve = true).text("command_sha"))
        val reject = NotificationActions.approvalAnswerTarget(
            payload = sealedApproval(), approve = false, records = listOf(record),
            knownGatewayIds = emptySet(), keysProvisioned = true, seen = MemorySeenStore(), now = now,
        )!!
        // The push showed the command, so the answer still names it.
        assertEquals(NotificationActions.commandSHA(commandText), reject.body(approve = false).text("command_sha"))
        assertEquals("deny", reject.body(approve = false).text("choice"))

        val withoutCommand = decision(command = null, sha = null)
        val plainReject = NotificationActions.approvalAnswerTarget(
            payload = sealedApproval(withoutCommand), approve = false, records = listOf(record),
            knownGatewayIds = emptySet(), keysProvisioned = true, seen = MemorySeenStore(), now = now,
        )!!
        assertNull(plainReject.body(approve = false)["command_sha"])
    }

    // --- the host's answer ---

    @Test
    fun `the answer outcome parses as the host writes it`() {
        assertEquals(ApprovalAnswerOutcome.Answered, ApprovalAnswerOutcome.from(status("answered")))
        assertEquals(ApprovalAnswerOutcome.NotWaiting, ApprovalAnswerOutcome.from(status("not_waiting")))
        assertEquals(ApprovalAnswerOutcome.NotWaiting, ApprovalAnswerOutcome.from(status("too_late")))
        assertEquals(ApprovalAnswerOutcome.Changed, ApprovalAnswerOutcome.from(status("changed")))
        assertEquals(ApprovalAnswerOutcome.Failed, ApprovalAnswerOutcome.from(status("unexpected")))
        assertEquals(ApprovalAnswerOutcome.Failed, ApprovalAnswerOutcome.from(JsonObject(emptyMap())))
    }

    @Test
    fun `a failed answer says why in iOS's words`() {
        val notApproved = NotificationActions.notSent(ApprovalAnswerOutcome.NotWaiting, approve = true)!!
        assertEquals("Not approved", notApproved.title)
        assertEquals("Hermes wasn't waiting on it any more. Tap to open the chat.", notApproved.body)

        val notRejected = NotificationActions.notSent(ApprovalAnswerOutcome.Changed, approve = false)!!
        assertEquals("Not rejected", notRejected.title)
        assertEquals("Hermes is waiting on another command now. Tap to review it.", notRejected.body)

        assertEquals(
            "Conduit couldn't answer it from the notification. Tap to answer it in the chat.",
            NotificationActions.notSent(ApprovalAnswerOutcome.Unavailable, approve = true)!!.body,
        )
        assertEquals(
            "Conduit couldn't reach Hermes in time. Tap to answer it in the chat.",
            NotificationActions.notSent(ApprovalAnswerOutcome.Failed, approve = false)!!.body,
        )
        assertNull(NotificationActions.notSent(ApprovalAnswerOutcome.Answered, approve = true))
    }

    @Test
    fun `the not-sent notification is one per chat`() {
        assertEquals(NotificationActions.notSentId("chat-1"), NotificationActions.notSentId("chat-1"))
        assertTrue(NotificationActions.notSentId("chat-1") != NotificationActions.notSentId("chat-2"))
    }

    @Test
    fun `a verified approval tap opens its stored chat`() {
        val tap = NotificationActions.pushTap(
            payload = sealedApproval(), records = listOf(record),
            knownGatewayIds = emptySet(), keysProvisioned = true, now = now,
        )
        assertEquals(
            PushTap(
                sessionId = "durable-456",
                profile = "work",
                type = "approval.needed",
                durableSessionId = "durable-456",
                hasDecision = true,
                decision = decision(),
                command = commandText,
                description = "Deploy to production?",
            ),
            tap,
        )
    }

    // --- workstream taps (#145) ---

    @Test
    fun `a workstream routing tap keeps its work ref and derives alternates only from session_ids`() {
        val routing = buildJsonObject {
            put("type", "approval.needed")
            put("profile", "mira")
            put("session_id", "hook-1")
            put("session_ids", kotlinx.serialization.json.buildJsonArray {
                add(JsonPrimitive("hook-1"))
                add(JsonPrimitive("local-turn-1"))
                add(JsonPrimitive("local-turn-1"))
            })
            put("stored_session_id", "stored-not-listed")
            put("work", "W3")
        }
        val tap = NotificationActions.routingTap(routing)
        assertNotNull(tap)
        // The stored id opens the chat; the durable id is never an alternate
        // candidate unless `session_ids` itself listed it (#145 as merged).
        assertEquals("stored-not-listed", tap!!.sessionId)
        assertEquals(listOf("hook-1", "local-turn-1"), tap.alternateSessionIds)
        assertEquals("W3", tap.workRef)
    }

    @Test
    fun `a plaintext workstream approval tap keeps its work ref, session ids, decision and command`() {
        val payload = buildJsonObject {
            put(
                "conduit",
                buildJsonObject {
                    put("type", "approval.needed")
                    put("dashboard_id", dashboardId)
                    put("profile", "mira")
                    put("stored_session_id", "local-turn-1")
                    put("session_id", "hook-1")
                    put("session_ids", kotlinx.serialization.json.buildJsonArray {
                        add(JsonPrimitive("hook-1"))
                        add(JsonPrimitive("local-turn-1"))
                    })
                    put("work", "W3")
                    put("decision", decision(sessionKey = "hook-1"))
                },
            )
        }
        val tap = NotificationActions.pushTap(
            payload = payload, records = emptyList(),
            knownGatewayIds = emptySet(), keysProvisioned = false, now = now,
        )
        assertNotNull(tap)
        assertEquals("local-turn-1", tap!!.sessionId)
        assertEquals(listOf("hook-1"), tap.alternateSessionIds)
        assertEquals("W3", tap.workRef)
        assertTrue(tap.hasDecision)
        assertEquals(commandText, tap.command)
        assertEquals("Deploy to production?", tap.description)
    }

    @Test
    fun `an inline waiting approval is built from the decision and answers by the waiting route`() {
        val tap = PushTap(
            sessionId = "local-turn-1",
            profile = "mira",
            type = "approval.needed",
            decision = decision(sessionKey = "hook-1"),
            workRef = "W3",
        )
        val approval = NotificationActions.waitingApproval(tap, fallbackSessionId = "local-turn-1")
        assertNotNull(approval)
        assertEquals("hook-1", approval!!.sessionId)
        assertEquals("req-1", approval.requestId)
        assertEquals(commandText, approval.command)
        assertEquals("Deploy to production?", approval.description)
        assertEquals(NotificationActions.commandSHA(commandText), approval.commandSha)
        assertTrue(approval.answerViaWaitingPost)
    }

    @Test
    fun `an inline waiting approval from a plain command names its sha, and no decision or command offers none`() {
        val tap = PushTap(
            sessionId = "local-turn-1",
            profile = "mira",
            type = "approval.needed",
            command = "deploy --prod",
            description = "Run it?",
        )
        val approval = NotificationActions.waitingApproval(tap, fallbackSessionId = "local-turn-1")
        assertNotNull(approval)
        assertEquals("local-turn-1", approval!!.sessionId)
        assertEquals("deploy --prod", approval.command)
        assertEquals("Run it?", approval.description)
        assertEquals(NotificationActions.commandSHA("deploy --prod"), approval.commandSha)
        assertTrue(approval.answerViaWaitingPost)
        assertEquals("only what its route takes is offered", listOf("once", "deny"), approval.choices)

        val bare = tap.copy(command = null, description = null)
        assertNull(NotificationActions.waitingApproval(bare, fallbackSessionId = "local-turn-1"))
    }

    @Test
    fun `an inline waiting approval that shows no command can only be denied`() {
        val tap = PushTap(
            sessionId = "local-turn-1",
            profile = "mira",
            type = "approval.needed",
            hasDecision = true,
            decision = buildJsonObject {
                put("kind", "approval")
                put("description", "Run it?")
            },
        )
        val approval = NotificationActions.waitingApproval(tap, fallbackSessionId = "local-turn-1")
        assertEquals(listOf("deny"), approval?.choices)
    }

    @Test
    fun `phone changes push without a session id routes to the surface fallback`() {
        val tap = NotificationActions.routingTap(
            buildJsonObject {
                put("type", "phone.changes")
                put("profile", "default")
            },
        )
        assertNotNull(tap)
        assertEquals("phone.changes", tap!!.type)
        assertEquals(NotificationActions.SURFACE_SESSION_ID, tap.sessionId)
    }

    private fun status(value: String): JsonObject = buildJsonObject { put("status", value) }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
