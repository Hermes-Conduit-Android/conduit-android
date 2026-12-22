package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The connect card's frames (`tui_gateway/contracts/connectors_operation.py`; iOS `ConnectionCardTests`). */
class ConnectionActivityTest {
    private fun event(type: String, payload: String): StreamEvent? =
        Parse.event(Json.parseToJsonElement("""{"type":"$type","session_id":"live-1","payload":$payload}""").jsonObject)

    private fun card(payload: String): ConnectionActivity =
        (event("connection.request", payload) as StreamEvent.Connection).activity

    private fun gmail(seq: Int, state: String, url: String? = null, settled: Boolean = false) = card(
        """{"op_id":"op1","seq":$seq,"settled":$settled,"targets":[{"name":"gmail","kind":"connector","action":"connect",
           "state":"$state"${url?.let { ""","connect_url":"$it"""" }.orEmpty()}}]}""",
    )

    private val page = "https://portal.example.com/connect/abc"

    @Test
    fun `a request reads as Hermes sends it`() {
        val card = card(
            """{"op_id":"op1","seq":1,"deadline_at":1900000000,"timeout_seconds":600,"tool_call_id":"call_1","targets":[
                 {"name":"google_calendar","kind":"connector","action":"connect","state":"initiated","connect_url":"$page"},
                 {"name":"github_mcp","kind":"mcp","action":"install","state":"pending","instructions":"Make a token",
                  "launch":{"kind":"stdio","target":"npx -y github-mcp","env":["GITHUB_TOKEN"]},
                  "required_env":[
                    {"name":"GITHUB_TOKEN","required":true,"secret":true,"default":"never-shown","prompt":"Personal access token"},
                    {"name":"GITHUB_HOST","required":false,"secret":false,"default":"github.com"}]},
                 {"name":"linear","kind":"plugin","action":"install","state":"pending","display":"Linear issues","tier":"community",
                  "scan":{"status":"warnings","summary":"Runs a shell"}}]}""",
        )
        val (calendar, github, linear) = card.targets
        assertTrue(card.needsUser)
        assertEquals("Google Calendar", calendar.title)
        assertTrue(calendar.opensPage)
        assertFalse(calendar.asksApproval)

        assertEquals("Github MCP", github.title)
        assertTrue(github.asksApproval)
        assertEquals(listOf("Runs: npx -y github-mcp", "Env: GITHUB_TOKEN"), github.launch)
        assertEquals(listOf("Personal access token", "GITHUB_HOST"), github.fields.map { it.label })
        assertEquals("a secret never starts from a value Hermes sent", listOf("", "github.com"), github.fields.map { it.defaultValue })
        assertFalse(github.hasRequired(mapOf("GITHUB_TOKEN" to " ")))
        assertTrue(github.hasRequired(mapOf("GITHUB_TOKEN" to "ghp_x")))

        assertEquals("Linear issues", linear.title)
        assertTrue(linear.asksApproval)
        assertEquals("warnings", linear.scanStatus)
    }

    @Test
    fun `only a web page opens and only a chat's own operation shows`() {
        assertFalse(gmail(1, "initiated", "file:///etc/passwd").targets.single().opensPage)
        assertNull(event("connection.update", """{"op_id":"op2","seq":1,"owner":{"type":"account"},"targets":[]}"""))
    }

    @Test
    fun `a row says what is left to do`() {
        assertTrue("a dead page gets a new one", gmail(1, "expired").targets.single().needsNewPage)
        assertTrue("Hermes is still making the page", gmail(1, "pending").targets.single().isWorking)
        assertTrue(gmail(1, "skipped").targets.single().isResolved)
    }

    @Test
    fun `a directory card keeps its suggestions when a later frame leaves them out`() {
        val shown = card("""{"op_id":"op1","seq":1,"targets":[],"display":{"suggested":["gmail"," ","slack"]}}""")
        assertEquals(listOf("gmail", "slack"), shown.suggested)
        val settled = card("""{"op_id":"op1","seq":2,"settled":true,"targets":[]}""").over(shown)!!
        assertEquals(listOf("gmail", "slack"), settled.suggested)
        assertTrue(settled.settled)
    }

    @Test
    fun `a newer frame moves the card and an older one does not`() {
        val shown = gmail(3, "initiated", page).copy(profile = "work")
        assertNull(gmail(2, "failed").over(shown))
        assertNull(gmail(3, "initiated", page).over(shown))

        val later = gmail(4, "initiated").over(shown)!!
        assertEquals("the page stays until Hermes makes a new one", page, later.targets.single().connectUrl)
        assertEquals("work", later.profile)

        val done = gmail(5, "connected", settled = true).over(later)!!
        assertNull("no frame reopens a settled card", gmail(6, "initiated").over(done))
    }

    @Test
    fun `an answer holds the buttons until a newer frame answers it`() {
        val sending = gmail(3, "initiated", page).copy(sentAtSeq = 3)
        assertFalse(gmail(3, "pending").over(sending)!!.needsUser)
        assertTrue(gmail(4, "failed").over(sending)!!.needsUser)
        assertNull(gmail(3, "connected", settled = true).over(sending)!!.sentAtSeq)
    }

    @Test
    fun `typed keys never print`() {
        assertFalse(ConnectionAnswer.Approve("github", mapOf("TOKEN" to "ghp_x")).toString().contains("ghp_x"))
    }
}
