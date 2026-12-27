package app.conduit.android.data

import app.conduit.android.proto.Approval
import app.conduit.android.proto.ApprovalStatus
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesNotice
import app.conduit.android.proto.MessageReaction
import app.conduit.android.proto.NoticeLevel
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import app.conduit.android.proto.ToolStep
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReducerTest {

    private val LIVE = "e7d5f071"
    private val ids = ChatIds(live = "e7d5f071", stored = "20261201_102828_12a6b6")
    private val empty = ChatState()

    // --- helpers ---

    private fun reduce(s: ChatState, e: StreamEvent, ids: ChatIds = this.ids): ChatState =
        ChatReducer.reduce(s, ids, e)

    private fun assistant(text: String, id: String = "a1") = ChatMessage(id = id, role = Role.Assistant, text = text)

    // --- plan Task 4 base behaviors ---

    @Test
    fun `start then deltas then complete content replaces streamed text with one assistant pong`() {
        var s = empty
        s = reduce(s, StreamEvent.MessageStart(LIVE))
        assertTrue(s.busy)
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "po"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "ng"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "pong"))

        assertEquals(1, s.messages.size)
        assertEquals(Role.Assistant, s.messages.single().role)
        assertEquals("pong", s.messages.single().text)
        assertFalse(s.busy)
    }

    @Test
    fun `message start sets busy true and appends empty assistant with live id`() {
        val s = reduce(empty, StreamEvent.MessageStart(LIVE))
        assertTrue(s.busy)
        assertEquals(1, s.messages.size)
        val msg = s.messages.single()
        assertEquals(Role.Assistant, msg.role)
        assertEquals("", msg.text)
        assertTrue("id should be live-<n>, was ${msg.id}", msg.id.startsWith("live-"))
    }

    @Test
    fun `message complete content replaces streamed text`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "some streamed draft"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "final"))
        assertEquals("final", s.messages.last().text)
        assertFalse(s.busy)
    }

    @Test
    fun `message complete null content keeps streamed text`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "streamed"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = null))
        assertEquals("streamed", s.messages.last().text)
        assertFalse(s.busy)
    }

    @Test
    fun `message complete status interrupted or error sets busy false`() {
        for (status in listOf("interrupted", "error")) {
            var s = reduce(empty, StreamEvent.MessageStart(LIVE))
            s = reduce(s, StreamEvent.MessageDelta(LIVE, "partial"))
            s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = null, status = status))
            assertFalse("status=$status should clear busy", s.busy)
        }
    }

    // --- CHANGE E: no merging into a previous finished reply ---

    @Test
    fun `delta after completed assistant does not merge into finished reply`() {
        // finished previous reply, nothing streaming
        val start = ChatState(messages = listOf(assistant("pong")), busy = false, approval = null, error = null)
        val s = reduce(start, StreamEvent.MessageDelta(LIVE, " extra"))
        // previous finished reply untouched, and delta is not merged into it
        assertEquals("pong", s.messages.first { it.text == "pong" }.text)
        assertFalse(s.messages.any { it.text == "pong extra" })
    }

    @Test
    fun `message start after finished reply appends a new streaming message not merge`() {
        val start = ChatState(messages = listOf(assistant("pong")), busy = false, approval = null, error = null)
        var s = reduce(start, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "new"))
        assertEquals(2, s.messages.size)
        assertEquals("pong", s.messages[0].text)
        assertEquals("new", s.messages[1].text)
    }

    // --- CHANGE A: chat identity matching ---

    @Test
    fun `accepts events matching live id`() {
        val s = reduce(empty, StreamEvent.MessageStart("e7d5f071"))
        assertTrue(s.busy)
    }

    @Test
    fun `accepts events matching stored id`() {
        val s = reduce(empty, StreamEvent.MessageStart("20261201_102828_12a6b6"))
        assertTrue("event carrying stored id should be accepted", s.busy)
    }

    @Test
    fun `ignores other sessions`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        val before = s
        s = reduce(s, StreamEvent.MessageDelta("some-other-session", "junk"))
        s = reduce(s, StreamEvent.MessageStart("some-other-session"))
        s = reduce(s, StreamEvent.MessageComplete("some-other-session", null, "junk"))
        s = reduce(s, StreamEvent.Interrupted("some-other-session"))
        s = reduce(s, StreamEvent.Error("some-other-session", "junk"))
        assertEquals(before, s)
    }

    @Test
    fun `works with null live id matching only stored`() {
        val idsNoLive = ChatIds(live = null, stored = "20261201_102828_12a6b6")
        val s = reduce(empty, StreamEvent.MessageStart("20261201_102828_12a6b6"), idsNoLive)
        assertTrue(s.busy)
    }

    // --- tool steps ---

    @Test
    fun `tool start then tool complete same tool id yields one done tool step`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.ToolStart(LIVE, name = "terminal", input = "ls", toolId = "t1"))
        s = reduce(s, StreamEvent.ToolComplete(LIVE, name = "terminal", output = "ok", toolId = "t1"))

        val tools = s.messages.last().tools
        assertEquals(1, tools.size)
        assertEquals("t1", tools.single().id)
        assertEquals("terminal", tools.single().name)
        assertEquals("ls", tools.single().input)
        assertEquals("ok", tools.single().output)
        assertTrue(tools.single().done)
    }

    // --- approval ---

    @Test
    fun `approval request sets approval next delta keeps it message complete clears it`() {
        val approval = Approval(sessionId = LIVE, requestId = "r1", command = "rm -rf /", description = "danger")
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.ApprovalRequest(LIVE, approval))
        assertEquals(approval, s.approval)
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "x"))
        assertEquals(approval, s.approval)
        s = reduce(s, StreamEvent.MessageComplete(LIVE, null, null))
        assertNull(s.approval)
    }

    // --- approvals withdrawn by the gateway (approval fix) ---

    @Test
    fun `a withdrawn approval keeps its card and says it was answered elsewhere`() {
        val approval = Approval(
            sessionId = LIVE,
            requestId = "req-9",
            command = "rm -rf /",
            description = null,
            serverRequestId = "srq-0a1b2c",
        )
        var s = reduce(empty, StreamEvent.ApprovalRequest(LIVE, approval))
        s = reduce(s, StreamEvent.ApprovalWithdrawn(LIVE, "srq-0a1b2c", "resolved"))

        assertEquals(ApprovalStatus.Expired, s.approval?.status)
        assertEquals("This approval was answered elsewhere.", s.approval?.notice)
        assertEquals("req-9", s.approval?.requestId)
    }

    @Test
    fun `a timed out withdrawal says Hermes timed it out and continued`() {
        val approval = Approval(
            sessionId = LIVE,
            requestId = "req-9",
            command = "ls",
            description = null,
            serverRequestId = "srq-0a1b2c",
        )
        var s = reduce(empty, StreamEvent.ApprovalRequest(LIVE, approval))
        s = reduce(s, StreamEvent.ApprovalWithdrawn(LIVE, "srq-0a1b2c", "timeout"))

        assertEquals(ApprovalStatus.Expired, s.approval?.status)
        assertEquals(
            "This approval is no longer active — Hermes timed it out and continued.",
            s.approval?.notice,
        )
    }

    @Test
    fun `an ended approval leaves with the next message and a waiting one stays`() {
        val approval = Approval(LIVE, "req-9", "ls", description = null, serverRequestId = "srq-1")
        val waiting = reduce(empty, StreamEvent.ApprovalRequest(LIVE, approval))
        assertEquals(approval, ChatReducer.userSent(waiting, "hello").approval)

        val ended = reduce(waiting, StreamEvent.ApprovalWithdrawn(LIVE, "srq-1", "timeout"))
        assertNull(ChatReducer.userSent(ended, "hello").approval)
    }

    @Test
    fun `an approval the host stopped waiting on drops the error of an earlier answer`() {
        val approval = Approval(LIVE, "req-9", "ls", description = null)
        val failed = reduce(empty, StreamEvent.ApprovalRequest(LIVE, approval)).copy(error = "Hermes didn't take that")

        val ended = ChatReducer.expireApproval(failed, approval, answerError = "Hermes didn't take that")
        assertEquals(ApprovalStatus.Expired, ended.approval?.status)
        assertNull(ended.error)
        assertEquals("another error stays", "Hermes didn't take that", ChatReducer.expireApproval(failed, approval).error)

        val another = Approval(LIVE, "req-10", "pwd", description = null)
        assertEquals("another card is left alone", failed, ChatReducer.expireApproval(failed, another))
    }

    @Test
    fun `a cancel for another request leaves the card answerable`() {
        val approval = Approval(
            sessionId = LIVE,
            requestId = "req-9",
            command = "ls",
            description = null,
            serverRequestId = "srq-0a1b2c",
        )
        var s = reduce(empty, StreamEvent.ApprovalRequest(LIVE, approval))
        s = reduce(s, StreamEvent.ApprovalWithdrawn(LIVE, "srq-other", "timeout"))

        assertEquals(approval, s.approval)
    }

    @Test
    fun `a submitting approval keeps its tap in flight when the request is re-delivered`() {
        val approval = Approval(
            sessionId = LIVE,
            requestId = "req-9",
            command = "ls",
            description = null,
            serverRequestId = "srq-0a1b2c",
        )
        var s = reduce(empty, StreamEvent.ApprovalRequest(LIVE, approval))
        s = ChatReducer.beginApprovalAnswer(s)
        assertEquals(ApprovalStatus.Submitting, s.approval?.status)

        s = reduce(s, StreamEvent.ApprovalRequest(LIVE, approval))
        assertEquals(ApprovalStatus.Submitting, s.approval?.status)
    }

    // --- interrupted / error ---

    @Test
    fun `interrupted clears busy`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.Interrupted(LIVE))
        assertFalse(s.busy)
    }

    // --- the gateway's own word on the turn (session.info) ---

    @Test
    fun `a session info saying the turn is over clears the Stop`() {
        // A chat resumed mid-turn is busy until the gateway says otherwise.
        var s = ChatState(messages = listOf(assistant("done")), busy = true, streaming = false)
        s = reduce(s, StreamEvent.Running(LIVE, running = false))

        assertFalse(s.busy)
        assertFalse(s.streaming)
        assertEquals("done", s.messages.single().text)
    }

    @Test
    fun `a session info holding the session busy keeps the Stop`() {
        // A manual compaction holds `running` while it rewrites the chat and
        // closes the edge with running=false when it is done
        // (session_compression.py:248-269).
        var s = reduce(empty, StreamEvent.Running(LIVE, running = true))
        assertTrue(s.busy)

        s = reduce(s, StreamEvent.Running(LIVE, running = false))
        assertFalse(s.busy)
    }

    @Test
    fun `a session info for another chat leaves this one alone`() {
        val busy = ChatState(messages = listOf(assistant("x")), busy = true)
        val s = reduce(busy, StreamEvent.Running("another-chat", running = false))
        assertEquals(busy, s)
    }

    @Test
    fun `a completion for the reply already shown settles it instead of drawing it twice`() {
        // A turn that ended while its resume answer was on the way: the
        // transcript already holds its words.
        val shown = ChatState(messages = listOf(assistant("A cat.")), busy = true)
        val s = reduce(shown, StreamEvent.MessageComplete(LIVE, messageId = null, content = "A cat."))

        assertEquals(1, s.messages.size)
        assertEquals("A cat.", s.messages.single().text)
        assertFalse(s.busy)
    }

    @Test
    fun `error and interrupted clear working state approval unfinished tools and segmentBase`() {
        val approval = Approval(sessionId = LIVE, requestId = "r1", command = "rm -rf /", description = "danger")
        val active = ChatState(
            messages = listOf(
                ChatMessage(
                    id = "a1",
                    role = Role.Assistant,
                    text = "partial",
                    tools = listOf(ToolStep(id = "t1", name = "terminal", input = "ls", output = null, done = false)),
                ),
            ),
            busy = true,
            streaming = true,
            approval = approval,
            turnId = "t1",
            segmentBase = 7,
        )

        val errored = reduce(active, StreamEvent.Error(LIVE, "boom"))
        assertEquals("boom", errored.error)
        assertFalse(errored.busy)
        assertFalse(errored.streaming)
        assertNull(errored.approval)
        assertEquals(0, errored.segmentBase)
        assertNull(errored.turnId)
        assertTrue(errored.messages.single().tools.single().done)

        val interrupted = reduce(active, StreamEvent.Interrupted(LIVE))
        assertNull(interrupted.error)
        assertFalse(interrupted.busy)
        assertFalse(interrupted.streaming)
        assertNull(interrupted.approval)
        assertEquals(0, interrupted.segmentBase)
        assertNull(interrupted.turnId)
        assertTrue(interrupted.messages.single().tools.single().done)
    }

    @Test
    fun `busy and running false clear working state turnId segmentBase and unfinished tools`() {
        val active = ChatState(
            messages = listOf(
                ChatMessage(
                    id = "a1",
                    role = Role.Assistant,
                    text = "partial",
                    tools = listOf(ToolStep(id = "t1", name = "terminal", input = "ls", output = null, done = false)),
                ),
            ),
            busy = true,
            streaming = true,
            turnId = "t1",
            segmentBase = 7,
        )

        assertTrue(reduce(empty, StreamEvent.Busy(LIVE, busy = true)).busy)

        for (event in listOf(StreamEvent.Busy(LIVE, busy = false), StreamEvent.Running(LIVE, running = false))) {
            val idle = reduce(active, event)
            assertFalse(idle.busy)
            assertFalse(idle.streaming)
            assertEquals(0, idle.segmentBase)
            assertNull(idle.turnId)
            assertTrue(idle.messages.single().tools.single().done)
        }
    }

    @Test
    fun `turn-settling events prune an empty trailing assistant shell`() {
        val user = ChatMessage(id = "u1", role = Role.User, text = "hi")
        val shell = ChatMessage(id = "a1", role = Role.Assistant, text = "")
        val active = ChatState(messages = listOf(user, shell), busy = true, streaming = true, turnId = "t1", segmentBase = 3)

        for (
            event in listOf(
                StreamEvent.Error(LIVE, "boom"),
                StreamEvent.Interrupted(LIVE),
                StreamEvent.Busy(LIVE, busy = false),
                StreamEvent.Running(LIVE, running = false),
            )
        ) {
            val settled = reduce(active, event)
            assertEquals(listOf(user), settled.messages)
        }
    }

    // --- resumeAfterDropReplacesPartialStream ---

    @Test
    fun resumeAfterDropReplacesPartialStream() {
        // partial stream in progress ("po"), then a drop; the turn completes /
        // re-resumes with full content -> replace streamed text, no duplicate.
        var partial = reduce(empty, StreamEvent.MessageStart(LIVE))
        partial = reduce(partial, StreamEvent.MessageDelta(LIVE, "po"))
        assertEquals("po", partial.messages.last().text)

        val restored = reduce(partial, StreamEvent.MessageComplete(LIVE, messageId = null, content = "pong"))

        assertEquals(1, restored.messages.count { it.role == Role.Assistant })
        assertEquals("pong", restored.messages.last().text)
        assertFalse(restored.busy)
    }

    // --- REVISION A: explicit streaming, no text loss ---

    @Test
    fun deltasAfterMissedStartStillShow() {
        // user opens a chat mid-reply / reconnects: message.start already happened
        val start = ChatState(
            messages = listOf(ChatMessage(id = "1", role = Role.User, text = "hi")),
            busy = false,
            approval = null,
            error = null,
        )
        var s = reduce(start, StreamEvent.MessageDelta(LIVE, "po"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "ng"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = null))

        val last = s.messages.last()
        assertEquals(Role.Assistant, last.role)
        assertEquals("pong", last.text)
        assertFalse(s.busy)
        assertFalse(s.streaming)
    }

    @Test
    fun completeWithoutStreamAppendsContent() {
        val start = ChatState(
            messages = listOf(ChatMessage(id = "1", role = Role.User, text = "hi")),
            busy = false,
            approval = null,
            error = null,
        )
        val s = reduce(start, StreamEvent.MessageComplete(LIVE, messageId = null, content = "pong"))

        assertEquals(2, s.messages.size)
        assertEquals(Role.Assistant, s.messages.last().role)
        assertEquals("pong", s.messages.last().text)
        assertFalse(s.busy)
        assertFalse(s.streaming)
    }

    @Test
    fun toolAfterFinishedReplyStartsNewMessage() {
        val finished = assistant("done", id = "a1")
        val start = ChatState(messages = listOf(finished), busy = false, approval = null, error = null)

        val s = reduce(start, StreamEvent.ToolStart(LIVE, name = "terminal", input = "ls", toolId = "t9"))

        assertEquals(2, s.messages.size)
        assertTrue("tool must not attach to earlier finished reply", s.messages[0].tools.isEmpty())
        assertEquals(1, s.messages.last().tools.size)
        assertEquals(Role.Assistant, s.messages.last().role)
        assertTrue(s.streaming)
    }

    @Test
    fun `message start sets streaming true and message complete clears it`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        assertTrue(s.streaming)
        s = reduce(s, StreamEvent.MessageComplete(LIVE, null, null))
        assertFalse(s.streaming)
    }

    @Test
    fun `interrupted clears streaming`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.Interrupted(LIVE))
        assertFalse(s.streaming)
        assertFalse(s.busy)
    }

    // --- a completion the transcript already holds ---

    private fun complete(s: ChatState, content: String) =
        reduce(s, StreamEvent.MessageComplete(LIVE, null, content, "complete"))

    @Test
    fun `a completion after a mid-turn resume read the reply does not add it again`() {
        for (held in listOf("All done.", "Checking.\n\nAll done.")) {
            // As a reconnect leaves a chat Hermes still says is running.
            val resumed = ChatState(messages = listOf(assistant(held)), busy = true, streaming = true, segmentBase = held.length)
            assertEquals(held, complete(resumed, "All done.").messages.single().text)
        }
    }

    @Test
    fun `a second completion of the turn does not add its words again`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE, turnId = "t1"))
        s = complete(s, "All done.")
        assertEquals("All done.", complete(s, "All done.").messages.single().text)
        // Words that only happen to end the same way still follow.
        assertEquals("All done.\n\ndone.", complete(s, "done.").messages.single().text)
    }

    // --- userSent ---

    @Test
    fun `user sent appends user message sets busy clears error`() {
        val s = ChatReducer.userSent(ChatState(error = "old"), "hello")
        assertEquals(1, s.messages.size)
        assertEquals(Role.User, s.messages.single().role)
        assertEquals("hello", s.messages.single().text)
        assertTrue(s.busy)
        assertNull(s.error)
    }

    // --- CHANGE F: replay fixture ---

    @Test
    fun `replay turn events fixture yields pong exactly once and not busy`() {
        val stream = javaClass.classLoader?.getResourceAsStream("fixtures/turn_events.jsonl")
        assertNotNull("fixture turn_events.jsonl missing", stream)
        val text = stream!!.bufferedReader().readText()

        var s = empty
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val element = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: continue
            val params = element as? JsonObject ?: continue
            val event = Parse.event(params) ?: continue
            s = reduce(s, event)
        }

        assertFalse("busy should be false after message.complete", s.busy)
        val assistant = s.messages.lastOrNull { it.role == Role.Assistant }
        assertNotNull("no assistant message", assistant)
        val finalText = assistant!!.text
        val count = Regex("pong", RegexOption.IGNORE_CASE).findAll(finalText).count()
        assertEquals("final assistant text should contain pong exactly once, was: $finalText", 1, count)
    }

    // --- Plan 2 Task 2.1: reactions, pending sends, slash notes ---

    private fun reactionFixture(name: String) =
        Json.parseToJsonElement(
            javaClass.classLoader!!.getResource("fixtures/plan2/$name")!!.readText(),
        )

    private fun assistantWithRow(rowId: Long, text: String = "pong") =
        ChatMessage(id = "a1", role = Role.Assistant, text = text, rowId = rowId)

    @Test
    fun `pending user message shows but does not mark the chat busy`() {
        val s = ChatReducer.userSent(empty, "later", pending = true, localId = "pending-1")
        val msg = s.messages.single()
        assertEquals("pending-1", msg.id)
        assertTrue(msg.pending)
        assertFalse(s.busy)
        assertNull(s.error)
    }

    @Test
    fun `optimistic user reaction paints then the same pick retracts`() {
        val start = ChatState(messages = listOf(assistantWithRow(7781)))
        val painted = ChatReducer.withUserReaction(start, "a1", "👍")
        val entry = painted.messages.single().reactions.single()
        assertEquals("👍", entry.emoji)
        assertEquals(MessageReaction.USER_AUTHOR, entry.author)

        val retracted = ChatReducer.withUserReaction(painted, "a1", "👍")
        assertTrue(retracted.messages.single().reactions.isEmpty())
    }

    @Test
    fun `server reaction result sets the row id and adopts its list`() {
        val result = Parse.reactionResult(reactionFixture("message_react.json"))!!
        val start = ChatState(messages = listOf(ChatMessage(id = "a1", role = Role.Assistant, text = "pong")))
        val painted = ChatReducer.withReactionResult(start, "a1", result)
        val msg = painted.messages.single()
        assertEquals(7781L, msg.rowId)
        assertEquals(result.reactions, msg.reactions)
        assertEquals("👍", msg.reactions.single().emoji)
    }

    @Test
    fun `agent reaction event matches by row id then by newest role`() {
        val withRow = ChatState(messages = listOf(assistantWithRow(7781)))
        val byRow = reduce(
            withRow,
            StreamEvent.MessageReaction(LIVE, 7781, listOf(MessageReaction("😂", MessageReaction.AGENT_AUTHOR)), "assistant"),
        )
        assertEquals("😂", byRow.messages.single().reactions.single().emoji)

        val noRow = ChatState(messages = listOf(ChatMessage(id = "a1", role = Role.Assistant, text = "pong")))
        val byRole = reduce(
            noRow,
            StreamEvent.MessageReaction(LIVE, 7790, listOf(MessageReaction("😮", MessageReaction.AGENT_AUTHOR)), "assistant"),
        )
        assertEquals(7790L, byRole.messages.single().rowId)
        assertEquals("😮", byRole.messages.single().reactions.single().emoji)
    }

    @Test
    fun `canReact only addresses a reply with words and a target`() {
        val idle = ChatState(messages = listOf(ChatMessage(id = "a1", role = Role.Assistant, text = "pong")))
        assertTrue(ChatReducer.canReact(idle, idle.messages.single()))
        assertFalse(ChatReducer.canReact(idle.copy(busy = true), idle.messages.single()))
        // A durable row is always addressable, even while a turn runs.
        assertTrue(ChatReducer.canReact(idle.copy(busy = true), assistantWithRow(7781)))

        val older = ChatState(
            messages = listOf(
                ChatMessage(id = "a1", role = Role.Assistant, text = "pong"),
                ChatMessage(id = "a2", role = Role.Assistant, text = "later"),
            ),
        )
        assertFalse(ChatReducer.canReact(older, older.messages.first()))
        assertFalse(ChatReducer.canReact(idle, ChatMessage(id = "u", role = Role.User, text = "hi")))
        assertFalse(ChatReducer.canReact(idle, ChatMessage(id = "a2", role = Role.Assistant, text = "  ")))
    }

    // --- one turn draws one Hermes message (owner bug A) ---

    @Test
    fun `segments of one turn share one assistant message`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE, turnId = "turn-1"))
        s = reduce(s, StreamEvent.ReasoningDelta(LIVE, "first thought"))
        s = reduce(s, StreamEvent.ToolStart(LIVE, name = "terminal", input = "ls", toolId = "t1"))
        s = reduce(s, StreamEvent.ToolComplete(LIVE, name = "terminal", output = "ok", toolId = "t1"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = null))
        // The next step of the same turn: its own start/complete carries no words.
        s = reduce(s, StreamEvent.MessageStart(LIVE, turnId = "turn-1"))
        s = reduce(s, StreamEvent.ReasoningDelta(LIVE, " and second"))
        s = reduce(s, StreamEvent.ToolStart(LIVE, name = "read_file", input = "a.txt", toolId = "t2"))
        s = reduce(s, StreamEvent.ToolComplete(LIVE, name = "read_file", output = "hi", toolId = "t2"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = null))
        // The turn's answer.
        s = reduce(s, StreamEvent.MessageStart(LIVE, turnId = "turn-1"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "done", turnId = "turn-1"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "done"))

        assertEquals(1, s.messages.size)
        val reply = s.messages.single()
        assertEquals(Role.Assistant, reply.role)
        assertEquals("done", reply.text)
        assertEquals("first thought and second", reply.reasoning)
        assertEquals(listOf("t1", "t2"), reply.tools.map { it.id })
        assertFalse(s.busy)
        assertFalse(s.streaming)
    }

    @Test
    fun `a step after a worded segment keeps the turn's words and adds the next segment's`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE, turnId = "turn-2"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "First part.", turnId = "turn-2"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "First part."))
        s = reduce(s, StreamEvent.MessageStart(LIVE, turnId = "turn-2"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "Second part.", turnId = "turn-2"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "Second part."))

        assertEquals(1, s.messages.size)
        assertEquals("First part.\n\nSecond part.", s.messages.single().text)
    }

    @Test
    fun `a new user send begins a new reply rather than joining the one above`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE, turnId = "turn-3"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "one", turnId = "turn-3"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "one"))
        s = ChatReducer.userSent(s, "next")
        // The next turn even reuses the gateway's id: the user's row splits it.
        s = reduce(s, StreamEvent.MessageStart(LIVE, turnId = "turn-3"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "two", turnId = "turn-3"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "two"))

        assertEquals(3, s.messages.size)
        assertEquals(Role.User, s.messages[1].role)
        assertEquals("one", s.messages[0].text)
        assertEquals("two", s.messages[2].text)
    }

    @Test
    fun `a later start that omits the turn id still continues the known turn`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE, turnId = "turn-5"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = null))
        s = reduce(s, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "answer"))

        assertEquals(1, s.messages.size)
        assertEquals("answer", s.messages.single().text)
    }

    @Test
    fun `a delta that names the turn continues it without another start`() {
        var s = reduce(empty, StreamEvent.MessageStart(LIVE, turnId = "turn-4"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "aa", turnId = "turn-4"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "aa"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "bb", turnId = "turn-4"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "bb"))

        assertEquals(1, s.messages.size)
        assertEquals("aa\n\nbb", s.messages.single().text)
    }

    @Test
    fun `system note appends a slash output row`() {
        val s = ChatReducer.systemNote(empty, "runtime_coordination_required", "slash-1")
        assertEquals(Role.System, s.messages.single().role)
        assertEquals("runtime_coordination_required", s.messages.single().text)
    }

    @Test
    fun `mid-stream notice keeps streaming assistant row last and intact`() {
        val notice = HermesNotice("credits", null, "Low credits", NoticeLevel.Warn, "Details")
        var s = reduce(empty, StreamEvent.MessageStart(LIVE))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "Hel"))
        s = reduce(s, StreamEvent.ToolStart(LIVE, "tc1", "search", "q"))
        s = reduce(s, StreamEvent.Notice(LIVE, notice))

        assertTrue(s.streaming)
        assertEquals(Role.System, s.messages[0].role)
        assertEquals(Role.Assistant, s.messages.last().role)

        s = reduce(s, StreamEvent.ToolComplete(LIVE, "tc1", "search", "ok"))
        s = reduce(s, StreamEvent.MessageDelta(LIVE, "lo"))
        s = reduce(s, StreamEvent.MessageComplete(LIVE, messageId = null, content = "Hello"))

        assertEquals(2, s.messages.size)
        assertEquals("Low credits", s.messages[0].text)
        assertEquals("Hello", s.messages[1].text)
        assertTrue(s.messages[1].tools.single().done)
    }

    @Test
    fun `notice with blank ChatIds is ignored and everyChat clear crosses sessions`() {
        val notice = HermesNotice("credits", null, "Low credits", NoticeLevel.Warn, null)
        val ignored = ChatReducer.reduce(empty, ChatIds(null, ""), StreamEvent.Notice("", notice))
        assertTrue(ignored.messages.isEmpty())

        var s = reduce(empty, StreamEvent.Notice(LIVE, notice))
        assertEquals(1, s.messages.size)

        // Single-chat clear for another session leaves this chat alone.
        val kept = reduce(s, StreamEvent.NoticeClear("other-chat", "credits", everyChat = false))
        assertEquals(1, kept.messages.size)

        // Account-wide clear removes the keyed notice even when naming another session.
        val cleared = reduce(s, StreamEvent.NoticeClear("other-chat", "credits", everyChat = true))
        assertTrue(cleared.messages.isEmpty())
    }
}
