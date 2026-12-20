package app.conduit.android.ui

import app.conduit.android.data.AppStrings
import app.conduit.android.data.BotWorkAction
import app.conduit.android.data.BotWorkChecklistItem
import app.conduit.android.data.BotWorkCoordination
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkKind
import app.conduit.android.data.BotWorkPolicy
import app.conduit.android.data.BotWorkResolvedList
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStoreState
import app.conduit.android.data.ChatIds
import app.conduit.android.data.NeedsYouItem
import app.conduit.android.data.NeedsYouKind
import app.conduit.android.data.tr
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.proto.Approval
import app.conduit.android.proto.ApprovalStatus
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotMode
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import app.conduit.android.ui.work.BotWorkBesideLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatWorkstreamsTest {

    private val dispatcher = StandardTestDispatcher()
    private val live = "live-ws-1"
    private val stored = "stored-ws-1"
    private val ids = ChatIds(live = live, stored = stored)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        HeldSends.clear()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun workItem(
        ref: String = "W1",
        status: String = "running",
        title: String = "Audit login flow",
        sessionId: String = stored,
        closed: Boolean = false,
        fromCall: String = "",
        actions: List<BotWorkAction> = listOf(BotWorkAction.STOP),
        screenAsk: String = "",
    ): BotWorkItem = BotWorkItem(
        ref = ref,
        kind = BotWorkKind.WORKSTREAM,
        status = status,
        title = title,
        goal = title,
        sessionId = sessionId,
        isClosed = closed,
        fromCall = fromCall,
        actions = actions,
        screenAsk = screenAsk,
    )

    private fun snapshot(
        profile: String = "furina",
        items: List<BotWorkItem> = emptyList(),
        policy: String = BotWorkPolicy.LOOKUPS.wire,
        knownSessionIds: Set<String> = items.mapNotNull { it.sessionId.takeIf(String::isNotEmpty) }.toSet(),
    ): BotWorkSnapshot = BotWorkSnapshot(
        profile = profile,
        botName = "Furina",
        policy = policy,
        items = items,
        knownSessionIds = knownSessionIds,
    )

    private fun proposalQuestion(
        id: String,
        at: Double,
        text: String,
    ): BotWorkCoordination.CoordinationItem = BotWorkCoordination.CoordinationItem(
        id = id,
        kind = BotWorkCoordination.Kind.PROPOSAL,
        ref = "",
        refs = emptyList(),
        title = "",
        at = at,
        text = text,
        with = emptyList(),
        woke = true,
        state = "",
        status = "open",
        answer = "",
        why = emptyList(),
        canAnswer = true,
        canDismiss = false,
        choices = emptyList(),
        recommended = "",
        goingAhead = false,
        chat = "",
        answersInWords = false,
    )

    // --- SilenceMarkerStreamFilter wiring in ChatViewModel ---

    @Test
    fun `streamed bare SILENT chunks are held and leave no empty assistant row`() = runTest {
        val conn = FakeConnection()
        val seed = listOf(ChatMessage(id = "u1", role = Role.User, text = "Check W1"))
        val vm = ChatViewModel(conn, ids, initialMessages = seed)
        advanceUntilIdle()

        conn.emitEvent(StreamEvent.MessageStart(live, turnId = "t1"))
        conn.emitEvent(StreamEvent.MessageDelta(live, text = "[SI", turnId = "t1"))
        conn.emitEvent(StreamEvent.MessageDelta(live, text = "LENT]", turnId = "t1"))
        advanceTimeBy(200)
        // Nothing visible streamed while marker is held.
        assertEquals("", vm.state.value.messages.lastOrNull()?.text.orEmpty())

        conn.emitEvent(StreamEvent.MessageComplete(live, messageId = "a1", content = "[SILENT]"))
        advanceUntilIdle()
        // Empty silent assistant shell is pruned cleanly.
        assertEquals(listOf("u1"), vm.state.value.messages.map { it.id })
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun `streamed NO_REPLY with null final content prunes empty assistant row`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, initialMessages = emptyList())
        advanceUntilIdle()

        conn.emitEvent(StreamEvent.MessageStart(live, turnId = "t2"))
        conn.emitEvent(StreamEvent.MessageDelta(live, text = "NO_REPLY", turnId = "t2"))
        conn.emitEvent(StreamEvent.MessageComplete(live, messageId = null, content = null))
        advanceUntilIdle()

        assertTrue(vm.state.value.messages.isEmpty())
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun `non-marker prefix starting like SILENT releases once disambiguated`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids, initialMessages = emptyList())
        advanceUntilIdle()

        conn.emitEvent(StreamEvent.MessageStart(live, turnId = "t3"))
        conn.emitEvent(StreamEvent.MessageDelta(live, text = "[S", turnId = "t3"))
        advanceTimeBy(100)
        assertEquals("", vm.state.value.messages.lastOrNull()?.text.orEmpty())

        conn.emitEvent(StreamEvent.MessageDelta(live, text = "ummary] Done!\nNO_REPLY", turnId = "t3"))
        conn.emitEvent(StreamEvent.MessageComplete(live, messageId = "a3", content = "[Summary] Done!\nNO_REPLY"))
        advanceUntilIdle()

        assertEquals("[Summary] Done!", vm.state.value.messages.single().text)
    }

    @Test
    fun `filterInterimText suppresses quoted silence markers and strips trailing markers`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()

        assertNull(vm.filterInterimText("“[SILENT]”"))
        val kept = vm.filterInterimText("Checking build logs\n[SILENT]")
        assertNotNull(kept)
        assertEquals("Checking build logs", kept!!.interimText)
    }

    @Test
    fun `resumed transcript strips bare Unicode-quoted silence marker rows`() = runTest {
        val conn = FakeConnection().apply {
            resumeMessages = listOf(
                ChatMessage(id = "u1", role = Role.User, text = "Hi"),
                ChatMessage(id = "a1", role = Role.Assistant, text = "“[SILENT]”"),
                ChatMessage(id = "a2", role = Role.Assistant, text = "All set!\nNO_REPLY"),
            )
        }
        val vm = ChatViewModel.open(conn, stored)
        advanceUntilIdle()

        assertEquals(listOf("u1", "a2"), vm.state.value.messages.map { it.id })
        assertEquals("All set!", vm.state.value.messages.last().text)
    }

    // --- Inline Approval Routing in ChatViewModel ---

    @Test
    fun `answerMatchingApproval routes matching requestId through ChatViewModel and returns null otherwise`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()

        val approval = Approval(
            sessionId = live,
            requestId = "req-42",
            command = "rm -rf build/",
            description = "Clean build directory",
        )
        conn.emitEvent(StreamEvent.ApprovalRequest(live, approval))
        advanceUntilIdle()
        assertEquals("req-42", vm.state.value.approval?.requestId)

        // Mismatched requestId returns null so BotWorkPanel falls back to BotWorkStore.act.
        assertNull(vm.answerMatchingApproval("req-99", "once"))
        assertEquals("req-42", vm.state.value.approval?.requestId)

        // Matching requestId answers inline and clears the card.
        val ok = vm.answerMatchingApproval("req-42", "once")
        assertEquals(true, ok)
        assertNull(vm.state.value.approval)
        assertEquals(listOf("req-42" to "once"), conn.approvalCalls.map { it.first.requestId to it.second })
    }

    @Test
    fun `answerMatchingApproval restores pending card and returns false on failure`() = runTest {
        val conn = FakeConnection().apply {
            approvalError = RpcSocketClosedException("socket closed")
        }
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()

        val approval = Approval(sessionId = live, requestId = "req-7", command = "git push", description = null)
        conn.emitEvent(StreamEvent.ApprovalRequest(live, approval))
        advanceUntilIdle()

        val ok = vm.answerMatchingApproval("req-7", "deny")
        assertEquals(false, ok)
        assertEquals(ApprovalStatus.Pending, vm.state.value.approval?.status)
    }

    @Test
    fun `answerApproval with expected approval rejects stale or replaced requests and answers exact matches`() = runTest {
        val conn = FakeConnection()
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()

        val first = Approval(
            sessionId = live,
            requestId = "req-1",
            executionGeneration = 1L,
            command = "echo first",
            description = "First command",
            choices = listOf("once", "deny"),
        )
        val replacement = Approval(
            sessionId = live,
            requestId = "req-2",
            executionGeneration = 2L,
            command = "rm -rf /tmp/demo",
            description = "Second command",
            choices = listOf("once", "deny"),
        )
        conn.emitEvent(StreamEvent.ApprovalRequest(live, replacement))
        advanceUntilIdle()

        // Stale card from before replacement must be rejected.
        assertFalse(vm.answerApproval(first, "once"))
        advanceUntilIdle()
        assertTrue(conn.approvalCalls.isEmpty())
        assertEquals("req-2", vm.state.value.approval?.requestId)

        // Same requestId with different executionGeneration or command must also be rejected.
        assertFalse(vm.answerApproval(replacement.copy(executionGeneration = 1L), "once"))
        assertFalse(vm.answerApproval(replacement.copy(command = "echo other"), "once"))
        assertFalse(vm.answerApproval(replacement, "always"))
        advanceUntilIdle()
        assertTrue(conn.approvalCalls.isEmpty())

        // Exact match with offered choice succeeds; a repeat after clearing returns false.
        assertTrue(vm.answerApproval(replacement, "once"))
        advanceUntilIdle()
        assertNull(vm.state.value.approval)
        assertFalse(vm.answerApproval(replacement, "once"))
        assertEquals(listOf("req-2" to "once"), conn.approvalCalls.map { it.first.requestId to it.second })
    }

    // --- Canonical isBotChat, activeWorkstream, title fallback & unmatched lookup ---

    @Test
    fun `isBotChat identifies Bot Chat by title or canonicalSessionId and rejects workstreams`() {
        val bot = BotProfile(
            name = "furina",
            canonicalSession = BotCanonicalSession(id = "bot-sess-1", resolvedId = null, lastActive = null, preview = null),
        )
        assertTrue(ChatWorkstreamsLogic.isBotChat(BotMode.CANONICAL_CHAT_TITLE, null, emptySet(), isWorkstream = false))
        assertTrue(ChatWorkstreamsLogic.isBotChat("Custom", bot, setOf("bot-sess-1"), isWorkstream = false))
        assertFalse(ChatWorkstreamsLogic.isBotChat("Other chat", bot, setOf("other-id"), isWorkstream = false))
        assertFalse(ChatWorkstreamsLogic.isBotChat(BotMode.CANONICAL_CHAT_TITLE, bot, setOf("bot-sess-1"), isWorkstream = true))
    }

    @Test
    fun `resolveActiveWorkstream matches snapshot and resolved lists and ignores voice call jobs`() {
        val activeWs = workItem(ref = "W1", sessionId = "s-active")
        val voiceJob = workItem(ref = "W2", sessionId = "s-voice", fromCall = "phone")
        val resolvedWs = workItem(ref = "W3", status = "done", sessionId = "s-resolved", closed = true)

        val state = BotWorkStoreState(
            snapshots = mapOf("furina" to snapshot("furina", items = listOf(activeWs, voiceJob))),
            resolvedLists = mapOf("furina" to BotWorkResolvedList(items = listOf(resolvedWs))),
        )

        assertEquals("furina" to activeWs, ChatWorkstreamsLogic.resolveActiveWorkstream(state, setOf("s-active"), "furina"))
        assertEquals("furina" to resolvedWs, ChatWorkstreamsLogic.resolveActiveWorkstream(state, setOf("s-resolved"), "furina"))
        assertNull(ChatWorkstreamsLogic.resolveActiveWorkstream(state, setOf("s-voice"), "furina"))
    }

    @Test
    fun `resolveShownTitle falls back to workstream shownTitle for blank or New conversation`() {
        val ws = workItem(ref = "W4", title = "Migrate cache")
        assertEquals("Migrate cache", ChatWorkstreamsLogic.resolveShownTitle(null, "Chat", "Furina", ws))
        assertEquals("Migrate cache", ChatWorkstreamsLogic.resolveShownTitle("New conversation", "Chat", "Furina", ws))
        assertEquals("Custom title", ChatWorkstreamsLogic.resolveShownTitle("Custom title", "Chat", "Furina", ws))
        assertEquals("Furina", ChatWorkstreamsLogic.resolveShownTitle(BotMode.CANONICAL_CHAT_TITLE, "Chat", "Furina", null))
    }

    // A Bot Chat is born hidden: opened from its portrait on Bots Home, the
    // session list gives it no title, so the roster's canonical_session names it.
    private fun canonical(id: String, tip: String? = null) =
        BotCanonicalSession(id = id, resolvedId = tip, lastActive = null, preview = null)

    private val portraitRoster = listOf(
        BotProfile(name = "default", displayName = "Ayla", isDefault = true, canonicalSession = canonical("bc-default")),
        BotProfile(name = "nova", displayName = "Nova", canonicalSession = canonical("bc-nova")),
    )

    /** What ChatScreen draws for a chat opened on [profile] with [ids] and no title. */
    private fun untitledTitle(profile: String, ids: Set<String>): String {
        val chatBot = ChatWorkstreamsLogic.chatBotFor(portraitRoster, profile)
        val isBotChat = ChatWorkstreamsLogic.isBotChat(null, chatBot, ids, isWorkstream = false)
        return ChatWorkstreamsLogic.resolveShownTitle(
            chatTitle = null,
            fallbackTitle = "Chat",
            agentName = ComposerPlaceholder.agentName(profile, portraitRoster),
            activeWorkstream = null,
            isBotChat = isBotChat,
        )
    }

    @Test
    fun `the default bot's Bot Chat opened from its portrait with no title shows the agent's name`() {
        assertEquals("Ayla", untitledTitle("default", setOf("bc-default", "live-1")))
    }

    @Test
    fun `a secondary bot's Bot Chat opened from its portrait with no title shows the agent's name`() {
        assertEquals("Nova", untitledTitle("nova", setOf("bc-nova", "live-2")))
    }

    @Test
    fun `an untitled chat that isn't the bot's Bot Chat keeps the fallback title`() {
        assertEquals("Chat", untitledTitle("nova", setOf("other-chat")))
        assertEquals("Chat", untitledTitle("default", setOf("bc-nova")))
        assertEquals("Chat", untitledTitle("ghost", setOf("bc-nova")))
    }

    @Test
    fun `a compressed Bot Chat is recognised by the canonical session's lineage tip`() {
        val bot = BotProfile(name = "nova", canonicalSession = canonical("bc-nova", tip = "bc-nova-tip"))
        assertTrue(ChatWorkstreamsLogic.isBotChat(null, bot, setOf("bc-nova-tip"), isWorkstream = false))
        assertFalse(ChatWorkstreamsLogic.isBotChat(null, bot, setOf("other"), isWorkstream = false))
        assertFalse(ChatWorkstreamsLogic.isBotChat(null, BotProfile(name = "nova", canonicalSession = canonical("bc-nova", tip = "")), setOf(""), isWorkstream = false))
    }

    @Test
    fun `a workstream with no title keeps its own title, not the agent's name`() {
        val ws = workItem(ref = "W5", title = "Migrate cache")
        assertEquals("Migrate cache", ChatWorkstreamsLogic.resolveShownTitle(null, "Chat", "Nova", ws, isBotChat = true))
    }

    @Test
    fun `unmatchedLookupPlan loads resolved once for known workstream else polls refresh`() {
        assertEquals(
            ChatWorkstreamsLogic.UnmatchedLookupPlan.LOAD_RESOLVED_ONCE,
            ChatWorkstreamsLogic.unmatchedLookupPlan(
                servesBotWorkstreams = true,
                isBotChat = false,
                activeWorkstream = null,
                sessionIds = setOf("s-old"),
                hasChatBot = true,
                isKnownWorkstreamSession = true,
            ),
        )
        assertEquals(
            ChatWorkstreamsLogic.UnmatchedLookupPlan.POLL_REFRESH,
            ChatWorkstreamsLogic.unmatchedLookupPlan(
                servesBotWorkstreams = true,
                isBotChat = false,
                activeWorkstream = null,
                sessionIds = setOf("s-new"),
                hasChatBot = true,
                isKnownWorkstreamSession = false,
            ),
        )
        assertEquals(
            ChatWorkstreamsLogic.UnmatchedLookupPlan.NONE,
            ChatWorkstreamsLogic.unmatchedLookupPlan(
                servesBotWorkstreams = true,
                isBotChat = true,
                activeWorkstream = null,
                sessionIds = setOf("s-bot"),
                hasChatBot = true,
                isKnownWorkstreamSession = false,
            ),
        )
    }

    // --- Asked questions bar, composer stop, and destructive menu gating ---

    @Test
    fun `askedQuestionsForChat filters to open chat and orders oldest first`() {
        val qOlder = proposalQuestion(id = "P1", at = 100.0, text = "Deploy now?")
        val qNewer = proposalQuestion(id = "P2", at = 200.0, text = "Keep branch?")
        val items = listOf(
            NeedsYouItem("asked-P2", "furina", NeedsYouKind.QUESTION, listOf(stored), since = 200.0, asked = qNewer),
            NeedsYouItem("asked-P1", "Furina", NeedsYouKind.QUESTION, listOf(live), since = 100.0, asked = qOlder),
            NeedsYouItem("asked-P3", "other", NeedsYouKind.QUESTION, listOf(stored), since = 50.0, asked = qOlder),
            NeedsYouItem("ap-1", "furina", NeedsYouKind.APPROVAL, listOf(stored), since = 10.0, asked = null),
        )

        val ordered = ChatWorkstreamsLogic.askedQuestionsForChat(items, setOf(stored, live), "furina")
        assertEquals(listOf("P1", "P2"), ordered.map { it.id })
    }

    @Test
    fun `composer stop on workstream shows only when idle empty open and stoppable`() {
        val running = workItem(status = "running", closed = false, actions = listOf(BotWorkAction.STOP))
        val closed = workItem(status = "done", closed = true, actions = listOf(BotWorkAction.STOP))
        val unstop = workItem(status = "waiting", closed = false, actions = emptyList())

        assertTrue(ChatWorkstreamsLogic.shouldShowWorkstreamComposerStop(chatBusy = false, hasDraftOrAttachments = false, activeWorkstream = running))
        assertFalse(ChatWorkstreamsLogic.shouldShowWorkstreamComposerStop(chatBusy = true, hasDraftOrAttachments = false, activeWorkstream = running))
        assertFalse(ChatWorkstreamsLogic.shouldShowWorkstreamComposerStop(chatBusy = false, hasDraftOrAttachments = true, activeWorkstream = running))
        assertFalse(ChatWorkstreamsLogic.shouldShowWorkstreamComposerStop(chatBusy = false, hasDraftOrAttachments = false, activeWorkstream = closed))
        assertFalse(ChatWorkstreamsLogic.shouldShowWorkstreamComposerStop(chatBusy = false, hasDraftOrAttachments = false, activeWorkstream = unstop))
        assertFalse(ChatWorkstreamsLogic.shouldShowWorkstreamComposerStop(chatBusy = false, hasDraftOrAttachments = false, activeWorkstream = null))
    }

    @Test
    fun `destructive session menu actions are hidden on workstream chats`() {
        assertFalse(ChatWorkstreamsLogic.allowsDestructiveSessionMenuActions(workItem()))
        assertTrue(ChatWorkstreamsLogic.allowsDestructiveSessionMenuActions(null))
    }

    @Test
    fun `visibleWorkstreamPlan shows checklist only for open workstreams and hides on resolved`() {
        val steps = listOf(
            BotWorkChecklistItem(index = 0, step = "Audit auth", state = BotWorkChecklistItem.State.DONE),
            BotWorkChecklistItem(index = 1, step = "Add tests", state = BotWorkChecklistItem.State.DOING),
        )
        val openWithPlan = workItem(status = "running", closed = false).copy(checklist = steps)
        val resolvedWithPlan = workItem(status = "done", closed = true).copy(checklist = steps)
        val openWithoutPlan = workItem(status = "running", closed = false).copy(checklist = emptyList())

        val shown = ChatWorkstreamsLogic.visibleWorkstreamPlan(openWithPlan)
        assertNotNull(shown)
        assertEquals(2, shown!!.items.size)
        assertNull(ChatWorkstreamsLogic.visibleWorkstreamPlan(resolvedWithPlan))
        assertNull(ChatWorkstreamsLogic.visibleWorkstreamPlan(openWithoutPlan))
        assertNull(ChatWorkstreamsLogic.visibleWorkstreamPlan(null))
    }

    @Test
    fun `tr with fallback returns English fallback on JVM and distinct workstreams translation when resolved`() {
        val previous = AppStrings.resolver
        try {
            AppStrings.resolver = null
            assertEquals("Work", tr("Work (workstreams)", fallback = "Work"))
            assertEquals("Work", snapshot("furina", items = listOf(workItem(status = "idle"))).stripText)

            AppStrings.resolver = { key ->
                when (key) {
                    "Work (workstreams)" -> "作業"
                    "Work" -> "職場"
                    else -> null
                }
            }
            assertEquals("作業", tr("Work (workstreams)", fallback = "Work"))
            assertEquals("職場", tr("Work"))
            assertEquals("作業", snapshot("furina", items = listOf(workItem(status = "idle"))).stripText)
        } finally {
            AppStrings.resolver = previous
        }
    }

    // --- Bot Chat reply work links, ID mending & bare ref linking ---

    @Test
    fun `prepareAssistantReply extracts link cards mends same-dashboard IDs and auto-links bare refs`() {
        val known = mapOf("W3" to "full-session-w3", "W7" to "full-session-w7")
        val reply = "W7 is already done. Started the audit ([Open W3](conduit://session/trunc-w3?profile=furina&dashboard=dash-1))."

        val prepared = ChatWorkMessageLogic.prepareAssistantReply(
            text = reply,
            isBotChat = true,
            profile = "furina",
            knownRefsToSessionIds = known,
            listDashboardId = "dash-1",
        )
        assertEquals(1, prepared.links.size)
        assertEquals("W3", prepared.links.single().ref)
        assertTrue(prepared.prose.contains("[W7](conduit://session/full-session-w7?profile=furina&dashboard=dash-1)"))
        assertFalse(prepared.prose.contains("Open W3"))

        // Non-Bot-Chat replies stay untouched.
        val ordinary = ChatWorkMessageLogic.prepareAssistantReply(
            text = reply,
            isBotChat = false,
            profile = "furina",
            knownRefsToSessionIds = known,
            listDashboardId = "dash-1",
        )
        assertEquals(reply, ordinary.prose)
        assertTrue(ordinary.links.isEmpty())

        // Truncated @session: ref on a separate line is stripped while bare W5 auto-links and card stays.
        val fullW5 = "local-0fdd274d05cab31cf7a0b69e42dc143766be4c9114639f1723aabbccddeeff00"
        val truncW5 = "local-0fdd274d05cab31cf7a0b69e42dc143766be4c9114639f1723"
        val preparedW5 = ChatWorkMessageLogic.prepareAssistantReply(
            text = "W5 is checking in the background.\n\n[Open W5](conduit://session/$fullW5)\n@session:$truncW5",
            isBotChat = true,
            profile = "centurion",
            knownRefsToSessionIds = mapOf("W5" to fullW5),
            listDashboardId = "dash-1",
        )
        assertEquals(1, preparedW5.links.size)
        assertEquals("W5", preparedW5.links.single().ref)
        assertEquals(
            "[W5](conduit://session/$fullW5?profile=centurion&dashboard=dash-1) is checking in the background.",
            preparedW5.prose,
        )

        // Cross-dashboard link does not strip a local dashboard's @session: ref.
        val crossDash = ChatWorkMessageLogic.prepareAssistantReply(
            text = "Compare [Open W5](conduit://session/remote-w5?profile=centurion&dashboard=dash-remote) with:\n\n@session:$fullW5",
            isBotChat = true,
            profile = "centurion",
            knownRefsToSessionIds = mapOf("W5" to fullW5),
            listDashboardId = "dash-1",
        )
        assertTrue(crossDash.prose.contains("@session:$fullW5"))
    }

    // --- BotWorkBesideLogic ---

    @Test
    fun `BotWorkBesideLogic gates wide same-profile connected chats and tracks live waiting banner`() {
        assertTrue(BotWorkBesideLogic.canOpenBeside("s1", "furina", "furina", isWide = true, isConnected = true))
        assertFalse(BotWorkBesideLogic.canOpenBeside("s1", "nahida", "furina", isWide = true, isConnected = true))
        assertFalse(BotWorkBesideLogic.canOpenBeside("s1", "furina", "furina", isWide = false, isConnected = true))
        assertFalse(BotWorkBesideLogic.canOpenBeside("s1", "furina", "furina", isWide = true, isConnected = false))
        assertFalse(BotWorkBesideLogic.canOpenBeside("", "furina", "furina", isWide = true, isConnected = true))

        val initial = workItem(ref = "W1", status = "running", sessionId = "s1")
        val waiting = workItem(ref = "W1", status = "needs_you", sessionId = "s1")
        val resolved = workItem(ref = "W1", status = "done", sessionId = "s1").copy(isClosed = true)
        val stateWaiting = BotWorkStoreState(snapshots = mapOf("furina" to snapshot("furina", items = listOf(waiting))))
        val stateResolved = BotWorkStoreState(
            snapshots = mapOf("furina" to snapshot("furina", items = emptyList())),
            resolvedLists = mapOf("furina" to BotWorkResolvedList(items = listOf(resolved))),
        )
        val stateEmpty = BotWorkStoreState(snapshots = mapOf("furina" to snapshot("furina", items = emptyList())))

        assertEquals(waiting, BotWorkBesideLogic.liveItem(stateWaiting, "furina", initial))
        assertTrue(BotWorkBesideLogic.waitsOnUser(stateWaiting, "furina", "s1"))
        // Resolving a workstream while open in the beside pane picks up the resolved item (isClosed = true).
        val liveResolved = BotWorkBesideLogic.liveItem(stateResolved, "furina", initial)
        assertEquals(resolved, liveResolved)
        assertTrue(liveResolved.isClosed)
        assertFalse(BotWorkBesideLogic.waitsOnUser(stateResolved, "furina", "s1"))
        // When unlisted in both open and resolved lists, falls back to initial for title and clears waiting banner.
        assertEquals(initial, BotWorkBesideLogic.liveItem(stateEmpty, "furina", initial))
        assertFalse(BotWorkBesideLogic.waitsOnUser(stateEmpty, "furina", "s1"))

        val many = (1..80).map { ChatMessage(id = "m$it", role = Role.Assistant, text = "row $it") }
        val capped = BotWorkBesideLogic.newestRows(many)
        assertEquals(BotWorkBesideLogic.ROW_LIMIT, capped.size)
        assertEquals("m21", capped.first().id)
        assertEquals("m80", capped.last().id)
    }
}
