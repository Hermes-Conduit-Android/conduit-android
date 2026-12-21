package app.conduit.android.launch

import android.content.Context
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetRefreshSource
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.Connection
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.SocketState
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class WidgetPromptResult(val reply: String, val sessionId: String, val reused: Boolean)

/**
 * Widget prompt runner: reuses one dedicated Hermes session per widget
 * (rotating every [AgentWidgetLogic.MAX_SESSION_TURNS] turns) so refreshes
 * don't clutter the chat list while remaining inspectable.
 */
object AgentWidgetPrompt {
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val REPLY_TIMEOUT_MS = 90_000L
    private const val POLL_MS = 1_500L
    private const val MAX_REPLY_CHARS = 500
    private val busySessions = ConcurrentHashMap.newKeySet<String>()

    internal data class AssistantTurn(
        val id: String,
        val text: String,
        val promptText: String?,
        val submissionId: String? = null,
    )

    internal fun isAcceptedSubmission(result: JsonObject?, speaksSessionAuthority: Boolean): Boolean {
        if (result == null) return true
        if ((result["accepted"] as? JsonPrimitive)?.booleanOrNull == false) return false
        val status = (result["status"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        if (status in setOf("rejected", "refused", "error", "failed", "steered", "redirected")) return false
        return PromptSubmissionOutcome.fromGatewayResult(result, speaksSessionAuthority, isRunning = false) ==
            PromptSubmissionOutcome.Accepted
    }

    internal fun matchingReply(
        replies: List<AssistantTurn>,
        reused: Boolean,
        baseCount: Int,
        baseLastKey: Pair<String, String>?,
        sentPrompt: String,
        submissionId: String? = null,
    ): String? {
        val latest = replies.lastOrNull() ?: return null
        val isNew = !reused || replies.size > baseCount || (latest.id to latest.text) != baseLastKey
        if (!isNew) return null
        if (reused) {
            if (submissionId != null && latest.submissionId != null) {
                if (latest.submissionId != submissionId) return null
            } else if (latest.promptText != null) {
                val expected = sentPrompt.replace("\r\n", "\n").trim()
                val actual = latest.promptText.replace("\r\n", "\n").trim()
                if (actual != expected) return null
            }
        }
        return latest.text
    }

    private fun rawUserContent(el: JsonElement?): String? = when (el) {
        is JsonPrimitive -> el.contentOrNull
        is JsonArray -> el.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            ((obj["text"] ?: obj["content"]) as? JsonPrimitive)?.contentOrNull
        }.joinToString("\n").takeIf { it.isNotEmpty() }
        else -> null
    }

    internal fun extractAssistantTurns(rows: JsonArray): List<AssistantTurn> {
        val rawUserById = HashMap<String, String>()
        rows.forEachIndexed { index, raw ->
            val obj = raw as? JsonObject ?: return@forEachIndexed
            val role = ((obj["role"] ?: obj["type"]) as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            if (role != "user") return@forEachIndexed
            val id = listOf("row_id", "id", "message_id")
                .firstNotNullOfOrNull { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }
                ?: index.toString()
            rawUserContent(obj["content"] ?: obj["text"])?.trim()?.takeIf { it.isNotEmpty() }?.let { rawUserById[id] = it }
        }
        val out = mutableListOf<AssistantTurn>()
        var lastUser: String? = null
        var lastSubmissionId: String? = null
        for (m in Parse.transcript(rows)) {
            when (m.role) {
                Role.User -> if (m.displayKind != "steer" && m.displayKind != "content_refused") {
                    lastUser = (rawUserById[m.id] ?: m.text).trim().takeIf { it.isNotEmpty() }
                    lastSubmissionId = m.submissionId
                }
                Role.Assistant -> m.text.trim().takeIf { it.isNotEmpty() }?.let { txt ->
                    out += AssistantTurn(m.id, txt, lastUser, lastSubmissionId)
                }
                else -> Unit
            }
        }
        return out
    }

    suspend fun run(
        app: ConduitApp, prompt: String, profile: String, title: String, dashboardId: String, stillOwned: () -> Boolean,
    ): String? = runFull(app, prompt, profile, title, dashboardId, stillOwned = stillOwned)
        ?.trim()?.let { if (it.length <= MAX_REPLY_CHARS) it else it.substring(0, MAX_REPLY_CHARS).trimEnd() }

    suspend fun runSession(
        app: ConduitApp, prompt: String, profile: String, title: String, dashboardId: String,
        reuseSessionId: String? = null, sessionTurns: Int = 0, timeoutMs: Long = REPLY_TIMEOUT_MS, stillOwned: () -> Boolean,
    ): WidgetPromptResult? = runSessionInternal(
        app.connection, app.dashboardRegistry.entry(dashboardId)?.baseUrl, prompt, profile, title,
        reuseSessionId?.takeIf { sessionTurns < AgentWidgetLogic.MAX_SESSION_TURNS }, timeoutMs, stillOwned,
    )

    suspend fun runFull(
        app: ConduitApp, prompt: String, profile: String, title: String, dashboardId: String,
        timeoutMs: Long = REPLY_TIMEOUT_MS, stillOwned: () -> Boolean,
    ): String? = runFull(app.connection, app.dashboardRegistry.entry(dashboardId)?.baseUrl, prompt, profile, title, timeoutMs, stillOwned)

    internal suspend fun runFull(
        connection: Connection, baseUrl: String?, prompt: String, profile: String, title: String,
        timeoutMs: Long = REPLY_TIMEOUT_MS, stillOwned: () -> Boolean,
    ): String? = runSessionInternal(connection, baseUrl, prompt, profile, title, null, timeoutMs, stillOwned)?.reply

    private suspend fun runSessionInternal(
        connection: Connection, baseUrl: String?, prompt: String, profile: String, title: String,
        reuseSessionId: String?, timeoutMs: Long, stillOwned: () -> Boolean,
    ): WidgetPromptResult? {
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

        val reservedReuse = reuseSessionId?.takeIf { it.isNotBlank() && busySessions.add(it) }
        try {
            var live: String? = null
            var stored: String? = null
            var reused = false
            var baseCount = 0
            var baseLastKey: Pair<String, String>? = null
            if (reservedReuse != null) {
                val resumed = rpcOrNull { connection.resume(reservedReuse, scope, expectedGeneration = gen) }
                val resumedLive = resumed?.ids?.live?.takeIf { !resumed.running && it.isNotBlank() }
                if (resumedLive != null) {
                    val resumedStored = resumed.ids.stored.ifBlank { resumedLive }
                    val existing = assistantReplies(connection, resumedStored, profile, baseUrl)
                    if (existing != null) {
                        live = resumedLive
                        stored = resumedStored
                        reused = true
                        baseCount = existing.size
                        baseLastKey = existing.lastOrNull()?.let { it.id to it.text }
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
            val submitId = UUID.randomUUID().toString()
            val accepted = rpcOrNull {
                val submitRes = connection.sendPromptResult(live, prompt, scope, expectedGeneration = gen, submissionId = submitId)
                isAcceptedSubmission(submitRes, connection.speaksSessionAuthority)
            } ?: false
            if (!accepted) return null
            val storedId = stored ?: live
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                delay(POLL_MS)
                if (!bound()) return null
                val replies = assistantReplies(connection, storedId, profile, baseUrl) ?: continue
                if (!bound()) return null
                val reply = matchingReply(replies, reused, baseCount, baseLastKey, prompt, submitId)
                if (reply != null) return WidgetPromptResult(reply, storedId, reused)
            }
            return null
        } finally {
            reservedReuse?.let { busySessions.remove(it) }
        }
    }

    private suspend fun assistantReplies(connection: Connection, sessionId: String, profile: String, dashboardScope: String): List<AssistantTurn>? {
        val response = rpcOrNull {
            connection.sessionMessages(
                sessionId, profile,
                listOf("limit" to "20", "order" to "latest", "include_compacted" to "true", "inline_images" to "false"),
                dashboardScope = dashboardScope,
            )
        } ?: return null
        val rows = (response["messages"] ?: response["data"] ?: response["_array"]) as? JsonArray ?: return null
        return extractAssistantTurns(rows)
    }
}

internal suspend fun <T> rpcOrNull(block: suspend () -> T): T? = try {
    block()
} catch (_: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    null
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    null
}

/** Resolves widget-level and per-block bindings and redraws widget placements. */
object AgentWidgetRefresh {
    private const val MAX_URL_BYTES = 65_536L
    private const val URL_TIMEOUT_S = 15L

    /** Isolated client for agent-supplied URLs: no dashboard auth/Cloudflare headers, no redirects, bounded timeout. */
    private val urlClient: OkHttpClient by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).callTimeout(URL_TIMEOUT_S, TimeUnit.SECONDS).build()
    }

    suspend fun refresh(context: Context, app: ConduitApp, widgetId: String? = null, nonce: String? = null) {
        try {
            val now = System.currentTimeMillis()
            val records = selectRecordsForRefresh(AgentWidgetStore.all(context), widgetId, nonce, now)
            for (record in records) {
                if (!owned(app, record)) continue
                val result = resolve(context, app, record)
                if (!owned(app, record)) continue
                AgentWidgetStore.update(context, record.id, record.nonce) { latest ->
                    if (latest.spec != record.spec || latest.dashboardId != record.dashboardId) latest
                    else latest.copy(state = result.mergeInto(latest.state, System.currentTimeMillis()))
                }
                AgentWidgetProvider.refreshRecord(context, record.id)
            }
        } finally {
            if (widgetId != null) AgentWidgetStore.noteRefreshFinished(widgetId)
        }
    }

    internal fun selectRecordsForRefresh(
        records: List<AgentWidgetRecord>,
        widgetId: String?,
        nonce: String?,
        now: Long = System.currentTimeMillis(),
    ): List<AgentWidgetRecord> = records.filter {
        if (widgetId != null) it.id == widgetId && (nonce == null || it.nonce == nonce)
        else it.appWidgetId != null && AgentWidgetLogic.isDue(it.spec, it.state, now)
    }

    internal fun owned(app: ConduitApp, record: AgentWidgetRecord): Boolean =
        AgentWidgetLogic.ownsDashboard(record.dashboardId, app.dashboardRegistry.activeId())

    internal fun blockBinding(block: AgentWidgetBlock): AgentWidgetBinding? = when (block) {
        is AgentWidgetBlock.Text -> block.binding
        is AgentWidgetBlock.Metric -> block.binding
        is AgentWidgetBlock.ListBlock -> block.binding
        is AgentWidgetBlock.Checklist -> block.binding
        is AgentWidgetBlock.Progress -> block.binding
        is AgentWidgetBlock.Status -> block.binding
        is AgentWidgetBlock.Sparkline -> block.binding
        else -> null
    }

    internal sealed interface UrlFetchResult {
        data class Ok(val body: String) : UrlFetchResult
        data class Failed(val message: String) : UrlFetchResult
    }

    internal class Resolved(initial: AgentWidgetState) {
        val snapshotRevs: Map<String, Long> = initial.localRevs
        var working = initial
        private val deltas = mutableListOf<(AgentWidgetState) -> AgentWidgetState>()
        var sessionId: String? = initial.sessionId
        var sessionTurns: Int = initial.sessionTurns
        private var newSessionId: String? = null
        private var reusedTurnsAdded: Int = 0
        private var rotatedTurns: Int = 0
        var error: String? = null

        fun noteSession(r: WidgetPromptResult) {
            sessionId = r.sessionId
            if (r.reused) {
                sessionTurns += 1
                if (newSessionId != null) rotatedTurns += 1 else reusedTurnsAdded += 1
            } else {
                sessionTurns = 1
                newSessionId = r.sessionId
                rotatedTurns = 1
                reusedTurnsAdded = 0
            }
        }

        fun applyDelta(op: (AgentWidgetState) -> AgentWidgetState) {
            working = op(working)
            deltas += op
        }

        fun applyBlockDelta(block: AgentWidgetBlock, el: JsonElement) {
            applyDelta { st ->
                if (AgentWidgetLogic.isLocallyEditable(block) &&
                    (st.localRevs[block.id] ?: 0L) != (snapshotRevs[block.id] ?: 0L)
                ) {
                    st
                } else {
                    AgentWidgetLogic.applyBlockValue(block, st, el)
                }
            }
        }

        fun mergeInto(latest: AgentWidgetState, now: Long): AgentWidgetState {
            val mergedSessionId = newSessionId ?: latest.sessionId
            val mergedTurns = when {
                newSessionId != null -> rotatedTurns
                reusedTurnsAdded > 0 && latest.sessionId == sessionId -> latest.sessionTurns + reusedTurnsAdded
                else -> latest.sessionTurns
            }
            return deltas.fold(latest) { acc, op -> op(acc) }.copy(
                sessionId = mergedSessionId,
                sessionTurns = mergedTurns,
                error = error,
                updatedAt = if (error == null) now else latest.updatedAt,
            )
        }
    }

    internal suspend fun resolve(
        context: Context,
        app: ConduitApp?,
        record: AgentWidgetRecord,
        runPrompt: (suspend (prompt: String, sessionId: String?, turns: Int) -> WidgetPromptResult?)? = null,
        fetchUrl: suspend (String) -> UrlFetchResult = ::fetchUrlBody,
    ): Resolved {
        val out = Resolved(record.state)
        val urlCache = mutableMapOf<String, UrlFetchResult>()
        suspend fun cachedUrl(url: String) = urlCache.getOrPut(url) { fetchUrl(url) }
        val promptRunner: (suspend (String, String?, Int) -> WidgetPromptResult?)? = runPrompt ?: app?.let { a ->
            { p, sid, turns ->
                if (owned(a, record)) {
                    AgentWidgetPrompt.runSession(
                        a, p, record.profile, tr("Widget") + ": " + record.spec.title,
                        record.dashboardId, sid, turns,
                    ) { owned(a, record) }
                } else null
            }
        }
        var sharedJson: JsonElement? = null

        // 1. Optional widget-level refresh source (1 HTTP fetch or 1 agent call updates all blocks).
        when (val src = record.spec.refresh) {
            is AgentWidgetRefreshSource.Url -> runSafely(out) {
                when (val fetched = cachedUrl(src.url)) {
                    is UrlFetchResult.Failed -> out.error = fetched.message
                    is UrlFetchResult.Ok -> {
                        val parsed = runCatching { Json.parseToJsonElement(fetched.body) }.getOrNull()
                            ?.takeIf { it is JsonObject || it is JsonArray }
                        if (parsed == null) out.error = tr("Invalid JSON response") else sharedJson = parsed
                    }
                }
            }
            is AgentWidgetRefreshSource.Prompt -> if (promptRunner != null) runSafely(out) {
                if (!AgentWidgetStore.reserveCall(context, record.id, record.nonce)) {
                    out.error = tr("Daily limit reached")
                } else {
                    val prompt = AgentWidgetLogic.renderPrompt(src.prompt, record.spec, out.working)
                    val res = promptRunner(prompt, out.sessionId, out.sessionTurns)
                    if (res == null) {
                        out.error = tr("No reply yet — check the chat")
                    } else {
                        out.noteSession(res)
                        sharedJson = AgentWidgetLogic.extractJsonObject(res.reply)
                        out.applyDelta { st ->
                            AgentWidgetLogic.applyStructuredReply(record.spec, st, res.reply, out.snapshotRevs) ?: run {
                                val first = record.spec.leafBlocks().firstOrNull {
                                    it is AgentWidgetBlock.Text || it is AgentWidgetBlock.Metric || it is AgentWidgetBlock.ListBlock
                                }
                                if (first != null) AgentWidgetLogic.applyBlockValue(first, st, JsonPrimitive(res.reply.take(500))) else st
                            }
                        }
                    }
                }
            }
            null -> Unit
        }

        // 2. Per-block bindings.
        for (block in record.spec.leafBlocks()) {
            val binding = blockBinding(block) ?: continue
            if (app != null && !owned(app, record)) break
            runSafely(out) {
                when (binding) {
                    is AgentWidgetBinding.Prompt -> {
                        if (!AgentWidgetStore.reserveCall(context, record.id, record.nonce)) {
                            out.error = tr("Daily limit reached")
                        } else if (promptRunner != null) {
                            val prompt = AgentWidgetLogic.renderPrompt(binding.prompt, record.spec, out.working)
                            val res = promptRunner(prompt, out.sessionId, out.sessionTurns)
                            if (res == null) {
                                if (out.error == null) out.error = tr("No reply yet — check the chat")
                            } else {
                                out.noteSession(res)
                                val structured = AgentWidgetLogic.extractJsonObject(res.reply)
                                    ?: runCatching { Json.parseToJsonElement(res.reply.trim()) as? JsonArray }.getOrNull()
                                val el = if (structured != null && block !is AgentWidgetBlock.Text && block !is AgentWidgetBlock.ListBlock) structured
                                else JsonPrimitive(res.reply.take(500))
                                out.applyBlockDelta(block, el)
                            }
                        }
                    }
                    is AgentWidgetBinding.Cron -> app?.let { cronValue(it, binding.job, record.profile) }?.let { v ->
                        out.applyBlockDelta(block, JsonPrimitive(v))
                    }
                    AgentWidgetBinding.Pulse -> app?.let { pulseValue(it) }?.let { v ->
                        out.applyBlockDelta(block, JsonPrimitive(v))
                    }
                    is AgentWidgetBinding.Url -> when (val fetched = cachedUrl(binding.url)) {
                        is UrlFetchResult.Failed -> if (out.error == null) out.error = fetched.message
                        is UrlFetchResult.Ok -> extractUrlElement(fetched.body, binding.jsonPath, binding.format)?.let { el ->
                            out.applyBlockDelta(block, el)
                        }
                    }
                    is AgentWidgetBinding.JsonPath -> sharedJson?.let { root ->
                        AgentWidgetLogic.extractJsonPath(root, binding.path)?.let { found ->
                            val el = binding.format?.takeIf { it.isNotBlank() }?.let { f ->
                                AgentWidgetLogic.formatExtracted(found, f)?.let(::JsonPrimitive)
                            } ?: found
                            out.applyBlockDelta(block, el)
                        }
                    }
                    AgentWidgetBinding.Local -> Unit
                }
            }
        }
        return out
    }

    private suspend inline fun runSafely(out: Resolved, block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (t: Throwable) {
            out.error = t.message?.take(120) ?: t.javaClass.simpleName
        }
    }

    private fun extractUrlElement(body: String, jsonPath: String?, format: String?): JsonElement? {
        val parsed = runCatching { Json.parseToJsonElement(body) }.getOrNull()
        if (parsed != null && !jsonPath.isNullOrBlank()) {
            val found = AgentWidgetLogic.extractJsonPath(parsed, jsonPath) ?: return null
            return if (!format.isNullOrBlank()) AgentWidgetLogic.formatExtracted(found, format)?.let(::JsonPrimitive) else found
        }
        val obj = parsed as? JsonObject
        val text = ((obj?.get("text") as? JsonPrimitive)?.contentOrNull ?: (obj?.get("value") as? JsonPrimitive)?.contentOrNull ?: body)
            .trim().takeIf { it.isNotEmpty() } ?: return null
        val out = if (format.isNullOrBlank()) text else if ("{value}" in format) format.replace("{value}", text) else "$text$format"
        return JsonPrimitive(out)
    }

    private suspend fun cronValue(app: ConduitApp, job: String, profile: String): String? {
        val api = app.connection.cronApi()
        val match = api.jobs(profile).let { jobs ->
            jobs.firstOrNull { it.id == job } ?: jobs.firstOrNull { it.name?.trim().equals(job.trim(), ignoreCase = true) }
        } ?: return null
        val run = api.runs(match.id, profile).firstOrNull() ?: return tr("No runs yet")
        val body = run.preview?.trim()?.takeIf { it.isNotEmpty() } ?: run.title?.trim()?.takeIf { it.isNotEmpty() }
        return listOfNotNull(run.timeLabel().takeIf { it.isNotEmpty() }, body).joinToString(" · ")
    }

    private suspend fun pulseValue(app: ConduitApp): String? {
        val card = app.connection.pulseApi().feed(proposals = false, looks = false).cards.firstOrNull() ?: return tr("Nothing new")
        return card.title.trim().ifEmpty { card.quote.trim() }.ifEmpty { card.news.trim() }.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchUrlBody(url: String): UrlFetchResult {
        val request = runCatching { Request.Builder().url(url).build() }.getOrNull()
            ?: return UrlFetchResult.Failed(tr("Invalid URL"))
        return suspendCancellableCoroutine { cont ->
            val call = urlClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resume(UrlFetchResult.Failed(e.message?.take(120)?.ifBlank { null } ?: tr("Couldn't reach URL")))
                    }
                }
                override fun onResponse(call: Call, response: Response) {
                    val res = response.use { r ->
                        if (!r.isSuccessful) UrlFetchResult.Failed(trf("HTTP %s", r.code))
                        else runCatching {
                            val src = r.body?.source() ?: return@runCatching UrlFetchResult.Ok("")
                            src.request(MAX_URL_BYTES)
                            UrlFetchResult.Ok(src.buffer.readUtf8(minOf(src.buffer.size, MAX_URL_BYTES)).trim())
                        }.getOrElse { UrlFetchResult.Failed(tr("Couldn't read response")) }
                    }
                    if (cont.isActive) cont.resume(res)
                }
            })
        }
    }
}
