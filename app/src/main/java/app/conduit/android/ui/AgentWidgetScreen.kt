package app.conduit.android.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetGuidance
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetRefreshSource
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.AgentWidgetStyle
import app.conduit.android.data.AgentWidgetTheme
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.AgentWidgetJobService
import app.conduit.android.launch.AgentWidgetPrompt
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.launch.AgentWidgetRefresh
import app.conduit.android.launch.AgentWidgetTicker
import app.conduit.android.launch.AgentWidgetWebActivity
import app.conduit.android.ui.cards.AgentWidgetPreviewSurface
import app.conduit.android.ui.cards.WidgetPreviewCallbacks
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.launch

/** One agent-built widget's detail page (#365): interactive preview, theme presets, checklist editor, agent edits, permissions, and lifecycle. */
@Composable
fun AgentWidgetScreen(widgetId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val scope = rememberCoroutineScope()
    val revision by AgentWidgetStore.revision.collectAsState()
    val current = remember(widgetId, revision) { AgentWidgetStore.get(context, widgetId) }
    var changeText by remember { mutableStateOf("") }
    var newTodoDraft by remember { mutableStateOf("") }
    var checklistError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var refreshAsked by remember { mutableStateOf(0L) }
    var refreshSeqAtAsk by remember { mutableStateOf<Long?>(null) }
    var proposed by remember { mutableStateOf<AgentWidgetSpec?>(null) }
    val refreshSeq = AgentWidgetStore.refreshFinished.collectAsState().value[widgetId]

    DisposableEffect(widgetId) {
        AgentWidgetTicker.setInAppPreview(context, widgetId, true)
        onDispose { AgentWidgetTicker.setInAppPreview(context, widgetId, false) }
    }

    LaunchedEffect(refreshSeq) {
        val asked = refreshAsked
        if (asked > 0L && refreshSeq != null && refreshSeq != refreshSeqAtAsk) {
            refreshAsked = 0L; refreshSeqAtAsk = null
            val latest = AgentWidgetStore.get(context, widgetId)
            val owned = app != null && latest != null && AgentWidgetLogic.ownsDashboard(latest.dashboardId, app.dashboardRegistry.activeId())
            status = refreshStatus(asked, latest, owned)
        }
    }
    if (current == null) {
        InfoPage(tr("Widget"), onBack) { Footnote(tr("This widget was deleted.")) }
        return
    }
    val primaryChecklist = current.spec.leafBlocks().filterIsInstance<AgentWidgetBlock.Checklist>().firstOrNull()

    InfoPage(current.spec.title, onBack) {
        InfoSection(tr("Preview")) {
            AgentWidgetPreviewSurface(
                spec = current.spec, record = current,
                callbacks = WidgetPreviewCallbacks(
                    onToggleChecklist = { bId, itemId -> AgentWidgetProvider.toggleChecklistItem(context, current, bId, itemId) },
                    onStepCounter = { bId, delta -> AgentWidgetProvider.stepCounter(context, current, bId, delta) },
                    onFlipToggle = { bId -> AgentWidgetProvider.flipToggle(context, current, bId) },
                    onRunEvent = { ev, ops, loc -> AgentWidgetProvider.dispatchLocalEvent(context, current, ev, ops, loc) },
                    onLaunchHtml = { bId -> AgentWidgetWebActivity.launch(context, current.id, bId) },
                ),
            )
            val activeTheme = current.spec.style?.theme ?: "dark"
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (preset in AgentWidgetTheme.PRESETS) {
                    val selected = activeTheme.equals(preset, ignoreCase = true)
                    val shape = RoundedCornerShape(14.dp)
                    Text(
                        themePresetLabel(preset),
                        color = if (selected) ConduitColors.Accent else ConduitColors.TextSecondary,
                        fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.clip(shape)
                            .background(if (selected) ConduitColors.Accent.copy(alpha = 0.20f) else ConduitColors.CardFill)
                            .border(0.5.dp, if (selected) ConduitColors.Accent.copy(alpha = 0.45f) else ConduitColors.CardStroke, shape)
                            .clickable {
                                val nextStyle = AgentWidgetStyle(
                                    theme = preset,
                                    cornerRadius = current.spec.style?.cornerRadius,
                                    padding = current.spec.style?.padding,
                                    showHeader = current.spec.style?.showHeader,
                                    showFooter = current.spec.style?.showFooter,
                                )
                                AgentWidgetStore.updateSpec(context, current.id, current.spec.copy(style = nextStyle))
                                AgentWidgetProvider.refreshRecord(context, current.id)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            Footnote(tr("Tap a preset above to restyle instantly, or ask your agent below for any custom layout or look."))
        }

        if (primaryChecklist != null) {
            InfoSection(primaryChecklist.label ?: tr("Checklist")) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newTodoDraft,
                        onValueChange = { if (it.length <= 120) { newTodoDraft = it; checklistError = null } },
                        modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text(tr("Add an item…")) },
                    )
                    ConduitAccentButton(
                        label = tr("Add"),
                        enabled = newTodoDraft.isNotBlank(),
                        onClick = {
                            val text = newTodoDraft.trim()
                            var added = false
                            val updated = AgentWidgetStore.updateState(context, current.id, current.nonce) {
                                if (!AgentWidgetLogic.canAddChecklistItem(primaryChecklist, it)) it
                                else {
                                    added = true
                                    AgentWidgetLogic.addChecklistItem(primaryChecklist, it, text)
                                }
                            }
                            if (!added) {
                                checklistError = trf("Checklist is full (%s items max). Clear completed items first.", AgentWidgetParse.MAX_CHECKLIST_ITEMS)
                                return@ConduitAccentButton
                            }
                            newTodoDraft = ""
                            checklistError = null
                            AgentWidgetProvider.refreshRecord(context, current.id)
                            if (updated != null && !primaryChecklist.syncPrompt.isNullOrBlank()) {
                                AgentWidgetJobService.runStateSync(context, updated, primaryChecklist.id, "Added item: $text")
                            }
                        },
                    )
                }
                checklistError?.let { Text(it, color = ConduitColors.Destructive, fontSize = 12.sp) }
                if (AgentWidgetLogic.checklistItems(primaryChecklist, current.state).any { it.done }) {
                    ConduitAccentButton(
                        label = tr("Clear completed"),
                        style = AccentButtonStyle.TONAL,
                        onClick = {
                            val updated = AgentWidgetStore.updateState(context, current.id, current.nonce) {
                                AgentWidgetLogic.clearCompletedChecklist(primaryChecklist, it)
                            }
                            checklistError = null
                            AgentWidgetProvider.refreshRecord(context, current.id)
                            if (updated != null && !primaryChecklist.syncPrompt.isNullOrBlank()) {
                                AgentWidgetJobService.runStateSync(context, updated, primaryChecklist.id, "Cleared completed items")
                            }
                        },
                    )
                }
            }
        }

        InfoSection(tr("Tell the agent what to change")) {
            OutlinedTextField(
                value = changeText, onValueChange = { changeText = it }, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                placeholder = { Text(tr("e.g. Make it transparent black & white, add weather")) },
            )
            ConduitAccentButton(
                label = if (busy) tr("Asking…") else tr("Send to agent"),
                enabled = !busy && changeText.isNotBlank(),
                onClick = {
                    val request = changeText.trim()
                    scope.launch {
                        busy = true; status = null
                        if (app == null) { status = tr("Not connected."); busy = false; return@launch }
                        if (!AgentWidgetLogic.ownsDashboard(current.dashboardId, app.dashboardRegistry.activeId())) {
                            status = tr("Switch to this widget's dashboard to change it."); busy = false; return@launch
                        }
                        if (!AgentWidgetStore.reserveCall(context, current.id, current.nonce)) {
                            status = tr("Daily limit reached"); busy = false; return@launch
                        }
                        val stateJson = AgentWidgetLogic.stateSummaryJson(current.spec, current.state)
                        val prompt = buildString {
                            append("Here is my Conduit Android home-screen widget spec:\n\n```json\n${AgentWidgetParse.toJson(current.spec)}\n```\n")
                            if (stateJson != "{}") append("\nCurrent interactive state: $stateJson\n")
                            append("\nChange it: $request\n\nReply with the full updated spec in a ```${AgentWidgetSpec.FENCE_LANGUAGE} code block, keeping the id \"${current.id}\".")
                            append(AgentWidgetGuidance.buildGuide())
                        }
                        fun owned() = AgentWidgetLogic.ownsDashboard(current.dashboardId, app.dashboardRegistry.activeId())
                        val reply = AgentWidgetPrompt.runFull(app, prompt, current.profile, tr("Widget") + ": " + current.spec.title, current.dashboardId, stillOwned = ::owned)
                        val updated = reply?.let(AgentWidgetParse::fromMarkdown)
                        val stillOwned = owned()
                        if (updated != null && stillOwned) { proposed = updated.copy(id = current.id); status = null }
                        else status = when {
                            !stillOwned -> tr("Switch to this widget's dashboard to change it.")
                            reply == null -> tr("The agent didn't answer in time.")
                            else -> tr("The agent's reply didn't include a widget spec.")
                        }
                        busy = false
                    }
                },
            )
            status?.let { Footnote(it) }
        }

        proposed?.let { next ->
            InfoSection(tr("Proposed change")) {
                AgentWidgetPreviewSurface(next, current.copy(state = AgentWidgetLogic.carryState(current.spec, next, current.state)))
                Footnote(tr("What this widget does:"))
                for (line in permissions(next)) Text("• $line", color = ConduitColors.TextPrimary)
                ConduitAccentButton(
                    label = tr("Apply changes"),
                    onClick = {
                        if (AgentWidgetStore.get(context, current.id)?.nonce == current.nonce) {
                            AgentWidgetTicker.stop(current.id)
                            AgentWidgetStore.updateSpec(context, current.id, next)
                            AgentWidgetProvider.refreshRecord(context, current.id)
                            AgentWidgetJobService.refreshNow(context, current.id, current.nonce)
                            changeText = ""; status = tr("Updated.")
                        }
                        proposed = null
                    },
                )
                ConduitAccentButton(tr("Discard"), onClick = { proposed = null }, style = AccentButtonStyle.TONAL)
            }
        }

        InfoSection(tr("Permissions")) {
            for (line in permissions(current.spec)) Text(line, color = ConduitColors.TextPrimary)
            Footnote(trf("%s of %s agent calls used today", AgentWidgetLogic.callsToday(current.state, AgentWidgetLogic.today()), AgentWidgetLogic.DAILY_CALL_CAP))
        }

        InfoSection(tr("Widget")) {
            if (current.appWidgetId == null) {
                ConduitAccentButton(
                    label = tr("Add to home screen"),
                    onClick = {
                        if (!AgentWidgetProvider.requestPin(context, current)) {
                            Toast.makeText(context, tr("Pin the Conduit widget from your launcher"), Toast.LENGTH_LONG).show()
                        }
                    },
                )
            }
            ConduitAccentButton(
                label = tr("Refresh now"),
                style = AccentButtonStyle.TONAL,
                onClick = {
                    if (app != null && !AgentWidgetLogic.ownsDashboard(current.dashboardId, app.dashboardRegistry.activeId())) {
                        status = tr("Switch to this widget's dashboard to change it.")
                    } else {
                        refreshSeqAtAsk = AgentWidgetStore.refreshFinished.value[widgetId]
                        refreshAsked = System.currentTimeMillis()
                        AgentWidgetJobService.refreshNow(context, current.id, current.nonce)
                        status = tr("Refreshing…")
                    }
                },
            )
            ConduitAccentButton(
                label = tr("Delete widget"),
                style = AccentButtonStyle.DESTRUCTIVE,
                onClick = {
                    AgentWidgetTicker.stop(current.id)
                    AgentWidgetStore.delete(context, current.id)
                    AgentWidgetProvider.refreshAll(context)
                    onBack()
                },
            )
        }
    }
}

internal fun themePresetLabel(preset: String) = when (preset) {
    "dark" -> tr("Dark"); "clear" -> tr("Clear"); "glass" -> tr("Glass"); "bw" -> tr("B&W")
    "bw_light" -> tr("Paper"); "light" -> tr("Light"); "terminal" -> tr("Terminal"); "minimal" -> tr("Minimal")
    else -> preset
}

internal fun refreshStatus(asked: Long, latest: AgentWidgetRecord?, owned: Boolean): String? = when {
    latest == null -> null
    latest.state.updatedAt >= asked -> latest.state.error ?: tr("Updated.")
    !owned -> tr("Switch to this widget's dashboard to refresh it.")
    else -> latest.state.error ?: tr("Refresh didn't finish — check the widget.")
}

internal fun permissions(spec: AgentWidgetSpec): List<String> = buildList {
    when (val r = spec.refresh) {
        is AgentWidgetRefreshSource.Prompt -> add(tr("Refreshes via agent: ") + r.prompt.take(120))
        is AgentWidgetRefreshSource.Url -> add(tr("Reads ") + r.url)
        null -> Unit
    }
    for (b in spec.leafBlocks()) {
        AgentWidgetRefresh.blockBinding(b)?.takeIf { it !is AgentWidgetBinding.JsonPath }?.let { add(bindingLine(it)) }
        when (b) {
            is AgentWidgetBlock.Button -> add(actionLine(b.label, b.action))
            is AgentWidgetBlock.Counter -> add(trf("Counter \"%s\" is kept on this phone", b.label) + if (b.onChangePrompt != null) " " + tr("(syncs with agent)") else "")
            is AgentWidgetBlock.Checklist -> {
                val n = b.label ?: tr("Checklist")
                add(if (b.syncPrompt != null) trf("Checklist \"%s\" syncs changes with your agent", n) else trf("Checklist \"%s\" is interactive on this phone", n))
            }
            is AgentWidgetBlock.Toggle -> add(if (b.onPrompt != null || b.offPrompt != null) trf("Toggle \"%s\" runs an agent prompt", b.label) else trf("Toggle \"%s\" is kept on this phone", b.label))
            is AgentWidgetBlock.Input -> add(when {
                b.targetBlock != null -> tr("Quick input adds items right from your home screen")
                b.prompt != null -> tr("Quick input asks your agent: ") + b.prompt.take(100)
                else -> tr("The text box opens this page to ask your agent")
            })
            is AgentWidgetBlock.Clock -> add(tr("Live clock (on-device, no network)"))
            is AgentWidgetBlock.CanvasBlock -> add(tr("Interactive canvas drawn on-device (no network)"))
            else -> Unit
        }
    }
    if (spec.onTick.isNotEmpty() && spec.tickMs != null) add(trf("Live game/timer loop every %s ms while active (pauses when idle)", spec.tickMs))
}.ifEmpty { listOf(tr("Shows the values written in its spec; no network access.")) }

private fun bindingLine(b: AgentWidgetBinding) = when (b) {
    is AgentWidgetBinding.Prompt -> tr("Asks your agent: ") + b.prompt.take(120)
    is AgentWidgetBinding.Cron -> trf("Reads the cron job \"%s\"", b.job)
    AgentWidgetBinding.Pulse -> tr("Reads the Pulse feed")
    is AgentWidgetBinding.Url -> tr("Reads ") + b.url
    is AgentWidgetBinding.JsonPath -> tr("Reads widget data")
    AgentWidgetBinding.Local -> tr("Keeps its state on this phone")
}

private fun actionLine(label: String, a: AgentWidgetAction) = when (a) {
    is AgentWidgetAction.Prompt -> trf("Button \"%s\" asks your agent: %s", label, a.prompt.take(120)) + if (a.confirm != null) " " + tr("(asks for a second tap)") else ""
    is AgentWidgetAction.InputPrompt -> trf("Button \"%s\" asks for input and prompts your agent", label)
    AgentWidgetAction.Refresh -> trf("Button \"%s\" refreshes the widget", label)
    is AgentWidgetAction.Open -> trf("Button \"%s\" opens %s", label, a.url)
    is AgentWidgetAction.Event -> trf("Button \"%s\" updates widget state on-device", label)
    is AgentWidgetAction.Html -> trf("Button \"%s\" launches a sandboxed 60fps overlay (offline)", label)
}
