package app.conduit.android.ui

import app.conduit.android.data.BotLiveChats
import app.conduit.android.data.BotLiveStatus
import app.conduit.android.data.BotPortraitStatus
import app.conduit.android.data.BotWorkApi
import app.conduit.android.data.BotWorkCoordination
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkPolicy
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.BotWorkTransport
import app.conduit.android.data.NeedsYouApi
import app.conduit.android.data.NeedsYouItem
import app.conduit.android.data.NeedsYouKind
import app.conduit.android.data.NeedsYouStore
import app.conduit.android.data.NeedsYouWorkWait
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BotsWorkstreamsTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun workSnapshot(
        profile: String = "atlas",
        policy: BotWorkPolicy = BotWorkPolicy.LOOKUPS,
        workingCount: Int = 0,
        rawNeedsYouCount: Int = 0,
        questionCount: Int = 0,
        readyCount: Int = 0,
        isKept: Boolean = false,
        items: List<BotWorkItem> = emptyList(),
        knownSessionIds: Set<String> = emptySet(),
    ): BotWorkSnapshot = BotWorkSnapshot(
        profile = profile,
        policy = policy.wire,
        botName = profile.replaceFirstChar { it.uppercase() },
        workingCount = workingCount,
        needsYouCount = rawNeedsYouCount + questionCount,
        rawNeedsYouCount = rawNeedsYouCount,
        questionCount = questionCount,
        readyCount = readyCount,
        items = items,
        knownSessionIds = knownSessionIds,
        isKept = isKept,
    )

    private fun proposalItem(id: String, text: String): BotWorkCoordination.CoordinationItem =
        BotWorkCoordination.CoordinationItem.parse(
            Json.parseToJsonElement(
                """{"id":"$id","kind":"proposal","at":100.0,"text":"$text","status":"open","actions":["approve","decline"]}""",
            ) as JsonObject,
        )!!

    private fun reportedCaps(vararg caps: String): NotifierPluginCapabilities =
        NotifierPluginCapabilities(
            state = NotifierPluginCapabilities.State.Reported(
                version = "0.240.0",
                capabilities = caps.toSet(),
            ),
        )

    // --- Finish Ripple detection (BotFinishRipple) ---

    @Test
    fun `finish ripple fires on live readyCount increase on same dashboard`() {
        val prev = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 1, isKept = false))
        val next = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 2, isKept = false))
        assertTrue(BotFinishRipple.shouldRipple(prev, next))
    }

    @Test
    fun `finish ripple never fires on cold-start cache hydration when previous is kept`() {
        val cached = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 1, isKept = true))
        val live = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 3, isKept = false))
        assertFalse(BotFinishRipple.shouldRipple(cached, live))
    }

    @Test
    fun `finish ripple never fires on dashboard switch or initial observation`() {
        val dashA = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 1, isKept = false))
        val dashB = BotReadyCountSample.of("https://dash-b", workSnapshot(readyCount = 4, isKept = false))
        assertFalse(BotFinishRipple.shouldRipple(null, dashA))
        assertFalse(BotFinishRipple.shouldRipple(dashA, dashB))
    }

    @Test
    fun `finish ripple never fires when readyCount is unchanged decreased or null`() {
        val two = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 2, isKept = false))
        val one = BotReadyCountSample.of("https://dash-a", workSnapshot(readyCount = 1, isKept = false))
        val empty = BotReadyCountSample.of("https://dash-a", null)
        assertFalse(BotFinishRipple.shouldRipple(two, two))
        assertFalse(BotFinishRipple.shouldRipple(two, one))
        assertFalse(BotFinishRipple.shouldRipple(empty, two))
        assertFalse(BotFinishRipple.shouldRipple(one, empty))
    }

    @Test
    fun `finish ripple frame interpolates scale and opacity cleanly`() {
        val (startScale, startAlpha) = BotFinishRipple.rippleFrame(0L)
        assertEquals(1.0f, startScale, 0.001f)
        assertEquals(0.9f, startAlpha, 0.001f)

        val (midScale, midAlpha) = BotFinishRipple.rippleFrame(BotFinishRipple.RIPPLE_DURATION_MS / 2)
        assertEquals(1.45f, midScale, 0.001f)
        assertEquals(0.45f, midAlpha, 0.001f)

        val (endScale, endAlpha) = BotFinishRipple.rippleFrame(BotFinishRipple.RIPPLE_DURATION_MS * 2)
        assertEquals(1.9f, endScale, 0.001f)
        assertEquals(0.0f, endAlpha, 0.001f)
    }

    // --- Live chats & NeedsYou merge (BotsWorkstreamsLogic.botLiveChats) ---

    @Test
    fun `botLiveChats adds regular chat waits while excluding workstreams rooms and asked questions`() {
        val askedQuestion = proposalItem(id = "P1", text = "Proceed with deploy?")
        val waits = listOf(
            // Regular chat approval -> counted
            NeedsYouItem(
                waitId = "w-regular",
                profile = "atlas",
                kind = NeedsYouKind.APPROVAL,
                sessionIds = listOf("chat-1"),
                since = 200.0,
            ),
            // Workstream wait -> excluded via leavingOut
            NeedsYouItem(
                waitId = "w-work",
                profile = "atlas",
                kind = NeedsYouKind.WORKSTREAM,
                sessionIds = listOf("ws-1"),
                work = "W1",
                workWait = NeedsYouWorkWait.INTERRUPTED,
                since = 210.0,
            ),
            // Asked question -> excluded because work.needsYouCount already includes counts.questions
            NeedsYouItem(
                waitId = "asked-P1",
                profile = "atlas",
                kind = NeedsYouKind.QUESTION,
                sessionIds = listOf("chat-2"),
                asked = askedQuestion,
                since = 220.0,
            ),
            // Group room wait -> excluded
            NeedsYouItem(
                waitId = "w-room",
                profile = "atlas",
                kind = NeedsYouKind.APPROVAL,
                sessionIds = listOf("room-chat"),
                roomId = "room-9",
                since = 230.0,
            ),
            // Another bot's wait -> excluded
            NeedsYouItem(
                waitId = "w-other",
                profile = "nova",
                kind = NeedsYouKind.APPROVAL,
                sessionIds = listOf("chat-9"),
                since = 240.0,
            ),
        )
        val rows = listOf(
            BotLiveStatus.Row(runtimeId = "r1", storedId = "chat-1", status = "waiting", profileScoped = true),
            BotLiveStatus.Row(runtimeId = "r2", storedId = "ws-1", status = "working", profileScoped = true),
            BotLiveStatus.Row(runtimeId = "r3", storedId = "chat-3", status = "working", profileScoped = true),
        )

        val live = BotsWorkstreamsLogic.botLiveChats(
            profile = "atlas",
            rows = rows,
            needsYouItems = waits,
            leavingOut = setOf("ws-1"),
        )
        assertEquals(BotLiveChats(waiting = 1, working = 1), live)

        // Combined with work.needsYouCount (1 raw + 1 question = 2) -> total NeedsYou(3)
        val snap = workSnapshot(profile = "atlas", rawNeedsYouCount = 1, questionCount = 1, knownSessionIds = setOf("ws-1"))
        assertEquals(BotPortraitStatus.NeedsYou(3), BotPortraitStatus.of(snap, emptyList(), live))
    }

    // --- Portrait Pill Tap routing (chatWaitThePillOpens) ---

    @Test
    fun `portrait pill opens waiting chat directly only when NeedsYou has zero workstream waits`() {
        val chatWait = NeedsYouItem(
            waitId = "w-1",
            profile = "atlas",
            kind = NeedsYouKind.APPROVAL,
            sessionIds = listOf("chat-42"),
            title = "Deploy check",
            since = 500.0,
        )

        // Regular chat wait + work.needsYouCount == 0 -> opens waiting chat directly
        val openDirectly = BotsWorkstreamsLogic.chatWaitThePillOpens(
            profile = "atlas",
            status = BotPortraitStatus.NeedsYou(1),
            snapshot = workSnapshot(profile = "atlas", rawNeedsYouCount = 0, questionCount = 0),
            servesBotWorkstreams = true,
            needsYouItems = listOf(chatWait),
        )
        assertEquals(chatWait, openDirectly)

        // Workstream wait present (work.needsYouCount > 0) -> returns null so BotOverviewSheet opens
        val openOverview = BotsWorkstreamsLogic.chatWaitThePillOpens(
            profile = "atlas",
            status = BotPortraitStatus.NeedsYou(2),
            snapshot = workSnapshot(profile = "atlas", rawNeedsYouCount = 1),
            servesBotWorkstreams = true,
            needsYouItems = listOf(chatWait),
        )
        assertNull(openOverview)

        // Open coordination question present (questionCount > 0 -> needsYouCount == 1) -> BotOverviewSheet opens
        val openOverviewForQuestion = BotsWorkstreamsLogic.chatWaitThePillOpens(
            profile = "atlas",
            status = BotPortraitStatus.NeedsYou(1),
            snapshot = workSnapshot(profile = "atlas", questionCount = 1),
            servesBotWorkstreams = true,
            needsYouItems = listOf(chatWait),
        )
        assertNull(openOverviewForQuestion)

        // Non-NeedsYou status (e.g. Working) -> BotOverviewSheet opens
        val workingStatus = BotsWorkstreamsLogic.chatWaitThePillOpens(
            profile = "atlas",
            status = BotPortraitStatus.Working(2),
            snapshot = workSnapshot(profile = "atlas", workingCount = 2),
            servesBotWorkstreams = true,
            needsYouItems = listOf(chatWait),
        )
        assertNull(workingStatus)

        // When plugin does not serve workstreams, work snapshot is ignored -> waiting chat opens directly
        val withoutWorkstreamsCap = BotsWorkstreamsLogic.chatWaitThePillOpens(
            profile = "atlas",
            status = BotPortraitStatus.NeedsYou(1),
            snapshot = workSnapshot(profile = "atlas", rawNeedsYouCount = 2),
            servesBotWorkstreams = false,
            needsYouItems = listOf(chatWait),
        )
        assertEquals(chatWait, withoutWorkstreamsCap)
    }

    @Test
    fun `portrait pill falls back to profile-scoped registry waiting row when NeedsYouStore is empty`() {
        val rows = listOf(
            BotLiveStatus.Row(runtimeId = "rt-1", storedId = "stored-9", status = "waiting", profileScoped = true),
        )
        val resolved = BotsWorkstreamsLogic.chatWaitThePillOpens(
            profile = "atlas",
            status = BotPortraitStatus.NeedsYou(1),
            snapshot = workSnapshot(profile = "atlas", rawNeedsYouCount = 0),
            servesBotWorkstreams = true,
            needsYouItems = emptyList(),
            liveRows = rows,
        )
        assertNotNull(resolved)
        assertEquals(listOf("stored-9"), resolved!!.sessionIds)
        assertEquals("atlas", resolved.profile)
    }

    // --- SessionsScreen Needs You tap routing ---

    @Test
    fun `resolveNeedsYouTap routes workstreams and asked questions directly with revealsCard false`() {
        val workstreamWait = NeedsYouItem(
            waitId = "ws-wait-1",
            profile = "atlas",
            kind = NeedsYouKind.WORKSTREAM,
            sessionIds = listOf("ws-session-1"),
            work = "W3",
            workWait = NeedsYouWorkWait.INTERRUPTED,
        )
        val wsAction = BotsWorkstreamsLogic.resolveNeedsYouTap(workstreamWait)
        assertEquals(
            NeedsYouTapAction.OpenChat(
                sessionId = "ws-session-1",
                profile = "atlas",
                revealsCard = false,
                isWorkstream = true,
            ),
            wsAction,
        )

        val askedItem = NeedsYouItem(
            waitId = "asked-P7",
            profile = "atlas",
            kind = NeedsYouKind.QUESTION,
            sessionIds = listOf("bot-chat-1"),
            asked = proposalItem(id = "P7", text = "Merge PR?"),
        )
        val askedAction = BotsWorkstreamsLogic.resolveNeedsYouTap(askedItem)
        assertEquals(
            NeedsYouTapAction.OpenChat(
                sessionId = "bot-chat-1",
                profile = "atlas",
                revealsCard = false,
                isWorkstream = false,
            ),
            askedAction,
        )

        val regularApproval = NeedsYouItem(
            waitId = "appr-1",
            profile = "atlas",
            kind = NeedsYouKind.APPROVAL,
            sessionIds = listOf("chat-7"),
        )
        assertEquals(
            NeedsYouTapAction.OpenChat(
                sessionId = "chat-7",
                profile = "atlas",
                revealsCard = true,
                isWorkstream = false,
            ),
            BotsWorkstreamsLogic.resolveNeedsYouTap(regularApproval),
        )

        val groupApproval = NeedsYouItem(
            waitId = "room-1",
            profile = "atlas",
            kind = NeedsYouKind.APPROVAL,
            sessionIds = listOf("room-session"),
            roomId = "grp-99",
        )
        assertEquals(
            NeedsYouTapAction.OpenGroupRoom("grp-99"),
            BotsWorkstreamsLogic.resolveNeedsYouTap(groupApproval),
        )
    }

    @Test
    fun `a bot of another dashboard that waits without a listed item is counted there alone`() {
        val bots = listOf("work", "third").flatMap { id -> listOf("atlas", "nova").map { BotProfile(it, dashboardId = id) } }
        val statuses = mapOf(
            "work\u001Fatlas" to BotPortraitStatus.NeedsYou(2),
            "work\u001Fnova" to BotPortraitStatus.Working(1),
            "third\u001Fatlas" to BotPortraitStatus.NeedsYou(1),
        )
        val listed = NeedsYouItem(waitId = "w1", profile = "Atlas", kind = NeedsYouKind.APPROVAL, sessionIds = listOf("s1"))
        fun waiting(waits: Map<String, List<NeedsYouItem>>) =
            BotsWorkstreamsLogic.uncoveredFarBots(bots, statuses, waits).map { (bot, count) -> Triple(bot.dashboardId, bot.name, count) }
        assertEquals(listOf(Triple("work", "atlas", 2), Triple("third", "atlas", 1)), waiting(emptyMap()))
        assertEquals("its own list covers it, no other's", listOf(Triple("third", "atlas", 1)), waiting(mapOf("work" to listOf(listed))))
    }

    @Test
    fun `SessionsScreen Needs You counts deduplicate profiles covered by NeedsYouStore`() {
        val waits = listOf(
            NeedsYouItem(waitId = "w1", profile = "atlas", kind = NeedsYouKind.WORKSTREAM, sessionIds = listOf("s1"), work = "W1"),
            NeedsYouItem(waitId = "w2", profile = "atlas", kind = NeedsYouKind.APPROVAL, sessionIds = listOf("s2")),
        )
        val statuses = mapOf(
            "atlas" to BotPortraitStatus.NeedsYou(2),
            "nova" to BotPortraitStatus.NeedsYou(1),
            "idle" to BotPortraitStatus.Working(1),
        )
        assertEquals(listOf("nova" to 1), BotsWorkstreamsLogic.uncoveredNeedsYouBots(waits, statuses))
        assertEquals(4, BotsWorkstreamsLogic.totalNeedsYouCount(waits, statuses, unreadSessionsCount = 1))
        assertEquals(2, BotsWorkstreamsLogic.waitingCountForProfile("atlas", statuses, waits))
        assertEquals(1, BotsWorkstreamsLogic.waitingCountForProfile("nova", statuses, waits))
    }

    // --- BotsViewModel reactive BotWorkStore & NeedsYouStore integration ---

    @Test
    fun `BotsViewModel reacts live to shared BotWorkStore and NeedsYouStore updates without polling`() = runTest(dispatcher) {
        val conn = FakeConnection().apply {
            botRosterResult = BotRosterSnapshot(
                bots = listOf(BotProfile(name = "atlas", displayName = "Atlas")),
            )
            pluginCapabilities.value = reportedCaps(
                NotifierPluginCapabilities.CAPABILITY_BOT_WORKSTREAMS,
                NotifierPluginCapabilities.CAPABILITY_WAITING_LIST,
            )
        }
        val workStore = BotWorkStore()
        val needsYouStore = NeedsYouStore()
        var legacyFeedCalls = 0

        val vm = BotsViewModel(
            connection = conn,
            workFeed = {
                legacyFeedCalls++
                null
            },
            botWorkStore = workStore,
            needsYouStore = needsYouStore,
        )
        advanceUntilIdle()
        assertEquals(emptyMap<String, BotPortraitStatus>(), vm.state.value.statuses)

        // Updating BotWorkStore immediately updates BotsViewModel status without needing refreshStatuses()
        workStore.setSnapshot(workSnapshot(profile = "atlas", workingCount = 2))
        advanceUntilIdle()
        assertEquals(BotPortraitStatus.Working(2), vm.state.value.statuses["atlas"])

        // Adding a regular chat wait in NeedsYouStore immediately elevates status to NeedsYou(1)
        needsYouStore.apply(
            listOf(
                NeedsYouItem(
                    waitId = "w-chat",
                    profile = "atlas",
                    kind = NeedsYouKind.APPROVAL,
                    sessionIds = listOf("chat-1"),
                    since = 100.0,
                ),
            ),
            profile = "atlas",
        )
        advanceUntilIdle()
        assertEquals(BotPortraitStatus.NeedsYou(1), vm.state.value.statuses["atlas"])

        // Pill tap resolves directly to chat-1 because work.needsYouCount == 0
        val pillWait = vm.chatWaitForPillTap("atlas", BotPortraitStatus.NeedsYou(1))
        assertEquals("chat-1", pillWait?.sessionIds?.firstOrNull())

        // Adding a workstream wait elevates to NeedsYou(2) and pill tap now opens BotOverviewSheet (returns null)
        workStore.setSnapshot(workSnapshot(profile = "atlas", rawNeedsYouCount = 1, workingCount = 1))
        advanceUntilIdle()
        assertEquals(BotPortraitStatus.NeedsYou(2), vm.state.value.statuses["atlas"])
        assertNull(vm.chatWaitForPillTap("atlas", BotPortraitStatus.NeedsYou(2)))

        // Legacy workFeed was never invoked because botWorkStore is wired
        assertEquals(0, legacyFeedCalls)
    }

    @Test
    fun `BotsViewModel refreshStatuses uses BotWorkStore refresh when wired instead of legacy workFeed`() = runTest(dispatcher) {
        var apiCalls = 0
        var legacyCalls = 0
        val transport = BotWorkTransport { _, _, _, _, _, _ ->
            apiCalls++
            Json.parseToJsonElement(
                """{"ok":true,"policy":"lookups","bot":"Atlas","counts":{"working":3,"needs_you":0,"questions":0,"ready":1,"background":0},"work":[]}""",
            ) as JsonObject
        }
        val workStore = BotWorkStore(
            api = BotWorkApi(transport),
            isConnected = { true },
            servesWorkstreams = { true },
        )
        val conn = FakeConnection().apply {
            botRosterResult = BotRosterSnapshot(
                bots = listOf(BotProfile(name = "atlas", displayName = "Atlas")),
            )
            pluginCapabilities.value = reportedCaps(
                NotifierPluginCapabilities.CAPABILITY_BOT_WORKSTREAMS,
            )
        }

        val vm = BotsViewModel(
            connection = conn,
            workFeed = {
                legacyCalls++
                null
            },
            botWorkStore = workStore,
        )
        advanceUntilIdle()

        vm.refreshStatuses()
        advanceUntilIdle()

        assertEquals(1, apiCalls)
        assertEquals(0, legacyCalls)
        assertEquals(BotPortraitStatus.Working(3), vm.state.value.statuses["atlas"])
        assertEquals(1, vm.workSnapshot("atlas")?.readyCount)
    }

    @Test
    fun `BotsViewModel hides workstream status when servesBotWorkstreams flips false`() = runTest(dispatcher) {
        val conn = FakeConnection().apply {
            botRosterResult = BotRosterSnapshot(
                bots = listOf(BotProfile(name = "atlas", displayName = "Atlas")),
            )
            pluginCapabilities.value = reportedCaps(
                NotifierPluginCapabilities.CAPABILITY_BOT_WORKSTREAMS,
            )
        }
        val workStore = BotWorkStore()
        workStore.setSnapshot(workSnapshot(profile = "atlas", workingCount = 2))

        val vm = BotsViewModel(
            connection = conn,
            botWorkStore = workStore,
        )
        advanceUntilIdle()
        assertEquals(BotPortraitStatus.Working(2), vm.state.value.statuses["atlas"])

        // Capability drops -> workstream status disappears immediately
        conn.pluginCapabilities.value = reportedCaps()
        advanceUntilIdle()
        assertNull(vm.state.value.statuses["atlas"])
    }

    @Test
    fun `refreshStatuses queues one follow-up pass when capabilities arrive mid-initial-refresh`() = runTest(dispatcher) {
        val firstActiveSessionsStarted = CompletableDeferred<Unit>()
        val releaseFirstActiveSessions = CompletableDeferred<Unit>()
        var activeSessionsCalls = 0
        var waitingCalls = 0
        var workCalls = 0

        val waitingApi = NeedsYouApi(
            request = DashboardRequest { _, _, _, _, _ ->
                waitingCalls++
                Json.parseToJsonElement(
                    """
                    {
                      "ok": true,
                      "waiting": [
                        {
                          "id": "w-chat-1",
                          "kind": "approval",
                          "title": "Run tests",
                          "session_ids": ["chat-1"],
                          "at": 500.0
                        }
                      ]
                    }
                    """.trimIndent(),
                ) as JsonObject
            },
        )
        val workStore = BotWorkStore(
            api = BotWorkApi(
                transport = { _, _, _, _, _, _ ->
                    workCalls++
                    Json.parseToJsonElement(
                        """{"ok":true,"policy":"lookups","bot":"Atlas","counts":{"working":1,"needs_you":0,"questions":0,"ready":0,"background":0},"work":[]}""",
                    ) as JsonObject
                },
            ),
            isConnected = { true },
            servesWorkstreams = { true },
        )
        val needsYouStore = NeedsYouStore()

        val baseConn = FakeConnection().apply {
            botRosterResult = BotRosterSnapshot(
                bots = listOf(BotProfile(name = "atlas", displayName = "Atlas")),
            )
            // Start with Unknown capabilities (neither waiting-list nor bot-workstreams reported yet).
            pluginCapabilities.value = NotifierPluginCapabilities()
        }
        val conn = object : ConduitConnection by baseConn {
            override fun needsYouApi(): NeedsYouApi = waitingApi
            override suspend fun activeSessions(profile: String): JsonObject? {
                activeSessionsCalls++
                if (activeSessionsCalls == 1) {
                    firstActiveSessionsStarted.complete(Unit)
                    releaseFirstActiveSessions.await()
                }
                return null
            }
        }

        val vm = BotsViewModel(
            connection = conn,
            botWorkStore = workStore,
            needsYouStore = needsYouStore,
        )
        advanceUntilIdle()

        // Initial refresh begins before capabilities arrive.
        vm.refreshStatuses()
        firstActiveSessionsStarted.await()
        assertEquals(0, waitingCalls)
        assertEquals(0, workCalls)

        // Capabilities arrive while the first statusJob is still active; refreshStatuses is invoked again.
        baseConn.pluginCapabilities.value = reportedCaps(
            NotifierPluginCapabilities.CAPABILITY_BOT_WORKSTREAMS,
            NotifierPluginCapabilities.CAPABILITY_WAITING_LIST,
        )
        vm.refreshStatuses()
        // Extra overlapping calls collapse into a single follow-up pass.
        vm.refreshStatuses()

        // Release first refresh -> queued follow-up pass runs automatically once.
        releaseFirstActiveSessions.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, activeSessionsCalls)
        assertEquals(1, waitingCalls)
        assertEquals(1, workCalls)
        assertEquals(1, needsYouStore.items.value.size)
        assertEquals("chat-1", needsYouStore.items.value.single().sessionIds.first())
        assertEquals(BotPortraitStatus.NeedsYou(1), vm.state.value.statuses["atlas"])
    }
}
