package app.conduit.android.launch

import app.conduit.android.ConduitApp
import app.conduit.android.data.Connection
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppPhotoException
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.net.SocketState
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One answered `hermes.ask`: the reply and the Hermes chat it came from. */
data class MiniAppReply(val text: String, val sessionId: String, val reused: Boolean)

/**
 * Runs a mini app's `hermes.ask`. Unlike a widget prompt, which opens a new
 * chat per call, each app keeps one Hermes chat and continues it for up to
 * [MiniAppLogic.MAX_SESSION_TURNS] calls, so an app used 30 times a day adds
 * a few chats to the list instead of 30.
 *
 * The answer is the assistant reply that directly follows this call's own
 * message in the chat: the newest user message with the prompt's text that
 * wasn't there before sending ([Baseline]). A reply from another turn (a late
 * answer to a call that timed out, or something typed into the chat in
 * Conduit) is never returned for it. The baseline must be read successfully
 * before a chat is continued; if it can't be, the call starts a new chat.
 * Every session call names the app's saved profile explicitly, so switching
 * profiles mid-call can't move it to another bot.
 *
 * Photos are staged in the chat first, as an ordinary message's are, and the
 * question only goes with all of them. Hermes rewrites the text of a message
 * with photos, so its row is found by [PhotoTurn] instead.
 */
object MiniAppPrompt {
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val REPLY_TIMEOUT_MS = 90_000L
    /** Hermes may describe each photo in words before the model starts. */
    private const val PHOTOS_REPLY_TIMEOUT_MS = 180_000L
    private const val UPLOAD_TIMEOUT_MS = 60_000L
    private const val DETACH_TIMEOUT_MS = 10_000L
    private const val POLL_MS = 1_500L

    /** The ids of the chat's messages before the call; anything else is new. */
    internal data class Baseline(val ids: Set<String>)

    /**
     * What names a question with photos in the chat: the id it was submitted
     * with, which Hermes keeps with the message, or, for one that doesn't, the
     * file names Hermes gave its photos, which its text or pictures name (some
     * versions copy them to another folder).
     */
    internal data class PhotoTurn(val submissionId: String, val paths: List<String>) {
        private val names = paths.map { it.substringAfterLast('/') }

        fun owns(msg: ChatMessage): Boolean =
            if (msg.submissionId != null) {
                msg.submissionId == submissionId
            } else {
                names.isNotEmpty() && names.all { name -> name in msg.text || msg.attachments.any { it.uri.substringAfterLast('/') == name } }
            }
    }

    suspend fun ask(
        app: ConduitApp,
        record: MiniAppRecord,
        prompt: String,
        photos: List<ByteArray>,
        stillOwned: () -> Boolean,
    ): MiniAppReply? =
        run(
            connection = app.connection,
            baseUrl = app.dashboardRegistry.entry(record.dashboardId)?.baseUrl,
            prompt = prompt,
            profile = record.profile,
            title = record.spec.title,
            reuseSessionId = MiniAppLogic.reusableSession(record),
            photos = photos,
            leaveSession = { MiniAppStore.leaveSession(app, record.id, record.instance) },
            stillOwned = stillOwned,
        )

    internal suspend fun run(
        connection: Connection,
        baseUrl: String?,
        prompt: String,
        profile: String,
        title: String,
        reuseSessionId: String?,
        photos: List<ByteArray> = emptyList(),
        leaveSession: () -> Unit = {},
        timeoutMs: Long = if (photos.isEmpty()) REPLY_TIMEOUT_MS else PHOTOS_REPLY_TIMEOUT_MS,
        stillOwned: () -> Boolean,
    ): MiniAppReply? {
        if (baseUrl == null) return null
        // Always explicit ("default" included), so a profile switch during the call can't redirect it.
        val scope = profile.trim().ifEmpty { "default" }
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
                val before = transcript(connection, resumedStored, scope, baseUrl, prompt, baseline = null)
                if (before != null) {
                    live = resumedLive
                    stored = resumedStored
                    baseline = Baseline(before.map { it.id }.toSet())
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
        val turn = if (photos.isEmpty()) {
            if (rpcOrNull { connection.sendPromptResult(live, prompt, scope, expectedGeneration = gen); Unit } == null) return null
            null
        } else {
            sendWithPhotos(connection, live, prompt, scope, gen, photos, ::bound, leaveSession) ?: return null
        }
        val sessionId = stored ?: live
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            if (!bound()) return null
            val messages = transcript(connection, sessionId, scope, baseUrl, prompt, baseline, turn) ?: continue
            if (!bound()) return null
            replyTo(messages, prompt, baseline, turn)?.let { return MiniAppReply(it, sessionId, reused = baseline != null) }
        }
        return null
    }

    /**
     * Stages [photos] in the chat and submits [prompt] with them; null when the
     * submit failed or the app lost its access. Hermes sends whatever is still
     * staged with the chat's next message, so if this one doesn't go the photos
     * are taken back. Hermes 1.1 can't take back a single photo, and an upload
     * that failed here may still arrive there, so then Conduit detaches from
     * the chat, which drops them all. The app leaves the chat in case that
     * fails too.
     */
    private suspend fun sendWithPhotos(
        connection: Connection,
        live: String,
        prompt: String,
        profile: String,
        gen: Int,
        photos: List<ByteArray>,
        bound: () -> Boolean,
        leaveSession: () -> Unit,
    ): PhotoTurn? {
        val paths = mutableListOf<String>()
        var sent = false
        try {
            withTimeoutOrNull(UPLOAD_TIMEOUT_MS) {
                photos.forEachIndexed { index, jpeg ->
                    if (!bound()) return@withTimeoutOrNull
                    val base64 = Base64.getEncoder().encodeToString(jpeg)
                    val path = rpcOrNull { connection.attachImage(live, base64, "photo-${index + 1}.jpg", profile, gen) }
                    paths += path?.takeIf { it.isNotBlank() } ?: return@withTimeoutOrNull
                }
            }
            if (!bound()) return null
            if (paths.size < photos.size) throw MiniAppPhotoException(tr("The photo couldn't be sent, so the question wasn't either. Try again."))
            val turn = PhotoTurn(UUID.randomUUID().toString(), paths)
            sent = rpcOrNull { connection.sendPromptResult(live, prompt, profile, paths, turn.submissionId, gen); Unit } != null
            return turn.takeIf { sent }
        } finally {
            if (!sent) {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { leaveSession() }
                    withTimeoutOrNull(DETACH_TIMEOUT_MS) {
                        val takenBack = paths.count { rpcOrNull { connection.detachImage(live, it, profile, gen) } != null }
                        if (takenBack < photos.size) rpcOrNull { connection.detachSession(live, profile, gen) }
                    }
                }
            }
        }
    }

    /**
     * The answer to [prompt] in [messages] (oldest first), or null while there
     * isn't one yet: the first assistant reply after this call's own message
     * and before the next user message. This call's message is the single new
     * user message with the prompt's text (every message counts in a new
     * chat); if more than one new message matches, it's ambiguous and there is
     * no answer. Without an identifiable message of its own, there is no
     * answer: a timeout is better than someone else's reply.
     */
    internal fun replyTo(messages: List<ChatMessage>, prompt: String, baseline: Baseline?, turn: PhotoTurn? = null): String? {
        val matches = ownMatches(messages, prompt, baseline, turn)
        if (matches.size != 1) return null
        val mine = matches.single()
        return messages.drop(mine + 1)
            .takeWhile { it.role != Role.User }
            .firstOrNull { it.role == Role.Assistant && it.text.isNotBlank() }
            ?.text?.trim()
    }

    /** Indexes of this call's own user rows: new rows with the prompt's exact text, or with its photos ([turn]). */
    private fun ownMatches(messages: List<ChatMessage>, prompt: String, baseline: Baseline?, turn: PhotoTurn?): List<Int> {
        val asked = prompt.trim()
        return messages.withIndex().filter { (_, msg) ->
            msg.role == Role.User && (turn?.owns(msg) ?: (msg.text.trim() == asked)) && (baseline == null || msg.id !in baseline.ids)
        }.map { it.index }
    }

    /** Older raw rows first, then what was already read; rows with the same server id are kept once. */
    internal fun mergeRows(older: List<JsonElement>, newer: List<JsonElement>): List<JsonElement> {
        val seen = HashSet<String>()
        val out = ArrayList<JsonElement>(older.size + newer.size)
        for (row in older + newer) {
            val key = rowKey(row)
            if (key == null || seen.add(key)) out += row
        }
        return out
    }

    private fun rowKey(row: JsonElement): String? {
        val obj = row as? JsonObject ?: return null
        for (key in listOf("row_id", "id", "message_id")) {
            val value = (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            if (value != null) return "$key:$value"
        }
        return null
    }

    /**
     * The chat's latest messages, oldest first, or null if they couldn't be
     * read. Pages back a few windows of raw rows until this call's own message
     * is in the list, so a tool-heavy turn can't push it out of the latest
     * one; the combined rows are parsed once so ids and turns stay whole.
     */
    private suspend fun transcript(
        connection: Connection,
        sessionId: String,
        profile: String,
        dashboardScope: String,
        prompt: String,
        baseline: Baseline?,
        turn: PhotoTurn? = null,
    ): List<ChatMessage>? {
        var read = emptyList<JsonElement>()
        var offset = 0
        repeat(MAX_PAGES) { page ->
            val response = rpcOrNull {
                connection.sessionMessages(
                    sessionId,
                    profile,
                    listOf(
                        "limit" to "$PAGE_SIZE",
                        "offset" to "$offset",
                        "order" to "latest",
                        "include_compacted" to "true",
                        "inline_images" to "false",
                    ),
                    dashboardScope = dashboardScope,
                )
            }
            val rows = response?.let { (it["messages"] ?: it["data"] ?: it["_array"]) as? JsonArray }
            if (rows == null) return if (page == 0) null else parse(read)
            val combined = mergeRows(rows.toList(), read)
            val messages = parse(combined)
            if (ownMatches(messages, prompt, baseline, turn).isNotEmpty() || rows.isEmpty() || combined.size == read.size) return messages
            read = combined
            offset += rows.size
        }
        return parse(read)
    }

    /** The messages of raw [rows], without what the agent says before a tool call: that isn't its answer. */
    internal fun parse(rows: List<JsonElement>): List<ChatMessage> =
        Parse.transcript(JsonArray(rows.filterNot { ((it as? JsonObject)?.get("tool_calls") as? JsonArray).orEmpty().isNotEmpty() }))

    private const val PAGE_SIZE = 120
    private const val MAX_PAGES = 4
}
