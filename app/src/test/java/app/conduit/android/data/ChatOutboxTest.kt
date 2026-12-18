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

    private lateinit var root: File
    private val dashA = "https://a.example"
    private val dashB = "https://b.example"

    private fun entry(
        id: String,
        dashboard: String = dashA,
        profile: String? = "default",
        mode: HeldSendMode = HeldSendMode.Send,
        status: OutboxStatus = OutboxStatus.Pending,
        possiblySent: Boolean = false,
        submissionId: String = "sub-$id",
        createdAtMs: Long = System.currentTimeMillis(),
        draftText: String? = null,
        replyQuote: String? = null,
        errorMessage: String? = null,
        chatTitle: String? = null,
        botDisplayName: String? = null,
        dashboardId: String? = "dash-a",
    ) = HeldSends.Held(
        id = id,
        text = "msg-$id",
        mode = mode,
        possiblySent = possiblySent,
        draftText = draftText,
        replyQuote = replyQuote,
        profile = profile,
        dashboard = dashboard,
        submissionId = submissionId,
        status = status,
        errorMessage = errorMessage,
        createdAtMs = createdAtMs,
        chatTitle = chatTitle,
        botDisplayName = botDisplayName,
        dashboardId = dashboardId,
    )

    @Before
    fun setUp() {
        root = Files.createTempDirectory("chat-outbox-test").toFile()
        HeldSends.useStorage(null)
        HeldSends.clear()
    }

    @After
    fun tearDown() {
        HeldSends.useStorage(null)
        HeldSends.clear()
        root.deleteRecursively()
    }

    @Test
    fun `storage round-trips enhanced fields and recovers from corrupt JSON`() {
        val storage = InMemoryOutboxStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        val item = entry(
            id = "e1",
            status = OutboxStatus.Failed,
            errorMessage = "refused",
            draftText = "original draft",
            replyQuote = "quoted",
            chatTitle = "Deploy chat",
            botDisplayName = "Atlas",
            dashboardId = "dash-1",
        )
        HeldSends.add("s1", item)

        // Simulate cold restart.
        HeldSends.useStorage(null)
        HeldSends.clear()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertEquals(listOf(item), HeldSends.all("s1"))

        // Corrupt JSON resets cleanly without throwing.
        storage.put(ChatOutboxConstants.STORAGE_KEY, "{not-valid-json")
        HeldSends.useStorage(null)
        HeldSends.clear()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        assertTrue(HeldSends.allSessions().isEmpty())
    }

    @Test
    fun `legacy plaintext file migrates into encrypted storage and is deleted`() {
        val legacy = File(root, ChatOutboxConstants.LEGACY_FILE_NAME)
        legacy.writeText(
            """{"s1":[{"id":"old-1","text":"legacy hello","mode":"Send","dashboard":"$dashA","profile":"atlas"}]}""",
        )
        val storage = InMemoryOutboxStorage()

        HeldSends.useStorage(storage, legacyFile = legacy, now = { 5_000_000L })

        assertFalse("legacy file should be deleted after migration", legacy.exists())
        val migrated = HeldSends.all("s1").single()
        assertEquals("old-1", migrated.id)
        assertEquals("legacy hello", migrated.text)
        assertEquals("atlas", migrated.profile)
        assertEquals(5_000_000L, migrated.createdAtMs)
        assertTrue(migrated.submissionId.isNotBlank())
        assertNotNull(storage.get(ChatOutboxConstants.STORAGE_KEY))
    }

    @Test
    fun `crash recovery converts Sending entries to Pending with possiblySent`() {
        val storage = InMemoryOutboxStorage()
        HeldSends.useStorage(storage, now = { 2_000_000L })
        HeldSends.add("s1", entry("inflight", status = OutboxStatus.Sending, possiblySent = false))

        HeldSends.useStorage(null)
        HeldSends.clear()
        HeldSends.useStorage(storage, now = { 2_000_000L })

        val recovered = HeldSends.all("s1").single()
        assertEquals(OutboxStatus.Pending, recovered.status)
        assertTrue(recovered.possiblySent)
    }

    @Test
    fun `prunes entries past 7-day TTL and caps total at 200`() {
        val nowMs = 10L * 24L * 60L * 60L * 1000L
        val storage = InMemoryOutboxStorage()
        HeldSends.useStorage(storage, now = { nowMs })
        val expiredAt = nowMs - ChatOutboxConstants.MAX_AGE_MS - 1_000L
        HeldSends.add("s-old", entry("expired", createdAtMs = expiredAt))
        assertTrue(HeldSends.all("s-old").isEmpty())

        for (i in 1..205) {
            HeldSends.add("s1", entry("e$i", createdAtMs = nowMs - (300 - i) * 1_000L))
        }
        val kept = HeldSends.all("s1")
        assertEquals(ChatOutboxConstants.MAX_ENTRIES, kept.size)
        assertEquals("e6", kept.first().id)
        assertEquals("e205", kept.last().id)
    }

    @Test
    fun `clearDashboard wipes only normalized matching URL and switch preserves others`() {
        HeldSends.add("s1", entry("a", dashboard = "HTTPS://A.EXAMPLE/"))
        HeldSends.add("s2", entry("b", dashboard = dashB))

        HeldSends.clearDashboard("https://a.example")

        assertTrue(HeldSends.all("s1").isEmpty())
        assertEquals(listOf("b"), HeldSends.all("s2").map { it.id })
    }

    @Test
    fun `drain returns Idle immediately when signed out`() = runTest {
        HeldSends.add("s1", entry("a", dashboard = dashA))
        var connected = false
        val controller = OutboxDrainController(
            activeDashboardScope = { "   " },
            isLocked = { false },
            isSocketOpen = { false },
            ensureConnecting = { connected = true },
            awaitSocketOpen = { true },
            resumeSession = { stored, _ -> error("should not resume $stored") },
            sendMessage = { _, _, _ -> error("should not send") },
        )

        assertEquals(DrainResult.Idle, controller.drainOnce())
        assertFalse(connected)
        assertEquals(1, HeldSends.all("s1").size)
    }

    @Test
    fun `drain defers when App Lock is locked`() = runTest {
        HeldSends.add("s1", entry("a", dashboard = dashA))
        var connected = false
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { true },
            isSocketOpen = { false },
            ensureConnecting = { connected = true },
            awaitSocketOpen = { true },
            resumeSession = { stored, _ -> error("should not resume $stored") },
            sendMessage = { _, _, _ -> error("should not send") },
        )

        assertEquals(DrainResult.Deferred, controller.drainOnce())
        assertFalse(connected)
        assertEquals(1, HeldSends.all("s1").size)
    }

    @Test
    fun `drain wakes reconnect non-destructively and delivers FIFO skipping open chats`() = runTest {
        HeldSends.add("s1", entry("1", submissionId = "sub-1"))
        HeldSends.add("s1", entry("2", submissionId = "sub-2"))
        HeldSends.add("s2", entry("open"))
        HeldSends.showing(Any(), "s2")

        var wakeCalls = 0
        var socketOpen = false
        val sent = mutableListOf<Triple<String, String, String>>()
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { socketOpen },
            ensureConnecting = { wakeCalls += 1 },
            awaitSocketOpen = { socketOpen = true; true },
            resumeSession = { stored, _ -> Resumed(ChatIds("live-$stored", stored), emptyList(), running = false) },
            sendMessage = { live, text, subId -> sent += Triple(live, text, subId) },
        )

        assertEquals(DrainResult.Delivered, controller.drainOnce())
        assertEquals(1, wakeCalls)
        assertEquals(
            listOf(
                Triple("live-s1", "msg-1", "sub-1"),
                Triple("live-s1", "msg-2", "sub-2"),
            ),
            sent,
        )
        assertTrue(HeldSends.all("s1").isEmpty())
        assertEquals(1, HeldSends.all("s2").size)
    }

    @Test
    fun `drain reconciles possiblySent entries against resumed transcript before sending`() = runTest {
        HeldSends.add("s1", entry("already", possiblySent = true, submissionId = "sub-already"))
        HeldSends.add("s1", entry("missing", possiblySent = true, submissionId = "sub-missing"))
        val sent = mutableListOf<Pair<String, String>>()
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { stored, _ ->
                Resumed(
                    ids = ChatIds("live-$stored", stored),
                    messages = listOf(ChatMessage(id = "r1", role = Role.User, text = "msg-already")),
                    running = false,
                )
            },
            sendMessage = { _, text, subId -> sent += text to subId },
        )

        assertEquals(DrainResult.Delivered, controller.drainOnce())
        assertEquals(listOf("msg-missing" to "sub-missing"), sent)
        assertTrue(HeldSends.all("s1").isEmpty())
    }

    @Test
    fun `drain retries socket close and timeout with possiblySent while continuing other chats`() = runTest {
        HeldSends.add("s1", entry("eof", submissionId = "sub-eof"))
        HeldSends.add("s2", entry("not-sent", submissionId = "sub-notsent"))
        HeldSends.add("s3", entry("timed-out", submissionId = "sub-timeout"))
        HeldSends.add("s4", entry("ok", submissionId = "sub-ok"))
        val sent = mutableListOf<String>()
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { stored, _ -> Resumed(ChatIds("live-$stored", stored), emptyList(), running = false) },
            sendMessage = { live, text, _ ->
                when (live) {
                    "live-s1" -> throw RpcSocketClosedException("socket closed: EOF")
                    "live-s2" -> throw RpcSocketClosedException("socket is not open")
                    "live-s3" -> withTimeout(1) { delay(50) }
                    else -> sent += text
                }
            },
        )

        assertEquals(DrainResult.Retry, controller.drainOnce())
        assertEquals(listOf("msg-ok"), sent)
        assertTrue(HeldSends.all("s1").single().possiblySent)
        assertEquals(OutboxStatus.Pending, HeldSends.all("s1").single().status)
        assertFalse(HeldSends.all("s2").single().possiblySent)
        assertEquals(OutboxStatus.Pending, HeldSends.all("s2").single().status)
        assertTrue(HeldSends.all("s3").single().possiblySent)
        assertEquals(OutboxStatus.Pending, HeldSends.all("s3").single().status)
        assertTrue(HeldSends.all("s4").isEmpty())
    }

    @Test
    fun `terminal RpcError marks Failed, stops FIFO for chat, notifies only when off-screen, and continues others`() = runTest {
        HeldSends.add("s1", entry("fail", draftText = "draft-1", replyQuote = "quote-1"))
        HeldSends.add("s1", entry("blocked"))
        HeldSends.add("s2", entry("visible-fail"))
        HeldSends.add("s3", entry("ok"))

        val notified = mutableListOf<Pair<String, String>>()
        val sent = mutableListOf<String>()
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { stored, _ -> Resumed(ChatIds("live-$stored", stored), emptyList(), running = false) },
            sendMessage = { live, text, _ ->
                when (live) {
                    "live-s1", "live-s2" -> throw RpcError(4001, "session closed", null)
                    else -> sent += text
                }
            },
            isChatVisible = { key, _, _ -> key == "s2" },
            onEntryFailed = { key, failed, msg -> notified += key to "${failed.id}:$msg" },
        )

        assertEquals(DrainResult.Delivered, controller.drainOnce())
        val failed = HeldSends.all("s1").first()
        assertEquals(OutboxStatus.Failed, failed.status)
        assertEquals("draft-1", failed.draftText)
        assertEquals("quote-1", failed.replyQuote)
        assertEquals(OutboxStatus.Pending, HeldSends.all("s1")[1].status)
        assertEquals(listOf("msg-ok"), sent)
        assertEquals(1, notified.size)
        assertEquals("s1", notified.single().first)
    }

    @Test
    fun `sign out mid-send suppresses failure notification`() = runTest {
        HeldSends.add("s1", entry("a"))
        var notified = false
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { stored, _ -> Resumed(ChatIds("live-$stored", stored), emptyList(), running = false) },
            sendMessage = { _, _, _ ->
                HeldSends.clear()
                throw RpcError(4001, "session closed", null)
            },
            onEntryFailed = { _, _, _ -> notified = true },
        )

        controller.drainOnce()
        assertFalse(notified)
    }

    @Test
    fun `OutboxRetryReceiver authorization enforces lock and dashboard binding`() {
        assertTrue(
            OutboxRetryReceiver.isRetryAuthorized(
                expectedDashboardId = "dash-a",
                activeDashboardId = "dash-a",
                expectedDashboardScope = "https://a.example/",
                activeDashboardScope = "https://a.example",
                isLocked = false,
            ),
        )
        assertFalse(
            OutboxRetryReceiver.isRetryAuthorized(
                expectedDashboardId = "dash-a",
                activeDashboardId = "dash-a",
                expectedDashboardScope = dashA,
                activeDashboardScope = dashA,
                isLocked = true,
            ),
        )
        assertFalse(
            OutboxRetryReceiver.isRetryAuthorized(
                expectedDashboardId = "dash-a",
                activeDashboardId = "dash-b",
                expectedDashboardScope = dashA,
                activeDashboardScope = dashA,
                isLocked = false,
            ),
        )
        assertFalse(
            OutboxRetryReceiver.isRetryAuthorized(
                expectedDashboardId = null,
                activeDashboardId = "dash-a",
                expectedDashboardScope = dashA,
                activeDashboardScope = dashB,
                isLocked = false,
            ),
        )
        assertFalse(
            OutboxRetryReceiver.isRetryAuthorized(
                expectedDashboardId = null,
                activeDashboardId = null,
                expectedDashboardScope = null,
                activeDashboardScope = dashA,
                isLocked = false,
            ),
        )
    }

    @Test
    fun `formatOutboxFailure respects lock-screen privacy levels`() {
        val item = entry(id = "f1", chatTitle = "Secret Project", botDisplayName = "Atlas")
        val generic = PushNotifier.formatOutboxFailure(item, "quota exceeded", NotificationDetail.Generic)
        assertEquals("Message not sent", generic.title)
        assertFalse(generic.body.orEmpty().contains("Secret Project"))
        assertFalse(generic.body.orEmpty().contains("quota exceeded"))

        val names = PushNotifier.formatOutboxFailure(item, "quota exceeded", NotificationDetail.ChatNames)
        assertEquals("Secret Project", names.title)
        assertFalse(names.body.orEmpty().contains("quota exceeded"))

        val previews = PushNotifier.formatOutboxFailure(item, "quota exceeded", NotificationDetail.Previews)
        assertEquals("Secret Project", previews.title)
        assertEquals("quota exceeded", previews.body)
    }

    @Test
    fun `OutboxDrainJobService reschedules only on Retry and when unlocked with active pending`() {
        assertTrue(OutboxDrainJobService.shouldReschedule(DrainResult.Retry))
        assertFalse(OutboxDrainJobService.shouldReschedule(DrainResult.Deferred))
        assertFalse(OutboxDrainJobService.shouldReschedule(DrainResult.Delivered))
        assertFalse(OutboxDrainJobService.shouldReschedule(DrainResult.Idle))

        assertTrue(OutboxDrainJobService.shouldReschedule(hasPendingForActiveDashboard = true, isLocked = false))
        assertFalse(OutboxDrainJobService.shouldReschedule(hasPendingForActiveDashboard = true, isLocked = true))
        assertFalse(OutboxDrainJobService.shouldReschedule(hasPendingForActiveDashboard = false, isLocked = false))
        assertFalse(OutboxDrainJobService.shouldReschedule(hasPendingForActiveDashboard = false, isLocked = true))
    }

    @Test
    fun `permanent resumeSession RpcError marks head Failed, notifies off-screen, and drains other chats`() = runTest {
        HeldSends.add("s1", entry("deleted-chat", draftText = "draft-del", replyQuote = "quote-del"))
        HeldSends.add("s2", entry("visible-deleted"))
        HeldSends.add("s3", entry("ok"))
        val notified = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val scheduleUpdates = mutableListOf<Boolean>()
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { stored, _ ->
                if (stored == "s1" || stored == "s2") throw RpcError(404, "not_found", null)
                Resumed(ChatIds("live-$stored", stored), emptyList(), running = false)
            },
            sendMessage = { _, text, _ -> sent += text },
            isChatVisible = { key, _, _ -> key == "s2" },
            onEntryFailed = { key, failed, _ -> notified += "$key:${failed.id}" },
            onScheduleChanged = { scheduleUpdates += it },
        )

        assertEquals(DrainResult.Delivered, controller.drainOnce())
        val failed = HeldSends.all("s1").single()
        assertEquals(OutboxStatus.Failed, failed.status)
        assertEquals("draft-del", failed.draftText)
        assertEquals("quote-del", failed.replyQuote)
        assertEquals(listOf("s1:deleted-chat"), notified)
        assertEquals(listOf("msg-ok"), sent)
        assertEquals(listOf(false), scheduleUpdates)
    }

    @Test
    fun `permanent resumeSession RpcError after dashboard switch returns Idle without failing entry`() = runTest {
        HeldSends.add("s1", entry("a", dashboard = dashA))
        var active = dashA
        var notified = false
        val controller = OutboxDrainController(
            activeDashboardScope = { active },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { _, _ ->
                active = dashB
                throw RpcError(404, "not_found", null)
            },
            sendMessage = { _, _, _ -> error("should not send") },
            onEntryFailed = { _, _, _ -> notified = true },
        )

        assertEquals(DrainResult.Idle, controller.drainOnce())
        assertEquals(OutboxStatus.Pending, HeldSends.all("s1").single().status)
        assertFalse(notified)
    }

    @Test
    fun `retryable resumeSession failures keep entries Pending and return Retry`() = runTest {
        HeldSends.add("s1", entry("io"))
        HeldSends.add("s2", entry("sock"))
        HeldSends.add("s3", entry("timeout"))
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { true },
            ensureConnecting = {},
            awaitSocketOpen = { true },
            resumeSession = { stored, _ ->
                when (stored) {
                    "s1" -> throw IOException("network reset")
                    "s2" -> throw RpcSocketClosedException("socket closed")
                    else -> {
                        withTimeout(1) { delay(50) }
                        error("should have timed out")
                    }
                }
            },
            sendMessage = { _, _, _ -> error("should not send") },
        )

        assertEquals(DrainResult.Retry, controller.drainOnce())
        assertEquals(OutboxStatus.Pending, HeldSends.all("s1").single().status)
        assertEquals(OutboxStatus.Pending, HeldSends.all("s2").single().status)
        assertEquals(OutboxStatus.Pending, HeldSends.all("s3").single().status)
    }

    @Test
    fun `hasPendingForDashboard respects includeOpen and scopes onScheduleChanged to active dashboard`() = runTest {
        HeldSends.add("s-other", entry("b", dashboard = dashB))
        assertFalse(HeldSends.hasPendingForDashboard(dashA, includeOpen = true))
        assertTrue(HeldSends.hasPendingForDashboard(dashB, includeOpen = false))

        val scheduleUpdates = mutableListOf<Boolean>()
        val controller = OutboxDrainController(
            activeDashboardScope = { dashA },
            isLocked = { false },
            isSocketOpen = { false },
            ensureConnecting = {},
            awaitSocketOpen = { false },
            resumeSession = { _, _ -> error("should not resume") },
            sendMessage = { _, _, _ -> error("should not send") },
            onScheduleChanged = { scheduleUpdates += it },
        )

        assertEquals(DrainResult.Idle, controller.drainOnce())
        assertEquals(listOf(false), scheduleUpdates)

        HeldSends.add("s-open", entry("open", dashboard = dashA))
        HeldSends.showing(Any(), "s-open")
        assertFalse(HeldSends.hasPendingForDashboard(dashA))
        assertTrue(HeldSends.hasPendingForDashboard(dashA, includeOpen = true))

        assertEquals(DrainResult.Idle, controller.drainOnce())
        assertEquals(listOf(false, true), scheduleUpdates)
    }
}
