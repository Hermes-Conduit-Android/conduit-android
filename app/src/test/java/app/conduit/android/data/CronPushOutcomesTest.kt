package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** What scheduled runs' notifications came to, after iOS CronPushOutcomes.swift. */
class CronPushOutcomesTest {

    @Before
    fun setUp() {
        AppStrings.resolver = null
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun rows(vararg rows: String) =
        CronPushOutcome.rows(json("""{"ok":true,"runs":[${rows.joinToString(",")}]}"""))

    private fun run(id: String, execution: String? = null) =
        CronRun(id, null, null, null, null, null, null, null, "cron", executionId = execution)

    private fun kinds(runs: List<CronRun>, vararg rows: String) =
        CronPushOutcome.merged(runs, rows(*rows)).map { it.pushOutcome?.kind?.wire }

    @Test
    fun `each outcome reads in words, and only a known reason is added`() {
        fun label(kind: CronPushOutcome.Kind, reason: String? = null) = CronPushOutcome(kind, reason).label
        assertEquals("Notified", label(CronPushOutcome.Kind.DELIVERED))
        assertEquals("Not notified", label(CronPushOutcome.Kind.MUTED))
        assertEquals("Notification failed", label(CronPushOutcome.Kind.FAILED))
        assertEquals("May not have notified", label(CronPushOutcome.Kind.UNCERTAIN))
        assertEquals("Notifying…", label(CronPushOutcome.Kind.PENDING))
        // Quiet and muted are told apart only by the reason the plugin gives.
        assertEquals("Not notified · Nothing to report", label(CronPushOutcome.Kind.MUTED, "nothing_to_report"))
        assertEquals("Not notified · Notifications off", label(CronPushOutcome.Kind.MUTED, "job_muted"))
        assertEquals("Notification failed · Relay refused", label(CronPushOutcome.Kind.FAILED, "relay_refused:429"))
        // A word the app doesn't know is never shown raw.
        assertEquals("May not have notified", label(CronPushOutcome.Kind.UNCERTAIN, "host_stopped"))
    }

    @Test
    fun `every reason iOS words has its words`() {
        val words = mapOf(
            "job_muted" to "Notifications off", "warnings_off" to "Notifications off",
            "nothing_to_report" to "Nothing to report", "chat_muted" to "Chat muted",
            "on_screen" to "Chat on screen", "device_preferences" to "Device settings",
            "unreachable" to "Relay unreachable", "certificate" to "Relay unreachable",
            "relay_refused" to "Relay refused", "relay_forgot_host" to "Relay refused",
            "blocked_before_relay" to "Relay refused", "clock_ahead" to "Relay refused",
            "paused_after_refusal" to "Relay refused", "unpaired" to "No paired device",
            "paired_again" to "No paired device", "bot_chat" to "Sent from the Bot Chat",
            "bot_chat_turn" to "Sent from the Bot Chat", "call" to "A call rang instead",
        )
        words.forEach { (reason, label) ->
            assertEquals(reason, label, CronPushOutcome(CronPushOutcome.Kind.MUTED, reason).reasonLabel)
        }
        assertNull(CronPushOutcome(CronPushOutcome.Kind.MUTED).reasonLabel)
    }

    @Test
    fun `rows the app can't place or read are left out`() {
        val read = rows(
            """{"execution_id":"1","session_id":null,"outcome":"delivered","reason":null}""",
            """{"session_id":"s2","outcome":"muted","reason":""}""",
            """{"execution_id":"3","outcome":"a-new-kind"}""",
            """{"execution_id":"4"}""",
            """{"execution_id":5,"session_id":"","outcome":"failed"}""",
            """{"outcome":"failed"}""",
            """"not a row"""",
        )
        assertEquals(
            listOf(
                CronPushOutcome.Row("1", null, CronPushOutcome(CronPushOutcome.Kind.DELIVERED)),
                CronPushOutcome.Row(null, "s2", CronPushOutcome(CronPushOutcome.Kind.MUTED)),
            ),
            read,
        )
        listOf("""{}""", """{"ok":false,"runs":[{"session_id":"s","outcome":"failed"}]}""", """{"ok":true,"runs":{}}""")
            .forEach { assertEquals(emptyList<CronPushOutcome.Row>(), CronPushOutcome.rows(json(it))) }
    }

    @Test
    fun `a run is matched by execution, else session, newest first, in its own order`() {
        val runs = listOf(run("s1", "7"), run("s2"), run("s3", "9"), run("s4", "10"))
        val merged = CronPushOutcome.merged(
            runs,
            rows(
                """{"execution_id":"7","session_id":"elsewhere","outcome":"delivered"}""",
                """{"execution_id":"7","outcome":"failed"}""",
                """{"session_id":"s2","outcome":"muted","reason":"job_muted"}""",
                """{"session_id":"s2","outcome":"failed"}""",
                """{"session_id":"s3","outcome":"pending"}""",
            ),
        )
        assertEquals(runs.map { it.id }, merged.map { it.id })
        assertEquals(listOf("delivered", "muted", "pending", null), merged.map { it.pushOutcome?.kind?.wire })
    }

    @Test
    fun `the execution's row beats a newer one for the session`() {
        assertEquals(
            listOf("failed"),
            kinds(
                listOf(run("s1", "7")),
                """{"session_id":"s1","outcome":"delivered"}""",
                """{"execution_id":"7","session_id":"s1","outcome":"failed"}""",
            ),
        )
    }

    @Test
    fun `a session that could belong to another execution gets nothing`() {
        // The row names a different execution from the run's own.
        assertEquals(
            listOf(null),
            kinds(listOf(run("s1", "7")), """{"execution_id":"8","session_id":"s1","outcome":"delivered"}"""),
        )
        // The session's rows name two executions, and the run names neither.
        assertEquals(
            listOf(null),
            kinds(
                listOf(run("s1")),
                """{"execution_id":"7","session_id":"s1","outcome":"delivered"}""",
                """{"execution_id":"8","session_id":"s1","outcome":"failed"}""",
            ),
        )
        // The row's execution is another listed run's.
        assertEquals(
            listOf("delivered", null),
            kinds(listOf(run("a", "7"), run("b")), """{"execution_id":"7","session_id":"b","outcome":"delivered"}"""),
        )
        // One execution named, and no other run claims it: the older record matches.
        assertEquals(
            listOf("delivered"),
            kinds(listOf(run("s1")), """{"execution_id":"7","session_id":"s1","outcome":"delivered"}"""),
        )
    }

    @Test
    fun `an execution two runs share is matched by session or not at all`() {
        val runs = listOf(run("a", "7"), run("b", "7"))
        assertEquals(
            listOf(null, "failed"),
            kinds(runs, """{"execution_id":"7","session_id":"b","outcome":"failed"}"""),
        )
        assertEquals(listOf(null, null), kinds(runs, """{"execution_id":"7","outcome":"failed"}"""))
    }

    @Test
    fun `a run's execution id is read from the row or its nested session`() {
        val runs = CronParse.runs(
            json(
                """{"runs":[{"id":"a","cron_execution_id":"7"},
                {"cron_execution_id":"8","session":{"id":"b","cron_execution_id":null}},
                {"session":{"id":"c","cron_execution_id":"9"}},{"id":"d","cron_execution_id":""}]}""",
            ),
        )
        assertEquals(listOf("7", "8", "9", null), runs.map { it.executionId })
    }
}
