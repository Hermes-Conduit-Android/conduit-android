package app.conduit.android.ui

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.conduit.android.ConduitApp
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.phone.PhoneCalendarAccess
import app.conduit.android.phone.PhoneCalendarWindow
import app.conduit.android.phone.PhoneSyncPause
import app.conduit.android.phone.PhoneSyncPreferences
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import java.text.DateFormat
import java.util.Date

internal object PhoneSettingsText {
    fun accessTitle(a: PhoneCalendarAccess) = when (a) {
        PhoneCalendarAccess.OFF -> tr("Off")
        PhoneCalendarAccess.READ_ONLY -> tr("Read only")
        PhoneCalendarAccess.WRITE_ONLY -> tr("Add only")
        PhoneCalendarAccess.FULL -> tr("Read and add")
    }

    fun accessShort(a: PhoneCalendarAccess) = when (a) {
        PhoneCalendarAccess.OFF -> tr("Off")
        PhoneCalendarAccess.READ_ONLY -> tr("Read")
        PhoneCalendarAccess.WRITE_ONLY -> tr("Add")
        PhoneCalendarAccess.FULL -> tr("Both")
    }

    fun accessCaption(a: PhoneCalendarAccess) = when (a) {
        PhoneCalendarAccess.FULL -> tr("Hermes reads events from the last week and the time ahead you choose, and can ask to add or change them.")
        PhoneCalendarAccess.READ_ONLY -> tr("Hermes reads events from the last week and the time ahead you choose, but can't add, change or delete any. Good for calendars you share with other people.")
        PhoneCalendarAccess.WRITE_ONLY -> tr("Hermes can ask to add events but can't read your calendar.")
        PhoneCalendarAccess.OFF -> tr("Hermes doesn't see your calendar.")
    }

    fun windowTitle(w: PhoneCalendarWindow) = when (w) {
        PhoneCalendarWindow.DAYS_30 -> tr("Next 30 days")
        PhoneCalendarWindow.DAYS_60 -> tr("Next 60 days")
        PhoneCalendarWindow.DAYS_180 -> tr("Next 6 months")
    }

    fun pause(p: PhoneSyncPause) = when (p) {
        PhoneSyncPause.SignInRequired -> tr("Paused: sign in to this dashboard again. Sharing catches up when you open Conduit.")
        PhoneSyncPause.PluginMissing -> tr("Paused: update the Conduit plugin on this host to share your calendar and phone status.")
        PhoneSyncPause.OtherDashboard -> tr("Waiting: this goes only to the dashboard it was turned on for. Switch back to it to sync.")
        is PhoneSyncPause.PluginOff -> trf("Paused: %s", p.remedy)
        is PhoneSyncPause.Refused -> trf("Paused: the host refused the upload (%s).", p.detail)
    }

    fun permissionsFor(a: PhoneCalendarAccess): Array<String> = when (a) {
        // Android CalendarContract needs READ_CALENDAR to resolve a writable CALENDAR_ID even in Add-only mode.
        PhoneCalendarAccess.FULL, PhoneCalendarAccess.WRITE_ONLY ->
            arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        PhoneCalendarAccess.READ_ONLY -> arrayOf(Manifest.permission.READ_CALENDAR)
        PhoneCalendarAccess.OFF -> emptyArray()
    }
}

/** Settings > Calendar & phone: opt-in sealed sharing of Android calendars and Conduit reminders. */
@Composable
fun PhoneSettingsScreen(
    onBack: () -> Unit,
    pluginCapabilities: NotifierPluginCapabilities = NotifierPluginCapabilities(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val controller = remember { (context.applicationContext as ConduitApp).phoneSyncController }
    val ui by controller.uiState.collectAsState()
    val prefs = ui.preferences
    val pluginServes = pluginCapabilities.servesPhoneSync

    var draft by remember(prefs) {
        mutableStateOf(if (prefs.isOn) prefs else PhoneSyncPreferences(calendar = PhoneCalendarAccess.FULL, reminders = true))
    }
    var showConsent by remember { mutableStateOf(false) }
    var showTurnOff by remember { mutableStateOf(false) }
    var showCalendars by remember { mutableStateOf(false) }
    var pendingApply by remember { mutableStateOf<PhoneSyncPreferences?>(null) }
    var permissionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { controller.refreshUiState() }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val target = pendingApply ?: return@rememberLauncherForActivityResult
        pendingApply = null
        if (target.calendar != PhoneCalendarAccess.OFF && !PhoneSettingsText.permissionsFor(target.calendar).all { grants[it] == true }) {
            permissionError = tr("Conduit doesn't have access to your calendar. Allow it in Android Settings.")
            if (prefs.isOn) draft = prefs
            return@rememberLauncherForActivityResult
        }
        permissionError = null
        if (prefs.isOn) controller.updatePreferences(target) else controller.turnOn(target)
    }

    fun commit(next: PhoneSyncPreferences, askPermissions: Boolean) {
        val needed = if (askPermissions) PhoneSettingsText.permissionsFor(next.calendar) else emptyArray()
        if (needed.isNotEmpty()) {
            pendingApply = next
            permissionLauncher.launch(needed)
        } else {
            permissionError = null
            if (prefs.isOn) controller.updatePreferences(next) else controller.turnOn(next)
        }
    }

    fun applyChoices(next: PhoneSyncPreferences) {
        if (prefs.isOn && !next.sharesAnything) { showTurnOff = true; return }
        draft = next
        if (prefs.isOn) commit(next, askPermissions = next.calendar != prefs.calendar)
    }

    val destination = prefs.destination ?: ui.destination
    val profile = destination?.profile ?: "default"
    val host = destination?.host.orEmpty()
    val showsOtherProfiles = pluginCapabilities.servesPhoneHealthProfiles || prefs.otherProfiles

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Calendar & phone"),
        subtitle = if (prefs.isOn) trf("Sharing with %s", profile) else tr("Off by default"),
        onBack = onBack,
        actions = {
            SettingsStatusPill(
                label = if (prefs.isOn) tr("Sharing") else tr("Off"),
                color = if (prefs.isOn) ConduitColors.Success else ConduitColors.TextSecondary,
            )
        },
    ) {
        item(key = "phone-e2ee") {
            SectionCard {
                Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(ConduitColors.Accent.copy(alpha = 0.14f)), Alignment.Center) {
                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(19.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("Sealed end to end"), style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
                        Text(
                            tr("Share your calendar and reminders with Hermes so your agent can plan around your day and keep your reminders. Everything goes straight from this phone to your Hermes host, sealed end to end, never through the push relay."),
                            style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary,
                        )
                    }
                }
            }
        }

        if (!prefs.isOn && !pluginServes) {
            item(key = "phone-plugin-missing") { SettingsNoticeBanner(message = PhoneSettingsText.pause(PhoneSyncPause.PluginMissing)) }
        }

        if (prefs.isOn) {
            item(key = "phone-status") {
                SectionCard(title = tr("Sharing")) {
                    SettingsInfoRow(tr("Destination"), trf("%s on %s", profile, host.ifBlank { "—" }))
                    ui.syncState.lastSyncMillis?.let { lastSync ->
                        ConduitHairlineDivider(insetStart = 14.dp)
                        SettingsInfoRow(tr("Last synced"), DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lastSync)))
                    }
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        ui.syncState.pause?.let { SettingsNoticeBanner(message = PhoneSettingsText.pause(it)) }
                        (permissionError ?: ui.lastError?.takeIf { ui.syncState.pause == null })?.let {
                            SettingsNoticeBanner(message = it, isError = true)
                        }
                        ConduitAccentButton(
                            label = if (ui.isSyncing) tr("Syncing…") else tr("Sync now"),
                            icon = Icons.Rounded.Sync, style = AccentButtonStyle.TONAL, enabled = !ui.isSyncing,
                            onClick = { Haptics.selection(view); controller.syncNow() }, modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        } else if (permissionError != null) {
            item(key = "phone-perm-error") { SettingsNoticeBanner(message = permissionError.orEmpty(), isError = true) }
        }

        if (prefs.isOn || pluginServes) {
            item(key = "phone-calendar-reminders") {
                SectionCard(title = tr("Calendar")) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SettingsSegmentedBar(
                            options = listOf(PhoneCalendarAccess.OFF, PhoneCalendarAccess.READ_ONLY, PhoneCalendarAccess.WRITE_ONLY, PhoneCalendarAccess.FULL),
                            selectedOption = draft.calendar, labelOf = PhoneSettingsText::accessShort, descriptionOf = PhoneSettingsText::accessTitle,
                            onSelect = { applyChoices(draft.copy(calendar = it)) },
                        )
                        Text(
                            "${PhoneSettingsText.accessTitle(draft.calendar)} — ${PhoneSettingsText.accessCaption(draft.calendar)}",
                            style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary,
                        )
                        if (draft.calendar.reads) {
                            SettingsSegmentedBar(
                                options = PhoneCalendarWindow.entries, selectedOption = draft.window, labelOf = PhoneSettingsText::windowTitle,
                                onSelect = { applyChoices(draft.copy(window = it)) },
                            )
                        }
                    }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    SettingsToggleRow(
                        title = tr("Reminders"), subtitle = tr("On Android, reminders are stored privately in Conduit and synced with Hermes."),
                        icon = Icons.Rounded.TaskAlt, iconTint = ConduitColors.Accent, checked = draft.reminders,
                        onCheckedChange = { applyChoices(draft.copy(reminders = it)) },
                    )
                    if (draft.reminders) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = tr("Read only"), subtitle = tr("Hermes reads your reminders but can't add, change, complete or delete any."),
                            icon = Icons.Rounded.Lock, iconTint = ConduitColors.TextSecondary, checked = draft.remindersReadOnly,
                            onCheckedChange = { applyChoices(draft.copy(remindersReadOnly = it)) },
                        )
                    }
                    if (draft.calendar.reads || draft.reminders) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = tr("Share notes, attendees and links"), subtitle = tr("Without this, Hermes gets titles, times, places and lists only."),
                            icon = Icons.AutoMirrored.Rounded.Notes, iconTint = ConduitColors.AuraText, checked = draft.details,
                            onCheckedChange = { applyChoices(draft.copy(details = it)) },
                        )
                        if (draft.details && draft.calendar.reads) {
                            ConduitHairlineDivider()
                            SettingsToggleRow(
                                title = tr("Share attendee emails"), subtitle = tr("Include email addresses of people invited to your events."),
                                icon = Icons.Rounded.Email, iconTint = ConduitColors.AuraText, checked = draft.attendeeEmails,
                                onCheckedChange = { applyChoices(draft.copy(attendeeEmails = it)) },
                            )
                        }
                    }
                    if (prefs.isOn && ui.calendars.isNotEmpty()) {
                        ConduitHairlineDivider(insetStart = 14.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                .clickable { Haptics.selection(view); showCalendars = !showCalendars }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(tr("Calendars to share"), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
                            Icon(if (showCalendars) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = ConduitColors.TextSecondary)
                        }
                        if (showCalendars) {
                            ui.calendars.forEach { cal ->
                                val nativeId = cal.nativeId
                                ConduitHairlineDivider()
                                SettingsToggleRow(
                                    title = cal.title.ifBlank { tr("Calendar") },
                                    subtitle = if (cal.isReminder) tr("Reminders") else tr("Calendar"),
                                    icon = if (cal.isReminder) Icons.Rounded.TaskAlt else Icons.Rounded.Event,
                                    iconTint = ConduitColors.Accent, checked = nativeId == null || nativeId !in draft.hiddenCalendars, enabled = nativeId != null,
                                    onCheckedChange = { show ->
                                        if (nativeId != null) {
                                            applyChoices(draft.copy(hiddenCalendars = if (show) draft.hiddenCalendars - nativeId else draft.hiddenCalendars + nativeId))
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (draft.calendar.adds || (draft.reminders && !draft.remindersReadOnly)) {
                item(key = "phone-changes") {
                    SectionCard(title = tr("Changes from Hermes")) {
                        SettingsToggleRow(
                            title = tr("Add without asking"),
                            subtitle = tr("New events and reminders go in right away with an Undo banner. Updates and deletions always ask."),
                            icon = Icons.Rounded.AutoAwesome, iconTint = ConduitColors.Accent, checked = draft.autoAdd,
                            onCheckedChange = { applyChoices(draft.copy(autoAdd = it)) },
                        )
                    }
                }
            }

            if (prefs.isOn && showsOtherProfiles) {
                item(key = "phone-other-profiles") {
                    SectionCard(title = tr("Other profiles")) {
                        SettingsToggleRow(
                            title = tr("Share with this host's other profiles"),
                            subtitle = trf("When this is on, other Hermes profiles on %s that are paired with this phone can read your calendar and reminders.", host.ifBlank { tr("this host") }),
                            icon = Icons.Rounded.Group, iconTint = ConduitColors.AuraText, checked = draft.otherProfiles,
                            onCheckedChange = { applyChoices(draft.copy(otherProfiles = it)) },
                        )
                    }
                }
            }

            item(key = "phone-actions") {
                if (!prefs.isOn) {
                    SectionCard {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            ConduitAccentButton(
                                label = tr("Turn on sharing"), icon = Icons.Rounded.CalendarMonth, style = AccentButtonStyle.PRIMARY,
                                enabled = draft.sharesAnything && destination != null,
                                onClick = { Haptics.selection(view); showConsent = true }, modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                text = if (ui.deletePending) tr("Sharing is off. The host couldn't be reached, so Conduit deletes the data there the next time it connects.") else tr("Sharing is off."),
                                style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary,
                            )
                        }
                    }
                } else {
                    ConduitAccentButton(
                        label = tr("Stop sharing and delete"), icon = Icons.Rounded.Close, style = AccentButtonStyle.DESTRUCTIVE,
                        onClick = { Haptics.selection(view); showTurnOff = true }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    if (showConsent) {
        PhoneConfirmDialog(
            title = tr("Calendar & phone"),
            body = trf(
                "Conduit sends what you chose to the %s profile on %s, sealed end to end. Notes, attendees and emails stay on this phone unless you turn them on, and you can stop sharing and delete the host's copy at any time.",
                profile, host.ifBlank { tr("your Hermes host") },
            ),
            confirmLabel = tr("Turn on"), confirmColor = ConduitColors.Accent, dismissLabel = tr("Not now"),
            onConfirm = { showConsent = false; commit(draft, askPermissions = true) },
            onDismiss = { showConsent = false },
        )
    }

    if (showTurnOff) {
        PhoneConfirmDialog(
            title = tr("Turn off sharing"),
            body = tr("Conduit stops sending your calendar and reminders. Delete what the host already has too?"),
            confirmLabel = tr("Stop sharing and delete"), confirmColor = ConduitColors.Destructive, dismissLabel = tr("Cancel"),
            extraLabel = tr("Turn off, keep it"),
            onExtra = { showTurnOff = false; controller.turnOff(deleteFromHost = false) },
            onConfirm = { showTurnOff = false; controller.turnOff(deleteFromHost = true) },
            onDismiss = { showTurnOff = false },
        )
    }
}

@Composable
private fun SectionCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    if (title != null) ConduitSectionHeader(title = title, horizontalPadding = 0.dp)
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun PhoneConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    confirmColor: Color,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    extraLabel: String? = null,
    onExtra: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, style = MaterialTheme.typography.titleMedium, color = ConduitColors.TextPrimary) },
        text = { Text(body, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel, color = confirmColor, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            Row {
                if (extraLabel != null && onExtra != null) {
                    TextButton(onClick = onExtra) { Text(extraLabel, color = ConduitColors.Accent) }
                }
                TextButton(onClick = onDismiss) { Text(dismissLabel, color = ConduitColors.TextSecondary) }
            }
        },
    )
}
