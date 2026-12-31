package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.conduit.android.ui.work.ACCESSIBILITY_FONT_SCALE_THRESHOLD
import androidx.compose.ui.unit.dp
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.MiniAppActivity
import app.conduit.android.launch.MiniAppAsk
import app.conduit.android.launch.MiniAppRefresh
import app.conduit.android.launch.MiniAppReminders
import app.conduit.android.launch.MiniAppServer
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Settings › Mini apps: every agent-built mini app saved on this phone, with
 * Open, Install app (or Add to home screen on an App Lock dashboard) and Remove, so an app can be found again without
 * scrolling back to the chat that made it, and a switch for each phone feature it has asked for.
 */
@Composable
fun MiniAppsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val activeDashboard = app?.dashboardRegistry?.activeId().orEmpty()
    val revision by MiniAppStore.revision.collectAsState()
    var apps by remember { mutableStateOf<List<MiniAppRecord>>(emptyList()) }
    // Reading every saved page is disk work; keep it off the UI thread and re-read on each change.
    LaunchedEffect(revision) {
        apps = withContext(Dispatchers.IO) { MiniAppStore.list(context) }
    }
    var notice by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    // Re-read every minute, so a screen left open past midnight shows the new day's count.
    var today by remember { mutableStateOf(AgentWidgetLogic.today()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(TODAY_POLL_MS)
            today = AgentWidgetLogic.today()
        }
    }

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Mini apps"),
        subtitle = trf("%s saved", apps.size),
        onBack = onBack,
        anchorItemKeys = mapOf(tr("On this phone") to if (apps.isEmpty()) "empty" else "header"),
    ) {
        notice?.let { (message, isError) ->
            item(key = "notice") {
                SettingsNoticeBanner(message = message, isError = isError, isPositive = !isError)
            }
        }
        if (apps.isEmpty()) {
            item(key = "empty") {
                ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = tr("No mini apps yet. Ask your agent in chat for a small app, like a timer or a tracker, then tap Install app on its card."),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                        modifier = Modifier.padding(ConduitSpacing.ScreenHorizontal),
                    )
                }
            }
        } else {
            val reminders = apps.flatMap { record -> record.reminders.map { record to it } }.sortedBy { it.second.at }
            val refreshing = apps.filter { it.refreshMinutes > 0 }
            if (reminders.isNotEmpty() || refreshing.isNotEmpty()) {
                item(key = "scheduled-header") { ConduitSectionHeader(title = tr("Scheduled"), horizontalPadding = 0.dp) }
                for ((record, reminder) in reminders) {
                    item(key = "reminder-${record.instance}-${reminder.id}") {
                        val what = MiniAppParse.cut(reminder.title.ifEmpty { reminder.body }, WHO_WIDTH)
                        ScheduledRow(
                            title = record.spec.title,
                            detail = if (what.isEmpty()) {
                                trf("Reminder · %s", reminderTime(reminder.at))
                            } else {
                                trf("Reminder · %s · %s", reminderTime(reminder.at), what)
                            },
                            onCancel = {
                                val taken = MiniAppStore.takeReminder(context, record.id, record.instance, reminder.id)
                                if (taken == null) {
                                    notice = tr("Couldn't cancel that reminder. Try again.") to true
                                } else {
                                    MiniAppReminders.cancel(context, record.id, record.instance, taken.id, taken.at)
                                }
                            },
                        )
                    }
                }
                for (record in refreshing) {
                    item(key = "refresh-${record.instance}") {
                        ScheduledRow(
                            title = record.spec.title,
                            detail = refreshEvery(record.refreshMinutes),
                            onCancel = {
                                MiniAppRefresh.cancel(context, record.instance)
                                if (MiniAppStore.setRefresh(context, record.id, record.instance, 0) != MiniAppStore.Write.OK) {
                                    notice = tr("Couldn't cancel that refresh. Try again.") to true
                                }
                            },
                        )
                    }
                }
            }
            item(key = "header") { ConduitSectionHeader(title = tr("On this phone"), horizontalPadding = 0.dp) }
            for (record in apps) {
                item(key = "app-${record.id}") {
                    MiniAppRow(
                        record = record,
                        onThisDashboard = record.dashboardId.equals(activeDashboard, ignoreCase = true),
                        callsToday = MiniAppLogic.callsToday(record, today),
                        onNotice = { notice = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniAppRow(
    record: MiniAppRecord,
    onThisDashboard: Boolean,
    callsToday: Int,
    onNotice: (Pair<String, Boolean>) -> Unit,
) {
    val context = LocalContext.current
    val icon = remember(record.spec) { MiniAppActivity.icon(record).asImageBitmap() }
    val lockGuarded = remember(record.dashboardId) {
        (context.applicationContext as? ConduitApp)?.let { MiniAppAsk.guardedByAppLock(it, record) } == true
    }
    var confirmRemove by remember(record.id, record.instance) { mutableStateOf(false) }
    // A remove tap needs a second tap within 5 s.
    LaunchedEffect(confirmRemove) {
        if (confirmRemove) {
            delay(5_000)
            confirmRemove = false
        }
    }
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth().padding(bottom = ConduitSpacing.MD)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(ConduitSpacing.ScreenHorizontal),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    bitmap = icon,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(text = record.spec.title, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
                    Text(
                        text = if (onThisDashboard) {
                            trf("Profile %s · %s of %s agent calls today", record.profile, callsToday, MiniAppLogic.DAILY_CALL_CAP)
                        } else {
                            tr("Saved on another dashboard. Its agent calls wait until you switch back.")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                    )
                }
            }
            val asked = MiniAppFeature.entries.filter { it.id in record.permissions }
            if (asked.isNotEmpty()) {
                Column {
                    Text(
                        text = tr("Permissions"),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 14.dp), // As the rows below.
                    )
                    for (feature in asked) {
                        SettingsToggleRow(
                            title = feature.label(),
                            checked = record.permissions[feature.id] == true,
                            onCheckedChange = {
                                if (!MiniAppStore.setPermission(context, record.id, record.instance, feature, it)) {
                                    onNotice(tr("Couldn’t save that change. Try again.") to true)
                                }
                            },
                        )
                    }
                }
            }
            val openButton: @Composable (Modifier) -> Unit = { modifier ->
                ConduitAccentButton(
                    label = tr("Open"),
                    modifier = modifier,
                    onClick = { MiniAppActivity.open(context, record.id, record.instance) },
                )
            }
            val homeButton: @Composable (Modifier) -> Unit = { modifier ->
                ConduitAccentButton(
                    label = if (lockGuarded) tr("Add to home screen") else tr("Install app"),
                    style = AccentButtonStyle.TONAL,
                    modifier = modifier,
                    onClick = {
                        onNotice(
                            when {
                                lockGuarded && MiniAppActivity.pin(context, record) ->
                                    tr("Finish placing it on your home screen.") to false
                                lockGuarded -> tr("Your launcher can't add icons. Open the app from here instead.") to true
                                MiniAppServer.openInBrowser(context, record) ->
                                    tr("Chrome opens the app. Tap Install app in Chrome's menu (⋮).") to false
                                else -> tr("Couldn't start Conduit's app server.") to true
                            },
                        )
                    },
                )
            }
            // Side by side normally; stacked at large text sizes so neither label is cut off.
            if (LocalDensity.current.fontScale >= ACCESSIBILITY_FONT_SCALE_THRESHOLD) {
                Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                    openButton(Modifier.fillMaxWidth())
                    homeButton(Modifier.fillMaxWidth())
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                    openButton(Modifier.weight(1f))
                    homeButton(Modifier.weight(1f))
                }
            }
            ConduitAccentButton(
                label = if (confirmRemove) tr("Tap again to remove") else tr("Remove app"),
                style = AccentButtonStyle.DESTRUCTIVE,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (confirmRemove) {
                        confirmRemove = false
                        onNotice(
                            if (MiniAppActivity.remove(context, record)) {
                                trf("Removed %s. If you installed it, uninstall it from your home screen too.", record.spec.title) to false
                            } else {
                                tr("Couldn't remove the app. Try again.") to true
                            },
                        )
                    } else {
                        confirmRemove = true
                    }
                },
            )
        }
    }
}

private const val TODAY_POLL_MS = 60_000L

/** When a reminder goes off, in the phone's own way of writing times. */
/** How much of a reminder's own words a Scheduled row shows. */
private const val WHO_WIDTH = 60

internal fun reminderTime(at: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))

/** How often a background refresh runs, in whole hours where it can be. */
internal fun refreshEvery(minutes: Int): String = when {
    minutes == 60 -> tr("Refreshes every hour")
    minutes % 60 == 0 -> trf("Refreshes every %d hours", minutes / 60)
    else -> trf("Refreshes every %d minutes", minutes)
}

@Composable
private fun ScheduledRow(title: String, detail: String, onCancel: () -> Unit) {
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth().padding(bottom = ConduitSpacing.SM)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = ConduitSpacing.ScreenHorizontal, end = ConduitSpacing.SM, top = ConduitSpacing.SM, bottom = ConduitSpacing.SM),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
                Text(text = detail, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
            }
            Spacer(Modifier.width(ConduitSpacing.SM))
            ConduitAccentButton(
                label = tr("Cancel"),
                style = AccentButtonStyle.TONAL,
                modifier = Modifier.semantics { contentDescription = trf("Cancel %s", detail) },
                onClick = onCancel,
            )
        }
    }
}
