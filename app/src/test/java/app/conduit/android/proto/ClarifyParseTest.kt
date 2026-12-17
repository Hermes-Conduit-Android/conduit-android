package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plan 2 Task 2.4 parsers. The clarify fixtures are written from the
 * gateway's own payload (Hermes `tui_gateway/server.py:_clarify_block` and
 * `tui_gateway/server_requests.py`), not recorded live: a clarify needs an
 * agent to ask a question, which the throwaway capture chat never triggered
 * (`docs/protocol/plan2.md` §7).
 */
class ClarifyParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun fixture(name: String): JsonObject =
        json.parseToJsonElement(
            javaClass.classLoader!!.getResource("fixtures/plan2/$name")!!.readText(),
        ).jsonObject

    // --- one question ---

    @Test
    fun `single question fixture keeps its qid choices and text`() {
        val activity = Parse.clarify(fixture("clarify_single.json"), "srq-0a1b2c")
        assertNotNull(activity)
        val question = activity!!.questions.single()
        assertEquals("srq-0a1b2c", activity.requestId)
        assertEquals("q0", question.id)
        assertEquals("Which environment should I deploy to?", question.text)
        assertEquals(listOf("staging", "production"), question.choices.map { it.label })
        assertEquals(listOf("staging", "production"), question.choices.map { it.value })
        assertFalse(question.multiSelect)
        assertFalse(question.syntheticId)
        assertTrue(question.isAnswerable)
        assertEquals(ClarifyStatus.Pending, activity.presentationStatus)
    }

    @Test
    fun `a request with neither questions nor a question text is dropped`() {
        assertNull(Parse.clarify(fixture("clarify_malformed.json"), "srq-bad"))
    }

    @Test
    fun `an empty request id parses to nothing`() {
        assertNull(Parse.clarify(fixture("clarify_single.json"), "  "))
    }

    @Test
    fun `duplicate qids keep the first question`() {
        val payload = json.parseToJsonElement(
            """
            {"questions":[
              {"qid":"q0","question":"First","choices":["a"]},
              {"qid":"q0","question":"Second","choices":["b"]}
            ]}
            """.trimIndent(),
        ).jsonObject
        val activity = Parse.clarify(payload, "srq-dup")!!
        assertEquals(1, activity.questions.size)
        assertEquals("First", activity.questions.single().text)
    }

    // --- forms ---

    @Test
    fun `form fixture keeps question order free text and multi select`() {
        val activity = Parse.clarify(fixture("clarify_form.json"), "srq-form")!!
        assertEquals(listOf("q0", "q1", "q2"), activity.questions.map { it.id })
        assertTrue(activity.questions[0].isFreeText)
        assertEquals(listOf("main", "release/2.0"), activity.questions[1].choices.map { it.value })
        assertTrue(activity.questions[2].multiSelect)
        assertTrue("several questions, one typed -> a form", activity.isForm)
        assertTrue(activity.mayLeaveBlank(activity.questions[1]))
    }

    @Test
    fun `a choice-only batch is not a form`() {
        val payload = json.parseToJsonElement(
            """
            {"questions":[
              {"qid":"q0","question":"Pick one","choices":["a","b"]},
              {"qid":"q1","question":"Pick another","choices":["c","d"]}
            ]}
            """.trimIndent(),
        ).jsonObject
        val activity = Parse.clarify(payload, "srq-batch")!!
        assertFalse(activity.isForm)
        assertEquals(2, activity.questions.size)
    }

    // --- legacy scalar ---

    @Test
    fun `legacy scalar payload becomes one synthetic question`() {
        val activity = Parse.clarify(fixture("clarify_legacy_single.json"), "clarify-1234")!!
        val question = activity.questions.single()
        assertEquals("q0", question.id)
        assertEquals("Allow the deploy?", question.text)
        assertEquals(listOf("yes", "no"), question.choices.map { it.value })
        assertEquals(listOf("Yes", "No"), question.choices.map { it.label })
        assertTrue("a made-up qid must never ride the wire", question.syntheticId)
        assertFalse("a legacy single card offers no Skip", activity.mayLeaveBlank(question))
    }

    // --- answers ---

    @Test
    fun `multi select answer is a json array string and resolves back in choice order`() {
        val wire = ClarifyQuestion.multiSelectAnswer(listOf("b", "a"))
        assertEquals("""["b","a"]""", wire)
        val question = ClarifyQuestion(
            id = "q0",
            text = "Which?",
            choices = listOf(ClarifyChoice("A", "a"), ClarifyChoice("B", "b")),
            multiSelect = true,
            status = ClarifyStatus.Answered,
            answer = wire,
        )
        assertEquals("A, B", question.resolvedAnswer)
        assertTrue(ClarifyQuestion.isMultiSelectAnswer(wire))
        assertFalse(ClarifyQuestion.isMultiSelectAnswer("a"))
    }

    @Test
    fun `form answer leaves an unfilled field blank`() {
        val freeText = ClarifyQuestion(id = "q0", text = "Name?")
        assertEquals("", freeText.formAnswer(emptySet(), "   "))
        assertEquals("v2", freeText.formAnswer(emptySet(), " v2 "))
        val choice = ClarifyQuestion(
            id = "q1",
            text = "Branch?",
            choices = listOf(ClarifyChoice("main", "main"), ClarifyChoice("dev", "dev")),
        )
        assertEquals("main", choice.formAnswer(setOf("main"), ""))
        assertEquals("typed", choice.formAnswer(emptySet(), "typed"))
    }

    @Test
    fun `skip is an answered question with an empty answer`() {
        val skipped = ClarifyQuestion(id = "q0", text = "Name?", status = ClarifyStatus.Answered, answer = "")
        assertTrue(skipped.isSkipped)
        assertNull(skipped.resolvedAnswer)
    }

    // --- expiry events ---

    @Test
    fun `request cancel for a clarify expires its card`() {
        val event = Parse.event(
            json.parseToJsonElement(
                """
                {"type":"request.cancel","session_id":"e7d5f071",
                 "payload":{"id":"srq-0a1b2c","method":"clarify","reason":"timeout"}}
                """.trimIndent(),
            ).jsonObject,
        )
        assertEquals(StreamEvent.ClarifyExpired("e7d5f071", "srq-0a1b2c", "timeout"), event)
    }

    @Test
    fun `request cancel for another method is ignored`() {
        val event = Parse.event(
            jsonParse(
                """
                {"type":"request.cancel","session_id":"e7d5f071",
                 "payload":{"id":"req-1","method":"terminal.read"}}
                """,
            ),
        )
        assertNull(event)
    }

    @Test
    fun `clarify expire event reads the request id`() {
        val event = Parse.event(
            jsonParse(
                """
                {"type":"clarify.expire","session_id":"e7d5f071","payload":{"request_id":"srq-1"}}
                """,
            ),
        )
        assertEquals(StreamEvent.ClarifyExpired("e7d5f071", "srq-1", null), event)
    }

    @Test
    fun `clarify sent as an event maps to a request`() {
        val event = Parse.event(
            jsonParse(
                """
                {"type":"clarify","session_id":"e7d5f071",
                 "payload":{"request_id":"srq-evt","question":"Ship it?","choices":["Yes","No"]}}
                """,
            ),
        )
        assertTrue(event is StreamEvent.ClarifyRequest)
        val activity = (event as StreamEvent.ClarifyRequest).activity
        assertEquals("srq-evt", activity.requestId)
        assertEquals("Ship it?", activity.questions.single().text)
    }

    @Test
    fun `a clarify event without any question is dropped`() {
        val event = Parse.event(
            jsonParse("""{"type":"clarify","session_id":"e7d5f071","payload":{"request_id":"srq-none"}}"""),
        )
        assertNull(event)
    }

    private fun jsonParse(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    // --- session authority prompts (#173) ---

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text.trimIndent()) as JsonObject

    @Test
    fun `a canonical clarify request is one question with its generation`() {
        val event = Parse.event(
            json(
                """
                {"type":"clarify.request","session_id":"20261212_101500_a1b2c3","payload":{
                  "kind":"clarify","prompt_id":"clar-1","execution_generation":7,
                  "question":"Which env?","choices":["staging","production"],"multi_select":false}}
                """,
            ),
        ) as StreamEvent.ClarifyRequest

        val activity = event.activity
        assertEquals("clar-1", activity.requestId)
        assertEquals(7L, activity.executionGeneration)
        assertEquals(1, activity.questions.size)
        assertTrue(activity.questions[0].syntheticId)
        assertEquals(listOf("staging", "production"), activity.questions[0].choices.map { it.value })
    }

    @Test
    fun `a canonical clarify without its own generation takes the event frame's`() {
        val event = Parse.event(
            json(
                """
                {"type":"clarify.request","session_id":"20261212_101500_a1b2c3","execution_generation":9,
                 "payload":{"kind":"clarify","prompt_id":"clar-1","question":"Which env?"}}
                """,
            ),
        ) as StreamEvent.ClarifyRequest

        assertEquals(9L, event.activity.executionGeneration)
    }

    @Test
    fun `clarify settled resolves the card by its prompt id`() {
        val event = Parse.event(
            json(
                """
                {"type":"clarify.settled","session_id":"20261212_101500_a1b2c3",
                 "payload":{"prompt_id":"clar-1","execution_generation":7}}
                """,
            ),
        )

        assertEquals(StreamEvent.ClarifyExpired("20261212_101500_a1b2c3", "clar-1", reason = "resolved"), event)
    }

    @Test
    fun `a canonical resume restores the clarify from prompts`() {
        val activity = Parse.pendingClarify(
            json(
                """
                {"session_id":"20261212_101500_a1b2c3","prompts":[
                  {"kind":"approval","prompt_id":"appr-1","execution_generation":7,"command":"ls"},
                  {"kind":"clarify","prompt_id":"clar-1","execution_generation":7,"question":"Which env?"}]}
                """,
            ),
        )!!

        assertEquals("clar-1", activity.requestId)
        assertEquals(7L, activity.executionGeneration)
        assertEquals("Which env?", activity.questions.single().text)
    }
}
