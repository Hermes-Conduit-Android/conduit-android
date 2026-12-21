package app.conduit.android.launch

import app.conduit.android.ConduitApp
import app.conduit.android.data.Connection
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.net.SocketState
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray

/** One answered `hermes.ask`: the reply and the Hermes chat it came from. */
data class MiniAppReply(val text: String, val sessionId: String, val reused: Boolean)

/**
 * Runs a mini app's `hermes.ask`. Unlike a widget prompt, which opens a new
 * chat per call, each app keeps one Hermes chat and continues it for up to
 * [MiniAppLogic.MAX_SESSION_TURNS] calls, so an app used 30 times a day adds
 * a few chats to the list instead of 30.
 *
 * Continuing a chat needs to know which reply is new. The baseline (the
 * chat's latest reply before sending) must be read successfully first: if it
 * can't be, the call starts a new chat instead of risking the old reply
 * coming back as the answer.
 */
object MiniAppPrompt {
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val REPLY_TIMEOUT_MS = 90_000L
    private const val POLL_MS = 1_500L

    /** The chat's assistant replies before the call: how many, and the newest one's id. */
    internal data class Baseline(val count: Int, val lastId: String?)

    suspend fun ask(app: ConduitApp, record: MiniAppRecord, prompt: String, stillOwned: () -> Boolean): MiniAppReply? =
        run(
            connection = app.connection,
            baseUrl = app.dashboardRegistry.entry(record.dashboardId)?.baseUrl,
            prompt = prompt,
            profile = record.profile,
            title = record.spec.title,
            reuseSessionId = MiniAppLogic.reusableSession(record),
            stillOwned = stillOwned,
        )

    internal suspend fun run(
        connection: Connection,
        baseUrl: String?,
        prompt: String,
        profile: String,
        title: String,
        reuseSessionId: String?,
        timeoutMs: Long = REPLY_TIMEOUT_MS,
        stillOwned: () -> Boolean,
    ): MiniAppReply? {
        if (baseUrl == null) return null
        val activeProfile = connection.savedCredentials()?.profile?.trim()?.ifEmpty { null } ?: "default"
        val scope = profile.trim().takeIf { it.isNotEmpty() && !it.equals(activeProfile, ignoreCase = true) }
        if (connection.state.value != SocketState.Open) {
            connection.foregrounded()
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connection.state.first { it == SocketState.Open } } ?: return null
        }
        if (!stillOwned()) return null
        val gen = connection.openSocketGeneration(baseUrl) ?: return null
        fun bound() = stillOwned() && connection.openSocketGeneration(baseUrl) == gen

        var live: String? = null
        var stored: String? = null
        var baseline: Baseline? = null
        if (!reuseSessionId.isNullOrBlank()) {
            // Continue the app's chat only when it isn't mid-turn and its replies could be read.
            val resumed = rpcOrNull { connection.resume(reuseSessionId, scope, expectedGeneration = gen) }
            val resumedLive = resumed?.ids?.live?.takeIf { !resumed.running && it.isNotBlank() }
            if (resumedLive != null) {
                val resumedStored = resumed.ids.stored.ifBlank { resumedLive }
                val replies = assistantReplies(connection, resumedStored, profile, baseUrl)
                if (replies != null) {
                    live = resumedLive
                    stored = resumedStored
                    baseline = Baseline(replies.size, replies.lastOrNull()?.id)
                }
            }
        }
        if (!bound()) return null
        if (live == null) {
            val ids = rpcOrNull { connection.createSession(scope, expectedGeneration = gen) } ?: return null
            live = ids.live?.ifBlank { null } ?: return null
            stored = ids.stored.ifBlank { live }
            if (!bound()) return null
            rpcOrNull { connection.renameSession(live, title.take(60), scope, expectedGeneration = gen) }
        }
        if (!bound()) return null
        if (rpcOrNull { connection.sendPromptResult(live, prompt, scope, expectedGeneration = gen); Unit } == null) return null
        val sessionId = stored ?: live
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            if (!bound()) return null
            val replies = assistantReplies(connection, sessionId, profile, baseUrl) ?: continue
            if (!bound()) return null
            freshReply(replies, baseline)?.let { return MiniAppReply(it, sessionId, reused = baseline != null) }
        }
        return null
    }

    /**
     * The reply to this call among [replies] (oldest first), or null while
     * there isn't one yet. In a new chat ([baseline] null) any reply is; in a
     * continued chat only one newer than the baseline is.
     */
    internal fun freshReply(replies: List<ChatMessage>, baseline: Baseline?): String? {
        val latest = replies.lastOrNull() ?: return null
        if (baseline != null && latest.id == baseline.lastId) return null
        return latest.text.trim()
    }

    private suspend fun assistantReplies(
        connection: Connection,
        sessionId: String,
        profile: String,
        dashboardScope: String,
    ): List<ChatMessage>? {
        val response = rpcOrNull {
            connection.sessionMessages(
                sessionId,
                profile,
                listOf("limit" to "20", "order" to "latest", "include_compacted" to "true", "inline_images" to "false"),
                dashboardScope = dashboardScope,
            )
        } ?: return null
        val rows = (response["messages"] ?: response["data"] ?: response["_array"]) as? JsonArray ?: return null
        return Parse.transcript(rows).filter { it.role == Role.Assistant && it.text.trim().isNotEmpty() }
    }
}
