package app.conduit.android.voice.live

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * The turn runner, ported from iOS `ConduitTests/HermesVoiceGatewayTimeoutTests+LocalLive.swift`'s
 * `LocalLiveTurnScript` and `VoiceConversationControllerTests` turn tests.
 *
 * The runner's scope dispatches every task here ([QueueDispatcher]) rather than running it inline, as
 * the iOS main actor does: a turn started and then talked over before its task ran is skipped, and
 * turns run one at a time in the order the user spoke. [Harness.settle] drains the queue, as iOS's
 * `localLiveSettle` yields until its condition holds.
 */
class LocalLiveTurnRunnerTest {
    @Test
    fun streamsHermesReplyAsItIsWritten() {
        val harness = Harness()
        harness.runner.start("t1", "  What's on today?  ")
        harness.settle()
        assertEquals(listOf("What's on today?"), harness.script.submitted)

        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("other-chat", "not this call's"))
        harness.runner.observe(LocalLiveReplyEvent.Writing("rt-1"))
        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Two "))
        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "meetings."))
        assertEquals(listOf("t1:Two ", "t1:meetings."), harness.script.spoken)
        assertEquals(emptyList<String>(), harness.script.done)

        harness.runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Two meetings."))
        assertEquals("the reply isn't said twice", listOf("t1:Two ", "t1:meetings."), harness.script.spoken)
        assertEquals(listOf("t1"), harness.script.done)
        assertFalse(harness.runner.isFollowingReply)
    }

    @Test
    fun saysAWholeReplyThatCameWithoutDeltas() {
        val harness = Harness()
        harness.runner.start("t1", "Hi")
        harness.settle()
        harness.runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Hello there."))
        assertEquals(listOf("t1:Hello there."), harness.script.spoken)
        assertEquals(listOf("t1"), harness.script.done)
    }

    @Test
    fun waitsForNoTypedTurnAndSaysTheChatIsBusy() {
        val harness = Harness()
        harness.script.busy = true
        harness.runner.start("t1", "Hi")
        harness.settle()
        assertEquals("a turn already running in the chat is never steered", emptyList<String>(), harness.script.submitted)
        assertEquals(listOf("t1:${LocalLiveTurnRunner.BUSY_LINE}"), harness.script.spoken)
        assertEquals(listOf("t1"), harness.script.done)

        // A chat whose state can't be read isn't sent to either.
        harness.script.busy = false
        harness.script.busyReadFails = true
        harness.runner.start("t2", "Hi")
        harness.settle()
        assertEquals(emptyList<String>(), harness.script.submitted)
        assertEquals("t2:${LocalLiveTurnRunner.FAILURE_LINE}", harness.script.spoken.last())
    }

    @Test
    fun saysWhatHermesDidWithWordsItDidNotStartATurnFor() {
        val harness = Harness()
        harness.script.submission = LocalLiveSubmission.NotStarted("Queued in the chat.")
        harness.runner.start("t1", "Hi")
        harness.settle()
        assertEquals(listOf("t1:Queued in the chat."), harness.script.spoken)
        assertFalse(harness.runner.isFollowingReply)
    }

    @Test
    fun saysWhyATurnCouldNotGoToTheChat() {
        val reason = "This chat is open in Hermes Desktop. Take it over to send from here."
        assertEquals(reason, LocalLiveTurnRunner.spokenFailure(LocalLiveTurnUnavailableException(reason)))
        assertEquals(LocalLiveTurnRunner.BUSY_LINE, LocalLiveTurnRunner.spokenFailure(LocalLiveTurnBusyException()))
        assertEquals(LocalLiveTurnRunner.FAILURE_LINE, LocalLiveTurnRunner.spokenFailure(java.io.IOException("timed out")))
        assertEquals(
            "an empty reason says the failure line",
            LocalLiveTurnRunner.FAILURE_LINE,
            LocalLiveTurnRunner.spokenFailure(LocalLiveTurnUnavailableException("")),
        )
    }

    @Test
    fun cancelledTurnStopsSpeakingButHermesKeepsWorking() {
        val harness = Harness()
        harness.runner.start("t1", "Plan my week")
        harness.settle()
        harness.runner.cancel("t1")
        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Monday…"))
        assertEquals(emptyList<String>(), harness.script.spoken)
        assertTrue("the reply still lands in the chat", harness.runner.isFollowingReply)
        harness.runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Monday…"))
        assertEquals("the plugin already let the cancelled turn go", emptyList<String>(), harness.script.done)
        assertFalse(harness.runner.isFollowingReply)
    }

    @Test
    fun spokenOverHermesGoesIntoTheRunningReply() {
        val harness = Harness()
        val runner = harness.runner
        runner.start("t1", "Check my email")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Looking"))

        // The user speaks again: the plugin cancels t1 and sends t2.
        runner.cancel("t1")
        // The talked-over reply's words still in flight aren't t2's answer.
        harness.script.duringRedirect = { runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", " through everything")) }
        runner.start("t2", "only the work inbox")
        harness.settle()
        harness.script.duringRedirect = null
        assertFalse(runner.isCorrecting)
        assertEquals(listOf("t1:Looking"), harness.script.spoken)
        assertEquals(listOf("only the work inbox"), harness.script.redirected)
        assertEquals("no second turn starts", listOf("Check my email"), harness.script.submitted)

        // The marker for the cut-off words isn't the reply's end.
        runner.observe(LocalLiveReplyEvent.MessageInterrupted("rt-1"))
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", null))
        assertEquals("an empty completion still ends the turn", listOf("t2"), harness.script.done)

        harness.script.redirectResult = LocalLiveRedirectResult.NotRunning
        runner.start("t3", "Thanks")
        harness.settle()
        assertEquals("nothing was running to redirect into", 1, harness.script.redirected.size)
        assertEquals("Thanks", harness.script.submitted.last())
    }

    @Test
    fun turnsRunOneAtATimeAndSkipOnesTheUserTalkedOver() {
        val harness = Harness()
        harness.runner.start("t1", "Check my email")
        harness.settle()

        // Two turns back to back: the first was let go before it ran.
        harness.runner.start("t2", "only the work")
        harness.runner.start("t3", "only the work inbox")
        harness.settle()
        // t2 ran before t3 in the chain: it is settled too.
        assertEquals(listOf("only the work inbox"), harness.script.redirected)
        assertEquals(listOf("Check my email"), harness.script.submitted)
    }

    @Test
    fun aQueuedCorrectionEndsWithTheQueuedTurnsCompletion() {
        val harness = Harness()
        val runner = harness.runner
        runner.start("t1", "Check my email")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Looking"))

        runner.cancel("t1")
        harness.script.redirectResult = LocalLiveRedirectResult.Queued
        runner.start("t2", "only the work inbox")
        harness.settle()
        assertFalse(runner.isCorrecting)
        assertTrue("the reply is still followed for the queued words", runner.isFollowingReply)

        // Hermes ends the reply it was finishing: the queued turn's completion is the one the call
        // waits for (skipsCompletions), so this one isn't said and doesn't end the turn.
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Looking through everything."))
        assertEquals(listOf("t1:Looking"), harness.script.spoken)
        assertEquals(emptyList<String>(), harness.script.done)
        assertTrue(runner.isFollowingReply)

        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "The work inbox has two."))
        assertEquals("t2:The work inbox has two.", harness.script.spoken.last())
        assertEquals(listOf("t2"), harness.script.done)
        assertFalse(runner.isFollowingReply)
    }

    @Test
    fun aCompletionHeldWhileRedirectingIsDiscarded() {
        val harness = Harness()
        val runner = harness.runner
        runner.start("t1", "Check my email")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Looking"))

        runner.cancel("t1")
        // The cut-off reply's own end arrives before Hermes answers the redirect: it is held, then
        // dropped (the running reply carries on).
        harness.script.duringRedirect = { runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Looking")) }
        runner.start("t2", "only the work inbox")
        harness.settle()
        harness.script.duringRedirect = null
        assertFalse(runner.isCorrecting)
        assertTrue(runner.isFollowingReply)
        assertEquals("the held completion isn't the answer", listOf("t1:Looking"), harness.script.spoken)

        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Done."))
        assertEquals("t2:Done.", harness.script.spoken.last())
        assertEquals(listOf("t2"), harness.script.done)
    }

    @Test
    fun showsWhatsToBeSeenAndSaysTheRest() {
        val harness = Harness()
        val reply = "Mild all week.\n| Day | High |\n|---|---|\n| Mon | 20 |\nSee [the forecast](https://example.com/f)."
        harness.runner.start("t1", "Weather this week?")
        harness.settle()
        for (start in 0 until reply.length step 4) {
            harness.runner.observe(
                LocalLiveReplyEvent.MessageDelta("rt-1", reply.substring(start, minOf(start + 4, reply.length))),
            )
        }
        harness.runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", reply))
        val said = harness.script.spoken.joinToString("") { it.removePrefix("t1:") }
        assertEquals("Mild all week.\nSee the forecast.\n${LocalLiveTurnRunner.ON_SCREEN_LINE}", said)
        assertEquals(
            listOf("| Day | High |\n|---|---|\n| Mon | 20 |\n\n- [the forecast](https://example.com/f)"),
            harness.script.shown,
        )
        assertEquals(listOf("t1"), harness.script.done)
    }

    @Test
    fun doesntShowWhatHermesShowedOrHasNoScreenFor() {
        val harness = Harness()
        val runner = harness.runner
        val script = harness.script
        runner.start("t1", "Show me the table")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.ToolStarted("rt-1", LocalLiveTurnRunner.SHOW_TOOL_NAME))
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "It's up.\n| a |"))
        assertEquals("conduit_show already put it on screen", emptyList<String>(), script.shown)
        assertEquals(listOf("t1:It's up.\n"), script.spoken)

        script.hasScreen = false
        runner.start("t2", "And the code?")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Here.\n```\nx = 1\n```"))
        assertEquals(listOf("```\nx = 1\n```"), script.shown)
        assertEquals("no screen took it: the call doesn't say it's there", "t2:Here.\n", script.spoken.last())

        script.hasScreen = true
        runner.start("t3", "And now?")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Now.\n| b |"))
        assertEquals(
            "a line already ended: no extra pause",
            listOf("t3:Now.\n", "t3:${LocalLiveTurnRunner.ON_SCREEN_LINE}"),
            script.spoken.takeLast(2),
        )

        // A card stands for the tables, but a file the reply attached still shows.
        runner.start("t4", "And the report?")
        harness.settle()
        runner.observe(LocalLiveReplyEvent.ToolStarted("rt-1", LocalLiveTurnRunner.SHOW_TOOL_NAME))
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "It's up.\nMEDIA:/r.pdf\n| c |"))
        assertEquals("MEDIA:/r.pdf", script.shown.last())
        assertEquals(listOf("t4:It's up.\n", "t4:${LocalLiveTurnRunner.ON_SCREEN_LINE}"), script.spoken.takeLast(2))
        assertEquals(listOf("t1", "t2", "t3", "t4"), script.done)
    }

    @Test
    fun leavesNarratedActionsOutOfSpeech() {
        val harness = Harness()
        harness.runner.start("t1", "Is it done?")
        harness.settle()
        val chunks = listOf("Order! *sets", " down the gav", "el* The heist ", "is done, 5 * 3", " ways.")
        for (chunk in chunks) {
            harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", chunk))
        }
        harness.runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", chunks.joinToString("")))
        // A dropped action leaves a space, which can double across deltas.
        val said = harness.script.spoken.joinToString("") { it.removePrefix("t1:") }.replace("  ", " ")
        assertEquals("Order! The heist is done, 5 * 3 ways.", said)
        assertEquals(listOf("t1"), harness.script.done)
    }

    @Test
    fun leavesALongNarratedActionOut() {
        val filter = SpokenActionFilter()
        val reply = "Well. *" + "looks out over the harbour ".repeat(30).trim() + "* Yes."
        assertEquals("Well. Yes.", (reply.chunked(7).joinToString("") { filter.feed(it) } + filter.finish()).replace("  ", " "))
    }

    @Test
    fun saysHeldWordsBeforeTheCallsOwnLine() {
        val harness = Harness()
        harness.runner.start("t1", "Clear the old logs")
        harness.settle()
        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Let me check *the calendar for"))
        harness.runner.observe(
            LocalLiveReplyEvent.Approval(
                "rt-1",
                LocalLiveApprovalWait(description = "Delete the old logs", command = "rm -rf logs/old"),
            ),
        )
        val said = harness.script.spoken.joinToString("") { it.removePrefix("t1:") }
        assertTrue(said, said.startsWith("Let me check *the calendar for\n"))
        assertTrue(said, said.contains("Delete the old logs"))
    }

    @Test
    fun saysWhenHermesRanIntoAnError() {
        val harness = Harness()
        harness.runner.start("t1", "Delete the old files")
        harness.settle()
        harness.runner.observe(LocalLiveReplyEvent.MessageError("other", "x"))
        assertEquals(emptyList<String>(), harness.script.done)
        harness.runner.observe(LocalLiveReplyEvent.MessageError("rt-1", "Provider timeout"))
        assertEquals(listOf("t1:${LocalLiveTurnRunner.ERROR_LINE}"), harness.script.spoken)
        assertEquals(listOf("t1"), harness.script.done)

        harness.runner.start("t2", "Try again")
        harness.settle()
        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Here's the table:\n| a |"))
        harness.runner.observe(LocalLiveReplyEvent.MessageError("rt-1", "Provider timeout"))
        assertEquals(
            "what the broken reply still held isn't said after the call's line",
            listOf("t2:Here's the table:\n", "t2:${LocalLiveTurnRunner.ERROR_LINE}"),
            harness.script.spoken.takeLast(2),
        )
        assertEquals(emptyList<String>(), harness.script.shown)
    }

    @Test
    fun yesAnswersTheApprovalTheReplyWaitsOn() {
        val harness = Harness()
        val runner = harness.runner
        runner.start("t1", "Clear the old logs")
        harness.settle()
        runner.observe(
            LocalLiveReplyEvent.Approval(
                "rt-1",
                LocalLiveApprovalWait(description = "Delete the old logs", command = "rm -rf logs/old"),
            ),
        )
        assertTrue(harness.script.spoken.last().contains("Delete the old logs"))

        // The yes answers it: it isn't put into the paused reply or sent as a turn.
        runner.start("t2", "Yes")
        harness.settle()
        assertEquals(listOf("once"), harness.script.approvalAnswers)
        assertEquals(emptyList<String>(), harness.script.redirected)
        assertEquals(listOf("Clear the old logs"), harness.script.submitted)
        // The reply goes on and answers the turn that said yes.
        runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Done."))
        assertEquals("t2:Done.", harness.script.spoken.last())
    }

    @Test
    fun answersTheClarifyAndSaysTheNextQuestion() {
        val harness = Harness()
        val runner = harness.runner
        runner.start("t1", "Start the export")
        harness.settle()
        runner.observe(
            LocalLiveReplyEvent.Clarify("rt-1", LocalLiveClarifyWait(requestId = "q1", spokenQuestion = "Which folder should I use?")),
        )
        assertEquals("t1:Which folder should I use?", harness.script.spoken.last())

        harness.script.clarifyAnswer = { words, card ->
            when (words) {
                "Work" -> card.copy(spokenQuestion = "Which format?")
                else -> card.copy(spokenQuestion = null)
            }
        }
        runner.start("t2", "Work")
        harness.settle()
        assertEquals(listOf("t2:Which format?"), harness.script.spoken.takeLast(1))
        assertEquals(emptyList<String>(), harness.script.redirected)
        assertEquals(1, harness.script.submitted.size)

        // A card with no next question clears what the reply waits on: the words are taken.
        runner.start("t3", "CSV")
        harness.settle()
        assertEquals("no question is left to read out", "t2:Which format?", harness.script.spoken.last())
        assertEquals(1, harness.script.submitted.size)

        // With the card answered, the reply ends and the next words start a turn of their own.
        runner.observe(LocalLiveReplyEvent.MessageComplete("rt-1", "Exported."))
        assertEquals("t3:Exported.", harness.script.spoken.last())
        runner.start("t4", "And the next one")
        harness.settle()
        assertEquals(2, harness.script.submitted.size)
        assertEquals("And the next one", harness.script.submitted.last())
    }

    @Test
    fun anEmptyTurnFinishesWithDoneAndNoSubmit() {
        val harness = Harness()
        harness.runner.start("t1", "   \n ")
        harness.settle()
        assertEquals(emptyList<String>(), harness.script.submitted)
        assertEquals(listOf("t1"), harness.script.done)
    }

    @Test
    fun resetStopsFollowing() {
        val harness = Harness()
        harness.runner.start("t1", "Hi")
        harness.settle()
        assertTrue(harness.runner.isFollowingReply)
        harness.runner.reset()
        harness.runner.observe(LocalLiveReplyEvent.MessageDelta("rt-1", "Hello"))
        assertEquals(emptyList<String>(), harness.script.spoken)
        assertFalse(harness.runner.isFollowingReply)
    }

    @Test
    fun currentTurnCheckFollowsTheNewestTurn() {
        val harness = Harness()
        val runner = harness.runner
        runner.start("t1", "Hi")
        harness.settle()
        val first = runner.currentTurnCheck()
        assertTrue(first())

        runner.start("t2", "Again")
        assertFalse("a newer turn moved past it", first())
        harness.settle()
        val second = runner.currentTurnCheck()
        assertTrue(second())
        runner.cancel("t2")
        assertFalse("a cancelled turn isn't sent for", second())
    }

    @Test
    fun aCallGoesOnInANewChatWhenItsChatWasDeleted() {
        val made = mutableListOf<String?>()
        val create: suspend (String?) -> LocalLiveCallChatTarget = { profile ->
            made += profile
            LocalLiveCallChatTarget("rt-new${made.size}", "st-new${made.size}", profile)
        }
        val attached = LocalLiveCallChatTarget("rt-bot", "st-bot", "furina")

        // Found: the attached chat, then the call's own.
        var live = kotlinx.coroutines.runBlocking {
            LocalLiveTurnRunner.callChat(attached = attached, own = null, runtime = { "rt-bot-2" }, create = create)
        }
        assertEquals(LocalLiveChat("rt-bot-2", "furina"), live.first)
        assertNull(live.second)
        assertTrue(made.isEmpty())

        // The attached chat is gone: a new chat on its bot, kept as the call's own.
        val lost = kotlinx.coroutines.runBlocking {
            LocalLiveTurnRunner.callChat(attached = attached, own = null, runtime = { null }, create = create)
        }
        assertEquals(listOf<String?>("furina"), made)
        assertEquals(LocalLiveChat("rt-new1", "furina"), lost.first)
        assertEquals("st-new1", lost.second?.storedSessionId)

        // The next turn runs there.
        live = kotlinx.coroutines.runBlocking {
            LocalLiveTurnRunner.callChat(attached = null, own = lost.second, runtime = { it.runtimeSessionId }, create = create)
        }
        assertEquals("rt-new1", live.first.runtimeId)
        assertEquals(lost.second, live.second)
        assertEquals(1, made.size)

        // Resumed on another runtime: the own chat follows it (no stored id), so a delete that names
        // only the new runtime still matches.
        val legacy = LocalLiveCallChatTarget("rt-old", null, null)
        val resumed = kotlinx.coroutines.runBlocking {
            LocalLiveTurnRunner.callChat(attached = null, own = legacy, runtime = { "rt-reopened" }, create = create)
        }
        assertEquals("rt-reopened", resumed.first.runtimeId)
        assertEquals("rt-reopened", resumed.second?.runtimeSessionId)
        assertEquals(1, made.size)

        // A call from Home whose own chat was deleted makes another.
        val home = LocalLiveCallChatTarget("rt-home", "st-home", null)
        val again = kotlinx.coroutines.runBlocking {
            LocalLiveTurnRunner.callChat(attached = null, own = home, runtime = { null }, create = create)
        }
        assertEquals(listOf<String?>("furina", null), made)
        assertEquals(LocalLiveChat("rt-new2", null), again.first)
        assertEquals("rt-new2", again.second?.runtimeSessionId)

        // Any other failure is the turn's: the chat is kept.
        try {
            kotlinx.coroutines.runBlocking {
                LocalLiveTurnRunner.callChat(attached = null, own = home, runtime = { throw java.io.IOException("timed out") }, create = create)
            }
            throw AssertionError("a failed resume isn't a deleted chat")
        } catch (_: java.io.IOException) {
            // The turn says the failure.
        }
        assertEquals(2, made.size)
    }
}

/** A chat that records what the runner asked it to do (iOS `LocalLiveTurnScript`). */
private class LocalLiveTurnScript {
    var busy = false
    var chat = LocalLiveChat("rt-1")
    var submission: LocalLiveSubmission = LocalLiveSubmission.Started("rt-1")
    var redirectResult = LocalLiveRedirectResult.Redirected
    var busyReadFails = false

    /** Runs while a correction is on its way to Hermes. */
    var duringRedirect: (() -> Unit)? = null

    val submitted = mutableListOf<String>()
    val redirected = mutableListOf<String>()
    val spoken = mutableListOf<String>()
    val done = mutableListOf<String>()
    val shown = mutableListOf<String>()
    val approvalAnswers = mutableListOf<String>()
    val clarifyRequests = mutableListOf<String>()

    /** The card as it stands after answering the words, or null when Hermes didn't take them. */
    var clarifyAnswer: (words: String, clarify: LocalLiveClarifyWait) -> LocalLiveClarifyWait? = { _, _ -> null }
    var hasScreen = true

    fun makeRunner(scope: CoroutineScope): LocalLiveTurnRunner {
        val runner = LocalLiveTurnRunner(
            backend = object : LocalLiveTurnBackend {
                override suspend fun resolveChat(): LocalLiveChat = chat

                override suspend fun isBusy(chat: LocalLiveChat): Boolean {
                    if (busyReadFails) throw java.io.IOException("timed out")
                    return busy
                }

                override suspend fun submit(chat: LocalLiveChat, text: String): LocalLiveSubmission {
                    submitted += text
                    return submission
                }

                override suspend fun redirect(runtimeId: String, text: String): LocalLiveRedirectResult {
                    redirected += text
                    duringRedirect?.invoke()
                    return redirectResult
                }

                override suspend fun respondToApproval(words: String, approval: LocalLiveApprovalWait, profile: String?): Boolean {
                    val choice = when {
                        words.equals("yes", ignoreCase = true) -> "once"
                        words.equals("no", ignoreCase = true) -> "deny"
                        else -> return false
                    }
                    approvalAnswers += choice
                    return true
                }

                override suspend fun respondToClarify(
                    words: String,
                    clarify: LocalLiveClarifyWait,
                    sessionId: String?,
                    profile: String?,
                ): LocalLiveClarifyWait? {
                    clarifyRequests += "$sessionId:$words"
                    return clarifyAnswer(words, clarify)
                }
            },
            scope = scope,
        )
        runner.onDelta = { id, text -> spoken += "$id:$text" }
        runner.onDone = { id -> done += id }
        runner.onVisual = { markdown ->
            shown += markdown
            hasScreen
        }
        return runner
    }
}

/** A dispatcher that runs nothing inline: [Harness.settle] drains what was queued, as a main actor would. */
private class QueueDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    fun drain() {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }
}

private class Harness {
    private val dispatcher = QueueDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val script = LocalLiveTurnScript()
    val runner = script.makeRunner(scope)

    /** Yields until the queued work is done, as iOS's `localLiveSettle` does. */
    fun settle() = dispatcher.drain()
}
