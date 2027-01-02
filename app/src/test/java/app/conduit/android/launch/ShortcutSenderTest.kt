package app.conduit.android.launch

import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShortcutSenderTest {
    @Rule @JvmField val tmp = TemporaryFolder()

    private class FakeHermes {
        var now = 1_000_000L
        var connects = true
        val created = mutableListOf<Pair<String, String>>()
        val resumed = mutableListOf<ShortcutChatTarget>()
        var resumeFails = false
        val submitted = mutableListOf<Pair<String, String>>()
        var submitOutcome = PromptSubmissionOutcome.Accepted
        val goneRuntimes = mutableSetOf<String>()
        val reopened = mutableListOf<ShortcutChatTarget>()
        var reopenError: Throwable? = null
        var retriesLanded = 0
        val polls = mutableListOf<List<LiveSessionStatus>>()
        var liveSessionsError: Throwable? = null
        val replies = mutableListOf<ShortcutReply?>()
        var replyReads = 0
        var cancelsSleep = false
        val picks = mutableListOf<ShortcutPickedChat>()
        var pickedTarget: ShortcutChatTarget? = null
        val createErrors = mutableListOf<Throwable>()
        val resumeErrors = mutableListOf<Throwable>()
        val submitErrors = mutableListOf<Throwable>()
        var reconnects = 0
        var reconnectsLand = true
        var reconnectTakes = 0L

        fun backend() = ShortcutSendBackend(
            connect = { connects },
            reconnect = { reconnects += 1; now += reconnectTakes; reconnectsLand },
            activeProfile = { "default" },
            pickedChat = { picked -> picks += picked; pickedTarget ?: throw ShortcutSendError.chatUnavailable },
            createChat = { profile, title ->
                if (createErrors.isNotEmpty()) throw createErrors.removeAt(0)
                created += profile to title
                ShortcutChatTarget("run-${created.size}", "stored-${created.size}", title, profile)
            },
            resumeChat = { chat ->
                if (resumeErrors.isNotEmpty()) throw resumeErrors.removeAt(0)
                resumed += chat
                if (resumeFails) throw IllegalStateException("invalid response")
                "resumed-${resumed.size}"
            },
            reopenChat = { chat ->
                reopenError?.let { throw it }
                reopened += chat
                "reopened-${reopened.size}"
            },
            submit = { _, runtimeId, text ->
                if (submitErrors.isNotEmpty()) throw submitErrors.removeAt(0)
                if (runtimeId in goneRuntimes) throw RpcError(4001, "session not found", null)
                submitted += runtimeId to text
                submitOutcome
            },
            liveSessions = {
                liveSessionsError?.let { throw it }
                when {
                    polls.isEmpty() -> emptyList()
                    polls.size > 1 -> polls.removeAt(0)
                    else -> polls[0]
                }
            },
            latestReply = {
                replyReads += 1
                when {
                    replies.isEmpty() -> null
                    replies.size > 1 -> replies.removeAt(0)
                    else -> replies[0]
                }
            },
            retryLanded = { retriesLanded += 1 },
            sleep = { seconds ->
                if (cancelsSleep) throw CancellationException("run ended")
                now += (seconds * 1000).toLong()
            },
            now = { now },
        )
    }

    private fun store() = ShortcutChatStore(File(tmp.root, "shortcut-chats.json"))
    private fun sender(hermes: FakeHermes, chats: ShortcutChatStore = store()) = ShortcutSender(hermes.backend(), chats)
    private fun req(text: String, chat: String? = null, profile: String? = null, wait: Boolean = false) =
        ShortcutSendRequest(text = text, chatName = chat, profile = profile, waitsForAnswer = wait)
    private fun row(id: String, status: String) = LiveSessionStatus(id, "", status)
    private fun pickedChat(session: String = "chat-7") = ShortcutPickedChat(
        dashboardId = "00000000-0000-0000-0000-000000000007",
        reference = WidgetConversationReference(WidgetConversationKind.Dashboard, "work", null, session, false),
        title = "Trip planning",
    )

    private suspend fun expectError(kind: ShortcutSendErrorKind, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $kind")
        } catch (e: ShortcutSendError) {
            assertEquals(kind, e.kind)
        }
    }

    private suspend fun expectDrop(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected connection drop")
        } catch (e: Throwable) {
            assertTrue(ShortcutSender.isDrop(e))
        }
    }

    @Test fun `empty and blank text fail as empty`() = runBlocking {
        val hermes = FakeHermes()
        expectError(ShortcutSendErrorKind.Empty) { sender(hermes).send(req(" \n "), hermes.now + 25_000) }
        assertTrue(hermes.submitted.isEmpty())
        assertTrue(hermes.created.isEmpty())
    }

    @Test fun `text is trimmed and capped at 100000 characters`() = runBlocking {
        val hermes = FakeHermes()
        val outcome = sender(hermes).send(req("  " + "a".repeat(100_005) + "  "), hermes.now + 25_000)
        assertEquals(ShortcutSendOutcome.Sent, outcome)
        assertEquals(ShortcutSender.MAXIMUM_TEXT_LENGTH, hermes.submitted.single().second.length)
        assertEquals("a".repeat(100_000), hermes.submitted.single().second)
    }

    @Test fun `an emoji counts as one character and is never cut in half`() = runBlocking {
        val hermes = FakeHermes()
        val text = "a" + "😀".repeat(100_000)
        sender(hermes).send(req(text), hermes.now + 25_000)
        assertEquals("a" + "😀".repeat(99_999), hermes.submitted.single().second)
        assertEquals(hermes.submitted.single().second, SendToHermesAction.messagePreview(text))
    }

    @Test fun `new chat titles use newChatTitle or the first line of the text`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        assertEquals(ShortcutSendOutcome.Sent, sender(hermes, chats).send(req("  Weather: rain at 4\nmore  "), deadline))
        assertEquals(ShortcutSendOutcome.Sent, sender(hermes, chats).send(req("Second"), deadline))
        assertEquals(
            ShortcutSendOutcome.Sent,
            sender(hermes, chats).send(ShortcutSendRequest(text = "Third", waitsForAnswer = false, newChatTitle = "Card title"), deadline),
        )
        assertEquals(listOf("Shortcut: Weather: rain at 4", "Shortcut: Second", "Card title"), hermes.created.map { it.second })
        assertEquals(listOf("default", "default", "default"), hermes.created.map { it.first })
        assertEquals(listOf("run-1", "run-2", "run-3"), hermes.submitted.map { it.first })
        assertTrue(hermes.resumed.isEmpty())
    }

    @Test fun `long first line is shortened in the title`() {
        assertEquals("Shortcut: " + "a".repeat(59) + "…", ShortcutSender.title("a".repeat(100)))
        assertEquals("Shortcut: Second", ShortcutSender.title("\nSecond\nmore"))
    }

    @Test fun `newChatTitle and chatName are capped at 80 characters`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(ShortcutSendRequest(text = "one", waitsForAnswer = false, newChatTitle = "t".repeat(100)), deadline)
        sender(hermes, chats).send(req("two", chat = "c".repeat(100)), deadline)
        assertEquals(80, hermes.created[0].second.length)
        assertEquals(80, hermes.created[1].second.length)
    }

    @Test fun `a picked chat is resolved and resumed and wins over a chat name`() = runBlocking {
        val hermes = FakeHermes().apply { pickedTarget = ShortcutChatTarget("chat-7", "chat-7", "Trip planning", "work") }
        val chats = store()
        val outcome = sender(hermes, chats).send(req("Book the train", chat = "Log").copy(chat = pickedChat()), hermes.now + 25_000)
        assertEquals(ShortcutSendOutcome.Sent, outcome)
        assertEquals(listOf(pickedChat()), hermes.picks)
        assertEquals(listOf("chat-7"), hermes.resumed.map { it.storedSessionId })
        assertEquals(listOf("work"), hermes.resumed.map { it.profile })
        assertEquals(listOf("resumed-1"), hermes.submitted.map { it.first })
        assertTrue(hermes.created.isEmpty())
        assertNull(chats.chat(named = "Log", profile = "default"))
    }

    @Test fun `a missing picked chat never creates a new chat`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val request = req("Book the train").copy(chat = pickedChat())
        expectError(ShortcutSendErrorKind.ChatUnavailable) { sender(hermes, chats).send(request, hermes.now + 25_000) }
        hermes.pickedTarget = ShortcutChatTarget("chat-7", "chat-7", "Trip planning", "work")
        hermes.resumeFails = true
        expectError(ShortcutSendErrorKind.ChatUnavailable) { sender(hermes, chats).send(request, hermes.now + 25_000) }
        assertTrue(hermes.submitted.isEmpty())
        assertTrue(hermes.created.isEmpty())
    }

    @Test fun `a picked chat connection drop or timeout says not connected`() = runBlocking {
        val hermes = FakeHermes().apply {
            pickedTarget = ShortcutChatTarget("chat-7", "chat-7", "Trip planning", "work")
            resumeErrors += RpcSocketClosedException("socket closed")
            reconnectsLand = false
        }
        expectError(ShortcutSendErrorKind.NotConnected) { sender(hermes).send(req("Book").copy(chat = pickedChat()), hermes.now + 25_000) }

        val timeout = FakeHermes().apply {
            pickedTarget = ShortcutChatTarget("chat-7", "chat-7", "Trip planning", "work")
            resumeErrors += ShortcutTimeoutException()
        }
        expectError(ShortcutSendErrorKind.NotConnected) { sender(timeout).send(req("Book").copy(chat = pickedChat()), timeout.now + 25_000) }
        assertTrue(hermes.created.isEmpty())
        assertTrue(timeout.created.isEmpty())
    }

    @Test fun `a named chat is reused per profile ignoring case and spacing`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("one", chat = "Morning notes"), deadline)
        sender(hermes, chats).send(req("two", chat = " morning NOTES "), deadline)
        sender(hermes, chats).send(req("three", chat = "Morning notes", profile = "work"), deadline)
        assertEquals(listOf("Morning notes", "Morning notes"), hermes.created.map { it.second })
        assertEquals(listOf("default", "work"), hermes.created.map { it.first })
        assertEquals(listOf("stored-1"), hermes.resumed.map { it.storedSessionId })
        assertEquals(listOf("run-1", "resumed-1", "run-2"), hermes.submitted.map { it.first })
    }

    @Test fun `a named chat that cannot be resumed is replaced by a new one`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("one", chat = "Log"), deadline)
        hermes.resumeFails = true
        sender(hermes, chats).send(req("two", chat = "Log"), deadline)
        hermes.resumeFails = false
        sender(hermes, chats).send(req("three", chat = "Log"), deadline)
        assertEquals(2, hermes.created.size)
        assertEquals(listOf("stored-1", "stored-2"), hermes.resumed.map { it.storedSessionId })
        assertEquals(listOf("run-1", "run-2", "resumed-2"), hermes.submitted.map { it.first })
    }

    @Test fun `a drop while resuming a named chat does not create a duplicate`() = runBlocking {
        val hermes = FakeHermes().apply { resumeErrors += RpcSocketClosedException("socket is not open") }
        val chats = store().apply { save(ShortcutChatTarget("old", "stored-log", "Log", "default"), "Log", "default") }
        sender(hermes, chats).send(req("Ran 5 km", chat = "Log"), hermes.now + 25_000)
        assertEquals(1, hermes.reconnects)
        assertTrue(hermes.created.isEmpty())
        assertEquals(listOf("stored-log"), hermes.resumed.map { it.storedSessionId })
        assertEquals(listOf("resumed-1"), hermes.submitted.map { it.first })
    }

    @Test fun `the chat store keeps only the most recent chats and persists JSON`() {
        val file = File(tmp.root, "shortcut-chats.json")
        val store = ShortcutChatStore(file)
        for (i in 0..ShortcutChatStore.MAXIMUM_CHATS) {
            store.save(ShortcutChatTarget("r$i", null, "c$i", "default"), "c$i", "default", at = i.toLong())
        }
        assertNull(store.chat("c0", "default"))
        assertEquals("r1", store.chat("c1", "default")?.runtimeSessionId)
        assertEquals("r40", store.chat(" c40 ", " DEFAULT ")?.runtimeSessionId)
        assertTrue(file.isFile)
        val reloaded = ShortcutChatStore(file)
        assertEquals("r40", reloaded.chat("c40", "default")?.runtimeSessionId)
        reloaded.forget("c1", "default")
        assertNull(reloaded.chat("c1", "default"))
        assertTrue(file.parentFile!!.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun `a named chat is still found after a hundred others`() {
        val store = store()
        for (i in 0..100) store.save(ShortcutChatTarget("r$i", null, "c$i", "default"), "c$i", "default", at = i.toLong())
        assertEquals("r0", store.chat("c0", "default")?.runtimeSessionId)
    }

    @Test fun `the chat store recovers from corrupted JSON`() {
        val file = File(tmp.root, "corrupt-chats.json").apply { writeText("{not valid json") }
        val store = ShortcutChatStore(file)
        assertNull(store.chat("Log", "default"))
        store.save(ShortcutChatTarget("r1", "s1", "Log", "default"), "Log", "default", at = 1L)
        assertEquals("r1", ShortcutChatStore(file).chat("Log", "default")?.runtimeSessionId)
    }

    @Test fun `empty runtime from reopenChat fails as reopenFailed`() = runBlocking {
        val chats = store().apply { save(ShortcutChatTarget("old", "stored-1", "Drop box", "default"), "Drop box", "default") }
        var submits = 0
        val backend = ShortcutSendBackend(
            connect = { true },
            activeProfile = { "default" },
            createChat = { _, _ -> error("unexpected create") },
            resumeChat = { "stale-run" },
            reopenChat = { "" },
            submit = { _, runtimeId, _ ->
                if (runtimeId == "stale-run") throw RpcError(4001, "session not found", null)
                submits++
                PromptSubmissionOutcome.Accepted
            },
            liveSessions = { emptyList() },
            latestReply = { null },
            sleep = {},
            now = { 1_000_000L },
        )
        expectError(ShortcutSendErrorKind.ReopenFailed) { ShortcutSender(backend, chats).send(req("hi", chat = "Drop box"), 1_025_000L) }
        assertEquals(0, submits)
    }

    @Test fun `a drop under create waits for reconnect and sends`() = runBlocking {
        val hermes = FakeHermes().apply { createErrors += RpcSocketClosedException("socket closed") }
        val outcome = sender(hermes).send(req("Buy milk", chat = "Groceries"), hermes.now + 25_000)
        assertEquals(ShortcutSendOutcome.Sent, outcome)
        assertEquals(1, hermes.reconnects)
        assertEquals(listOf("Groceries"), hermes.created.map { it.second })
        assertEquals(listOf("Buy milk"), hermes.submitted.map { it.second })
    }

    @Test fun `only an unsent prompt is retried after a drop`() = runBlocking {
        val unsent = FakeHermes().apply { submitErrors += RpcSocketClosedException("socket is not open") }
        assertEquals(ShortcutSendOutcome.Sent, sender(unsent).send(req("Buy milk"), unsent.now + 25_000))
        assertEquals(1, unsent.reconnects)
        assertEquals(listOf("Buy milk"), unsent.submitted.map { it.second })

        val maybeSent = FakeHermes().apply { submitErrors += RpcSocketClosedException("socket closed") }
        expectDrop { sender(maybeSent).send(req("Buy milk"), maybeSent.now + 25_000) }
        assertEquals(0, maybeSent.reconnects)
        assertTrue(maybeSent.submitted.isEmpty())
    }

    @Test fun `a run gives up when reconnect fails or keeps dropping`() = runBlocking {
        val unreachable = FakeHermes().apply {
            createErrors += RpcSocketClosedException("socket closed")
            reconnectsLand = false
        }
        expectError(ShortcutSendErrorKind.NotConnected) { sender(unreachable).send(req("Buy milk"), unreachable.now + 25_000) }

        val flapping = FakeHermes().apply {
            repeat(ShortcutSender.MAXIMUM_RECONNECTS + 1) { createErrors += RpcSocketClosedException("socket closed") }
        }
        expectDrop { sender(flapping).send(req("Buy milk"), flapping.now + 25_000) }
        assertEquals(ShortcutSender.MAXIMUM_RECONNECTS, flapping.reconnects)
        assertTrue(flapping.submitted.isEmpty())
    }

    @Test fun `a reconnect that uses up the run sends nothing`() = runBlocking {
        val hermes = FakeHermes().apply {
            submitErrors += RpcSocketClosedException("socket is not open")
            reconnectTakes = 30_000L
        }
        expectError(ShortcutSendErrorKind.OutOfTime) { sender(hermes).send(req("Buy milk"), hermes.now + 25_000) }
        assertTrue(hermes.submitted.isEmpty())

        val late = FakeHermes().apply { createErrors += RpcSocketClosedException("socket closed") }
        expectError(ShortcutSendErrorKind.OutOfTime) { sender(late).send(req("Buy milk"), late.now) }
        assertEquals(0, late.reconnects)
    }

    @Test fun `the two reconnects are shared across the run's steps`() = runBlocking {
        val hermes = FakeHermes().apply {
            createErrors += RpcSocketClosedException("socket closed")
            createErrors += RpcSocketClosedException("socket closed")
            submitErrors += RpcSocketClosedException("socket is not open")
        }
        expectDrop { sender(hermes).send(req("Buy milk"), hermes.now + 25_000) }
        assertEquals(ShortcutSender.MAXIMUM_RECONNECTS, hermes.reconnects)
        assertTrue(hermes.submitted.isEmpty())
    }

    @Test fun `a gone runtime is reopened and the text sent once`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("one", chat = "Drop box"), deadline)
        hermes.goneRuntimes += "resumed-1"
        assertEquals(ShortcutSendOutcome.Sent, sender(hermes, chats).send(req("two", chat = "Drop box"), deadline))
        assertEquals(1, hermes.created.size)
        assertEquals(listOf("stored-1"), hermes.reopened.map { it.storedSessionId })
        assertEquals(listOf("one", "two"), hermes.submitted.map { it.second })
        assertEquals(listOf("run-1", "reopened-1"), hermes.submitted.map { it.first })
        assertEquals(1, hermes.retriesLanded)
        assertEquals("stored-1", chats.chat("Drop box", "default")?.storedSessionId)
        assertEquals("reopened-1", chats.chat("Drop box", "default")?.runtimeSessionId)
        sender(hermes, chats).send(req("three", chat = "Drop box"), deadline)
        assertEquals(listOf("one", "two", "three"), hermes.submitted.map { it.second })
        assertEquals(listOf("run-1", "reopened-1", "resumed-2"), hermes.submitted.map { it.first })
        assertEquals("resumed-2", chats.chat("Drop box", "default")?.runtimeSessionId)
    }

    @Test fun `a chat that cannot be reopened says nothing was sent`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("one", chat = "Drop box"), deadline)
        hermes.goneRuntimes += "resumed-1"
        hermes.reopenError = RpcError(4001, "session not found", null)
        expectError(ShortcutSendErrorKind.ReopenFailed) { sender(hermes, chats).send(req("two", chat = "Drop box"), deadline) }

        hermes.reopenError = null
        hermes.goneRuntimes.clear()
        hermes.goneRuntimes += setOf("resumed-2", "reopened-1")
        expectError(ShortcutSendErrorKind.ReopenFailed) { sender(hermes, chats).send(req("three", chat = "Drop box"), deadline) }
        assertEquals(listOf("one"), hermes.submitted.map { it.second })
        assertEquals(0, hermes.retriesLanded)
    }

    @Test fun `other submit failures are not retried`() = runBlocking {
        val hermes = FakeHermes().apply { submitErrors += IllegalStateException("invalid response") }
        try {
            sender(hermes).send(req("one", chat = "Drop box"), hermes.now + 25_000)
            fail("the send should fail")
        } catch (_: Throwable) {
        }
        assertTrue(hermes.reopened.isEmpty())
    }

    @Test fun `queued steered redirected and sent outcomes`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        hermes.submitOutcome = PromptSubmissionOutcome.Queued
        assertEquals(ShortcutSendOutcome.Queued, sender(hermes, chats).send(req("Later", wait = true), hermes.now + 25_000))
        hermes.submitOutcome = PromptSubmissionOutcome.Steered
        assertEquals(ShortcutSendOutcome.JoinedRunningReply, sender(hermes, chats).send(req("Also", wait = true), hermes.now + 25_000))
        hermes.submitOutcome = PromptSubmissionOutcome.Redirected
        assertEquals(ShortcutSendOutcome.JoinedRunningReply, sender(hermes, chats).send(req("Correction", wait = true), hermes.now + 25_000))
        hermes.submitOutcome = PromptSubmissionOutcome.Accepted
        assertEquals(ShortcutSendOutcome.Sent, sender(hermes, chats).send(req("No wait", wait = false), hermes.now + 25_000))
        assertEquals(0, hermes.replyReads)
    }

    @Test fun `waiting returns the reply once the turn ends`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "working"))
            polls += listOf(row("run-1", "working"))
            polls += listOf(row("run-1", "idle"))
            replies += ShortcutReply("It will rain at 4.")
        }
        val outcome = sender(hermes).send(req("Weather?", wait = true), hermes.now + 25_000)
        assertEquals(ShortcutSendOutcome.Answered("It will rain at 4."), outcome)
        assertEquals("It will rain at 4.", outcome.text)
    }

    @Test fun `an idle row right after the send is not taken as the end`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "idle"))
            polls += listOf(row("run-1", "idle"))
            polls += listOf(row("run-1", "working"))
            polls += listOf(row("run-1", "idle"))
            replies += listOf(null, null, ShortcutReply("Done."))
        }
        assertEquals(ShortcutSendOutcome.Answered("Done."), sender(hermes).send(req("Go", wait = true), hermes.now + 25_000))
        assertEquals(3, hermes.replyReads)
    }

    @Test fun `a reused chat's old reply is not taken as the answer`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("one", chat = "Log"), deadline)
        hermes.polls += listOf(row("resumed-1", "working"))
        hermes.polls += listOf(row("resumed-1", "idle"))
        hermes.replies += ShortcutReply("Old reply.", rowId = 7)
        assertEquals(ShortcutSendOutcome.StillWorking, sender(hermes, chats).send(req("two", chat = "Log", wait = true), deadline))
    }

    @Test fun `a new reply worded like the old one is still the answer`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("Lights off", chat = "Home"), deadline)
        hermes.polls += listOf(row("resumed-1", "working"))
        hermes.polls += listOf(row("resumed-1", "idle"))
        hermes.replies += listOf(ShortcutReply("Done.", rowId = 7), ShortcutReply("Done.", rowId = 9))
        assertEquals(ShortcutSendOutcome.Answered("Done."), sender(hermes, chats).send(req("Lights off", chat = "Home", wait = true), deadline))
    }

    @Test fun `reply mayBe deduplication rules`() {
        val saved = ShortcutReply("Done.", rowId = 7, prompt = "Lights on")
        assertFalse(ShortcutReply("Done.", openChatId = "live", prompt = "Lights off").mayBe(saved, sent = "Lights off"))
        assertFalse(ShortcutReply("Done.", rowId = 9, prompt = "Lights off").mayBe(ShortcutReply("Done.", openChatId = "a", prompt = "Lights on"), sent = "Lights off"))
        assertTrue(ShortcutReply("Done.", openChatId = "live", prompt = "Lights on").mayBe(saved, sent = "Lights off"))
        assertTrue(ShortcutReply("Done.", openChatId = "live", prompt = "Lights off").mayBe(ShortcutReply("Done.", rowId = 7, prompt = "Lights off"), sent = "Lights off"))
        assertTrue(ShortcutReply("Done.", openChatId = "live", prompt = "Lights off").mayBe(ShortcutReply("Done.", rowId = 7), sent = "Lights off"))
    }

    @Test fun `reply mayBe identity decides before wording`() {
        val saved = ShortcutReply("Done.", rowId = 7)
        assertTrue(ShortcutReply("Done.", rowId = 7).mayBe(saved))
        assertFalse(ShortcutReply("Done.", rowId = 9).mayBe(saved))
        assertFalse(ShortcutReply("Done.", openChatId = "live").mayBe(ShortcutReply("Done.", rowId = 7, openChatId = "7")))
        assertFalse(ShortcutReply("Done.", openChatId = "b").mayBe(ShortcutReply("Done.", openChatId = "a")))
        assertTrue(ShortcutReply("Done.", openChatId = "a").mayBe(ShortcutReply("Done.", openChatId = "a")))
        assertTrue(ShortcutReply("Done.", rowId = 7, openChatId = "7").mayBe(ShortcutReply("Done.", openChatId = "live")))
        assertFalse(ShortcutReply("On it.", rowId = 7).mayBe(ShortcutReply("Done.")))
        assertTrue(ShortcutReply("Done.").mayBe(ShortcutReply("Done.")))
    }

    @Test fun `a same worded reply in the open chat after a saved one is the answer`() = runBlocking {
        val hermes = FakeHermes()
        val chats = store()
        val deadline = hermes.now + 25_000
        sender(hermes, chats).send(req("Lights off", chat = "Home"), deadline)
        hermes.polls += listOf(row("resumed-1", "working"))
        hermes.polls += listOf(row("resumed-1", "idle"))
        hermes.replies += listOf(
            ShortcutReply("Done.", rowId = 7, prompt = "Lights on"),
            ShortcutReply("Done.", openChatId = "live", prompt = "Lights off"),
        )
        assertEquals(ShortcutSendOutcome.Answered("Done."), sender(hermes, chats).send(req("Lights off", chat = "Home", wait = true), deadline))
    }

    @Test fun `a question from Hermes says the chat needs an answer`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "working"))
            polls += listOf(row("run-1", "waiting"))
        }
        assertEquals(ShortcutSendOutcome.NeedsInput, sender(hermes).send(req("Book it", wait = true), hermes.now + 25_000))
    }

    @Test fun `a long turn runs out of time and checks the reply once at the end`() = runBlocking {
        val hermes = FakeHermes().apply { polls += listOf(row("run-1", "working")) }
        val start = hermes.now
        assertEquals(ShortcutSendOutcome.StillWorking, sender(hermes).send(req("Research", wait = true), start + 25_000))
        assertTrue(hermes.now - start <= 25_000)
        assertEquals(1, hermes.replyReads)
    }

    @Test fun `a turn that ends between polls still answers`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "idle"))
            replies += listOf(null, null, ShortcutReply("Quick answer."))
        }
        assertEquals(ShortcutSendOutcome.Answered("Quick answer."), sender(hermes).send(req("Hi", wait = true), hermes.now + 25_000))
    }

    @Test fun `a reply that lands as time runs out still answers`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "working"))
            replies += ShortcutReply("Made it.")
        }
        assertEquals(ShortcutSendOutcome.Answered("Made it."), sender(hermes).send(req("Long", wait = true), hermes.now + 25_000))
        assertEquals(1, hermes.replyReads)
    }

    @Test fun `disconnect while polling returns still working`() = runBlocking {
        val hermes = FakeHermes().apply { liveSessionsError = RpcSocketClosedException("socket is not open") }
        assertEquals(ShortcutSendOutcome.StillWorking, sender(hermes).send(req("Hi", wait = true), hermes.now + 25_000))
    }

    @Test fun `a missed running row needs two consecutive misses before the grace retry finds the reply`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "working"))
            polls.add(emptyList())
            replies += listOf(null, ShortcutReply("Done"))
        }
        val start = hermes.now
        assertEquals(ShortcutSendOutcome.Answered("Done"), sender(hermes).send(req("Go", wait = true), start + 25_000))
        assertEquals(2, hermes.replyReads)
        assertEquals(5_500L, hermes.now - start)
    }

    @Test fun `a reply that lands a moment after the turn ends is retried once`() = runBlocking {
        val hermes = FakeHermes().apply {
            polls += listOf(row("run-1", "working"))
            polls += listOf(row("run-1", "idle"))
            replies += listOf(null, ShortcutReply("Landed."))
        }
        val start = hermes.now
        assertEquals(ShortcutSendOutcome.Answered("Landed."), sender(hermes).send(req("Go", wait = true), start + 25_000))
        assertEquals(2, hermes.replyReads)
        assertEquals(4_000L, hermes.now - start)
    }

    @Test fun `a cancelled run ends as cancelled`() = runBlocking {
        val hermes = FakeHermes().apply { cancelsSleep = true }
        try {
            sender(hermes).send(req("Wait", wait = true), hermes.now + 25_000)
            fail("a cancelled run reported an outcome")
        } catch (e: Throwable) {
            assertTrue(e is CancellationException)
        }
    }

    @Test fun `spoken truncates long answers to 600 characters`() {
        assertEquals("Short.", ShortcutSender.spoken("Short."))
        val spoken = ShortcutSender.spoken("a".repeat(700))
        assertEquals(600, spoken.length)
        assertEquals("a".repeat(599) + "…", spoken)
        assertNotNull(spoken)
    }

    @Test fun `session authority queued admission receipt is accepted on an idle or new chat`() {
        val authorityReceipt = buildJsonObject {
            put("status", "queued")
            put("admission_id", "adm-1")
        }
        assertEquals(
            PromptSubmissionOutcome.Accepted,
            PromptSubmissionOutcome.fromGatewayResult(authorityReceipt, speaksSessionAuthority = true, isRunning = false),
        )
        assertEquals(
            PromptSubmissionOutcome.Queued,
            PromptSubmissionOutcome.fromGatewayResult(authorityReceipt, speaksSessionAuthority = true, isRunning = true),
        )
        assertEquals(
            PromptSubmissionOutcome.Accepted,
            PromptSubmissionOutcome.fromGatewayResult(authorityReceipt, speaksSessionAuthority = false, isRunning = false),
        )

        val forwardedLegacy = buildJsonObject {
            put("status", "queued")
            put("admission_id", "adm-2")
            put("forwarded", true)
        }
        assertEquals(
            PromptSubmissionOutcome.Queued,
            PromptSubmissionOutcome.fromGatewayResult(forwardedLegacy, speaksSessionAuthority = false, isRunning = false),
        )

        assertEquals(
            PromptSubmissionOutcome.Accepted,
            PromptSubmissionOutcome.fromGatewayResult(buildJsonObject { put("status", "streaming") }, false, false),
        )
        assertEquals(
            PromptSubmissionOutcome.Queued,
            PromptSubmissionOutcome.fromGatewayResult(buildJsonObject { put("status", "queued") }, false, false),
        )
        assertEquals(
            PromptSubmissionOutcome.Steered,
            PromptSubmissionOutcome.fromGatewayResult(buildJsonObject { put("status", "steered") }, false, false),
        )
        assertEquals(
            PromptSubmissionOutcome.Redirected,
            PromptSubmissionOutcome.fromGatewayResult(buildJsonObject { put("status", "redirected") }, false, false),
        )
    }
}
