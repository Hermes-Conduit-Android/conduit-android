package app.conduit.android.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.AgentWidgetJobService
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.launch.AgentWidgetTicker
import app.conduit.android.ui.cards.AgentWidgetPreviewSurface
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitStatusBadge
import app.conduit.android.ui.theme.SettingsSubpageScaffold

/** Settings > On this device > Agent widgets: tracks deployed and saved widgets with WYSIWYG previews. */
@Composable
fun AgentWidgetsScreen(onBack: () -> Unit, onOpenWidget: (String) -> Unit, onCreateInChat: () -> Unit) {
    val context = LocalContext.current
    val activeDashboard = (context.applicationContext as? ConduitApp)?.dashboardRegistry?.activeId().orEmpty()
    val revision by AgentWidgetStore.revision.collectAsState()
    val allWidgets = remember(revision, activeDashboard) {
        AgentWidgetStore.all(context)
            .filter { activeDashboard.isBlank() || it.dashboardId.equals(activeDashboard, ignoreCase = true) }
            .sortedByDescending { it.createdAt }
    }
    val (deployed, savedOnly) = remember(allWidgets) { allWidgets.partition { it.appWidgetId != null } }
    val today = AgentWidgetLogic.today()

    SettingsSubpageScaffold(title = tr("Agent widgets"), onBack = onBack) {
        if (allWidgets.isEmpty()) {
            item(key = "empty") {
                ConduitEmptyState(
                    icon = Icons.Rounded.Widgets,
                    title = tr("No widgets yet"),
                    description = tr("Ask your agent in any chat for a home-screen widget — weather, homelab health, shared to-do list, playable game, or any custom design — then tap Add to home screen."),
                    actionLabel = tr("Ask agent for a widget"),
                    onAction = onCreateInChat,
                )
            }
            return@SettingsSubpageScaffold
        }
        item(key = "create-cta") {
            ConduitAccentButton(tr("Create a new widget in chat"), onClick = onCreateInChat, modifier = Modifier.fillMaxWidth())
        }
        for ((key, title, list) in listOf(
            Triple("active", tr("Active on home screen"), deployed),
            Triple("saved", tr("Saved (not on home screen)"), savedOnly),
        )) {
            if (list.isEmpty()) continue
            item(key = "sec-$key") { ConduitSectionHeader(title = title, count = list.size, horizontalPadding = 0.dp) }
            for (record in list) item(key = "$key-${record.id}") { WidgetManagerCard(record, today, onOpenWidget) }
        }
    }
}

@Composable
private fun WidgetManagerCard(record: AgentWidgetRecord, today: String, onOpenWidget: (String) -> Unit) {
    val context = LocalContext.current
    val isActive = record.appWidgetId != null
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(record.spec.title, color = ConduitColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                ConduitStatusBadge(if (isActive) tr("Active") else tr("Saved"), if (isActive) ConduitColors.Success else ConduitColors.TextSecondary)
            }
            AgentWidgetPreviewSurface(record.spec, record)
            val used = AgentWidgetLogic.callsToday(record.state, today)
            Text(
                trf("%s of %s agent calls today", used, AgentWidgetLogic.DAILY_CALL_CAP) + if (record.spec.onTick.isNotEmpty()) " · " + tr("Interactive") else "",
                color = ConduitColors.TextSecondary, fontSize = 12.sp,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (!isActive) {
                    ConduitAccentButton(
                        label = tr("Pin"),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (!AgentWidgetProvider.requestPin(context, record)) {
                                Toast.makeText(context, tr("Pin the Conduit widget from your launcher"), Toast.LENGTH_LONG).show()
                            }
                        },
                    )
                } else {
                    ConduitAccentButton(
                        label = tr("Refresh"),
                        style = AccentButtonStyle.TONAL,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            AgentWidgetJobService.refreshNow(context, record.id, record.nonce)
                            Toast.makeText(context, tr("Refreshing…"), Toast.LENGTH_SHORT).show()
                        },
                    )
                }
                Spacer(Modifier.width(8.dp))
                ConduitAccentButton(
                    label = tr("Edit"),
                    style = if (isActive) AccentButtonStyle.PRIMARY else AccentButtonStyle.TONAL,
                    modifier = Modifier.weight(1f),
                    onClick = { onOpenWidget(record.id) },
                )
                Spacer(Modifier.width(8.dp))
                ConduitAccentButton(
                    label = tr("Delete"),
                    style = AccentButtonStyle.DESTRUCTIVE,
                    onClick = {
                        AgentWidgetTicker.stop(record.id)
                        AgentWidgetStore.delete(context, record.id)
                        AgentWidgetProvider.refreshAll(context)
                    },
                )
            }
        }
    }
}
