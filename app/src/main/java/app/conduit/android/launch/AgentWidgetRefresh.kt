package app.conduit.android.launch

import android.content.Context
import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetHealth
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.Connection
import app.conduit.android.data.CronParse
import app.conduit.android.data.PagesApi
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.health.HealthAvailability
import app.conduit.android.health.HealthConnectSource
import app.conduit.android.health.HealthController
import app.conduit.android.net.SocketState
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.net.runCatchingDashboard
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import app.conduit.android.proto.SilenceMarkers
import java.io.IOException
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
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
 * transcript (the same route Send to Hermes uses). What the user asks for (a
 * button, an edit) stays in the chat list, titled by the widget; a refresh
 * runs in a hidden session, or the list would gain a chat every half hour.
 *
 * Callers check [AgentWidgetLogic.ownsDashboard] and reserve the call
 * ([AgentWidgetStore.reserveCall]) first; this only talks to the server.
 */
object AgentWidgetPrompt {
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val REPLY_TIMEOUT_MS = 90_000L
    private const val POLL_MS = 1_500L
    private val TURN_ROLES = setOf("user", "assistant", "tool")

    /**
     * Notes Hermes writes between turns as user rows. The other kinds usually start a turn, so an answer is
     * still to come; the ones that don't carry a `completion_note`.
     */
    private val NOTE_KINDS = setOf("internal_notification", "model_switch", "personality_switch")

    /**
     * How those notes start when they were saved without a kind (Hermes may send them as "hidden"). They end
     * with "]", unless Hermes joined the user's next message to them. Its other `[System: …]` rows tell the
     * agent to go on, so the reply before them is only a part.
     */
    private val NOTE_STARTS = listOf(
        "[System: The active model for this chat has changed to ",
        "[System: The user has changed the assistant's personality.",
        "[System: The user has cleared the personality overlay.",
    )

    /**
     * The agent's whole reply, or null when it didn't answer in time. Every request is fenced to the socket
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
        hidden: Boolean = false,
        stillOwned: () -> Boolean,
    ): String? = runFull(
        app.connection,
        app.dashboardRegistry.entry(dashboardId)?.baseUrl,
        prompt,
        profile,
        title,
        hidden = hidden,
        stillOwned = stillOwned,
    )

    internal suspend fun runFull(
        connection: Connection,
        baseUrl: String?,
        prompt: String,
        profile: String,
        title: String,
        timeoutMs: Long = REPLY_TIMEOUT_MS,
        hidden: Boolean = false,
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
        val ids = rpcOrNull { connection.createSession(scope, expectedGeneration = gen, hidden = hidden) } ?: return null
        val live = ids.live?.ifBlank { null } ?: return null
        if (!bound()) return null
        // Hermes knows a bot's own chat by its title, so a widget's never stands bare.
        val chatTitle = if (title.isEmpty()) tr("Widget") else tr("Widget") + ": " + title
        rpcOrNull { connection.renameSession(live, chatTitle.take(60), scope, expectedGeneration = gen) }
        if (!bound()) return null
        if (rpcOrNull { connection.sendPromptResult(live, prompt, scope, expectedGeneration = gen); Unit } == null) return null
        val stored = ids.stored.ifBlank { live }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            if (!bound()) return null
            // Someone who tapped a button should read that the turn failed; a refresh must not show it as a value.
            val reply = rpcOrNull { lastReply(connection, stored, profile, baseUrl, failureNotice = !hidden) }
            if (!bound()) return null
            if (reply != null) return reply
        }
        return null
    }

    /** The agent's final reply in a saved chat, or null while there is none: what it says before a tool call isn't it. */
    internal suspend fun lastReply(
        connection: Connection,
        sessionId: String,
        profile: String,
        dashboardScope: String,
        failureNotice: Boolean = false,
    ): String? {
        val response = connection.sessionMessages(
            sessionId,
            profile,
            listOf("limit" to "20", "order" to "latest", "include_compacted" to "true", "inline_images" to "false"),
            dashboardScope = dashboardScope,
        )
        val rows = (response["messages"] ?: response["data"] ?: response["_array"]) as? JsonArray ?: return null
        val last = rows.filterIsInstance<JsonObject>().lastOrNull { it.text("role") in TURN_ROLES && !isNote(it) } ?: return null
        if (last.text("role") != "assistant" || (last["tool_calls"] as? JsonArray).orEmpty().isNotEmpty()) return null
        // Hermes closes a turn that failed with a row of its own, which isn't the agent's answer.
        if (last.text("display_kind") == "failed_turn" && !failureNotice) return null
        return Parse.transcript(JsonArray(listOf(last))).lastOrNull { it.role == Role.Assistant }?.text?.trim()?.ifEmpty { null }
    }

    private fun isNote(row: JsonObject): Boolean {
        if (row.text("role") != "user") return false
        val text = row.text("content").orEmpty().trim()
        return (NOTE_STARTS.any(text::startsWith) && text.endsWith("]")) ||
            Parse.displayMetadata(row["display_metadata"])?.get("completion_note") is JsonArray ||
            Parse.transcript(JsonArray(listOf(row))).any { it.displayKind in NOTE_KINDS }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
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
    private const val MAX_URL_BYTES = AgentWidgetParse.MAX_DATA.toLong()
    private const val URL_TIMEOUT_S = 15L
    private const val MAX_ERROR = 200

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

    internal suspend fun healthPermissions(context: Context): Set<String>? =
        if (HealthController.readAvailability(context) == HealthAvailability.AVAILABLE)
            HealthController.readGrantedPermissions(context) else null

    internal suspend fun readHealth(
        context: Context, record: AgentWidgetRecord, foreground: Boolean, permissions: Set<String>?,
    ): AgentWidgetHealth {
        val granted = permissions?.let { grants ->
            record.spec.health.filterTo(mutableSetOf()) { HealthConnectSource.readPermission(it.metric) in grants }
        }
        val allowed = foreground || HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in permissions.orEmpty()
        val source = if (allowed && permissions != null) HealthConnectSource(context) else null
        return AgentWidgetHealth.read(record, granted, source, System.currentTimeMillis(), ZoneId.systemDefault())
    }

    internal fun saveHealth(context: Context, record: AgentWidgetRecord, health: AgentWidgetHealth) {
        AgentWidgetStore.update(context, record.id, record.nonce) { latest ->
            if (latest.spec.health != record.spec.health || latest.spec.healthApps != record.spec.healthApps ||
                latest.state.health != record.state.health) latest
            else latest.copy(state = latest.state.copy(health = health))
        }
        AgentWidgetProvider.refreshRecord(context, record.id)
    }

    suspend fun refresh(
        context: Context, app: ConduitApp, widgetId: String? = null, manual: Boolean = false,
        online: Boolean = true, unlock: Boolean = false, nonce: String? = null, keepError: String? = null, pageOnly: Boolean = false,
        local: suspend (AgentWidgetRecord) -> AgentWidgetHealth = {
            readHealth(context, it, app.isMainAppInForeground(), healthPermissions(context))
        },
    ) {
        // The tapped widget is gone: whatever has its id now hears nothing of this refresh.
        fun replaced() = nonce != null && AgentWidgetStore.get(context, widgetId.orEmpty())?.nonce != nonce
        if (replaced()) return
        try {
            val now = System.currentTimeMillis()
            val records = AgentWidgetStore.all(context).filter { record ->
                if (widgetId != null) record.id == widgetId && (nonce == null || record.nonce == nonce)
                else record.placements.isNotEmpty()
            }
            // Read every due local total before waiting on any dashboard.
            for (record in records) {
                if (record.spec.health.isEmpty() || app.appLock.locked.value) continue
                val previous = record.state.health
                if (!manual && previous?.due(record.spec.refreshMinutes, now, ZoneId.systemDefault()) == false) continue
                val health = rpcOrNull { local(record) } ?: continue
                if (app.appLock.locked.value) return
                saveHealth(context, record, health)
            }
            if (!online) return
            for (record in records) {
                val due = widgetId != null || AgentWidgetLogic.isDue(record.spec, record.state, now)
                if (!due && record.state.reread == 0L) continue
                // One that isn't due yet but owes its page a read after a save gets only that.
                val readPageOnly = pageOnly || !due
                // An edit can swap the page for a prompt before a queued page-only refresh runs.
                if ((unlock || readPageOnly) && record.spec.binding !is AgentWidgetBinding.Page) continue
                if (!canRefresh(app, record)) continue
                val result = resolve(context, app, record, readPageOnly)
                // Blocks a page-only refresh left out are still due when they were, and any error may be theirs.
                val partial = readPageOnly && record.spec.blocks.any { source(it) != null }
                // The dashboard may have switched, or the spec been edited, while
                // we waited on the network: only commit to the record we resolved.
                if (!canRefresh(app, record)) continue
                val saved = AgentWidgetStore.update(context, record.id, record.nonce) { latest ->
                    if (latest.spec != record.spec || latest.dashboardId != record.dashboardId) return@update latest
                    val data = result.data?.let { AgentWidgetLogic.keepOffers(latest, it) }
                    latest.copy(
                        state = latest.state.copy(
                            values = latest.state.values + result.values,
                            items = latest.state.items + result.items,
                            data = data ?: latest.state.data,
                            // Not for a save that finished while the page was being read.
                            reread = if (data != null && latest.state.reread == record.state.reread) 0L else latest.state.reread,
                            hidden = if (data == null || latest.state.hidden.isEmpty()) latest.state.hidden else {
                                val listed = AgentWidgetLogic.listedKeys(record.spec, data)
                                latest.state.hidden.filter { (key, until) -> key in listed && until > now }
                            },
                            error = latest.state.error?.takeIf { it != record.state.error || it == keepError || partial } ?: result.error,
                            updatedAt = if (result.error == null && !partial) System.currentTimeMillis() else latest.state.updatedAt,
                            triedAt = if (partial) latest.state.triedAt else System.currentTimeMillis(),
                        ),
                    )
                } ?: continue
                if (saved.spec != record.spec) continue
                AgentWidgetProvider.refreshRecord(context, record.id)
                if (AgentWidgetPictures.fetch(context, app, saved, manual)) {
                    AgentWidgetProvider.refreshRecord(context, saved.id)
                }
            }
        } finally {
            if (widgetId != null && !replaced()) {
                AgentWidgetStore.noteRefreshFinished(widgetId)
                AgentWidgetJobService.refreshed(context.applicationContext, widgetId)
            }
        }
    }

    internal fun owned(app: ConduitApp, record: AgentWidgetRecord): Boolean =
        AgentWidgetLogic.ownsDashboard(record.dashboardId, app.dashboardRegistry.activeId())

    private fun canRefresh(app: ConduitApp, record: AgentWidgetRecord) =
        owned(app, record) && (record.spec.binding !is AgentWidgetBinding.Page || !app.appLock.locked.value)

    internal fun pageAccessError(app: ConduitApp, record: AgentWidgetRecord) =
        if (app.dashboardRegistry.entry(record.dashboardId)?.signedIn != true) tr("Sign in to this widget's dashboard")
        else tr("Switch to this widget's dashboard and profile")

    internal fun pages(app: ConduitApp, record: AgentWidgetRecord, readOnly: Boolean = false): PagesApi? =
        dashboard(app, record, readOnly)?.let { app.connection.pagesApi(record.profile, it) }

    internal fun dashboard(app: ConduitApp, record: AgentWidgetRecord, readOnly: Boolean = false): String? {
        val active = app.dashboardRegistry.active() ?: return null
        if (app.appLock.locked.value || !active.signedIn || !AgentWidgetLogic.ownsDashboard(record.dashboardId, active.id) ||
            (!readOnly && active.profile.ifBlank { "default" } != record.profile) ||
            app.connection.savedCredentials()?.profile?.ifBlank { "default" } != active.profile.ifBlank { "default" }
        ) return null
        return active.baseUrl
    }

    /** What one refresh found. A source that failed leaves its last values alone and says why in [error]. */
    private class Resolved {
        val values = mutableMapOf<String, String>()
        val items = mutableMapOf<String, List<String>>()
        var data: JsonObject? = null
        var error: String? = null

        fun put(block: AgentWidgetBlock, text: String) {
            if (text.isBlank()) return
            if (block is AgentWidgetBlock.ListBlock) items[block.id] = AgentWidgetLogic.asItems(text)
            else values[block.id] = text.take(AgentWidgetParse.MAX_VALUE).trimEnd()
        }
    }

    private fun source(block: AgentWidgetBlock): AgentWidgetBinding? = when (block) {
        is AgentWidgetBlock.Text -> block.binding
        is AgentWidgetBlock.ListBlock -> block.binding
        else -> null
    }

    private suspend fun resolve(context: Context, app: ConduitApp, record: AgentWidgetRecord, pageOnly: Boolean): Resolved {
        val out = Resolved()
        suspend fun read(binding: AgentWidgetBinding, use: (String) -> Unit) {
            if (!owned(app, record)) return // the dashboard switched mid-refresh: no further requests
            runCatchingDashboard { answer(context, app, record, binding)?.let(use) }
                .onFailure { out.error = dashboardErrorMessage(it).take(MAX_ERROR) }
        }
        record.spec.binding?.let { binding ->
            val asked = (binding as? AgentWidgetBinding.Prompt)?.let { it.copy(prompt = AgentWidgetLogic.dataPrompt(record.spec, it.prompt)) }
            read(asked ?: binding) {
                out.data = AgentWidgetParse.data(it)
                    ?: throw IOException(tr("The answer didn't fit this widget. Refresh to try again."))
            }
        }
        if (pageOnly) return out
        for (block in record.spec.blocks) {
            val binding = source(block) ?: continue
            read(binding) { out.put(block, if (binding is AgentWidgetBinding.Url) urlText(it) else it) }
        }
        return out
    }

    /** What a binding's source says now, or null when it has nothing to say. */
    private suspend fun answer(context: Context, app: ConduitApp, record: AgentWidgetRecord, binding: AgentWidgetBinding): String? =
        when (binding) {
            is AgentWidgetBinding.Prompt -> {
                if (!AgentWidgetStore.reserveCall(context, record.id, record.nonce)) throw IOException(tr("Daily limit reached"))
                AgentWidgetPrompt.runFull(
                    app, binding.prompt, record.profile, record.chatTitle, record.dashboardId, hidden = true,
                ) { owned(app, record) } ?: throw IOException(tr("The agent didn't answer in time. Refresh to try again."))
            }
            is AgentWidgetBinding.Cron ->
                app.dashboardRegistry.entry(record.dashboardId)?.baseUrl
                    ?.let { cronOutput(app.connection, it, binding.job, record.profile) }
            AgentWidgetBinding.Pulse -> pulseValue(app)
            is AgentWidgetBinding.Url -> urlBody(binding.url)
            is AgentWidgetBinding.Page -> (pages(app, record, readOnly = true) ?: throw IOException(pageAccessError(app, record)))
                .data(binding.page).let { AgentWidgetLogic.pageData(record.spec, it) }.toString()
            AgentWidgetBinding.Local -> null
        }

    /** The newest finished run of [job] that said something: what its script printed, or the agent's last reply. */
    internal suspend fun cronOutput(connection: Connection, baseUrl: String, job: String, profile: String): String {
        val api = connection.cronApi()
        val jobs = api.jobs(profile)
        val match = jobs.firstOrNull { it.id == job } ?: jobs.firstOrNull { it.name?.trim().equals(job.trim(), ignoreCase = true) }
            ?: throw IOException(trf("No scheduled job is named “%s”. Open the widget to change it.", job))
        val runs = api.runs(match.id, profile).filterNot { it.isActive }.ifEmpty { throw IOException(tr("The job hasn't run yet. Run it in Scheduled Jobs.")) }
        var home: String? = null
        return runs.firstNotNullOfOrNull { run ->
            val document = if (run.opensChat) null
            else api.scriptDocument(run, home ?: api.profileHome(profile).also { home = it }, profile)
            if (run.failed || document?.let(CronParse::scriptFailed) == true) {
                if (run === runs.first()) throw IOException(tr("The job's last run failed. Check it in Scheduled Jobs."))
                return@firstNotNullOfOrNull null
            }
            val said = if (run.opensChat) AgentWidgetPrompt.lastReply(connection, run.id, profile, baseUrl) else document?.let(CronParse::scriptOutput)
            said?.let(SilenceMarkers::shown)?.ifBlank { null }
        } ?: throw IOException(tr("The job's last runs said nothing. Check it in Scheduled Jobs."))
    }

    private suspend fun pulseValue(app: ConduitApp): String? {
        val page = app.connection.pulseApi().feed(proposals = false, looks = false)
        val card = page.cards.firstOrNull() ?: return tr("Nothing new")
        return card.title.trim().ifEmpty { card.quote.trim() }.ifEmpty { card.news.trim() }.takeIf { it.isNotEmpty() }
    }

    /** Reads at most [MAX_URL_BYTES] of the body; the call is cancelled with the refresh. */
    private suspend fun urlBody(url: String): String {
        val request = Request.Builder().url(url).build()
        return suspendCancellableCoroutine { cont ->
            val call = urlClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val body = runCatching {
                        response.use { if (it.isSuccessful) boundedText(it) else throw IOException("HTTP ${it.code}") }
                    }
                    if (cont.isActive) cont.resumeWith(body)
                }
            })
        }
    }

    /** What a block shows of a URL's body: a JSON object's `text` or `value`, else the body itself. */
    private fun urlText(body: String): String {
        val json = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        return (json?.get("text") as? JsonPrimitive)?.contentOrNull ?: (json?.get("value") as? JsonPrimitive)?.contentOrNull ?: body
    }

    private fun boundedText(response: Response): String {
        val source = response.body?.source() ?: return ""
        source.request(MAX_URL_BYTES)
        val buffer = source.buffer
        return buffer.readUtf8(minOf(buffer.size, MAX_URL_BYTES)).trim()
    }
}
