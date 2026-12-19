package app.conduit.android.data

import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.push.NotificationDetail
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatOutboxTest {

    private class MemoryStorage : OutboxStorage {
        private val map = mutableMapOf<String, String>()
        @Synchronized override fun get(key: String) = map[key]
        @Synchronized override fun put(key: String, value: String) { map[key] = value }
        @Synchronized override fun remove(key: String) { map.remove(key) }
    }

    private lateinit var root: File
    private val dashA = "https://a.example"
    private val dashB = "https://b.example"

    private fun single(key: String) = HeldSends.all(key).single()

    private fun entry(
        id: String,
        dashboard: String = dashA,
        status: OutboxStatus = OutboxStatus.Pending,
        possiblySent: Boolean = false,
        submissionId: String = "sub-$id",
        createdAtMs: Long = System.currentTimeMillis(),
        draftText: String? = null,
        replyQuote: String? = null,
        errorMessage: String? = null,
        chatTitle: String? = null,
    ) = HeldSends.Held(
        id = id, text = "msg-$id", mode = HeldSendMode.Send, possiblySent = possiblySent,
        draftText = draftText, replyQuote = replyQuote, profile = "default", dashboard = dashboard,
        submissionId = submissionId, status = status, errorMessage = errorMessage,
        createdAtMs = createdAtMs, chatTitle = chatTitle, botDisplayName = "Atlas", dashboardId = "dash-a",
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
    ) = OutboxDrainController(
        activeScope, locked, socketOpen, ensureConnecting, awaitSocketOpen,
        resume, send, onFailed, isVisible, onSchedule,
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
        val failed = entry("e1", status = OutboxStatus.Failed, errorMessage = "refused", draftText = "draft", replyQuote = "quote", chatTitle = "Deploy")
        HeldSends.add("s1", failed)
        HeldSends.add("s2", entry("inflight", status = OutboxStatus.Sending))

        // Cold restart: fields round-trip and Sending recovers to Pending + possiblySent.
        HeldSends.useStorage(null); HeldSends.clear()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertEquals(listOf(failed), HeldSends.all("s1"))
        assertEquals(OutboxStatus.Pending, single("s2").status)
        assertTrue(single("s2").possiblySent)

        // Corrupt JSON resets cleanly without throwing.
        storage.put(HeldSends.STORAGE_KEY, "{not-valid-json")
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
                resume = { s, _ -> Resumed(ChatIds("live-$s", s), listOf(ChatMessage(id = "r1", role = Role.User, text = "msg-already")), false) },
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
}
