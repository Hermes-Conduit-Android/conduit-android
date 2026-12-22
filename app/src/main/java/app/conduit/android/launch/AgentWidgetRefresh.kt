package app.conduit.android.launch

import android.content.Context
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.Connection
import app.conduit.android.data.tr
import app.conduit.android.net.SocketState
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import java.io.IOException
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * One-shot prompts for agent-built widgets: a fresh session on the signed-in
 * dashboard, the prompt sent, and the reply read back from the saved
 * transcript (the same route Send to Hermes uses). The session stays in the
 * chat list, titled by the widget, so the user can see what the widget asked.
 *
 * Callers check [AgentWidgetLogic.ownsDashboard] and reserve the call
 * ([AgentWidgetStore.reserveCall]) first; this only talks to the server.
 */
object AgentWidgetPrompt {
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val REPLY_TIMEOUT_MS = 90_000L
    private const val POLL_MS = 1_500L
    private const val MAX_REPLY_CHARS = 500

    /** The reply, cut to what a widget block can show; null when the agent didn't answer in time. */
    suspend fun run(
        app: ConduitApp,
        prompt: String,
        profile: String,
        title: String,
        dashboardId: String,
        stillOwned: () -> Boolean,
    ): String? =
        runFull(app, prompt, profile, title, dashboardId, stillOwned = stillOwned)?.let { reply ->
            reply.trim().let { if (it.length <= MAX_REPLY_CHARS) it else it.substring(0, MAX_REPLY_CHARS).trimEnd() }
        }

    /**
     * The whole reply, for the widget page's "Tell the agent what to change"
     * (it may carry a new spec). Every request is fenced to the socket
     * generation open on the widget's dashboard, and [stillOwned] is checked
     * before each one, so a dashboard switch during a wait stops the exchange
     * instead of continuing on the new one.
     */
    suspend fun runFull(
        app: ConduitApp,
        prompt: String,
        profile: String,
        title: String,
        dashboardId: String,
        timeoutMs: Long = REPLY_TIMEOUT_MS,
        stillOwned: () -> Boolean,
    ): String? = runFull(
        app.connection,
        app.dashboardRegistry.entry(dashboardId)?.baseUrl,
        prompt,
        profile,
        title,
        timeoutMs,
        stillOwned,
    )

    internal suspend fun runFull(
        connection: Connection,
        baseUrl: String?,
        prompt: String,
        profile: String,
        title: String,
        timeoutMs: Long = REPLY_TIMEOUT_MS,
        stillOwned: () -> Boolean,
    ): String? {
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
        val ids = rpcOrNull { connection.createSession(scope, expectedGeneration = gen) } ?: return null
        val live = ids.live?.ifBlank { null } ?: return null
        if (!bound()) return null
        rpcOrNull { connection.renameSession(live, title.take(60), scope, expectedGeneration = gen) }
        if (!bound()) return null
        if (rpcOrNull { connection.sendPromptResult(live, prompt, scope, expectedGeneration = gen); Unit } == null) return null
        val stored = ids.stored.ifBlank { live }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            if (!bound()) return null
            val reply = latestAssistantReply(connection, stored, profile, baseUrl)
            if (!bound()) return null
            if (reply != null) return reply
        }
        return null
    }

    private suspend fun latestAssistantReply(
        connection: Connection,
        sessionId: String,
        profile: String,
        dashboardScope: String,
    ): String? {
        val response = rpcOrNull {
            connection.sessionMessages(
                sessionId,
                profile,
                listOf("limit" to "20", "order" to "latest", "include_compacted" to "true", "inline_images" to "false"),
                dashboardScope = dashboardScope,
            )
        } ?: return null
        val rows = (response["messages"] ?: response["data"] ?: response["_array"]) as? JsonArray ?: return null
        val messages = Parse.transcript(rows)
        return messages.lastOrNull { it.role == Role.Assistant && it.text.trim().isNotEmpty() }?.text?.trim()
    }
}

/**
 * Runs one RPC, returning null on failure. A timeout from the call itself is a
 * failed call; a timeout that cancelled our caller still propagates.
 */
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

/** Resolves every binding of a widget and redraws its placements. */
object AgentWidgetRefresh {
    private const val MAX_URL_BYTES = 4096L
    private const val URL_TIMEOUT_S = 15L

    /**
     * URL bindings are agent-supplied, so they get their own client: no
     * Cloudflare Access interceptor (the dashboard's service token must never
     * ride along), no redirects (a 3xx can't bounce the request elsewhere),
     * and a hard time limit.
     */
    private val urlClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(URL_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Refreshes one widget, or (a periodic sweep, [widgetId] null) every
     * placed widget whose own interval has passed. Widgets saved on another
     * dashboard are left alone.
     */
    suspend fun refresh(context: Context, app: ConduitApp, widgetId: String? = null) {
        try {
            val now = System.currentTimeMillis()
            val records = AgentWidgetStore.all(context).filter { record ->
                if (widgetId != null) record.id == widgetId
                else record.appWidgetId != null && AgentWidgetLogic.isDue(record.spec, record.state, now)
            }
            for (record in records) {
                if (!owned(app, record)) continue
                val result = resolve(context, app, record)
                // The dashboard may have switched, or the spec been edited, while
                // we waited on the network: only commit to the record we resolved.
                if (!owned(app, record)) continue
                AgentWidgetStore.update(context, record.id, record.nonce) { latest ->
                    if (latest.spec != record.spec || latest.dashboardId != record.dashboardId) return@update latest
                    latest.copy(
                        state = latest.state.copy(
                            values = latest.state.values + result.values,
                            items = latest.state.items + result.items,
                            error = result.error,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
                AgentWidgetProvider.refreshRecord(context, record.id)
            }
        } finally {
            if (widgetId != null) AgentWidgetStore.noteRefreshFinished(widgetId)
        }
    }

    internal fun owned(app: ConduitApp, record: AgentWidgetRecord): Boolean =
        AgentWidgetLogic.ownsDashboard(record.dashboardId, app.dashboardRegistry.activeId())

    private class Resolved {
        val values = mutableMapOf<String, String>()
        val items = mutableMapOf<String, List<String>>()
        var error: String? = null

        fun put(block: AgentWidgetBlock, text: String) {
            if (block is AgentWidgetBlock.ListBlock) items[block.id] = AgentWidgetLogic.asItems(text)
            else values[block.id] = text
        }
    }

    private suspend fun resolve(context: Context, app: ConduitApp, record: AgentWidgetRecord): Resolved {
        val out = Resolved()
        for (block in record.spec.blocks) {
            val binding = when (block) {
                is AgentWidgetBlock.Text -> block.binding
                is AgentWidgetBlock.ListBlock -> block.binding
                else -> null
            } ?: continue
            if (!owned(app, record)) break // the dashboard switched mid-refresh: no further requests
            try {
                when (binding) {
                    is AgentWidgetBinding.Prompt -> {
                        if (!AgentWidgetStore.reserveCall(context, record.id, record.nonce)) {
                            out.put(block, tr("Daily limit reached"))
                            continue
                        }
                        AgentWidgetPrompt.run(app, binding.prompt, record.profile, record.spec.title, record.dashboardId) {
                            owned(app, record)
                        }?.let { out.put(block, it) }
                    }
                    is AgentWidgetBinding.Cron -> cronValue(app, binding.job, record.profile)?.let { out.put(block, it) }
                    AgentWidgetBinding.Pulse -> pulseValue(app)?.let { out.put(block, it) }
                    is AgentWidgetBinding.Url -> urlValue(binding.url)?.let { out.put(block, it) }
                    AgentWidgetBinding.Local -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                out.error = t.message?.take(120) ?: t.javaClass.simpleName
            }
        }
        return out
    }

    private suspend fun cronValue(app: ConduitApp, job: String, profile: String): String? {
        val api = app.connection.cronApi()
        val jobs = api.jobs(profile)
        val match = jobs.firstOrNull { it.id == job } ?: jobs.firstOrNull { it.name?.trim().equals(job.trim(), ignoreCase = true) }
            ?: return null
        val run = api.runs(match.id, profile).firstOrNull() ?: return tr("No runs yet")
        val body = run.preview?.trim()?.takeIf { it.isNotEmpty() } ?: run.title?.trim()?.takeIf { it.isNotEmpty() }
        return listOfNotNull(run.timeLabel().takeIf { it.isNotEmpty() }, body).joinToString(" · ")
    }

    private suspend fun pulseValue(app: ConduitApp): String? {
        val page = app.connection.pulseApi().feed(proposals = false, looks = false)
        val card = page.cards.firstOrNull() ?: return tr("Nothing new")
        return card.title.trim().ifEmpty { card.quote.trim() }.ifEmpty { card.news.trim() }.takeIf { it.isNotEmpty() }
    }

    /** Reads at most [MAX_URL_BYTES] of the body; the call is cancelled with the refresh. */
    private suspend fun urlValue(url: String): String? {
        val request = runCatching { Request.Builder().url(url).build() }.getOrNull() ?: return null
        val body = suspendCancellableCoroutine<String?> { cont ->
            val call = urlClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val text = response.use { r ->
                        if (!r.isSuccessful) return@use null
                        runCatching { boundedText(r) }.getOrNull()
                    }
                    if (cont.isActive) cont.resume(text)
                }
            })
        } ?: return null
        val json = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        val picked = (json?.get("text") as? JsonPrimitive)?.contentOrNull
            ?: (json?.get("value") as? JsonPrimitive)?.contentOrNull
        return (picked ?: body).trim().takeIf { it.isNotEmpty() }
    }

    private fun boundedText(response: Response): String {
        val source = response.body?.source() ?: return ""
        source.request(MAX_URL_BYTES)
        val buffer = source.buffer
        return buffer.readUtf8(minOf(buffer.size, MAX_URL_BYTES)).trim()
    }
}
