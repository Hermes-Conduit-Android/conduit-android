package app.conduit.android.data

import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import kotlinx.serialization.json.Json
import app.conduit.android.push.LiveTurnController
import app.conduit.android.push.NotificationDetail
import app.conduit.android.push.NotificationTracker
import app.conduit.android.push.OutboxDrainJobService
import app.conduit.android.push.OutboxRetryReceiver
import app.conduit.android.push.PushNotifier
import app.conduit.android.ui.HeldSendMode
import app.conduit.android.ui.HeldSends
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatOutboxTest {

    private class MemoryStorage : OutboxStorage {
        private val map = mutableMapOf<String, String>()
        var failWrites: Boolean = false
        var failRemoves: Boolean = false
        @Synchronized override fun get(key: String) = map[key]
        @Synchronized override fun putSync(key: String, value: String): Boolean {
            if (failWrites) return false
            map[key] = value
            return true
        }
        @Synchronized override fun putAllSync(values: Map<String, String>): Boolean {
            if (failWrites) return false
            map.putAll(values)
            return true
        }
        @Synchronized override fun removeSync(key: String): Boolean {
            if (failWrites || failRemoves) return false
            map.remove(key)
            return true
        }
    }

    private lateinit var root: File
    private val dashA = "https://a.example"
    private val dashB = "https://b.example"

    private fun single(key: String) = HeldSends.all(key).single()

    private fun entry(
        id: String,
        dashboard: String = dashA,
        profile: String = "default",
        status: OutboxStatus = OutboxStatus.Pending,
        possiblySent: Boolean = false,
        submissionId: String = "sub-$id",
        createdAtMs: Long = System.currentTimeMillis(),
        draftText: String? = null,
        replyQuote: String? = null,
        errorMessage: String? = null,
        chatTitle: String? = null,
        text: String = "msg-$id",
        priorMatchingUserCount: Int? = 0,
        voiceTurn: Boolean = false,
    ) = HeldSends.Held(
        id = id, text = text, mode = HeldSendMode.Send, voiceTurn = voiceTurn, possiblySent = possiblySent,
        draftText = draftText, replyQuote = replyQuote, profile = profile, dashboard = dashboard,
        submissionId = submissionId, status = status, errorMessage = errorMessage,
        createdAtMs = createdAtMs, chatTitle = chatTitle, botDisplayName = "Atlas", dashboardId = "dash-a",
        priorMatchingUserCount = priorMatchingUserCount,
    )

    private fun controller(
        activeScope: () -> String = { dashA },
        locked: () -> Boolean = { false },
        socketOpen: () -> Boolean = { true },
        ensureConnecting: () -> Unit = {},
        awaitSocketOpen: suspend (Long) -> Boolean = { true },
        resume: suspend (String, String?) -> Resumed = { s, _ -> Resumed(ChatIds("live-$s", s), emptyList(), running = false) },
        send: suspend (String, String, String) -> Unit = { _, _, _ -> error("unexpected send") },
        onFailed: (String, HeldSends.Held, String) -> Unit = { _, _, _ -> },
        isVisible: (String, String?, String?) -> Boolean = { _, _, _ -> false },
        onSchedule: (Boolean) -> Unit = {},
        activeGeneration: (String) -> Int? = { if (socketOpen()) 1 else null },
        hasTerminalAuthError: () -> Boolean = { false },
        sendWithProfile: (suspend (String, String, String, String?) -> Unit)? = null,
        sendWithVoiceTurn: (suspend (String, String, String, String?, Boolean, Boolean) -> Unit)? = null,
    ) = OutboxDrainController(
        activeScope, locked, socketOpen, ensureConnecting, awaitSocketOpen,
        { s, p, _ -> resume(s, p) },
        { live, text, subId, _, profile, voiceTurn, spoken ->
            when {
                sendWithVoiceTurn != null -> sendWithVoiceTurn(live, text, subId, profile, voiceTurn, spoken)
                sendWithProfile != null -> sendWithProfile(live, text, subId, profile)
                else -> send(live, text, subId)
            }
        },
        onFailed, isVisible, onSchedule, activeSocketGeneration = activeGeneration,
        hasTerminalAuthError = hasTerminalAuthError,
    )

    @Before fun setUp() {
        root = Files.createTempDirectory("chat-outbox-test").toFile()
        HeldSends.useStorage(null); HeldSends.clear()
    }

    @After fun tearDown() {
        HeldSends.useStorage(null); HeldSends.clear(); root.deleteRecursively()
    }

    @Test
    fun `storage round-trips fields, recovers Sending crash, migrates legacy file, and resets corrupt JSON`() {
        val storage = MemoryStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        val failed = entry("e1", status = OutboxStatus.Failed, errorMessage = "refused", draftText = "draft", replyQuote = "quote", chatTitle = "Deploy", voiceTurn = true)
        HeldSends.add("s1", failed)
        HeldSends.add("s2", entry("inflight", status = OutboxStatus.Sending))

        // Cold restart: fields round-trip and Sending recovers to Pending + possiblySent.
        HeldSends.useStorage(null); HeldSends.clear()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertEquals(listOf(failed), HeldSends.all("s1"))
        assertEquals(OutboxStatus.Pending, single("s2").status)
        assertTrue(single("s2").possiblySent)

        // Corrupt JSON resets cleanly without throwing.
        storage.putSync(HeldSends.STORAGE_KEY, "{not-valid-json")
        HeldSends.useStorage(null); HeldSends.clear()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue(HeldSends.all("s1").isEmpty() && HeldSends.all("s2").isEmpty())

        // Legacy plaintext file migrates into encrypted storage and is deleted.
        val legacy = File(root, HeldSends.LEGACY_FILE_NAME).apply {
            writeText("""{"s3":[{"id":"old-1","text":"legacy hello","mode":"Send","dashboard":"$dashA","profile":"atlas"}]}""")
        }
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 5_000_000L })
        assertFalse("legacy file should be deleted after migration", legacy.exists())
        val migrated = single("s3")
        assertEquals(listOf("old-1", "legacy hello", "atlas"), listOf(migrated.id, migrated.text, migrated.profile))
        assertEquals(5_000_000L, migrated.createdAtMs)
        assertTrue(migrated.submissionId.isNotBlank())
        assertNotNull(storage.get(HeldSends.STORAGE_KEY))
    }

    @Test
    fun `prunes entries past 7-day TTL, caps at 200, and scopes clearDashboard`() {
        val nowMs = 10L * 24L * 60L * 60L * 1000L
        HeldSends.useStorage(MemoryStorage(), now = { nowMs })
        HeldSends.add("s-old", entry("expired", createdAtMs = nowMs - HeldSends.MAX_AGE_MS - 1_000L))
        assertTrue(HeldSends.all("s-old").isEmpty())

        for (i in 1..205) HeldSends.add("s1", entry("e$i", createdAtMs = nowMs - (300 - i) * 1_000L))
        val kept = HeldSends.all("s1")
        assertEquals(HeldSends.MAX_ENTRIES, kept.size)
        assertEquals("e6" to "e205", kept.first().id to kept.last().id)

        HeldSends.clear()
        HeldSends.add("s1", entry("a", dashboard = "HTTPS://A.EXAMPLE/"))
        HeldSends.add("s2", entry("b", dashboard = dashB))
        HeldSends.clearDashboard("https://a.example")
        assertTrue(HeldSends.all("s1").isEmpty())
        assertEquals(listOf("b"), HeldSends.all("s2").map { it.id })
    }

    @Test
    fun `drain fails closed when signed out, defers when locked, wakes reconnect, and delivers FIFO`() = runTest {
        HeldSends.add("s1", entry("1", submissionId = "sub-1"))
        HeldSends.add("s1", entry("2", submissionId = "sub-2"))
        HeldSends.add("s2", entry("open"))
        val screen = Any().also { HeldSends.showing(it, "s2") }

        var wakeCalls = 0
        assertEquals(DrainResult.Idle, controller(activeScope = { "   " }, socketOpen = { false }, ensureConnecting = { wakeCalls++ }).drainOnce())
        assertEquals(DrainResult.Deferred, controller(locked = { true }, socketOpen = { false }, ensureConnecting = { wakeCalls++ }).drainOnce())
        assertEquals(0, wakeCalls)

        var socketOpen = false
        val sent = mutableListOf<Triple<String, String, String>>()
        val c = controller(
            socketOpen = { socketOpen }, ensureConnecting = { wakeCalls++ },
            awaitSocketOpen = { socketOpen = true; true },
            send = { live, text, subId -> sent += Triple(live, text, subId) },
        )
        assertEquals(DrainResult.Delivered, c.drainOnce())
        assertEquals(1, wakeCalls)
        assertEquals(listOf(Triple("live-s1", "msg-1", "sub-1"), Triple("live-s1", "msg-2", "sub-2")), sent)
        assertTrue(HeldSends.all("s1").isEmpty() && HeldSends.all("s2").size == 1)

        // Closing a screen with remaining entries bumps revision so JobScheduler re-arms.
        val revBefore = HeldSends.revision.value
        HeldSends.showing(screen, null)
        assertTrue(HeldSends.revision.value > revBefore)
    }

    @Test
    fun `drain reconciles possiblySent entries and handles retryable send and resume failures`() = runTest {
        HeldSends.add("s0", entry("already", possiblySent = true, submissionId = "sub-already"))
        HeldSends.add("s0", entry("missing", possiblySent = true, submissionId = "sub-missing"))
        val sent = mutableListOf<Pair<String, String>>()
        assertEquals(
            DrainResult.Delivered,
            controller(
                resume = { s, _ ->
                    Resumed(
                        ChatIds("live-$s", s),
                        listOf(ChatMessage(id = "r1", role = Role.User, text = "msg-already", submissionId = "sub-already")),
                        false,
                    )
                },
                send = { _, text, subId -> sent += text to subId },
            ).drainOnce(),
        )
        assertEquals(listOf("msg-missing" to "sub-missing"), sent)
        assertTrue(HeldSends.all("s0").isEmpty())

        // Retryable send failures preserve possiblySent accuracy while continuing other chats.
        HeldSends.add("s1", entry("eof")); HeldSends.add("s2", entry("not-sent"))
        HeldSends.add("s3", entry("timed-out")); HeldSends.add("s4", entry("ok"))
        val delivered = mutableListOf<String>()
        assertEquals(
            DrainResult.Retry,
            controller(send = { live, text, _ ->
                when (live) {
                    "live-s1" -> throw RpcSocketClosedException("socket closed: EOF")
                    "live-s2" -> throw RpcSocketClosedException("socket is not open")
                    "live-s3" -> withTimeout(1) { delay(50) }
                    else -> delivered += text
                }
            }).drainOnce(),
        )
        assertEquals(listOf("msg-ok"), delivered)
        assertTrue(single("s1").possiblySent && single("s1").status == OutboxStatus.Pending)
        assertFalse(single("s2").possiblySent)
        assertTrue(single("s3").possiblySent && HeldSends.all("s4").isEmpty())

        // Retryable resume failures keep entries Pending and return Retry.
        HeldSends.clear()
        HeldSends.add("r1", entry("io")); HeldSends.add("r2", entry("sock")); HeldSends.add("r3", entry("timeout"))
        assertEquals(
            DrainResult.Retry,
            controller(resume = { s, _ ->
                when (s) {
                    "r1" -> throw IOException("network reset")
                    "r2" -> throw RpcSocketClosedException("socket closed")
                    else -> { withTimeout(1) { delay(50) }; error("timed out") }
                }
            }).drainOnce(),
        )
        listOf("r1", "r2", "r3").forEach { assertEquals(OutboxStatus.Pending, single(it).status) }
    }

    @Test
    fun `an unconfirmed-subscription send failure is certainly not sent`() = runTest {
        HeldSends.add("g1", entry("gated"))
        assertEquals(
            DrainResult.Retry,
            controller(send = { _, _, _ ->
                throw SubscriptionNotConfirmedException("Hermes didn't confirm this chat is ready. Try again.")
            }).drainOnce(),
        )
        val held = single("g1")
        assertEquals(OutboxStatus.Pending, held.status)
        assertFalse(held.possiblySent)
    }

    @Test
    fun `terminal send or resume RpcError marks Failed, notifies off-screen only, and respects sign-out or switch`() = runTest {
        HeldSends.add("s1", entry("fail", draftText = "draft-1", replyQuote = "quote-1"))
        HeldSends.add("s1", entry("blocked"))
        HeldSends.add("s2", entry("visible-fail"))
        HeldSends.add("s3", entry("deleted-chat", draftText = "draft-del", replyQuote = "quote-del"))
        HeldSends.add("s4", entry("visible-deleted"))
        HeldSends.add("s5", entry("ok"))

        val notified = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val schedules = mutableListOf<Boolean>()
        val c = controller(
            resume = { s, _ -> if (s == "s3" || s == "s4") throw RpcError(404, "not_found", null) else Resumed(ChatIds("live-$s", s), emptyList(), false) },
            send = { live, text, _ -> if (live == "live-s1" || live == "live-s2") throw RpcError(4001, "closed", null) else sent += text },
            isVisible = { key, _, _ -> key == "s2" || key == "s4" },
            onFailed = { key, failed, _ -> notified += "$key:${failed.id}" },
            onSchedule = { schedules += it },
        )
        assertEquals(DrainResult.Delivered, c.drainOnce())
        assertEquals(Triple(OutboxStatus.Failed, "draft-1", "quote-1"), HeldSends.all("s1").first().let { Triple(it.status, it.draftText, it.replyQuote) })
        assertEquals(OutboxStatus.Pending, HeldSends.all("s1")[1].status)
        assertEquals(OutboxStatus.Failed to "draft-del", single("s3").status to single("s3").draftText)
        assertEquals(listOf("msg-ok"), sent)
        assertEquals(listOf("s1:fail", "s3:deleted-chat"), notified)
        assertEquals(listOf(false), schedules)

        // Sign out mid-send, dashboard switch mid-resume, and dashboard switch mid-send suppress failure/notification.
        HeldSends.clear(); notified.clear(); HeldSends.add("x1", entry("a"))
        controller(send = { _, _, _ -> HeldSends.clear(); throw RpcError(4001, "closed", null) }, onFailed = { _, _, _ -> notified += "x1" }).drainOnce()
        HeldSends.add("x2", entry("b", dashboard = dashA))
        var active = dashA
        assertEquals(DrainResult.Idle, controller(activeScope = { active }, resume = { _, _ -> active = dashB; throw RpcError(404, "not_found", null) }, onFailed = { _, _, _ -> notified += "r" }).drainOnce())
        assertEquals(OutboxStatus.Pending, single("x2").status)
        active = dashA
        assertEquals(DrainResult.Idle, controller(activeScope = { active }, send = { _, _, _ -> active = dashB; throw RpcError(4001, "closed", null) }, onFailed = { _, _, _ -> notified += "s" }).drainOnce())
        assertTrue(single("x2").status == OutboxStatus.Pending && single("x2").possiblySent && notified.isEmpty())
    }

    @Test
    fun `receiver auth, notification privacy, JobService reschedule, and active-dashboard schedule scoping`() = runTest {
        assertTrue(OutboxRetryReceiver.isRetryAuthorized("dash-a", "dash-a", "https://a.example/", "https://a.example", isLocked = false))
        assertFalse(OutboxRetryReceiver.isRetryAuthorized("dash-a", "dash-a", dashA, dashA, isLocked = true))
        assertFalse(OutboxRetryReceiver.isRetryAuthorized("dash-a", "dash-b", dashA, dashA, isLocked = false))
        assertFalse(OutboxRetryReceiver.isRetryAuthorized(null, "dash-a", dashA, dashB, isLocked = false))
        assertFalse(OutboxRetryReceiver.isRetryAuthorized(null, null, null, dashA, isLocked = false))

        val item = entry("f1", chatTitle = "Secret Project")
        val generic = PushNotifier.formatOutboxFailure(item, "quota exceeded", NotificationDetail.Generic)
        assertEquals("Message not sent", generic.title)
        assertFalse(generic.body.orEmpty().contains("Secret Project") || generic.body.orEmpty().contains("quota exceeded"))
        val names = PushNotifier.formatOutboxFailure(item, "quota exceeded", NotificationDetail.ChatNames)
        assertTrue(names.title == "Secret Project" && !names.body.orEmpty().contains("quota exceeded"))
        val previews = PushNotifier.formatOutboxFailure(item, "quota exceeded", NotificationDetail.Previews)
        assertEquals("Secret Project" to "quota exceeded", previews.title to previews.body)

        assertEquals(listOf(true, false, false, false), listOf(DrainResult.Retry, DrainResult.Deferred, DrainResult.Delivered, DrainResult.Idle).map(OutboxDrainJobService::shouldReschedule))
        assertTrue(OutboxDrainJobService.shouldReschedule(true, false))
        assertFalse(OutboxDrainJobService.shouldReschedule(true, true) || OutboxDrainJobService.shouldReschedule(false, false) || OutboxDrainJobService.shouldReschedule(false, true))

        HeldSends.add("s-other", entry("b", dashboard = dashB))
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true))
        assertTrue(HeldSends.hasPendingForDashboard(dashB, includeOpen = false))
        val schedules = mutableListOf<Boolean>()
        val c = controller(socketOpen = { false }, awaitSocketOpen = { false }, onSchedule = { schedules += it })
        assertEquals(DrainResult.Idle, c.drainOnce())
        HeldSends.add("s-open", entry("open", dashboard = dashA))
        HeldSends.showing(Any(), "s-open")
        assertFalse(HeldSends.hasPendingForDashboard(dashA))
        assertTrue(HeldSends.hasPendingForDashboard(dashA, includeOpen = true))
        assertEquals(DrainResult.Idle, c.drainOnce())
        assertEquals(listOf(false, true), schedules)
    }

    @Test
    fun `commit failure rolls back without bumping revision and migration marker blocks legacy re-import`() {
        val storage = MemoryStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue(HeldSends.add("s1", entry("e1")))
        val revBefore = HeldSends.revision.value

        storage.failWrites = true
        assertFalse(HeldSends.add("s1", entry("e2")))
        assertFalse(HeldSends.markFailed("s1", "e1", "err"))
        assertFalse(HeldSends.remove("s1", "e1"))
        assertEquals(revBefore, HeldSends.revision.value)
        assertEquals(listOf("e1"), HeldSends.all("s1").map { it.id })
        assertEquals(OutboxStatus.Pending, single("s1").status)

        // Revocation (clear) must still wipe memory and bump revision even when disk write fails.
        assertFalse(HeldSends.clear())
        assertTrue(HeldSends.revision.value > revBefore)
        assertTrue(HeldSends.all("s1").isEmpty())

        // Migration writes durable marker so a leftover legacy file is never re-imported on later launch.
        storage.failWrites = false
        assertTrue(HeldSends.clear())
        val legacy = File(root, HeldSends.LEGACY_FILE_NAME).apply {
            writeText("""{"s3":[{"id":"old-1","text":"legacy","mode":"Send","dashboard":"$dashA"}]}""")
        }
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 5_000_000L })
        assertEquals("true", storage.get(HeldSends.LEGACY_MIGRATED_KEY))
        assertTrue(HeldSends.remove("s3", "old-1"))

        // Simulate legacy file surviving delete failure; next startup must NOT re-import it.
        legacy.writeText("""{"s3":[{"id":"old-1","text":"legacy","mode":"Send","dashboard":"$dashA"}]}""")
        HeldSends.useStorage(null); HeldSends.clear()
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 6_000_000L })
        assertTrue(HeldSends.all("s3").isEmpty())
        assertFalse("already-migrated legacy file should still be cleaned up", legacy.exists())
    }

    @Test
    fun `reconcileArrived uses submissionId proof, never deletes on text alone in background, and scopes by dashboard and profile`() = runTest {
        // Parse.transcript extracts submission_id / submissionId from resumed payloads.
        val parsed = Parse.transcript(
            Json.parseToJsonElement(
                """{"messages":[
                    {"row_id":"1","role":"user","content":"yes","submission_id":"sub-wire-1"},
                    {"row_id":"2","role":"user","content":"ok","submissionId":"sub-wire-2"}
                ]}""",
            ),
        )
        assertEquals(listOf("sub-wire-1", "sub-wire-2"), parsed.map { it.submissionId })

        // Historical "yes" already in chat (baseline = 1): resumed transcript with only 1 "yes" proves new send did not arrive.
        HeldSends.add("s1", entry("new-yes", text = "yes", possiblySent = true, priorMatchingUserCount = 1))
        val sent = mutableListOf<String>()
        assertEquals(
            DrainResult.Delivered,
            controller(
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage("h1", Role.User, "yes")), false) },
                send = { _, text, _ -> sent += text },
            ).drainOnce(),
        )
        assertEquals(listOf("yes"), sent)
        assertTrue(HeldSends.all("s1").isEmpty())

        // Matching text row WITHOUT matching submissionId marks Failed with recovery guidance and notifies off-screen!
        sent.clear()
        val ambiguousNotified = mutableListOf<String>()
        HeldSends.add("s-text-only", entry("phone-yes", text = "yes", possiblySent = true, submissionId = "sub-phone", priorMatchingUserCount = 0))
        assertEquals(
            DrainResult.Idle,
            controller(
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage("h1", Role.User, "yes")), false) },
                send = { _, text, _ -> sent += text },
                onFailed = { key, failed, msg -> ambiguousNotified += "$key:${failed.id}:$msg" },
            ).drainOnce(),
        )
        assertTrue("ambiguous text-only match must not resend or delete", sent.isEmpty())
        assertTrue("entry must remain held as ambiguous", single("s-text-only").possiblySent)
        assertEquals(OutboxStatus.Failed, single("s-text-only").status)
        assertEquals("Could not confirm delivery. Check above, then Retry or Dismiss.", single("s-text-only").errorMessage)
        assertEquals(listOf("s-text-only:phone-yes:Could not confirm delivery. Check above, then Retry or Dismiss."), ambiguousNotified)
        assertFalse("ambiguous entry must not loop JobScheduler", HeldSends.hasPendingForDashboard(dashA))

        // Confirmed submissionId match retires the entry without resending.
        HeldSends.clear()
        HeldSends.add("s1", entry("arrived-yes", text = "yes", possiblySent = true, submissionId = "sub-confirmed", priorMatchingUserCount = 1))
        assertEquals(
            DrainResult.Delivered,
            controller(
                resume = { s, _ ->
                    Resumed(
                        ChatIds("live-$s", s),
                        listOf(
                            ChatMessage("h1", Role.User, "yes"),
                            ChatMessage("h2", Role.User, "yes", submissionId = "sub-confirmed"),
                        ),
                        false,
                    )
                },
                send = { _, text, _ -> sent += text },
            ).drainOnce(),
        )
        assertTrue(sent.isEmpty())
        assertTrue(HeldSends.all("s1").isEmpty())

        // Unknown baseline (null) with matching historical row: mark Failed so user can Retry or Dismiss.
        HeldSends.add("s2", entry("legacy-yes", text = "yes", possiblySent = true, priorMatchingUserCount = null))
        assertEquals(
            DrainResult.Idle,
            controller(
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage("h1", Role.User, "yes")), false) },
                send = { _, text, _ -> sent += text },
            ).drainOnce(),
        )
        assertTrue(sent.isEmpty())
        assertTrue(single("s2").possiblySent)
        assertEquals(OutboxStatus.Failed, single("s2").status)
        assertFalse("ambiguous unknown-baseline entry must not loop JobScheduler", HeldSends.hasPendingForDashboard(dashA))

        // Unknown baseline (null) with ZERO matching rows proves it did not arrive -> clears possiblySent and sends.
        HeldSends.clear()
        HeldSends.add("s3", entry("absent", text = "unique-prompt", possiblySent = true, priorMatchingUserCount = null))
        assertEquals(
            DrainResult.Delivered,
            controller(
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), emptyList(), false) },
                send = { _, text, _ -> sent += text },
            ).drainOnce(),
        )
        assertEquals(listOf("unique-prompt"), sent)

        // Dashboard and profile scoping: same sessionKey across different dashboards/profiles stays untouched.
        HeldSends.clear()
        HeldSends.add("shared", entry("dash-a-default", dashboard = dashA, profile = "default", text = "ping", possiblySent = true, submissionId = "sub-ping", priorMatchingUserCount = 0))
        HeldSends.add("shared", entry("dash-a-atlas", dashboard = dashA, profile = "atlas", text = "ping", possiblySent = true, submissionId = "sub-ping", priorMatchingUserCount = 0))
        HeldSends.add("shared", entry("dash-b-default", dashboard = dashB, profile = "default", text = "ping", possiblySent = true, submissionId = "sub-ping", priorMatchingUserCount = 0))
        assertTrue(
            HeldSends.reconcileArrived(
                "shared",
                listOf(ChatMessage("u1", Role.User, "ping", submissionId = "sub-ping")),
                dashboardScope = dashA,
                profile = "default",
            ),
        )
        assertEquals(listOf("dash-a-atlas", "dash-b-default"), HeldSends.all("shared").map { it.id })
        assertTrue(HeldSends.all("shared").all { it.possiblySent })
    }

    @Test
    fun `Sending head keeps schedule active, TTL prunes live during selection, and outbox notifications avoid ID overlap`() {
        var nowMs = 1_000_000L
        HeldSends.useStorage(MemoryStorage(), now = { nowMs })
        HeldSends.add("s1", entry("in-flight", createdAtMs = nowMs))
        assertTrue(HeldSends.markSending("s1", "in-flight"))
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true, includeSending = false))
        assertTrue(HeldSends.hasPendingForDashboard(dashA, includeOpen = true, includeSending = true))
        assertFalse(HeldSends.hasPendingForDashboard("", includeOpen = true, includeSending = true))

        // Live 7-day TTL pruning during selection without process restart.
        HeldSends.clear()
        HeldSends.add("s-exp", entry("old", createdAtMs = nowMs))
        nowMs += HeldSends.MAX_AGE_MS + 1_000L
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true))
        assertNull(HeldSends.claimForDrain(dashA, emptySet()))
        assertTrue(HeldSends.all("s-exp").isEmpty())

        // Outbox notification ID sits outside LiveTurnController's 46000..50095 range and uses distinct per-entry tags.
        val outboxId = PushNotifier.OUTBOX_FAILURE_NOTIFICATION_ID
        assertTrue(outboxId !in LiveTurnController.TURN_PROGRESS_ID_BASE..(LiveTurnController.TURN_PROGRESS_ID_BASE + 0x0FFF))
        val tagA = PushNotifier.outboxFailureTag("entry-a")
        val tagB = PushNotifier.outboxFailureTag("entry-b")
        assertTrue(tagA != tagB)
        val tracker = NotificationTracker()
        tracker.record(NotificationTracker.ActiveEntry(outboxId, PushNotifier.TYPE_OUTBOX_FAILED, "default", setOf("s1"), dashboardId = "dash-a", tag = tagA))
        tracker.record(NotificationTracker.ActiveEntry(outboxId, PushNotifier.TYPE_OUTBOX_FAILED, "default", setOf("s2"), dashboardId = "dash-a", tag = tagB))
        assertEquals(listOf(NotificationTracker.NotificationKey(outboxId, tagA)), tracker.takeForChatKeys("default", listOf("s1"), dashboardId = "dash-a"))
        assertEquals(listOf(NotificationTracker.NotificationKey(outboxId, tagB)), tracker.takeMatchingKeys { it.type == PushNotifier.TYPE_OUTBOX_FAILED })
    }

    @Test
    fun `outbox replay preserves per-entry voice_turn and spoken in FIFO order`() = runTest {
        HeldSends.add("s1", entry("voice-1", voiceTurn = true))
        HeldSends.add("s1", entry("typed-2", voiceTurn = false))
        HeldSends.add("s1", entry("live-3").copy(spoken = true))
        val sent = mutableListOf<Triple<String, Boolean, Boolean>>()
        val c = controller(
            sendWithVoiceTurn = { _, text, _, _, voiceTurn, spoken -> sent += Triple(text, voiceTurn, spoken) },
        )
        assertEquals(DrainResult.Delivered, c.drainOnce())
        assertEquals(
            listOf(
                Triple("msg-voice-1", true, true),
                Triple("msg-typed-2", false, false),
                Triple("msg-live-3", false, true),
            ),
            sent,
        )
        assertTrue(HeldSends.all("s1").isEmpty())
    }

    @Test
    fun `failed settlement writes recover without repeating RPCs, terminal auth defers, and explicit profile is pinned`() = runTest {
        val storage = MemoryStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        HeldSends.add("s1", entry("ack-1", profile = "default", submissionId = "sub-ack-1"))
        HeldSends.add("s1", entry("next-2", profile = "default", submissionId = "sub-next-2"))

        // Send succeeds, then storage fails on remove() -> returns Retry, does NOT proceed to next-2, and does NOT resend ack-1 on recovery!
        val sentProfiles = mutableListOf<Pair<String, String?>>()
        val c = controller(
            sendWithProfile = { _, text, _, profile ->
                sentProfiles += text to profile
                if (text == "msg-ack-1") storage.failWrites = true
            },
        )
        assertEquals(DrainResult.Retry, c.drainOnce())
        assertEquals(listOf("msg-ack-1" to "default"), sentProfiles)
        assertEquals(OutboxStatus.Sending, HeldSends.all("s1").first().status)

        // While storage is still failing, next drain returns Retry without repeating ack-1.
        assertEquals(DrainResult.Retry, c.drainOnce())
        assertEquals(listOf("msg-ack-1" to "default"), sentProfiles)

        // Storage recovers -> flushes ack-1 removal without resending it, then delivers next-2 with explicit "default" profile.
        storage.failWrites = false
        assertEquals(DrainResult.Delivered, c.drainOnce())
        assertEquals(listOf("msg-ack-1" to "default", "msg-next-2" to "default"), sentProfiles)
        assertTrue(HeldSends.all("s1").isEmpty())

        // Failed markPending / markFailed writes also recover on next pass instead of stranding Sending.
        HeldSends.add("s2", entry("fail-settle"))
        val notified = mutableListOf<String>()
        val c2 = controller(
            send = { _, _, _ -> storage.failWrites = true; throw RpcError(4001, "refused", null) },
            onFailed = { key, failed, _ -> notified += "$key:${failed.id}" },
        )
        assertEquals(DrainResult.Retry, c2.drainOnce())
        assertTrue("must not notify until Failed persists", notified.isEmpty())
        storage.failWrites = false
        assertEquals(DrainResult.Idle, c2.drainOnce())
        assertEquals(OutboxStatus.Failed, single("s2").status)
        assertEquals(listOf("s2:fail-settle"), notified)

        // Terminal auth error defers drain, cancels schedule, and preserves queue without calling ensureConnecting.
        HeldSends.clear()
        HeldSends.add("s3", entry("keep-me"))
        var wakeCalls = 0
        val schedules = mutableListOf<Boolean>()
        val cAuth = controller(
            socketOpen = { false },
            ensureConnecting = { wakeCalls++ },
            onSchedule = { schedules += it },
            hasTerminalAuthError = { true },
        )
        assertEquals(DrainResult.Deferred, cAuth.drainOnce())
        assertEquals(0, wakeCalls)
        assertEquals(listOf(false), schedules)
        assertEquals(1, HeldSends.all("s3").size)
    }

    @Test
    fun `unreadable legacy file defers migration, FileOutboxStorage propagates write failure, and TTL holds even if prune fails`() {
        val storage = MemoryStorage()
        // Non-empty directory at legacyFile path forces readText() IOException and writeAtomically() failure.
        val unreadableLegacy = File(root, "unreadable-legacy.json").apply {
            mkdir()
            File(this, "keep").writeText("occupied")
        }
        HeldSends.useStorage(storage, legacyFile = unreadableLegacy, now = { 5_000_000L })
        assertTrue("unreadable legacy path must remain untouched", unreadableLegacy.exists())
        assertNull("legacy_migrated must not be set on read error", storage.get(HeldSends.LEGACY_MIGRATED_KEY))

        // FileOutboxStorage.putSync returns false when ChatCache.writeAtomically fails (directory target).
        assertFalse(FileOutboxStorage(unreadableLegacy).putSync(HeldSends.STORAGE_KEY, "{}"))

        // Expired entries are excluded from all(), hasPendingForDashboard(), claimForDrain(), and markSending() even if prune save fails.
        var nowMs = 1_000_000L
        HeldSends.useStorage(storage, now = { nowMs })
        HeldSends.add("s-ttl", entry("expiring", createdAtMs = nowMs))
        storage.failWrites = true
        nowMs += HeldSends.MAX_AGE_MS + 1_000L
        assertTrue(HeldSends.all("s-ttl").isEmpty())
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true, includeSending = true))
        assertNull(HeldSends.claimForDrain(dashA, emptySet()))
        assertFalse(HeldSends.markSending("s-ttl", "expiring"))
    }

    @Test
    fun `revocation clears memory on disk failure, falls back to removeSync, and replays purge on recovery`() {
        val storage = MemoryStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue(HeldSends.add("s1", entry("a1", dashboard = dashA)))
        assertTrue(HeldSends.add("s2", entry("b1", dashboard = dashB)))

        // clearDashboard() revokes dashA in memory and bumps revision even when putSync fails, keeping dashB intact.
        storage.failWrites = true
        val revBeforeDashClear = HeldSends.revision.value
        assertFalse(HeldSends.clearDashboard(dashA))
        assertTrue(HeldSends.revision.value > revBeforeDashClear)
        assertTrue(HeldSends.all("s1").isEmpty())
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true, includeSending = true))
        assertEquals(listOf("b1"), HeldSends.all("s2").map { it.id })

        // Once storage recovers, useStorage() replays the pending dashboard purge instead of resurrecting dashA.
        storage.failWrites = false
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue(HeldSends.all("s1").isEmpty())
        assertEquals(listOf("b1"), HeldSends.all("s2").map { it.id })
        assertFalse(storage.get(HeldSends.STORAGE_KEY).orEmpty().contains("a1"))

        // clear() falls back to removeSync(STORAGE_KEY) when putSync fails.
        val putFailsRemoveWorks = object : OutboxStorage {
            private val m = mutableMapOf<String, String>()
            var failPut = false
            override fun get(key: String) = m[key]
            override fun putSync(key: String, value: String): Boolean {
                if (failPut) return false
                m[key] = value
                return true
            }
            override fun removeSync(key: String): Boolean {
                m.remove(key)
                return true
            }
        }
        HeldSends.useStorage(null); HeldSends.clear()
        HeldSends.useStorage(putFailsRemoveWorks, now = { 2_000_000L })
        assertTrue(HeldSends.add("s1", entry("fallback-1", dashboard = dashA)))
        putFailsRemoveWorks.failPut = true
        assertTrue("clear() should succeed via removeSync fallback", HeldSends.clear())
        assertTrue(HeldSends.all("s1").isEmpty())
        assertNull(putFailsRemoveWorks.get(HeldSends.STORAGE_KEY))

        // When both putSync and removeSync fail, clear() revokes memory, returns false, and replays purge on recovery.
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue(HeldSends.add("s1", entry("wipe-me", dashboard = dashA)))
        storage.failWrites = true
        val revBeforeClear = HeldSends.revision.value
        assertFalse(HeldSends.clear())
        assertTrue(HeldSends.revision.value > revBeforeClear)
        assertTrue(HeldSends.all("s1").isEmpty())
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true, includeSending = true))
        assertNotNull("disk still holds stale copy until recovery", storage.get(HeldSends.STORAGE_KEY))

        storage.failWrites = false
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue("pending clearAll must not resurrect stale disk entries", HeldSends.all("s1").isEmpty())
        assertFalse(storage.get(HeldSends.STORAGE_KEY).orEmpty().contains("wipe-me"))
    }

    @Test
    fun `failed legacy migration commit rolls back memory without bumping revision or deleting legacy file`() {
        val storage = MemoryStorage()
        val legacy = File(root, HeldSends.LEGACY_FILE_NAME).apply {
            writeText("""{"s3":[{"id":"legacy-1","text":"legacy hi","mode":"Send","dashboard":"$dashA"}]}""")
        }
        storage.failWrites = true
        val revBefore = HeldSends.revision.value
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 5_000_000L })

        assertTrue("legacy file must remain intact on failed commit", legacy.exists())
        assertNull("migration marker must not be set on failed commit", storage.get(HeldSends.LEGACY_MIGRATED_KEY))
        assertTrue("unmigrated legacy entries must not be exposed in memory", HeldSends.all("s3").isEmpty())
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true, includeSending = true))
        assertEquals("revision must not bump for rolled-back legacy entries", revBefore, HeldSends.revision.value)

        // Once storage recovers, the next launch migrates cleanly and deletes the legacy file.
        storage.failWrites = false
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 6_000_000L })
        assertFalse(legacy.exists())
        assertEquals("true", storage.get(HeldSends.LEGACY_MIGRATED_KEY))
        assertEquals(listOf("legacy-1"), HeldSends.all("s3").map { it.id })
        assertFalse("legacy entries without voiceTurn decode as typed", single("s3").voiceTurn)
        assertTrue(HeldSends.revision.value > revBefore)
    }

    @Test
    fun `rekey defers while source or target is claimed by a drain or has a Sending entry`() {
        HeldSends.add("old-key", entry("e1", dashboard = dashA))
        HeldSends.add("target-key", entry("e2", dashboard = dashA))

        // Active drain claim on source key blocks rekey.
        val claimedSource = HeldSends.claimForDrain(dashA, emptySet())
        assertEquals("old-key", claimedSource)
        assertFalse(HeldSends.rekey("old-key", "new-key"))
        assertEquals(listOf("e1"), HeldSends.all("old-key").map { it.id })
        assertTrue(HeldSends.all("new-key").isEmpty())
        HeldSends.releaseDrain("old-key")

        // Active drain claim on target key also blocks rekey.
        val claimedTarget = HeldSends.claimForDrain(dashA, setOf("old-key"))
        assertEquals("target-key", claimedTarget)
        assertFalse(HeldSends.rekey("old-key", "target-key"))
        assertEquals(listOf("e1"), HeldSends.all("old-key").map { it.id })
        HeldSends.releaseDrain("target-key")

        // Sending entry in source key blocks rekey even when not claimed by background drain.
        assertTrue(HeldSends.markSending("old-key", "e1"))
        assertFalse(HeldSends.rekey("old-key", "new-key"))
        assertEquals(listOf("e1"), HeldSends.all("old-key").map { it.id })
        assertTrue(HeldSends.markPending("old-key", "e1", possiblySent = false))

        // Once neither claimed nor Sending, rekey completes cleanly.
        assertTrue(HeldSends.rekey("old-key", "new-key"))
        assertTrue(HeldSends.all("old-key").isEmpty())
        assertEquals(listOf("e1"), HeldSends.all("new-key").map { it.id })
    }

    @Test
    fun `clear and clearDashboard purge retained pre-migration legacy plaintext file and fail closed when deletion fails`() {
        val storage = MemoryStorage()
        // Multi-dashboard unmigrated legacy file retained after failed migration commit.
        val legacy = File(root, HeldSends.LEGACY_FILE_NAME).apply {
            writeText(
                """{"s1":[{"id":"leg-a","text":"secret-a","mode":"Send","dashboard":"$dashA"}],
                    "s2":[{"id":"leg-b","text":"keep-b","mode":"Send","dashboard":"$dashB"}]}""",
            )
        }
        storage.failWrites = true
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 5_000_000L })
        assertTrue(legacy.exists())

        // clearDashboard(dashA) rewrites legacyFile without dashA while keeping dashB intact.
        assertTrue(HeldSends.clearDashboard(dashA))
        assertTrue(legacy.exists())
        val afterA = legacy.readText()
        assertFalse("dashA plaintext must be removed from legacy file", afterA.contains("secret-a"))
        assertTrue("dashB plaintext must stay intact", afterA.contains("keep-b"))

        // clearDashboard(dashB) deletes legacyFile completely once no entries remain.
        assertTrue(HeldSends.clearDashboard(dashB))
        assertFalse("legacy file should be deleted once all dashboards are purged", legacy.exists())

        // clear() deletes an unmigrated legacy file on Sign Out.
        legacy.writeText("""{"s1":[{"id":"leg-a2","text":"secret-a2","mode":"Send","dashboard":"$dashA"}]}""")
        HeldSends.useStorage(storage, legacyFile = legacy, now = { 5_000_000L })
        assertTrue(legacy.exists())
        storage.failWrites = false
        assertTrue(HeldSends.clear())
        assertFalse("clear() must delete retained legacy plaintext file", legacy.exists())

        // If retained legacy path cannot be deleted (non-empty directory), clear() fails closed and returns false.
        val stuckLegacy = File(root, "stuck-legacy.json").apply {
            mkdir()
            File(this, "keep").writeText("occupied")
        }
        HeldSends.useStorage(storage, legacyFile = stuckLegacy, now = { 5_000_000L })
        assertFalse("clear() must fail closed when legacy file cannot be deleted", HeldSends.clear())
        assertFalse("clearDashboard() must fail closed when legacy file is unreadable", HeldSends.clearDashboard(dashA))
    }

    @Test
    fun `ambiguous reconciliation suppresses notification when chat is visible and retries when disk write fails`() = runTest {
        val storage = MemoryStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        HeldSends.add("s-vis", entry("vis-1", text = "yes", possiblySent = true, submissionId = "sub-vis", priorMatchingUserCount = 0))
        val notified = mutableListOf<String>()

        // Storage write failure during ambiguous reconciliation returns Retry without notifying or marking Failed.
        storage.failWrites = true
        assertEquals(
            DrainResult.Retry,
            controller(
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage("h1", Role.User, "yes")), false) },
                onFailed = { key, failed, _ -> notified += "$key:${failed.id}" },
            ).drainOnce(),
        )
        assertEquals(OutboxStatus.Pending, single("s-vis").status)
        assertTrue(notified.isEmpty())

        // Once storage recovers and chat is visible, marks Failed without firing off-screen notification.
        storage.failWrites = false
        assertEquals(
            DrainResult.Idle,
            controller(
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage("h1", Role.User, "yes")), false) },
                isVisible = { key, _, _ -> key == "s-vis" },
                onFailed = { key, failed, _ -> notified += "$key:${failed.id}" },
            ).drainOnce(),
        )
        assertEquals(OutboxStatus.Failed, single("s-vis").status)
        assertTrue("visible chat must suppress off-screen ambiguous failure notification", notified.isEmpty())
    }
}
