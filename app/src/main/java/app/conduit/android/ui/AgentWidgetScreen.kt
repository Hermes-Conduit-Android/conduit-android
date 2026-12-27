package app.conduit.android.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.AgentWidgetJobService
import app.conduit.android.launch.AgentWidgetPrompt
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.ui.cards.AgentWidgetBlocks
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.launch

/**
 * One agent-built widget's page (#365): a preview, a "Tell the agent what to
 * change" box (the agent replies with an updated ```conduit-widget spec),
 * the permissions the widget uses, and Delete. Opened from the chat card,
 * the widget's title, or `conduit://widget-agent/<id>`.
 */
@Composable
fun AgentWidgetScreen(widgetId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val scope = rememberCoroutineScope()
    // Re-read on every store change, so a refresh or an edit shows up here at once.
    val revision by AgentWidgetStore.revision.collectAsState()
    val current = remember(widgetId, revision) { AgentWidgetStore.get(context, widgetId) }
    var changeText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var refreshAsked by remember { mutableStateOf(0L) }
    var refreshSeqAtAsk by remember { mutableStateOf<Long?>(null) }
    // The agent's proposed edit waits here until the user has seen what it would do.
    var proposed by remember { mutableStateOf<AgentWidgetSpec?>(null) }
    val refreshFinished by AgentWidgetStore.refreshFinished.collectAsState()
    val refreshSeq = refreshFinished[widgetId]
    LaunchedEffect(refreshSeq) {
        val asked = refreshAsked
        if (asked > 0L && refreshSeq != null && refreshSeq != refreshSeqAtAsk) {
            refreshAsked = 0L
            refreshSeqAtAsk = null
            val latest = AgentWidgetStore.get(context, widgetId)
            val owned = app != null && latest != null &&
                AgentWidgetLogic.ownsDashboard(latest.dashboardId, app.dashboardRegistry.activeId())
            status = refreshStatus(asked, latest, owned)
        }
    }
    if (current == null) {
        InfoPage(tr("Widget"), onBack) {
            Footnote(tr("This widget was deleted."))
        }
        return
    }
    val notice = if (current.spec.health.isNotEmpty()) healthNotice(context) else null
    var access by remember(widgetId) { mutableStateOf(false) }
    if (access && current.spec.health.isNotEmpty() && notice == null) {
        AgentWidgetHealthDialog(current) { access = false }
    }
    val title = current.shown(android.text.format.DateFormat.getTimeFormat(context)).title
    InfoPage(title, onBack) {
        InfoSection(tr("Preview")) {
            AgentWidgetBlocks(current)
            Footnote(tr("This is what the home-screen widget shows. Counters and buttons work on the widget itself."))
        }
        InfoSection(tr("Tell the agent what to change")) {
            OutlinedTextField(
                value = changeText,
                onValueChange = { changeText = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                placeholder = { Text(tr("e.g. Show my next meeting instead")) },
            )
            ConduitAccentButton(
                label = if (busy) tr("Asking…") else tr("Send to agent"),
                enabled = !busy && changeText.isNotBlank(),
                onClick = {
                    val request = changeText.trim()
                    scope.launch {
                        busy = true
                        status = null
                        if (app == null) {
                            status = tr("Not connected.")
                            busy = false
                            return@launch
                        }
                        // The spec only ever goes to the dashboard it was saved on, and counts as a call.
                        if (!AgentWidgetLogic.ownsDashboard(current.dashboardId, app.dashboardRegistry.activeId())) {
                            status = tr("Switch to this widget's dashboard to change it.")
                            busy = false
                            return@launch
                        }
                        if (!AgentWidgetStore.reserveCall(context, current.id, current.nonce)) {
                            status = tr("Daily limit reached")
                            busy = false
                            return@launch
                        }
                        val specJson = AgentWidgetParse.toJson(current.spec).toString()
                        val prompt = "Here is my Conduit home-screen widget spec:\n\n" +
                            "```json\n$specJson\n```\n\n" +
                            "Change it: $request\n\n" +
                            "Reply with the full updated spec in a ```${AgentWidgetSpec.FENCE_LANGUAGE} code block, " +
                            "keeping the id \"${current.id}\"."
                        fun owned() = AgentWidgetLogic.ownsDashboard(current.dashboardId, app.dashboardRegistry.activeId())
                        val reply = AgentWidgetPrompt.runFull(
                            app,
                            prompt,
                            current.profile,
                            current.chatTitle,
                            current.dashboardId,
                            stillOwned = ::owned,
                        )
                        val updated = reply?.let { AgentWidgetParse.fromMarkdown(it) }
                        val stillOwned = owned()
                        if (updated != null && stillOwned) {
                            proposed = updated.copy(id = current.id)
                            status = null
                        } else {
                            status = when {
                                !stillOwned -> tr("Switch to this widget's dashboard to change it.")
                                reply == null -> tr("The agent didn't answer in time.")
                                else -> tr("The agent's reply didn't include a widget spec.")
                            }
                        }
                        busy = false
                    }
                },
            )
            status?.let { Footnote(it) }
        }
        proposed?.let { next ->
            // Nothing the agent proposed runs until the user applies it: new
            // prompts and URLs are listed here first, like on the chat card.
            InfoSection(tr("Proposed change")) {
                AgentWidgetBlocks(current.copy(id = "", spec = next,
                    state = AgentWidgetLogic.carryState(current.spec, next, current.state)))
                Footnote(tr("What this widget does:"))
                for (line in permissions(next, current.spec)) {
                    Text(text = "• $line", color = ConduitColors.TextPrimary)
                }
                ConduitAccentButton(
                    label = tr("Apply changes"),
                    onClick = {
                        if (AgentWidgetStore.get(context, current.id)?.nonce == current.nonce) {
                            AgentWidgetStore.updateSpec(context, current.id, next)
                            AgentWidgetProvider.refreshRecord(context, current.id)
                            AgentWidgetJobService.schedulePeriodic(context)
                            AgentWidgetJobService.refreshNow(context, current.id)
                            changeText = ""
                            status = tr("Updated.")
                        }
                        proposed = null
                    },
                )
                ConduitAccentButton(
                    label = tr("Discard"),
                    style = AccentButtonStyle.TONAL,
                    onClick = { proposed = null },
                )
            }
        }
        InfoSection(tr("Permissions")) {
            val lines = permissions(current.spec)
            for (line in lines) {
                Text(text = line, color = ConduitColors.TextPrimary)
            }
            if (notice != null) Footnote(notice)
            else if (current.spec.health.isNotEmpty()) {
                ConduitAccentButton(label = tr("Widget health access"), onClick = { access = true })
            }
            val today = AgentWidgetLogic.today()
            val used = AgentWidgetLogic.callsToday(current.state, today)
            Footnote(trf("%s of %s agent calls used today", used, AgentWidgetLogic.DAILY_CALL_CAP))
        }
        InfoSection(tr("Widget")) {
            ConduitAccentButton(
                label = tr("Refresh now"),
                style = AccentButtonStyle.TONAL,
                onClick = {
                    if (current.spec.health.isEmpty() && app != null && !AgentWidgetLogic.ownsDashboard(current.dashboardId, app.dashboardRegistry.activeId())) {
                        status = tr("Switch to this widget's dashboard to change it.")
                    } else {
                        refreshSeqAtAsk = AgentWidgetStore.refreshFinished.value[widgetId]
                        refreshAsked = System.currentTimeMillis()
                        AgentWidgetJobService.refreshNow(context, current.id, manual = true)
                        status = tr("Refreshing…")
                    }
                },
            )
            ConduitAccentButton(
                label = tr("Delete widget"),
                style = AccentButtonStyle.DESTRUCTIVE,
                onClick = {
                    AgentWidgetStore.delete(context, current.id)
                    AgentWidgetProvider.refreshAll(context)
                    onBack()
                },
            )
        }
    }
}

/** What the page says once a requested refresh ends, whether or not it could commit a result. */
internal fun refreshStatus(asked: Long, latest: AgentWidgetRecord?, owned: Boolean): String? = when {
    latest == null -> null
    latest.spec.health.isNotEmpty() -> {
        val health = latest.state.health
        val totals = when (health?.totals?.values?.count { it.at >= asked } ?: 0) {
            0 -> tr("Health totals couldn't update.")
            latest.spec.health.size -> tr("Health totals updated.")
            else -> tr("Some health totals updated.")
        }
        when {
            !latest.spec.hasBinding -> totals
            latest.state.updatedAt < asked -> trf("%s The rest of the widget couldn't refresh.", totals)
            latest.state.error != null -> trf("%s %s", totals, latest.state.error)
            else -> trf("%s The rest of the widget refreshed.", totals)
        }
    }
    latest.state.updatedAt >= asked -> latest.state.error ?: tr("Updated.")
    !owned -> tr("Switch to this widget's dashboard to refresh it.")
    else -> latest.state.error ?: tr("Refresh didn't finish — check the widget.")
}

/** What the widget may do, in the user's words: one line per binding and action. */
internal fun permissions(spec: AgentWidgetSpec, previous: AgentWidgetSpec? = null): List<String> = buildList {
    if (spec.tap != null) add(spec.tap.label)
    else if (previous?.tap != null) add(tr("Tap opens widget settings"))
    if (spec.health.isNotEmpty()) add(spec.healthDisclosure())
    for (name in listOfNotNull(spec.maxAge?.picture, spec.maxAge?.pictureWide).distinct()) {
        if (name !in spec.pictures) add(trf("Unknown picture \"%s\"", name))
    }
    val folders = spec.pictures.values.distinct().groupBy { it.substringBeforeLast('/') + "/" }
    for ((folder, paths) in folders) {
        if (paths.size == 1) add(trf("Reads dashboard picture \"%s\"", paths.single()))
        else add(trf("Reads %s pictures from the dashboard folder \"%s\": %s",
            paths.size, folder, paths.joinToString { it.substringAfterLast('/') }))
    }
    if (spec.chat) add(tr("Opens Bot Chat"))
    spec.binding?.let { add(bindingLine(it)) }
    for (block in spec.blocks) {
        val binding = when (block) {
            is AgentWidgetBlock.Text -> block.binding
            is AgentWidgetBlock.ListBlock -> block.binding
            else -> null
        }
        binding?.let { add(bindingLine(it)) }
        when (block) {
            is AgentWidgetBlock.Repeat -> block.buttons.forEach {
                val itemLabel = AgentWidgetLogic.PATH.matches(it.label)
                val line = actionLine(it.label, it.action, itemLabel)
                if (!itemLabel || line !in this) add(line)
            }
            is AgentWidgetBlock.Button -> add(actionLine(block.label, block.action))
            is AgentWidgetBlock.Counter -> add(trf("Counter \"%s\" is kept on this phone", block.label))
            is AgentWidgetBlock.Input -> add(tr("The text box opens this page to ask your agent"))
            else -> Unit
        }
    }
}.ifEmpty { listOf(tr("Shows the values written in its spec; no network access.")) }

private fun bindingLine(binding: AgentWidgetBinding): String = when (binding) {
    is AgentWidgetBinding.Prompt -> tr("Asks your agent: ") + binding.prompt.take(120)
    is AgentWidgetBinding.Cron -> trf("Reads the cron job \"%s\"", binding.job)
    AgentWidgetBinding.Pulse -> tr("Reads the Pulse feed")
    is AgentWidgetBinding.Url -> tr("Reads ") + binding.url
    is AgentWidgetBinding.Page -> trf("Reads Live Page \"%s\"", binding.page)
    AgentWidgetBinding.Local -> tr("Keeps its state on this phone")
}

private fun actionLine(label: String, action: AgentWidgetAction, itemLabel: Boolean = false): String = when (action) {
    is AgentWidgetAction.Prompt -> trf("Button \"%s\" asks your agent: %s", label, action.prompt.take(120))
    is AgentWidgetAction.Page -> if (itemLabel) {
        trf("Item buttons can save to Live Page \"%s\"", action.page)
    } else trf("Button \"%s\" saves to Live Page \"%s\"", label, action.page)
    AgentWidgetAction.Refresh -> trf("Button \"%s\" refreshes the widget", label)
    is AgentWidgetAction.Open -> trf("Button \"%s\" opens %s", label, action.url)
} + if (action.confirm != null) " " + tr("(asks for a second tap)") else ""
