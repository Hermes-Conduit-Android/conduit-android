package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * What a scheduled run's notification came to, as the host's notifier plugin
 * records it (capability `cron-push-outcomes`), ported from iOS
 * `Conduit/Services/CronPushOutcomes.swift`. It says nothing about whether the
 * job succeeded, or whether anyone saw or read the notification.
 */
data class CronPushOutcome(val kind: Kind, val reason: String? = null) {
    enum class Kind(val wire: String) {
        DELIVERED("delivered"), MUTED("muted"), FAILED("failed"), UNCERTAIN("uncertain"), PENDING("pending")
    }

    /** The row's line: the outcome, then why when there's a word for it. */
    val label: String
        get() {
            val outcome = when (kind) {
                Kind.DELIVERED -> tr("Notified")
                Kind.MUTED -> tr("Not notified")
                Kind.FAILED -> tr("Notification failed")
                Kind.UNCERTAIN -> tr("May not have notified")
                Kind.PENDING -> tr("Notifying…")
            }
            return reasonLabel?.let { "$outcome · $it" } ?: outcome
        }

    /**
     * The reason in words, for the reasons a person can act on or would want
     * to know; the rest show the outcome alone.
     */
    val reasonLabel: String?
        get() = when (reason?.substringBefore(':')) {
            "job_muted", "warnings_off" -> tr("Notifications off")
            "nothing_to_report" -> tr("Nothing to report")
            "chat_muted" -> tr("Chat muted")
            "on_screen" -> tr("Chat on screen")
            "device_preferences" -> tr("Device settings")
            "unreachable", "certificate" -> tr("Relay unreachable")
            "relay_refused", "relay_forgot_host", "blocked_before_relay", "clock_ahead", "paused_after_refusal" ->
                tr("Relay refused")
            "unpaired", "paired_again" -> tr("No paired device")
            "bot_chat", "bot_chat_turn" -> tr("Sent from the Bot Chat")
            "call" -> tr("A call rang instead")
            else -> null
        }

    /** One answer row: the run it names (by execution id, else session id) and its outcome. */
    data class Row(val executionId: String?, val sessionId: String?, val outcome: CronPushOutcome)

    companion object {
        const val PATH = "${NotifierPluginCapabilities.CONDUIT_PUSH_PREFIX}cron/push-outcomes"

        /** The route's rows; one with no run to name, or an outcome this app doesn't know, is left out. */
        fun rows(response: JsonObject): List<Row> {
            if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) return emptyList()
            return (response["runs"] as? JsonArray).orEmpty().mapNotNull { element ->
                val row = element as? JsonObject ?: return@mapNotNull null
                fun text(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                val kind = Kind.entries.firstOrNull { it.wire == text("outcome") } ?: return@mapNotNull null
                val execution = text("execution_id")
                val session = text("session_id")
                if (execution == null && session == null) return@mapNotNull null
                Row(execution, session, CronPushOutcome(kind, text("reason")))
            }
        }

        /**
         * Each run with its outcome, in the runs' own order: matched by
         * execution id, else by its session (its row's id). The route lists
         * newest first, so the first row for a run is kept. A match that could
         * belong to another run is dropped rather than guessed: an execution id
         * two runs share, or a session whose rows name another execution.
         */
        fun merged(runs: List<CronRun>, rows: List<Row>): List<CronRun> {
            if (rows.isEmpty()) return runs
            val listed = runs.mapNotNull { it.executionId }.groupingBy { it }.eachCount()
            return runs.map { run ->
                val byExecution = run.executionId?.takeIf { listed[it] == 1 }
                    ?.let { id -> rows.firstOrNull { it.executionId == id } }
                val row = byExecution ?: rows.filter { it.sessionId == run.id }.let { session ->
                    val named = session.mapNotNull { it.executionId }.distinct()
                    val safe = named.isEmpty() || named.size == 1 &&
                        (named[0] == run.executionId || run.executionId == null && named[0] !in listed)
                    session.firstOrNull().takeIf { safe }
                }
                run.copy(pushOutcome = row?.outcome)
            }
        }
    }
}
