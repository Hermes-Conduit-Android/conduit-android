package app.conduit.android.push

import app.conduit.android.data.BotLiveStatus
import app.conduit.android.proto.Approval
import app.conduit.android.proto.ClarifyActivity
import app.conduit.android.proto.ConnectionActivity
import app.conduit.android.proto.ContextReading
import app.conduit.android.proto.InputPromptActivity
import app.conduit.android.proto.InputPromptKind
import app.conduit.android.proto.PromptCacheReading
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTurnProgressTest {

    private val baseAttributes = TurnProgressAttributes(
        chatTitle = "Deploy plan",
        startedAtMs = 1_000L,
        linkSessionId = "stored-1",
        sessionIds = setOf("live-1", "stored-1"),
        profile = "default",
        profileName = "Hermes",
        dashboardId = "dash-1",
    )

    @Test
    fun openConnectCardWaitsOnTheUserUntilItSettles() {
        val card = ConnectionActivity(opId = "op1", seq = 1, targets = emptyList())
        val waiting = LiveTurnProgressReducer.apply(StreamEvent.Connection("live-1", card), TurnProgressState(phase = TurnPhase.TOOL), 0)!!
        assertEquals(TurnPhase.INPUT, waiting.phase)
        val settled = LiveTurnProgressReducer.apply(StreamEvent.Connection("live-1", card.copy(settled = true)), waiting, 0)!!
        assertEquals(TurnPhase.THINKING, settled.phase)
    }

    @Test
    fun toolClassifierCoversAll17CategoriesAndOverrides() {
        val cases = listOf(
            "terminal" to ToolCategory.TERMINAL,
            "  PROCESS  " to ToolCategory.TERMINAL,
            "execute_code" to ToolCategory.CODE,
            "read_file" to ToolCategory.FILES,
            "write_file" to ToolCategory.FILES,
            "patch" to ToolCategory.FILES,
            "search_files" to ToolCategory.FILES,
            "web_search" to ToolCategory.WEB,
            "web_extract" to ToolCategory.WEB,
            "web_crawl" to ToolCategory.WEB,
            "web_fetch" to ToolCategory.WEB,
            "browser_navigate" to ToolCategory.BROWSER,
            "delegate_task" to ToolCategory.AGENTS,
            "memory" to ToolCategory.MEMORY,
            "session_search" to ToolCategory.MEMORY,
            "vision_analyze" to ToolCategory.IMAGES,
            "image_generate" to ToolCategory.IMAGES,
            "text_to_speech" to ToolCategory.AUDIO,
            "todo" to ToolCategory.PLANNING,
            "cronjob" to ToolCategory.SCHEDULE,
            "send_message" to ToolCategory.MESSAGES,
            "message_agent" to ToolCategory.MESSAGES,
            "skill_view" to ToolCategory.SKILLS,
            "skill_manage" to ToolCategory.SKILLS,
            "skills_list" to ToolCategory.SKILLS,
            "skill_custom" to ToolCategory.SKILLS,
            "mcp_github_issues" to ToolCategory.CONNECTOR,
            "conduit_location" to ToolCategory.PHONE,
            "ha_toggle_light" to ToolCategory.HOME,
            // Explicitly NOT PHONE: user's computer, not phone.
            "conduit_user_computer" to ToolCategory.TOOL,
            "unknown_tool_xyz" to ToolCategory.TOOL,
        )
        for ((name, expected) in cases) {
            assertEquals("tool=$name", expected, ToolCategory.fromToolName(name))
        }
        assertEquals(17, ToolCategory.entries.size)
        for (cat in ToolCategory.entries) {
            assertTrue("copy for $cat", LiveTurnCopy.toolLabel(cat).isNotBlank())
        }
        assertEquals("Using your phone", LiveTurnCopy.toolLabel(ToolCategory.PHONE))
    }

    @Test
    fun reducerHandlesAllStreamEventTransitions() {
        val now = 10_000L
        val initial = TurnProgressState(phase = TurnPhase.THINKING)

        // Writing & reasoning
        val writing = LiveTurnProgressReducer.apply(StreamEvent.MessageDelta("s1", "hi"), initial, now)!!
        assertEquals(TurnPhase.WRITING, writing.phase)
        assertNull(writing.tool)
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.MessageDelta("s1", " more"), writing, now))

        val reasoning = LiveTurnProgressReducer.apply(StreamEvent.ReasoningDelta("s1", "hmm"), writing, now)!!
        assertEquals(TurnPhase.THINKING, reasoning.phase)

        // ToolStart increments tools; clarify sets INPUT without incrementing tools
        val tool = LiveTurnProgressReducer.apply(StreamEvent.ToolStart("s1", "terminal", null, null), initial, now)!!
        assertEquals(TurnPhase.TOOL, tool.phase)
        assertEquals(ToolCategory.TERMINAL, tool.tool)
        assertEquals(1, tool.tools)

        val afterTool = LiveTurnProgressReducer.apply(StreamEvent.ToolComplete("s1", "terminal", null, null), tool, now)!!
        assertEquals(TurnPhase.THINKING, afterTool.phase)
        assertNull(afterTool.tool)
        assertEquals(1, afterTool.tools)

        val clarifyTool = LiveTurnProgressReducer.apply(StreamEvent.ToolStart("s1", " Clarify ", null, null), afterTool, now)!!
        assertEquals(TurnPhase.INPUT, clarifyTool.phase)
        assertNull(clarifyTool.tool)
        assertEquals(1, clarifyTool.tools)

        // Approval / Clarify / InputPrompt + withdrawals/expirations
        val approval = LiveTurnProgressReducer.apply(
            StreamEvent.ApprovalRequest("s1", Approval("req-1", "s1", "rm -rf", "danger")),
            afterTool,
            now,
        )!!
        assertEquals(TurnPhase.APPROVAL, approval.phase)
        val withdrawn = LiveTurnProgressReducer.apply(StreamEvent.ApprovalWithdrawn("s1", "req-1"), approval, now)!!
        assertEquals(TurnPhase.THINKING, withdrawn.phase)
        // Withdrawn when not waiting is ignored
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.ApprovalWithdrawn("s1", "req-1"), withdrawn, now))

        val clarify = LiveTurnProgressReducer.apply(
            StreamEvent.ClarifyRequest("s1", ClarifyActivity("c1", emptyList())),
            withdrawn,
            now,
        )!!
        assertEquals(TurnPhase.INPUT, clarify.phase)
        val expired = LiveTurnProgressReducer.apply(StreamEvent.ClarifyExpired("s1", "c1"), clarify, now)!!
        assertEquals(TurnPhase.THINKING, expired.phase)

        val inputPrompt = LiveTurnProgressReducer.apply(
            StreamEvent.InputPromptRequest("s1", InputPromptActivity("ip1", "s1", InputPromptKind.Sudo, prompt = "Password")),
            expired,
            now,
        )!!
        assertEquals(TurnPhase.INPUT, inputPrompt.phase)
        val ipExpired = LiveTurnProgressReducer.apply(StreamEvent.InputPromptExpired("s1", "ip1"), inputPrompt, now)!!
        assertEquals(TurnPhase.THINKING, ipExpired.phase)

        // Context clamping including NaN, Infinity, negative, huge Double
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.ContextUpdated("s1", Double.NaN, 0, 0), initial, now))
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.ContextUpdated("s1", Double.POSITIVE_INFINITY, 0, 0), initial, now))
        assertEquals(0, LiveTurnProgressReducer.apply(StreamEvent.ContextUpdated("s1", -5.0, 0, 100), initial, now)!!.contextPercent)
        assertEquals(100, LiveTurnProgressReducer.apply(StreamEvent.ContextUpdated("s1", 1e20, 0, 100), initial, now)!!.contextPercent)
        assertEquals(42, LiveTurnProgressReducer.apply(StreamEvent.ContextUpdated("s1", 41.6, 42, 100), initial, now)!!.contextPercent)

        val tick = LiveTurnProgressReducer.apply(
            StreamEvent.UsageTick("s1", ContextReading(67.4, 67, 100), PromptCacheReading.Unchanged),
            initial,
            now,
        )!!
        assertEquals(67, tick.contextPercent)

        // Terminal events
        val done = LiveTurnProgressReducer.apply(StreamEvent.MessageComplete("s1", "m1", "ok"), tool, now)!!
        assertEquals(TurnPhase.DONE, done.phase)
        assertNull(done.tool)
        assertEquals(now, done.endedAtMs)

        val failed = LiveTurnProgressReducer.apply(StreamEvent.Error("s1", "boom"), tool, now)!!
        assertEquals(TurnPhase.FAILED, failed.phase)

        val stopped = LiveTurnProgressReducer.apply(StreamEvent.Interrupted("s1"), tool, now)!!
        assertEquals(TurnPhase.STOPPED, stopped.phase)

        // Busy/Running idle signals blocked while waitsOnUser or true
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.Busy("s1", true), initial, now))
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.Running("s1", true), initial, now))
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.Busy("s1", false), approval, now))
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.Running("s1", false), clarify, now))
        assertEquals(TurnPhase.DONE, LiveTurnProgressReducer.apply(StreamEvent.Busy("s1", false), initial, now)!!.phase)
        assertEquals(TurnPhase.DONE, LiveTurnProgressReducer.apply(StreamEvent.Running("s1", false), initial, now)!!.phase)

        // Unrelated event ignored
        assertNull(LiveTurnProgressReducer.apply(StreamEvent.SessionsChanged("s1"), initial, now))
    }

    @Test
    fun newTurnEventsSlicesFromLastMessageStart() {
        val events = listOf(
            StreamEvent.MessageDelta("s1", "old"),
            StreamEvent.MessageStart("s1", "t1"),
            StreamEvent.ToolStart("s1", "terminal", null, null),
            StreamEvent.MessageStart("s1", "t2"),
            StreamEvent.MessageDelta("s1", "new"),
        )
        val sliced = LiveTurnProgressReducer.newTurnEvents(events)
        assertEquals(2, sliced.size)
        assertTrue(sliced[0] is StreamEvent.MessageStart)
        assertEquals("t2", (sliced[0] as StreamEvent.MessageStart).turnId)
        assertEquals(emptyList<StreamEvent>(), LiveTurnProgressReducer.newTurnEvents(listOf(StreamEvent.MessageDelta("s1", "tail"))))

        // Pre-MessageStart Error / Interrupted are preserved so fast failures never strand "Thinking".
        val preStartError = LiveTurnProgressReducer.newTurnEvents(
            listOf(StreamEvent.MessageDelta("s1", "old tail"), StreamEvent.Error("s1", "rate limited")),
        )
        assertEquals(1, preStartError.size)
        assertTrue(preStartError[0] is StreamEvent.Error)

        val preStartInterrupt = LiveTurnProgressReducer.newTurnEvents(listOf(StreamEvent.Interrupted("s1")))
        assertEquals(1, preStartInterrupt.size)
        assertTrue(preStartInterrupt[0] is StreamEvent.Interrupted)
    }

    @Test
    fun registryVerdictAndTwoStrikeAbsenceReconciliation() {
        val state = TurnProgressState(phase = TurnPhase.THINKING)

        // Within 30s grace -> UNKNOWN
        assertEquals(
            LiveTurnProgressReducer.RegistryVerdict.UNKNOWN,
            LiveTurnProgressReducer.registryVerdict(baseAttributes, state, emptySet(), "default", "dash-1", nowMs = 30_999L),
        )
        // Past 30s grace -> ABSENT
        assertEquals(
            LiveTurnProgressReducer.RegistryVerdict.ABSENT,
            LiveTurnProgressReducer.registryVerdict(baseAttributes, state, emptySet(), "default", "dash-1", nowMs = 31_000L),
        )
        // Present in live set -> RUNNING
        assertEquals(
            LiveTurnProgressReducer.RegistryVerdict.RUNNING,
            LiveTurnProgressReducer.registryVerdict(baseAttributes, state, setOf("live-1"), "default", "dash-1", nowMs = 50_000L),
        )
        // Wrong dashboard or wrong profile -> UNKNOWN
        assertEquals(
            LiveTurnProgressReducer.RegistryVerdict.UNKNOWN,
            LiveTurnProgressReducer.registryVerdict(baseAttributes, state, emptySet(), "default", "dash-2", nowMs = 50_000L),
        )
        assertEquals(
            LiveTurnProgressReducer.RegistryVerdict.UNKNOWN,
            LiveTurnProgressReducer.registryVerdict(baseAttributes, state, emptySet(), "other-bot", "dash-1", nowMs = 50_000L),
        )

        // Two-strike RegistryAbsences across 8s span, reset on running, expire past 32s
        val absences = LiveTurnProgressReducer.RegistryAbsences()
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.STARTED, absences.record(LiveTurnProgressReducer.RegistryVerdict.ABSENT, "t1", 100_000L))
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.NONE, absences.record(LiveTurnProgressReducer.RegistryVerdict.ABSENT, "t1", 107_999L))
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.OVER, absences.record(LiveTurnProgressReducer.RegistryVerdict.ABSENT, "t1", 108_000L))

        // Reset on RUNNING
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.NONE, absences.record(LiveTurnProgressReducer.RegistryVerdict.RUNNING, "t1", 109_000L))
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.STARTED, absences.record(LiveTurnProgressReducer.RegistryVerdict.ABSENT, "t1", 110_000L))

        // Expire past 4 * 8s = 32s -> starts fresh instead of ending
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.STARTED, absences.record(LiveTurnProgressReducer.RegistryVerdict.ABSENT, "t1", 142_001L))
        assertEquals(LiveTurnProgressReducer.RegistryAbsences.Outcome.OVER, absences.record(LiveTurnProgressReducer.RegistryVerdict.ABSENT, "t1", 150_001L))

        // liveSessionIds skips idle rows
        val liveIds = LiveTurnProgressReducer.liveSessionIds(
            listOf(
                BotLiveStatus.Row("r1", "s1", "working", true),
                BotLiveStatus.Row("r2", "s2", "waiting", true),
                BotLiveStatus.Row("r3", "s3", "starting", true),
                BotLiveStatus.Row("r4", "s4", "idle", true),
            ),
        )
        assertEquals(setOf("r1", "s1", "r2", "s2", "r3", "s3"), liveIds)
    }

    @Test
    fun privacyFormattingRedactsGenericAndFormatsNames() {
        val state = TurnProgressState(phase = TurnPhase.TOOL, tool = ToolCategory.TERMINAL, tools = 3, contextPercent = 42)
        val generic = LiveTurnCopy.format(baseAttributes, state, NotificationDetail.Generic)
        assertEquals("Running a command", generic.title)
        assertEquals("Hermes", generic.subText)
        assertEquals("3 tools · Context 42%", generic.text)
        assertTrue(generic.ongoing)
        assertTrue(generic.showChronometer)
        assertEquals(42, generic.progressPercent)
        assertFalse(generic.indeterminate)

        val named = LiveTurnCopy.format(baseAttributes, state, NotificationDetail.ChatNames)
        assertEquals("Hermes · Deploy plan", named.subText)

        val singular = LiveTurnCopy.format(baseAttributes, TurnProgressState(phase = TurnPhase.THINKING, tools = 1), NotificationDetail.Previews)
        assertEquals("1 tool", singular.text)
        assertTrue(singular.indeterminate)

        val approval = LiveTurnCopy.format(baseAttributes, TurnProgressState(phase = TurnPhase.APPROVAL), NotificationDetail.ChatNames)
        assertEquals("Waiting for your approval", approval.title)
        assertEquals("Review", approval.actionLabel)

        val input = LiveTurnCopy.format(baseAttributes, TurnProgressState(phase = TurnPhase.INPUT), NotificationDetail.ChatNames)
        assertEquals("Waiting for your answer", input.title)
        assertEquals("Open chat", input.actionLabel)
    }

    @Test
    fun controllerBuffersEarlyEventsProtectsPreTurnIdleAndAutoClearsAfter5Min() = runTest {
        var now = 10_000L
        val fake = FakeTurnNotifier()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        // Early events before turnStarted: old tail before MessageStart is ignored
        controller.turnSubmitting(setOf("live-1", "stored-1"))
        controller.observe(StreamEvent.MessageDelta("live-1", "stale tail"))
        controller.observe(StreamEvent.MessageStart("live-1", "turn-2"))
        controller.observe(StreamEvent.ToolStart("live-1", "read_file", null, null))

        controller.turnStarted(
            sessionIds = setOf("live-1", "stored-1"),
            primaryId = "live-1",
            linkId = "stored-1",
            title = "Deploy plan",
            profile = "default",
            profileName = "Hermes",
            dashboardId = "dash-1",
        )
        // Notification I/O is dispatched off the calling thread rather than blocking synchronously
        assertEquals(0, fake.posts.size)
        runCurrent()
        // Replayed events are applied atomically in turnStarted (single initial post, no stale THINKING flash)
        assertEquals(1, fake.posts.size)
        assertEquals(TurnPhase.TOOL, fake.posts.last().state.phase)
        assertEquals(ToolCategory.FILES, fake.posts.last().state.tool)
        assertEquals(1, fake.posts.last().state.tools)

        // Subsequent non-urgent live update within 2s is throttled until 2s elapses
        now += 500L
        controller.observe(StreamEvent.MessageDelta("live-1", "writing"))
        runCurrent()
        assertEquals(1, fake.posts.size)
        now += 1_500L
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(2, fake.posts.size)
        assertEquals(TurnPhase.WRITING, fake.posts.last().state.phase)

        // Pre-turn stale Busy(false) within 5s grace is ignored
        now = 14_999L
        controller.observe(StreamEvent.Busy("live-1", false))
        runCurrent()
        assertEquals(2, fake.posts.size)

        // Busy(false) at >= 5s ends the turn and auto-clears after 5 minutes
        now = 15_000L
        controller.observe(StreamEvent.Busy("live-1", false))
        runCurrent()
        assertEquals(3, fake.posts.size)
        assertEquals(TurnPhase.DONE, fake.posts.last().state.phase)
        assertEquals(15_000L, fake.posts.last().state.endedAtMs)
        assertTrue(fake.cancelled.isEmpty())

        advanceTimeBy(LiveTurnProgressReducer.DISMISS_AFTER_END_MS - 1L)
        runCurrent()
        assertTrue(fake.cancelled.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(fake.posts.last().notificationId), fake.cancelled)
    }

    @Test
    fun controllerHandlesReplayedTerminalUrgentAndPreStartFailureAtomically() = runTest {
        val now = 10_000L
        val fake = FakeTurnNotifier()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        // Early buffer already contains MessageStart + MessageComplete -> atomic single DONE post + 5m auto-dismiss
        controller.turnSubmitting(setOf("s-fast"))
        controller.observe(StreamEvent.MessageStart("s-fast", "t1"))
        controller.observe(StreamEvent.MessageComplete("s-fast", "m1", "done"))
        controller.turnStarted(setOf("s-fast"), "s-fast", "s-fast", "Fast", "default", dashboardId = "d1")
        runCurrent()
        assertEquals(1, fake.posts.size)
        assertEquals(TurnPhase.DONE, fake.posts.last().state.phase)
        val fastId = fake.posts.last().notificationId
        advanceTimeBy(LiveTurnProgressReducer.DISMISS_AFTER_END_MS)
        runCurrent()
        assertEquals(listOf(fastId), fake.cancelled)

        // Pre-MessageStart Error during connection.send() -> finishes as FAILED immediately, never stuck as Thinking
        controller.turnSubmitting(setOf("s-err"))
        controller.observe(StreamEvent.Error("s-err", "model unavailable"))
        controller.turnStarted(setOf("s-err"), "s-err", "s-err", "Fail", "default", dashboardId = "d1")
        runCurrent()
        assertEquals(2, fake.posts.size)
        assertEquals(TurnPhase.FAILED, fake.posts.last().state.phase)
        val errId = fake.posts.last().notificationId
        advanceTimeBy(LiveTurnProgressReducer.DISMISS_AFTER_END_MS)
        runCurrent()
        assertTrue(errId in fake.cancelled)

        // Pre-MessageStart Interrupted during connection.send() -> finishes as STOPPED immediately
        controller.turnSubmitting(setOf("s-stop"))
        controller.observe(StreamEvent.Interrupted("s-stop"))
        controller.turnStarted(setOf("s-stop"), "s-stop", "s-stop", "Stop", "default", dashboardId = "d1")
        runCurrent()
        assertEquals(3, fake.posts.size)
        assertEquals(TurnPhase.STOPPED, fake.posts.last().state.phase)

        // Early buffer containing ApprovalRequest posts APPROVAL atomically
        controller.turnSubmitting(setOf("s-app"))
        controller.observe(StreamEvent.MessageStart("s-app", "t2"))
        controller.observe(StreamEvent.ApprovalRequest("s-app", Approval("r1", "s-app", "ls", "run")))
        controller.turnStarted(setOf("s-app"), "s-app", "s-app", "Need OK", "default", dashboardId = "d1")
        runCurrent()
        assertEquals(4, fake.posts.size)
        assertEquals(TurnPhase.APPROVAL, fake.posts.last().state.phase)
        controller.endAll()
        runCurrent()
    }

    @Test
    fun controllerSchedulesPostGraceRecheckWhenAbsentWithinGraceWindow() = runTest {
        var now = 1_000L
        val fake = FakeTurnNotifier()
        val rechecked = mutableListOf<String>()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            requestActiveSessions = { rechecked += it },
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.turnStarted(setOf("s-bg"), "s-bg", "s-bg", "BG Chat", "default", dashboardId = "d1")
        runCurrent()
        // Absent at 11s (< 30s grace): confirmationNeeded=false, but schedules post-grace recheck at 20s + 1s = 21s
        now = 11_000L
        assertFalse(controller.reconcile(emptySet(), profile = "default", dashboardId = "d1", nowMs = now))
        advanceTimeBy(20_999L)
        runCurrent()
        assertTrue(rechecked.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf("default"), rechecked)
        controller.endAll()
        runCurrent()
    }

    @Test
    fun controllerOnNotificationTappedDropsFinishedTimerButKeepsRunningTurn() = runTest {
        val now = 1_000L
        val fake = FakeTurnNotifier()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.turnStarted(setOf("s-run"), "s-run", "s-run", "Run", "default", dashboardId = "d1")
        runCurrent()
        val runId = fake.posts.last().notificationId
        controller.turnStarted(setOf("s-fin"), "s-fin", "s-fin", "Fin", "default", dashboardId = "d1")
        runCurrent()
        val finId = fake.posts.last().notificationId
        controller.observe(StreamEvent.MessageComplete("s-fin", "m1", "ok"))
        runCurrent()

        controller.onNotificationTapped(finId)
        controller.onNotificationTapped(runId)

        // Running turn is still active; finished turn's 5m timer was cancelled so no cancel fires
        assertEquals(setOf("default"), controller.activeProfiles())
        advanceTimeBy(LiveTurnProgressReducer.DISMISS_AFTER_END_MS)
        runCurrent()
        assertTrue(fake.cancelled.isEmpty())
        controller.endAll()
        runCurrent()
    }

    @Test
    fun controllerAdoptClampsClockRollbackAndCancelsWhenDisabled() = runTest {
        val now = 1_000L
        // Clock jumped backwards so startedAtMs is in the future: remaining must be clamped to STALE_AFTER_MS
        val futureStart = AdoptedTurnNotification(
            notificationId = 46_050,
            turnKey = "d1|default|clock",
            attributes = baseAttributes.copy(startedAtMs = now + 999_999_999L, linkSessionId = "clock", sessionIds = setOf("clock")),
            state = TurnProgressState(phase = TurnPhase.THINKING),
            postedAtMs = now,
            isOngoing = true,
        )
        val fake = FakeTurnNotifier(initialActive = listOf(futureStart))
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )
        controller.adoptExisting()
        runCurrent()
        assertTrue(fake.cancelled.isEmpty())
        advanceTimeBy(LiveTurnProgressReducer.STALE_AFTER_MS)
        runCurrent()
        assertEquals(listOf(46_050), fake.cancelled)

        // When disabled (or signed out), adoptExisting cancels lingering notifications immediately
        val fakeDisabled = FakeTurnNotifier(initialActive = listOf(futureStart))
        val disabledController = LiveTurnController(
            scope = this,
            isEnabled = { false },
            notifier = fakeDisabled,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )
        disabledController.adoptExisting()
        runCurrent()
        assertEquals(listOf(46_050), fakeDisabled.cancelled)
    }

    @Test
    fun controllerReconcilesTwoStrikeAbsenceAndSchedulesRecheck() = runTest {
        var now = 1_000L
        val fake = FakeTurnNotifier()
        val recheckedProfiles = mutableListOf<String>()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            requestActiveSessions = { recheckedProfiles += it },
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.turnStarted(
            sessionIds = setOf("live-1", "stored-1"),
            primaryId = "live-1",
            linkId = "stored-1",
            title = "Chat A",
            profile = "default",
            dashboardId = "dash-1",
        )
        runCurrent()
        // First absence after 30s grace -> schedules recheck in 9s
        now = 40_000L
        assertTrue(controller.reconcile(emptySet(), profile = "default", dashboardId = "dash-1", nowMs = now))
        runCurrent()
        assertEquals(1, fake.posts.size)

        advanceTimeBy(LiveTurnProgressReducer.REGISTRY_ABSENCE_SPAN_MS + 1_000L)
        runCurrent()
        assertEquals(listOf("default"), recheckedProfiles)

        // Second absence 9s later -> finishes as DONE with unknown end timestamp
        now = 49_000L
        assertFalse(controller.reconcile(emptySet(), profile = "default", dashboardId = "dash-1", nowMs = now))
        runCurrent()
        assertEquals(TurnPhase.DONE, fake.posts.last().state.phase)
        assertNull(fake.posts.last().state.endedAtMs)

        // Cancel auto-dismiss coroutine cleanly
        controller.endAll()
        runCurrent()
    }

    @Test
    fun controllerColdRestartCancelsZombiesAndAdoptsActiveTurns() = runTest {
        val now = 20 * 60_000L
        val staleOngoing = AdoptedTurnNotification(
            notificationId = 46_001,
            turnKey = "dash-1|default|stale",
            attributes = baseAttributes.copy(startedAtMs = now - LiveTurnProgressReducer.STALE_AFTER_MS - 1_000L, linkSessionId = "stale", sessionIds = setOf("stale")),
            state = TurnProgressState(phase = TurnPhase.THINKING),
            postedAtMs = now - LiveTurnProgressReducer.STALE_AFTER_MS - 1_000L,
            isOngoing = true,
        )
        val expiredFinished = AdoptedTurnNotification(
            notificationId = 46_002,
            turnKey = "dash-1|default|old-done",
            attributes = baseAttributes.copy(startedAtMs = now - 600_000L, linkSessionId = "old-done", sessionIds = setOf("old-done")),
            state = TurnProgressState(phase = TurnPhase.DONE, endedAtMs = now - LiveTurnProgressReducer.DISMISS_AFTER_END_MS - 1_000L),
            postedAtMs = now - 301_000L,
            isOngoing = false,
        )
        val freshActive = AdoptedTurnNotification(
            notificationId = 46_003,
            turnKey = "dash-1|default|live-ok",
            attributes = baseAttributes.copy(startedAtMs = now - 60_000L, linkSessionId = "live-ok", sessionIds = setOf("live-ok")),
            state = TurnProgressState(phase = TurnPhase.WRITING),
            postedAtMs = now - 60_000L,
            isOngoing = true,
        )
        val fake = FakeTurnNotifier(initialActive = listOf(staleOngoing, expiredFinished, freshActive))
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.adoptExisting()
        runCurrent()
        assertEquals(setOf(46_001, 46_002), fake.cancelled.toSet())
        assertEquals(setOf("default"), controller.activeProfiles())

        // Adopted active turn still receives stream events
        controller.observe(StreamEvent.MessageComplete("live-ok", "m1", "done"))
        runCurrent()
        assertEquals(46_003, fake.posts.last().notificationId)
        assertEquals(TurnPhase.DONE, fake.posts.last().state.phase)
        controller.endAll()
        runCurrent()
    }

    @Test
    fun controllerSupportsConcurrentChatsFlushHeldAndEndAll() = runTest {
        var now = 5_000L
        val fake = FakeTurnNotifier()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.turnStarted(setOf("chat-a"), "chat-a", "chat-a", "Chat A", "default", dashboardId = "d1")
        controller.turnStarted(setOf("chat-b"), "chat-b", "chat-b", "Chat B", "default", dashboardId = "d1")
        runCurrent()
        assertEquals(2, fake.posts.size)
        val idA = fake.posts[0].notificationId
        val idB = fake.posts[1].notificationId
        assertNotEquals(idA, idB)

        // Held update flushed immediately on flushHeld (e.g. onStop)
        now = 5_500L
        controller.observe(StreamEvent.MessageDelta("chat-a", "hello"))
        runCurrent()
        assertEquals(2, fake.posts.size)
        controller.flushHeld()
        runCurrent()
        assertEquals(3, fake.posts.size)
        assertEquals(idA, fake.posts.last().notificationId)
        assertEquals(TurnPhase.WRITING, fake.posts.last().state.phase)

        // endAll cancels both
        controller.endAll()
        runCurrent()
        assertTrue(idA in fake.cancelled && idB in fake.cancelled)
    }

    @Test
    fun controllerClearFinishedForChatOnlyCancelsFinishedTurn() = runTest {
        val now = 1_000L
        val fake = FakeTurnNotifier()
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.turnStarted(setOf("s-run"), "s-run", "s-run", "Running", "default", dashboardId = "d1")
        controller.turnStarted(setOf("s-done"), "s-done", "s-done", "Finished", "default", dashboardId = "d1")
        runCurrent()
        val doneId = fake.posts.last().notificationId
        controller.observe(StreamEvent.MessageComplete("s-done", "m1", "ok"))
        runCurrent()

        controller.clearFinishedForChat(setOf("s-run", "s-done"))
        runCurrent()
        assertEquals(listOf(doneId), fake.cancelled)
        assertEquals(setOf("default"), controller.activeProfiles())
        controller.endAll()
        runCurrent()
    }

    @Test
    fun controllerEndTurnsScopesByDashboardAndAdoptedReconciledFinishUsesPostedTime() = runTest {
        val now = 20 * 60_000L
        // A 6-minute-old turn that finished 1 min ago via reconciliation (endedAtMs == null) stays alive 4 more min.
        val reconciledFinish = AdoptedTurnNotification(
            notificationId = 46_009,
            turnKey = "d1|default|rec",
            attributes = baseAttributes.copy(startedAtMs = now - 6 * 60_000L, linkSessionId = "rec", sessionIds = setOf("rec"), dashboardId = "d1"),
            state = TurnProgressState(phase = TurnPhase.DONE, endedAtMs = null),
            postedAtMs = now - 60_000L,
            isOngoing = false,
        )
        val fake = FakeTurnNotifier(initialActive = listOf(reconciledFinish))
        val controller = LiveTurnController(
            scope = this,
            isEnabled = { true },
            notifier = fake,
            clock = { now },
            ioDispatcher = EmptyCoroutineContext,
        )

        controller.adoptExisting()
        runCurrent()
        assertTrue(fake.cancelled.isEmpty())

        controller.turnStarted(setOf("s-d2"), "s-d2", "s-d2", "Other", "default", dashboardId = "d2")
        runCurrent()
        val d2Id = fake.posts.last().notificationId
        controller.endTurns("d1")
        runCurrent()
        assertEquals(listOf(46_009), fake.cancelled)
        assertTrue(d2Id !in fake.cancelled)

        controller.endAll()
        runCurrent()
        assertTrue(d2Id in fake.cancelled)
    }

    @Test
    fun controllerStaysQuietInForegroundAndPublishesOnBackground() = runTest {
        var now = 10_000L
        var foreground = true
        val ongoing = AdoptedTurnNotification(
            46_020, "d1|default|adopt-fg",
            baseAttributes.copy(startedAtMs = now - 30_000L, linkSessionId = "adopt-fg", sessionIds = setOf("adopt-fg"), dashboardId = "d1"),
            TurnProgressState(phase = TurnPhase.WRITING), now - 30_000L, isOngoing = true,
        )
        val fake = FakeTurnNotifier(initialActive = listOf(ongoing))
        val controller = LiveTurnController(this, { true }, fake, clock = { now }, ioDispatcher = EmptyCoroutineContext, isAppInForeground = { foreground })

        // Adopted ongoing turn is hidden while foregrounded, and a turn finishing in foreground never posts.
        controller.adoptExisting()
        controller.turnStarted(setOf("s-fg"), "s-fg", "s-fg", "Bot Chat", "default", dashboardId = "d1")
        controller.observe(StreamEvent.ToolStart("s-fg", "terminal", null, null))
        now += 3_000L
        controller.observe(StreamEvent.MessageComplete("s-fg", "m1", "done"))
        controller.turnStarted(setOf("s-bg"), "s-bg", "s-bg", "Long task", "default", dashboardId = "d1")
        controller.observe(StreamEvent.ToolStart("s-bg", "read_file", null, null))
        runCurrent()
        assertTrue(fake.posts.isEmpty())
        assertEquals(listOf(46_020), fake.cancelled)

        // Backgrounding publishes both running turns with accumulated state; returning hides them while keeping tracking.
        foreground = false
        controller.onForegroundChanged(false)
        runCurrent()
        assertEquals(2, fake.posts.size)
        val bgPost = fake.posts.first { it.attributes.linkSessionId == "s-bg" }
        assertEquals(TurnPhase.TOOL, bgPost.state.phase)
        assertEquals(ToolCategory.FILES, bgPost.state.tool)
        assertEquals(1, bgPost.state.tools)

        foreground = true
        controller.onForegroundChanged(true)
        runCurrent()
        assertTrue(bgPost.notificationId in fake.cancelled)
        assertEquals(setOf("default"), controller.activeProfiles())

        // Background throttle holds WRITING, foreground visit advances to TOOL (2 tools), re-backgrounding publishes TOOL (never stale WRITING).
        foreground = false
        controller.onForegroundChanged(false)
        runCurrent()
        now += 500L
        controller.observe(StreamEvent.MessageDelta("s-bg", "drafting"))
        foreground = true
        controller.onForegroundChanged(true)
        now += 500L
        controller.observe(StreamEvent.ToolStart("s-bg", "terminal", null, null))
        foreground = false
        now += 500L
        controller.onForegroundChanged(false)
        runCurrent()
        val refreshed = fake.posts.last { it.attributes.linkSessionId == "s-bg" }
        assertEquals(TurnPhase.TOOL, refreshed.state.phase)
        assertEquals(ToolCategory.TERMINAL, refreshed.state.tool)
        assertEquals(2, refreshed.state.tools)

        // Finishing while back in foreground drops the turn without posting "Finished".
        foreground = true
        controller.onForegroundChanged(true)
        val postsBeforeFinish = fake.posts.size
        controller.observe(StreamEvent.MessageComplete("s-bg", "m2", "done"))
        controller.observe(StreamEvent.MessageComplete("adopt-fg", "m3", "done"))
        runCurrent()
        assertEquals(postsBeforeFinish, fake.posts.size)
        assertTrue(controller.activeProfiles().isEmpty())
    }

    private data class PostedTurn(
        val notificationId: Int,
        val turnKey: String,
        val attributes: TurnProgressAttributes,
        val state: TurnProgressState,
    )

    private class FakeTurnNotifier(
        private val initialActive: List<AdoptedTurnNotification> = emptyList(),
    ) : LiveTurnNotifier {
        val posts = mutableListOf<PostedTurn>()
        val cancelled = mutableListOf<Int>()

        override fun post(notificationId: Int, turnKey: String, attributes: TurnProgressAttributes, state: TurnProgressState) {
            posts += PostedTurn(notificationId, turnKey, attributes, state)
        }

        override fun cancel(notificationId: Int) {
            cancelled += notificationId
        }

        override fun activeNotifications(): List<AdoptedTurnNotification> = initialActive
    }
}
