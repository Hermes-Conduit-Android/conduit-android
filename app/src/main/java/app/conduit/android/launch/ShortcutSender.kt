package app.conduit.android.launch

import android.content.Context
import app.conduit.android.data.SessionAuthority
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

internal fun String?.cleanOrNull(max: Int = Int.MAX_VALUE): String? =
    this?.trim()?.takeIf { it.isNotEmpty() }?.take(max)

internal inline fun <T> catchNonCancel(onError: (Throwable) -> T, block: () -> T): T = try {
    block()
} catch (e: Throwable) {
    if (e is CancellationException) throw e
    onError(e)
}

/** One chat a shortcut sends to (iOS `VoiceThreadTarget`). */
@Serializable
data class ShortcutChatTarget(
    val runtimeSessionId: String,
    val storedSessionId: String? = null,
    val title: String = "",
    val profile: String? = null,
) {
    fun owns(sessionId: String): Boolean =
        sessionId.isNotEmpty() && (sessionId == runtimeSessionId || sessionId == storedSessionId)
}

/** A chat the action was given (iOS `ShortcutPickedChat`). */
data class ShortcutPickedChat(val dashboardId: String, val reference: WidgetConversationReference, val title: String? = null)

/** What a run asks for (iOS `ShortcutSendRequest`). */
data class ShortcutSendRequest(
    val text: String,
    val chatName: String? = null,
    val profile: String? = null,
    val waitsForAnswer: Boolean,
    val chat: ShortcutPickedChat? = null,
    val newChatTitle: String? = null,
    val onlyOnDashboard: String? = null,
)

/** Typed result of `prompt.submit` (iOS `PromptSubmissionOutcome`). */
enum class PromptSubmissionOutcome {
    Accepted, Steered, Redirected, Queued;

    companion object {
        fun fromGatewayStatus(status: String?) = when (status?.lowercase()) {
            "steered" -> Steered; "redirected" -> Redirected; "queued" -> Queued; else -> Accepted
        }

        /**
         * Session-authority gateways return `status = "queued"` on every
         * admission receipt whether a turn is running or not (iOS
         * `HermesClient.swift:4199-4211`). Only treat it as [Queued] when a
         * turn was already running in that chat.
         */
        fun fromGatewayResult(
            result: JsonObject?,
            speaksSessionAuthority: Boolean,
            isRunning: Boolean,
        ): PromptSubmissionOutcome {
            val status = (result?.get("status") as? JsonPrimitive)?.contentOrNull
            val hasAdmission = (result?.get("admission_id") as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true
            val forwarded = (result?.get("forwarded") as? JsonPrimitive)?.booleanOrNull == true
            if (speaksSessionAuthority || (hasAdmission && !forwarded)) {
                return if (isRunning) Queued else Accepted
            }
            return fromGatewayStatus(status)
        }
    }
}

/** One row of `session.active_list` (iOS `LiveSessionStatus`). */
data class LiveSessionStatus(val runtimeSessionId: String, val storedSessionId: String = "", val status: String) {
    val isRunning: Boolean get() = status == "working" || status == "waiting"
}

/** What a run hands back to the action or shortcut (iOS `ShortcutSendOutcome`). */
sealed class ShortcutSendOutcome(val key: String) {
    data class Answered(val reply: String) : ShortcutSendOutcome("answered")
    data object Sent : ShortcutSendOutcome("sent")
    data object StillWorking : ShortcutSendOutcome("stillWorking")
    data object NeedsInput : ShortcutSendOutcome("needsInput")
    data object Queued : ShortcutSendOutcome("queued")
    data object JoinedRunningReply : ShortcutSendOutcome("joinedRunningReply")

    val text: String get() = when (this) {
        is Answered -> reply
        Sent -> tr("Sent to Hermes.")
        StillWorking -> tr("Hermes is still working on it. The answer will be in the chat in Conduit.")
        NeedsInput -> tr("Hermes needs your answer. Open the chat in Conduit.")
        Queued -> tr("Hermes is busy in that chat, so it will read this when its current reply finishes.")
        JoinedRunningReply -> tr("Hermes added this to the reply already running in that chat.")
    }
}

enum class ShortcutSendErrorKind(val defaultMessage: () -> String) {
    Empty({ tr("There's no text to send. Give Send to Hermes a message.") }),
    OutOfTime({ tr("Conduit ran out of time before it could send this. Nothing was sent; try again.") }),
    NotConnected({ tr("Conduit couldn't reach Hermes. Open Conduit and check the connection.") }),
    ChatUnavailable({ tr("Conduit couldn't find that chat on Hermes, so nothing was sent. Pick another chat.") }),
    ChatUnconfirmed({ tr("Conduit couldn't confirm that chat on Hermes, so nothing was sent. Try again.") }),
    ChatOnAnotherDashboard({ tr("That chat is on another Hermes dashboard. Switch to it in Conduit first, then run this again.") }),
    ProfileOnAnotherDashboard({ tr("That profile is on another Hermes dashboard. Switch to it in Conduit first, then run this again.") }),
    ReopenFailed({ tr("Conduit couldn't reopen that chat, so nothing was sent. Open it in Conduit and try again.") }),
}

/** A failure a run reports in words the person can act on (iOS `ShortcutSendError`). */
class ShortcutSendError(
    val kind: ShortcutSendErrorKind,
    override val message: String = kind.defaultMessage(),
) : Exception(message) {
    override fun equals(other: Any?) = other is ShortcutSendError && kind == other.kind && message == other.message
    override fun hashCode() = 31 * kind.hashCode() + message.hashCode()

    companion object {
        val empty get() = ShortcutSendError(ShortcutSendErrorKind.Empty)
        val outOfTime get() = ShortcutSendError(ShortcutSendErrorKind.OutOfTime)
        val notConnected get() = ShortcutSendError(ShortcutSendErrorKind.NotConnected)
        val chatUnavailable get() = ShortcutSendError(ShortcutSendErrorKind.ChatUnavailable)
        val chatUnconfirmed get() = ShortcutSendError(ShortcutSendErrorKind.ChatUnconfirmed)
        val chatOnAnotherDashboard get() = ShortcutSendError(ShortcutSendErrorKind.ChatOnAnotherDashboard)
        val profileOnAnotherDashboard get() = ShortcutSendError(ShortcutSendErrorKind.ProfileOnAnotherDashboard)
        val reopenFailed get() = ShortcutSendError(ShortcutSendErrorKind.ReopenFailed)
    }
}

/** A chat's newest reply, with what tells it apart from an earlier one (iOS `ShortcutReply`). */
data class ShortcutReply(
    val text: String,
    val rowId: Long? = null,
    val openChatId: String? = null,
    val prompt: String? = null,
) {
    /** Whether this may be [earlier] read again. The text decides only when nothing else can. */
    fun mayBe(earlier: ShortcutReply, sent: String? = null): Boolean = when {
        rowId != null && earlier.rowId != null -> rowId == earlier.rowId
        sent != null && prompt == sent && earlier.prompt != null && earlier.prompt != sent -> false
        earlier.rowId == null && rowId != null -> text == earlier.text
        openChatId != null && earlier.openChatId != null -> openChatId == earlier.openChatId
        else -> text == earlier.text
    }
}

/** A production timeout, kept apart from coroutine cancellation (iOS `HermesError.timeout`). */
class ShortcutTimeoutException : Exception()

/** Hermes operations a run needs; closures so tests can script them. */
class ShortcutSendBackend(
    val connect: suspend (deadline: Long) -> Boolean,
    val reconnect: (suspend (deadline: Long) -> Boolean)? = null,
    val activeProfile: () -> String,
    val pickedChat: suspend (ShortcutPickedChat) -> ShortcutChatTarget = { throw ShortcutSendError.chatUnavailable },
    val createChat: suspend (profile: String, title: String) -> ShortcutChatTarget,
    val resumeChat: suspend (ShortcutChatTarget) -> String,
    val reopenChat: suspend (ShortcutChatTarget) -> String,
    val submit: suspend (chat: ShortcutChatTarget, runtimeId: String, text: String) -> PromptSubmissionOutcome,
    val liveSessions: suspend (profile: String) -> List<LiveSessionStatus>,
    val latestReply: suspend (chat: ShortcutChatTarget) -> ShortcutReply?,
    val retryLanded: () -> Unit = {},
    val sleep: suspend (seconds: Double) -> Unit = { delay((it * 1000).toLong()) },
    val now: () -> Long = { System.currentTimeMillis() },
)

@Serializable
private data class ShortcutChatEntry(val key: String, val chat: ShortcutChatTarget, val usedAt: Long)

/** Remembers up to [MAXIMUM_CHATS] named-chat targets in `filesDir/shortcut-chats.json` (iOS `ShortcutChatStore`). */
class ShortcutChatStore(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    @Synchronized fun chat(named: String, profile: String): ShortcutChatTarget? =
        entries().firstOrNull { it.key == key(named, profile) }?.chat

    @Synchronized fun save(chat: ShortcutChatTarget, named: String, profile: String, at: Long = System.currentTimeMillis()) {
        val k = key(named, profile)
        write((entries().filter { it.key != k } + ShortcutChatEntry(k, chat, at)).sortedByDescending { it.usedAt }.take(MAXIMUM_CHATS))
    }

    @Synchronized fun forget(named: String, profile: String) =
        write(entries().filter { it.key != key(named, profile) })

    private fun entries(): List<ShortcutChatEntry> =
        if (!file.isFile) emptyList() else runCatching { JSON.decodeFromString<List<ShortcutChatEntry>>(file.readText()) }.getOrDefault(emptyList())

    private fun write(list: List<ShortcutChatEntry>) {
        val text = runCatching { JSON.encodeToString(list) }.getOrNull() ?: return
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        val ok = runCatching {
            temp.writeText(text)
            temp.renameTo(file) || (file.delete() && temp.renameTo(file))
        }.getOrDefault(false)
        if (!ok) temp.delete()
    }

    companion object {
        const val FILE_NAME = "shortcut-chats.json"
        /** A name that is forgotten starts a second chat, so this is far more than anyone uses (iOS: 40). */
        const val MAXIMUM_CHATS = 500
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun key(name: String, profile: String): String = "${profile.trim().lowercase()}\n${name.trim().lowercase()}"
    }
}

/** One run of Send to Hermes: find or make the chat, send, and wait until [deadline] if asked (iOS `ShortcutSender`). */
class ShortcutSender(
    private val backend: ShortcutSendBackend,
    private val chats: ShortcutChatStore,
) {
    private class DropBudget(var reconnects: Int = 0)

    suspend fun send(request: ShortcutSendRequest, deadline: Long): ShortcutSendOutcome {
        val drops = DropBudget()
        val text = ShareDraftLimits.truncated(request.text.trim())
        if (text.isEmpty()) throw ShortcutSendError.empty
        if (!backend.connect(deadline)) throw ShortcutSendError.notConnected
        val profile = request.profile.cleanOrNull() ?: backend.activeProfile()
        val name = if (request.chat == null) request.chatName.cleanOrNull(80) else null

        val picked = request.chat
        val saved = if (picked == null && name != null) chats.chat(named = name, profile = profile) else null
        val savedRuntime = saved?.let {
            runOverDrops(deadline, drops, onFailure = { null }) { backend.resumeChat(it) }?.takeIf(String::isNotEmpty)
        }
        var (chat, reused) = when {
            picked != null -> {
                val target = overDrops(deadline, drops) { backend.pickedChat(picked) }
                val resumed = runOverDrops(deadline, drops, timeoutIsNotConnected = true, onFailure = { throw ShortcutSendError.chatUnavailable }) {
                    backend.resumeChat(target)
                }
                if (resumed.isEmpty()) throw ShortcutSendError.chatUnavailable
                target.copy(runtimeSessionId = resumed) to true
            }
            saved != null && savedRuntime != null -> saved.copy(runtimeSessionId = savedRuntime) to true
            else -> {
                val title = name ?: request.newChatTitle.cleanOrNull(80) ?: title(text)
                overDrops(deadline, drops) { backend.createChat(profile, title) } to false
            }
        }
        if (name != null) chats.save(chat, named = name, profile = profile, at = backend.now())
        ensureTime(deadline)

        // A reused chat already has replies: only a new one answers this run.
        val earlier = if (reused && request.waitsForAnswer) backend.latestReply(chat) else null
        val outcome = catchNonCancel({ firstError ->
            if (!isSessionNotFoundError(firstError)) throw firstError
            val reopened = runOverDrops(deadline, drops, onFailure = { throw ShortcutSendError.reopenFailed }) {
                backend.reopenChat(chat)
            }.takeIf(String::isNotEmpty) ?: throw ShortcutSendError.reopenFailed
            currentCoroutineContext().ensureActive()
            chat = chat.copy(runtimeSessionId = reopened)
            if (name != null) chats.save(chat, named = name, profile = profile, at = backend.now())
            ensureTime(deadline)
            catchNonCancel({ err -> throw if (isSessionNotFoundError(err)) ShortcutSendError.reopenFailed else err }) {
                overDrops(deadline, drops, unsent = true) { backend.submit(chat, reopened, text) }
            }.also { backend.retryLanded() }
        }) {
            overDrops(deadline, drops, unsent = true) { backend.submit(chat, chat.runtimeSessionId, text) }
        }
        return when (outcome) {
            PromptSubmissionOutcome.Queued -> ShortcutSendOutcome.Queued
            PromptSubmissionOutcome.Steered, PromptSubmissionOutcome.Redirected -> ShortcutSendOutcome.JoinedRunningReply
            PromptSubmissionOutcome.Accepted ->
                if (request.waitsForAnswer) waitForReply(chat, earlier, text, deadline) else ShortcutSendOutcome.Sent
        }
    }

    private suspend fun <T> runOverDrops(
        deadline: Long,
        drops: DropBudget,
        timeoutIsNotConnected: Boolean = false,
        onFailure: () -> T,
        step: suspend () -> T,
    ): T = catchNonCancel({ e ->
        when {
            e is ShortcutSendError -> throw e
            isDrop(e) || (timeoutIsNotConnected && e is ShortcutTimeoutException) -> throw ShortcutSendError.notConnected
            else -> onFailure()
        }
    }) { overDrops(deadline, drops, step = step) }

    private suspend fun ensureTime(deadline: Long) {
        currentCoroutineContext().ensureActive()
        if (backend.now() >= deadline) throw ShortcutSendError.outOfTime
    }

    /** Retries [step] across connection drops while the run has time and drop budget left. */
    private suspend fun <T> overDrops(
        deadline: Long,
        drops: DropBudget,
        unsent: Boolean = false,
        step: suspend () -> T,
    ): T {
        while (true) {
            try {
                return step()
            } catch (e: Throwable) {
                if (e is CancellationException || !(if (unsent) isUnsentDrop(e) else isDrop(e))) throw e
                if (backend.now() >= deadline) throw ShortcutSendError.outOfTime
                if (drops.reconnects >= MAXIMUM_RECONNECTS) throw e
                drops.reconnects += 1
                currentCoroutineContext().ensureActive()
                if (!(backend.reconnect ?: backend.connect)(deadline)) throw ShortcutSendError.notConnected
                ensureTime(deadline)
            }
        }
    }

    /** Polls `session.active_list` until a reply lands or [deadline] passes; throws only on cancellation. */
    private suspend fun waitForReply(
        chat: ShortcutChatTarget,
        earlier: ShortcutReply?,
        sent: String,
        deadline: Long,
    ): ShortcutSendOutcome {
        suspend fun checkReply(): ShortcutSendOutcome.Answered? {
            val reply = backend.latestReply(chat) ?: return null
            val text = reply.text.trim().ifEmpty { return null }
            if (earlier != null && reply.copy(text = text).mayBe(earlier.copy(text = earlier.text.trim()), sent = sent)) return null
            return ShortcutSendOutcome.Answered(text)
        }
        var sawRunning = false
        var missed = 0
        while (backend.now() + 1_500L < deadline) {
            backend.sleep(POLL_INTERVAL_SECONDS)
            val rows = catchNonCancel({ e ->
                if (isDrop(e) || (e as? ShortcutSendError)?.kind == ShortcutSendErrorKind.NotConnected) {
                    return ShortcutSendOutcome.StillWorking
                }
                null
            }) { backend.liveSessions(chat.profile ?: backend.activeProfile()) } ?: continue
            val row = rows.firstOrNull { chat.owns(it.runtimeSessionId) || chat.owns(it.storedSessionId) }
            if (row != null) {
                missed = 0
                if (row.status == "waiting") return ShortcutSendOutcome.NeedsInput
                if (row.isRunning) { sawRunning = true; continue }
            }
            if (!sawRunning) { checkReply()?.let { return it }; continue }
            if (row == null && ++missed < 2) continue
            checkReply()?.let { return it }
            if (backend.now() + 1_000L >= deadline) break
            backend.sleep(1.0)
            return checkReply() ?: ShortcutSendOutcome.StillWorking
        }
        return checkReply() ?: ShortcutSendOutcome.StillWorking
    }

    companion object {
        /** As much as a share carries. Hermes takes any length; iOS stops at 20,000. */
        const val MAXIMUM_TEXT_LENGTH = ShareDraftLimits.MAXIMUM_TEXT_CHARACTERS
        const val MAXIMUM_RECONNECTS = 2
        const val POLL_INTERVAL_SECONDS = 1.5

        fun isDrop(error: Throwable): Boolean = error is RpcSocketClosedException

        fun isUnsentDrop(error: Throwable): Boolean =
            error is RpcSocketClosedException &&
                (error.message == "socket is not open" || error.message == "socket closed before frame could be sent")

        /** Whether [error] means the runtime session id is gone (iOS `HermesClient.isSessionNotFoundError`). */
        fun isSessionNotFoundError(error: Throwable): Boolean =
            ((error as? RpcError)?.let { it.code == 4001 && SessionAuthority.reason(it) in setOf(null, "not_found") } == true) ||
                error.message?.contains("session not found", ignoreCase = true) == true

        /** A new chat's title: the text's first non-empty line, shortened. */
        fun title(text: String): String {
            val trimmed = (text.split("\r\n", "\n", "\r").firstOrNull { it.isNotEmpty() } ?: text).trim()
            return trf("Shortcut: %s", if (trimmed.length > 60) trimmed.take(59) + "…" else trimmed)
        }

        /** Spoken form: long answers are cut to 600 chars; the result still gets the full reply. */
        fun spoken(text: String): String = if (text.length > 600) text.take(599) + "…" else text
    }
}
