package app.conduit.android.launch

import android.content.Context
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.net.SocketState
import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Request

/**
 * One-shot prompts for agent-built widgets: a fresh session on the signed-in
 * dashboard, the prompt sent, and the reply read back from the saved
 * transcript (the same route Send to Hermes uses). The session stays in the
 * chat list, titled by the widget, so the user can see what the widget asked.
 */
object AgentWidgetPrompt {
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val REPLY_TIMEOUT_MS = 90_000L
    private const val POLL_MS = 1_500L
    private const val MAX_REPLY_CHARS = 500

    /** The reply, cut to what a widget block can show; null when the agent didn't answer in time. */
    suspend fun run(app: ConduitApp, prompt: String, profile: String, title: String): String? =
        runFull(app, prompt, profile, title)?.let { reply ->
            reply.trim().let { if (it.length <= MAX_REPLY_CHARS) it else it.substring(0, MAX_REPLY_CHARS).trimEnd() }
        }

    /** The whole reply, for the widget page's "Tell the agent what to change" (it may carry a new spec). */
    suspend fun runFull(
        app: ConduitApp,
        prompt: String,
        profile: String,
        title: String,
        timeoutMs: Long = REPLY_TIMEOUT_MS,
    ): String? {
        val connection = app.connection
        val activeProfile = connection.savedCredentials()?.profile?.trim()?.ifEmpty { null } ?: "default"
        val scope = profile.trim().takeIf { it.isNotEmpty() && !it.equals(activeProfile, ignoreCase = true) }
        if (connection.state.value != SocketState.Open) {
            connection.foregrounded()
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connection.state.first { it == SocketState.Open } } ?: return null
        }
        val ids = try {
            connection.createSession(scope)
        } catch (e: TimeoutCancellationException) {
            return null
        } catch (_: Throwable) {
            return null
        }
        val live = ids.live?.ifBlank { null } ?: return null
        runCatching { connection.renameSession(live, title.take(60), scope) }
        try {
            connection.sendPromptResult(live, prompt, scope)
        } catch (_: Throwable) {
            return null
        }
        val stored = ids.stored.ifBlank { live }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            val reply = latestAssistantReply(app, stored, profile)
            if (reply != null) return reply
        }
        return null
    }

    private suspend fun latestAssistantReply(app: ConduitApp, sessionId: String, profile: String): String? {
        val response = try {
            app.connection.sessionMessages(
                sessionId,
                profile,
                listOf("limit" to "20", "order" to "latest", "include_compacted" to "true", "inline_images" to "false"),
            )
        } catch (_: Throwable) {
            return null
        }
        val rows = (response["messages"] ?: response["data"] ?: response["_array"]) as? JsonArray ?: return null
        val messages = Parse.transcript(rows)
        return messages.lastOrNull { it.role == Role.Assistant && it.text.trim().isNotEmpty() }?.text?.trim()
    }
}

/** Resolves every binding of a widget and redraws its placements. */
object AgentWidgetRefresh {
    private const val MAX_URL_BYTES = 4096

    /** Refreshes one widget, or every widget when [widgetId] is null. */
    suspend fun refresh(context: Context, app: ConduitApp, widgetId: String? = null) {
        val records = AgentWidgetStore.all(context).filter { widgetId == null || it.id == widgetId }
        if (records.isEmpty()) return
        val activeDashboard = app.dashboardRegistry.activeId()
        val today = AgentWidgetLogic.today()
        for (record in records) {
            if (record.dashboardId.isNotBlank() && !activeDashboard.isNullOrBlank() &&
                !record.dashboardId.equals(activeDashboard, ignoreCase = true)
            ) continue
            val next = resolve(app, record, today)
            AgentWidgetStore.updateState(context, record.id, next)
            AgentWidgetProvider.refreshRecord(context, record.id)
        }
    }

    private suspend fun resolve(app: ConduitApp, record: AgentWidgetRecord, today: String): AgentWidgetState {
        var state = record.state.copy(error = null)
        val values = state.values.toMutableMap()
        val items = state.items.toMutableMap()
        for (block in record.spec.blocks) {
            val binding = when (block) {
                is AgentWidgetBlock.Text -> block.binding
                is AgentWidgetBlock.ListBlock -> block.binding
                else -> null
            } ?: continue
            try {
                when (binding) {
                    is AgentWidgetBinding.Prompt -> {
                        if (!AgentWidgetLogic.canCall(state, today)) {
                            values[block.id] = tr("Daily limit reached")
                            continue
                        }
                        state = AgentWidgetLogic.recordCall(state, today)
                        val reply = AgentWidgetPrompt.run(app, binding.prompt, record.profile, record.spec.title)
                        if (reply != null) values[block.id] = reply
                    }
                    is AgentWidgetBinding.Cron -> {
                        val text = cronValue(app, binding.job, record.profile)
                        if (text != null) {
                            if (block is AgentWidgetBlock.ListBlock) items[block.id] = text.split('\n').take(6)
                            else values[block.id] = text
                        }
                    }
                    AgentWidgetBinding.Pulse -> {
                        val text = pulseValue(app)
                        if (text != null) values[block.id] = text
                    }
                    is AgentWidgetBinding.Url -> {
                        val text = urlValue(app, binding.url)
                        if (text != null) values[block.id] = text
                    }
                    AgentWidgetBinding.Local -> Unit
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                state = state.copy(error = t.message?.take(120) ?: t.javaClass.simpleName)
            }
        }
        return state.copy(values = values, items = items, updatedAt = System.currentTimeMillis())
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

    private suspend fun urlValue(app: ConduitApp, url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            app.httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string().orEmpty().take(MAX_URL_BYTES).trim()
                val json = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
                val picked = (json?.get("text") as? JsonPrimitive)?.contentOrNull
                    ?: (json?.get("value") as? JsonPrimitive)?.contentOrNull
                (picked ?: body).trim().takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }
}
