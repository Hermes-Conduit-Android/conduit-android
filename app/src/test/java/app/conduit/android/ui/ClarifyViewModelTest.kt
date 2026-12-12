package app.conduit.android.ui

import app.conduit.android.data.ChatIds
import app.conduit.android.data.Resumed
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.ClarifyActivity
import app.conduit.android.proto.ClarifyChoice
import app.conduit.android.proto.ClarifyOutcome
import app.conduit.android.proto.ClarifyQuestion
import app.conduit.android.proto.ClarifyStatus
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Plan 2 Task 2.4: answering a clarification from the chat. */
@OptIn(ExperimentalCoroutinesApi::class)
class ClarifyViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val live = "e7d5f071"
    private val stored = "20261201_102828_12a6b6"
    private val ids = ChatIds(live = live, stored = stored)

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun question(
        id: String = "q0",
        text: String = "Which environment?",
        choices: List<ClarifyChoice> = listOf(ClarifyChoice("staging", "staging"), ClarifyChoice("production", "production")),
        multiSelect: Boolean = false,
    ) = ClarifyQuestion(id = id, text = text, choices = choices, multiSelect = multiSelect)

    private fun activity(vararg questions: ClarifyQuestion, requestId: String = "srq-1") =
        ClarifyActivity(requestId = requestId, questions = questions.toList())

    /** A chat with the card already delivered (the flow replays nothing, so let the collector start first). */
    private fun TestScope.chatWith(conn: FakeConnection, vararg questions: ClarifyQuestion): ChatViewModel {
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()
        conn.tryEmitEvent(StreamEvent.ClarifyRequest(live, activity(*questions)))
        advanceUntilIdle()
        return vm
    }

    /** A chat whose only card is the legacy scalar one (`answers` ride the request-level shape). */
    private fun TestScope.legacyChat(conn: FakeConnection): ChatViewModel {
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()
        conn.tryEmitEvent(
            StreamEvent.ClarifyRequest(
                live,
                ClarifyActivity(
                    requestId = "clarify-1234",
                    questions = listOf(question().copy(syntheticId = true)),
                ),
            ),
        )
        advanceUntilIdle()
        return vm
    }

    // --- one tap ---

    @Test
    fun `a resumed pending question is a row after the turn that asked it`() = runTest {
        val conn = FakeConnection()
        conn.resumeResult = Resumed(
            ids = ids,
            messages = listOf(
                ChatMessage(id = "u", role = Role.User, text = "Deploy it"),
                ChatMessage(id = "a", role = Role.Assistant, text = "Let me ask first."),
            ),
            running = true,
            pendingClarify = activity(question()),
        )
        val vm = ChatViewModel.forStored(conn, stored)
        advanceUntilIdle()

        assertEquals(listOf(Role.User, Role.Assistant, Role.Clarify), vm.state.value.messages.map { it.role })
        assertEquals("srq-1", vm.state.value.clarifies.single().requestId)
        assertEquals("Let me ask first.", vm.state.value.messages[1].text)
    }

    @Test
    fun `a single choice answers with one tap and locks the card`() = runTest {
        val conn = FakeConnection()
        conn.clarifyOutcome = ClarifyOutcome.Accepted(remaining = emptyList())
        val vm = chatWith(conn, question())
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "staging")
        advanceUntilIdle()

        assertEquals(
            listOf(FakeConnection.ClarifyCall("srq-1", "q0", "staging")),
            conn.clarifyCalls,
        )
        val card = vm.state.value.clarifies.single()
        assertEquals(ClarifyStatus.Answered, card.presentationStatus)
        assertEquals("staging", card.questions.single().answer)
    }

    @Test
    fun `a second tap sends nothing more`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(conn, question())
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "staging")
        vm.answerClarify("srq-1", "q0", "production")
        advanceUntilIdle()

        assertEquals(1, conn.clarifyCalls.size)
        assertEquals("staging", conn.clarifyCalls.single().answer)
    }

    @Test
    fun `a blank typed answer is not sent`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(conn, question(choices = emptyList()))
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "   ")
        advanceUntilIdle()

        assertTrue(conn.clarifyCalls.isEmpty())
    }

    @Test
    fun `a multi select typed answer goes as a json array`() = runTest {
        val conn = FakeConnection()
        conn.clarifyOutcome = ClarifyOutcome.Accepted(remaining = emptyList())
        val vm = chatWith(conn, question(multiSelect = true))
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "staging")
        advanceUntilIdle()

        assertEquals("""["staging"]""", conn.clarifyCalls.single().answer)
    }

    @Test
    fun `a picked multi select answer sends its array form unchanged`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(conn, question(multiSelect = true))
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", ClarifyQuestion.multiSelectAnswer(listOf("staging", "production")))
        advanceUntilIdle()

        assertEquals("""["staging","production"]""", conn.clarifyCalls.single().answer)
    }

    // --- failure and retry ---

    @Test
    fun `a disconnected answer shows an error and can be retried`() = runTest {
        val conn = FakeConnection()
        conn.clarifyErrors += RpcSocketClosedException("socket is not open")
        val vm = chatWith(conn, question())
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "staging")
        advanceUntilIdle()
        val failed = vm.state.value.clarifies.single().questions.single()
        assertEquals(ClarifyStatus.Error, failed.status)
        assertEquals("Gateway connection is unavailable.", failed.error)
        assertTrue(failed.isAnswerable)

        vm.answerClarify("srq-1", "q0", "production")
        advanceUntilIdle()
        assertEquals(2, conn.clarifyCalls.size)
        val answered = vm.state.value.clarifies.single().questions.single()
        assertEquals(ClarifyStatus.Answered, answered.status)
        assertEquals("production", answered.answer)
    }

    @Test
    fun `a refused answer says Hermes did not accept it`() = runTest {
        val conn = FakeConnection()
        conn.clarifyError = IllegalStateException("unknown question_id")
        val vm = chatWith(conn, question())
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "staging")
        advanceUntilIdle()

        assertEquals(
            "Hermes did not accept that answer.",
            vm.state.value.clarifies.single().questions.single().error,
        )
    }

    // --- expiry ---

    @Test
    fun `an expired outcome shows the question expired`() = runTest {
        val conn = FakeConnection()
        conn.clarifyOutcome = ClarifyOutcome.Expired
        val vm = chatWith(conn, question())
        advanceUntilIdle()

        vm.answerClarify("srq-1", "q0", "staging")
        advanceUntilIdle()

        val card = vm.state.value.clarifies.single()
        assertEquals(ClarifyStatus.Expired, card.presentationStatus)
        assertNull(card.questions.single().answer)
        assertEquals(
            "This question is no longer active — Hermes timed it out and continued.",
            card.error,
        )
    }

    // --- session authority clarify (#173) ---

    private fun TestScope.canonicalChat(conn: FakeConnection): ChatViewModel {
        val vm = ChatViewModel(conn, ids)
        advanceUntilIdle()
        conn.tryEmitEvent(
            StreamEvent.ClarifyRequest(
                live,
                ClarifyActivity(
                    requestId = "clar-1",
                    questions = listOf(question().copy(syntheticId = true)),
                    executionGeneration = 7,
                ),
            ),
        )
        advanceUntilIdle()
        return vm
    }

    @Test
    fun `a canonical answer names the chat and the generation that asked`() = runTest {
        val conn = FakeConnection()
        conn.clarifyOutcome = ClarifyOutcome.Accepted(remaining = emptyList())
        val vm = canonicalChat(conn)

        vm.answerClarify("clar-1", "q0", "staging")
        advanceUntilIdle()

        assertEquals(listOf(FakeConnection.ClarifyCall("clar-1", null, "staging")), conn.clarifyCalls)
        assertEquals(listOf<Pair<String?, Long?>>(live to 7L), conn.clarifyAuthority)
        assertEquals(ClarifyStatus.Answered, vm.state.value.clarifies.single().presentationStatus)
    }

    @Test
    fun `a canonical answer taken elsewhere reads answered elsewhere without an error`() = runTest {
        val conn = FakeConnection()
        conn.clarifyOutcome = ClarifyOutcome.AnsweredElsewhere
        val vm = canonicalChat(conn)

        vm.answerClarify("clar-1", "q0", "staging")
        advanceUntilIdle()

        val card = vm.state.value.clarifies.single()
        assertEquals(ClarifyStatus.Expired, card.presentationStatus)
        assertEquals("This question was answered elsewhere.", card.error)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `a canonical answer whose turn ended reads no longer active`() = runTest {
        val conn = FakeConnection()
        conn.clarifyOutcome = ClarifyOutcome.Ended
        val vm = canonicalChat(conn)

        vm.answerClarify("clar-1", "q0", "staging")
        advanceUntilIdle()

        assertEquals("This question is no longer active.", vm.state.value.clarifies.single().error)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `a request cancel event expires the card`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(conn, question())
        advanceUntilIdle()

        conn.tryEmitEvent(StreamEvent.ClarifyExpired(live, "srq-1", "timeout"))
        advanceUntilIdle()

        assertEquals(ClarifyStatus.Expired, vm.state.value.clarifies.single().presentationStatus)
    }

    // --- forms ---

    @Test
    fun `a form sends every filled field once with blanks where left alone`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(
            conn,
            question(id = "q0", text = "Name?", choices = emptyList()),
            question(id = "q1"),
            question(id = "q2"),
        )
        advanceUntilIdle()

        vm.submitClarifyForm("srq-1", mapOf("q0" to "v2", "q1" to ""))
        advanceUntilIdle()

        assertEquals(
            listOf(
                FakeConnection.ClarifyCall("srq-1", "q0", "v2"),
                FakeConnection.ClarifyCall("srq-1", "q1", ""),
                FakeConnection.ClarifyCall("srq-1", "q2", ""),
            ),
            conn.clarifyCalls,
        )
        val card = vm.state.value.clarifies.single()
        assertEquals(ClarifyStatus.Answered, card.presentationStatus)
        assertTrue(card.questions.first { it.id == "q1" }.isSkipped)
    }

    @Test
    fun `a form cannot send twice while it is sending`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(
            conn,
            question(id = "q0", text = "Name?", choices = emptyList()),
            question(id = "q1"),
        )
        advanceUntilIdle()

        vm.submitClarifyForm("srq-1", mapOf("q0" to "v2"))
        vm.submitClarifyForm("srq-1", mapOf("q0" to "v2"))
        advanceUntilIdle()

        assertEquals(2, conn.clarifyCalls.size)   // one per field, not per tap
    }

    // --- skip ---

    @Test
    fun `skip sends a blank answer`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(conn, question(id = "q0"), question(id = "q1"))
        advanceUntilIdle()

        vm.skipClarify("srq-1", "q0")
        advanceUntilIdle()

        assertEquals(listOf(FakeConnection.ClarifyCall("srq-1", "q0", "")), conn.clarifyCalls)
        assertTrue(vm.state.value.clarifies.single().questions.first { it.id == "q0" }.isSkipped)
    }

    @Test
    fun `a legacy single question offers no skip`() = runTest {
        val conn = FakeConnection()
        val vm = legacyChat(conn)

        vm.skipClarify("clarify-1234", "q0")
        advanceUntilIdle()

        assertTrue(conn.clarifyCalls.isEmpty())
    }

    @Test
    fun `skip all sends every blank allowed question`() = runTest {
        val conn = FakeConnection()
        val vm = chatWith(
            conn,
            question(id = "q0"),
            question(id = "q1"),
            question(id = "q2"),
        )
        advanceUntilIdle()

        vm.skipRemainingClarify("srq-1")
        advanceUntilIdle()

        assertEquals(
            listOf(
                FakeConnection.ClarifyCall("srq-1", "q0", ""),
                FakeConnection.ClarifyCall("srq-1", "q1", ""),
                FakeConnection.ClarifyCall("srq-1", "q2", ""),
            ),
            conn.clarifyCalls,
        )
    }

    @Test
    fun `a legacy single question offers no skip all`() = runTest {
        val conn = FakeConnection()
        val vm = legacyChat(conn)

        vm.skipRemainingClarify("clarify-1234")
        advanceUntilIdle()

        assertTrue(conn.clarifyCalls.isEmpty())
    }
}
