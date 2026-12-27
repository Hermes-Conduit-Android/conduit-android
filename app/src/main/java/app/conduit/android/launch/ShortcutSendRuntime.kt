package app.conduit.android.launch

import app.conduit.android.ConduitApp
import app.conduit.android.data.BotLastReply
import app.conduit.android.data.BotLiveStatus
import app.conduit.android.data.Connection
import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** Binds the Send to Hermes action to the app's live [Connection] (iOS `AppState+ShortcutSend`). */
object ShortcutSendRuntime {
    const val RUN_TIME_MS = 25_000L
    private const val DEFAULT_PROFILE = "default"
    /** What fits in the action's [RUN_TIME_MS]. */
    private const val MAX_REPLY_PAGES = 4
    /** For Bots Home, which has no deadline: one long turn can be hundreds of tool calls with no words between them. */
    private const val MAX_LAST_REPLY_PAGES = 20
    private const val REPLY_PAGE_SIZE = 120

    fun backend(app: ConduitApp, onlyOnDashboard: String? = null): ShortcutSendBackend {
        val connection = app.connection
        val activeProfile = { connection.savedCredentials()?.profile.cleanOrNull() ?: DEFAULT_PROFILE }
        fun profileOf(chat: ShortcutChatTarget) = chat.profile.cleanOrNull() ?: activeProfile()
        fun scopedProfile(profile: String?) = profile.cleanOrNull()?.takeUnless { it.equals(activeProfile(), ignoreCase = true) }
        fun signedIn() = connection.savedCredentials() != null || app.credentialStore.load() != null
        fun requireSignedIn() { if (!signedIn()) throw RpcSocketClosedException("socket is not open") }
        fun checkDashboard(expected: String?) {
            val target = expected.cleanOrNull() ?: return
            val active = app.dashboardRegistry.activeId().cleanOrNull()
            if (active == null || !active.equals(target, ignoreCase = true)) {
                throw ShortcutSendError.chatOnAnotherDashboard
            }
        }
        suspend fun awaitOpen(deadline: Long): Boolean {
            if (!signedIn()) return false
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return connection.state.value == SocketState.Open
            return withTimeoutOrNull(left) {
                if (connection.state.value != SocketState.Open) connection.state.first { it == SocketState.Open }
                true
            } ?: false
        }
        suspend fun activeRows(profile: String) = BotLiveStatus.rows(rpc { connection.activeSessions(profile) })
        suspend fun resumeStored(stored: String, profile: String?) = rpc { connection.resume(stored, scopedProfile(profile)) }.ids.live.requireLive()
        suspend fun <T> botLookup(block: suspend () -> T): T = catchNonCancel({
            throw if (ShortcutSender.isDrop(it)) it else ShortcutSendError.chatUnavailable
        }) { rpc(block) }

        return ShortcutSendBackend(
            connect = { deadline ->
                if (connection.state.value == SocketState.Open) signedIn() else { connection.foregrounded(); awaitOpen(deadline) }
            },
            reconnect = { deadline ->
                if (connection.state.value == SocketState.Open) connection.networkChanged(available = true)
                connection.foregrounded()
                awaitOpen(deadline)
            },
            activeProfile = activeProfile,
            pickedChat = { picked ->
                checkDashboard(onlyOnDashboard)
                checkDashboard(picked.dashboardId)
                when (picked.reference.kind) {
                    WidgetConversationKind.Dashboard -> {
                        val session = picked.reference.sessionId.cleanOrNull() ?: throw ShortcutSendError.chatUnavailable
                        ShortcutChatTarget(session, session, picked.title.orEmpty(), scopedProfile(picked.reference.scopeProfile))
                    }
                    WidgetConversationKind.Bot -> {
                        val botName = picked.reference.botName.cleanOrNull() ?: throw ShortcutSendError.chatUnavailable
                        val bot = botLookup { connection.botRoster() }?.bots?.firstOrNull { it.name == botName && !it.isHiddenByMeta }
                            ?: throw ShortcutSendError.chatUnavailable
                        val rows = botLookup { connection.findBotChatSession(bot.name) } ?: throw ShortcutSendError.chatUnavailable
                        val resolution = BotChatResolver.resolve(rows, bot.canonicalSessionId)
                        val existing = resolution.getOrNull() as? BotChatResolution.OpenExisting
                            ?: throw if (resolution.exceptionOrNull() is BotChatUnconfirmedAbsence) ShortcutSendError.chatUnconfirmed
                            else ShortcutSendError.chatUnavailable
                        ShortcutChatTarget(existing.resumeId, existing.resumeId, picked.title ?: bot.displayLabel, bot.name)
                    }
                }
            },
            createChat = { profile, title ->
                checkDashboard(onlyOnDashboard)
                requireSignedIn()
                val scope = scopedProfile(profile)
                val ids = rpc { connection.createSession(scope) }
                checkDashboard(onlyOnDashboard)
                val live = ids.live.requireLive()
                catchNonCancel({ Unit }) { rpc { connection.renameSession(live, title, scope) } }
                ShortcutChatTarget(live, ids.stored.cleanOrNull(), title, profile)
            },
            resumeChat = { chat ->
                requireSignedIn()
                val profile = profileOf(chat)
                val rows = catchNonCancel({ emptyList() }) { activeRows(profile) }
                rows.firstOrNull { chat.owns(it.runtimeId) || chat.owns(it.storedId) }?.runtimeId
                    ?: resumeStored(chat.storedSessionId.cleanOrNull() ?: chat.runtimeSessionId.requireLive(), profile)
            },
            reopenChat = { chat ->
                requireSignedIn()
                resumeStored(chat.storedSessionId.cleanOrNull() ?: throw RpcError(4001, "session not found", null), chat.profile)
            },
            submit = { chat, runtimeId, text ->
                checkDashboard(onlyOnDashboard)
                requireSignedIn()
                val scope = scopedProfile(chat.profile)
                val isRunning = connection.speaksSessionAuthority &&
                    catchNonCancel({ emptyList() }) { activeRows(profileOf(chat)) }.any {
                        (chat.owns(it.runtimeId) || chat.owns(it.storedId) || it.runtimeId == runtimeId) &&
                            (it.status == "working" || it.status == "waiting")
                    }
                val result = rpc { connection.sendPromptResult(runtimeId, text, scope) }
                PromptSubmissionOutcome.fromGatewayResult(result, connection.speaksSessionAuthority, isRunning)
            },
            liveSessions = { profile ->
                requireSignedIn()
                activeRows(profile).map { LiveSessionStatus(it.runtimeId, it.storedId, it.status) }
            },
            latestReply = { chat ->
                val profile = profileOf(chat)
                listOfNotNull(chat.storedSessionId.cleanOrNull(), chat.runtimeSessionId.cleanOrNull())
                    .distinct()
                    .firstNotNullOfOrNull { latestSavedReply(connection, it, profile) }
            },
        )
    }

    private fun String?.requireLive(): String = cleanOrNull() ?: throw IllegalStateException("The gateway named no session")

    /** Turns an RPC timeout into a plain failure instead of coroutine cancellation. */
    private suspend fun <T> rpc(block: suspend () -> T): T = try { block() } catch (_: TimeoutCancellationException) {
        throw ShortcutTimeoutException()
    }

    /** A bot's last reply for Bots Home, or null when the read failed or found none. */
    suspend fun lastReply(connection: Connection, sessionId: String, profile: String): BotLastReply? =
        withContext(Dispatchers.Default) { newestSaved(connection, sessionId, profile, MAX_LAST_REPLY_PAGES) { BotLastReply.newestIn(it) } }

    private suspend fun latestSavedReply(connection: Connection, sessionId: String, profile: String): ShortcutReply? =
        newestSaved(connection, sessionId, profile, MAX_REPLY_PAGES) replyFrom@{ rows ->
            val messages = Parse.transcript(rows)
            val index = messages.indexOfLast { it.role == Role.Assistant && it.text.trim().isNotEmpty() }
            if (index < 0) return@replyFrom null
            val prompt = messages.subList(0, index).lastOrNull {
                it.role == Role.User && it.displayKind != "steer" && it.displayKind != "content_refused"
            }?.text?.trim()
            ShortcutReply(text = messages[index].text, rowId = messages[index].rowId, prompt = prompt)
        }

    /** Reads a chat's saved history from its newest page back, until [find] finds what it wants in one. */
    private suspend fun <T : Any> newestSaved(
        connection: Connection,
        sessionId: String,
        profile: String,
        maxPages: Int,
        find: (JsonArray) -> T?,
    ): T? {
        suspend fun fetch(query: List<Pair<String, String>>) = catchNonCancel({ null }) { rpc { connection.sessionMessages(sessionId, profile, query) } }
        fun rowsOf(obj: JsonObject) = (obj["messages"] ?: obj["data"] ?: obj["_array"]) as? JsonArray
        var offset = 0
        repeat(maxPages) { page ->
            val response = fetch(
                listOf("limit" to "$REPLY_PAGE_SIZE", "offset" to "$offset", "order" to "latest", "include_compacted" to "true", "inline_images" to "false"),
            ) ?: return null
            val rows = rowsOf(response) ?: return null
            val honorsTail = ((response["pagination"] as? JsonObject)?.get("order") as? JsonPrimitive)?.contentOrNull == "latest"
            if (!honorsTail) return if (page == 0) fetch(emptyList())?.let(::rowsOf)?.let(find) else null
            find(rows)?.let { return it }
            if (rows.isEmpty()) return null
            offset += rows.size
        }
        return null
    }
}
