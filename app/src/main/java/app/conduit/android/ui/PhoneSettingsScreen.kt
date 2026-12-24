package app.conduit.android.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.ConduitApp
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.phone.MediaStorePhotoCatalog
import app.conduit.android.phone.PhoneCalendarAccess
import app.conduit.android.phone.PhoneCalendarWindow
import app.conduit.android.phone.PhonePerson
import app.conduit.android.phone.PhonePersonProblem
import app.conduit.android.phone.PhonePhotoAccess
import app.conduit.android.phone.PhonePhotoProgress
import app.conduit.android.phone.PhoneShortcut
import app.conduit.android.phone.PhoneShortcutTargetType
import app.conduit.android.phone.PhoneSyncPause
import app.conduit.android.phone.PhoneSyncPreferences
import app.conduit.android.phone.PhoneSyncReason
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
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

    fun photosDenied() = tr("Conduit can't see your photos. Allow Photos for Conduit in Settings to share them with Hermes.")
}

/** Settings > Calendar & phone: opt-in sealed sharing of Android calendars and Conduit reminders. */
@Composable
fun PhoneSettingsScreen(
    onBack: () -> Unit,
    pluginCapabilities: NotifierPluginCapabilities = NotifierPluginCapabilities(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val app = context.applicationContext as ConduitApp
    val controller = remember { app.phoneSyncController }
    val ui by controller.uiState.collectAsState()
    val prefs = ui.preferences
    val pluginServes = pluginCapabilities.servesPhoneSync

    var draft by remember(prefs) {
        mutableStateOf(if (prefs.isOn) prefs else PhoneSyncPreferences(calendar = PhoneCalendarAccess.FULL, reminders = true))
    }
    var showConsent by remember { mutableStateOf(false) }
    var showTurnOff by remember { mutableStateOf(false) }
    var showCalendars by remember { mutableStateOf(false) }
    var showAddShortcut by remember { mutableStateOf(false) }
    var editingPerson by remember { mutableStateOf<PhonePerson?>(null) }
    var showFocusDialog by remember { mutableStateOf(false) }
    var pendingContactsConsent by remember { mutableStateOf<Boolean?>(null) } // false = read, true = read+write
    var pendingApply by remember { mutableStateOf<PhoneSyncPreferences?>(null) }
    var askedPermissions by remember { mutableStateOf(emptyList<String>()) }
    var permissionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { controller.refreshUiState() }

    val pickContact = rememberLauncherForActivityResult(ActivityResultContracts.PickContact()) { uri: Uri? ->
        if (uri != null) controller.pickContact(uri)
    }
    val requestReadContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        controller.refreshUiState()
        if (granted && prefs.isOn && prefs.contacts) controller.syncNow()
    }
    val requestWriteContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        controller.refreshUiState()
        if (controller.contactsSource.access.canWrite) {
            val next = draft.copy(contacts = true, contactsEdit = true)
            draft = next
            if (prefs.isOn) controller.updatePreferences(next)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val target = pendingApply ?: return@rememberLauncherForActivityResult
        pendingApply = null
        if (PhoneSettingsText.permissionsFor(target.calendar).any { it in askedPermissions && grants[it] != true }) {
            permissionError = tr("Conduit doesn't have access to your calendar. Allow it in Android Settings.")
            if (prefs.isOn) draft = prefs
            return@rememberLauncherForActivityResult
        }
        // Photos need the library; without it the rest of the choices still stand.
        val allowed = if (target.photos && !controller.photoSource.access.canRead) target.copy(photos = false) else target
        permissionError = if (allowed != target) PhoneSettingsText.photosDenied() else null
        draft = allowed
        if (!allowed.sharesAnything) return@rememberLauncherForActivityResult
        if (prefs.isOn) controller.updatePreferences(allowed) else controller.turnOn(allowed)
    }
    // More photos picked, or access given back, while Photos is already on.
    val requestPhotos = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        controller.refreshUiState()
        if (controller.photoSource.access.canRead) controller.syncNow()
    }

    fun commit(next: PhoneSyncPreferences, askPermissions: Boolean) {
        val needed = buildList {
            if (askPermissions) addAll(PhoneSettingsText.permissionsFor(next.calendar))
            if (next.photos && !(prefs.isOn && prefs.photos) && !controller.photoSource.access.canRead) addAll(MediaStorePhotoCatalog.permissions())
        }
        if (needed.isNotEmpty()) {
            pendingApply = next
            askedPermissions = needed
            permissionLauncher.launch(needed.toTypedArray())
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
    val showsAlarms = pluginCapabilities.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_ALARMS) || prefs.alarms
    val showsPeople = pluginCapabilities.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_CONTACTS) || prefs.contacts
    val showsContactEdits = pluginCapabilities.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_CONTACT_EDITS) || prefs.contactsEdit
    val showsShortcuts = pluginCapabilities.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_SHORTCUTS) || prefs.shortcuts
    val showsPhotos = pluginCapabilities.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_PHOTOS) || prefs.photos
    val showsTurnStatus = (draft.status || draft.focus) &&
        (pluginCapabilities.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_TURN_STATUS) || draft.turnStatus)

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

            if (draft.reminders || ui.reminders.isNotEmpty()) item(key = "phone-saved-reminders") {
                SectionCard(title = tr("Saved reminders")) {
                    if (ui.reminders.isEmpty()) {
                        Text(
                            tr("Reminders Hermes adds stay inside Conduit and appear here, not in another app."),
                            style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary,
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                        )
                    } else ui.reminders.forEachIndexed { i, r ->
                        if (i > 0) ConduitHairlineDivider()
                        PhoneServiceListRow(
                            title = r.title,
                            subtitle = listOfNotNull(if (r.completed) tr("Done") else null, r.dueText?.takeIf { it.isNotBlank() }, r.notes?.takeIf { it.isNotBlank() }).joinToString(" · ").ifEmpty { null },
                            stackForLargeText = true,
                            trailing = {
                                SmallServiceIconButton(
                                    if (r.completed) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                    if (r.completed) tr("Reopen") else tr("Mark done"),
                                    if (r.completed) ConduitColors.Success else ConduitColors.TextSecondary,
                                ) {
                                    Haptics.selection(view)
                                    if (!controller.setReminderCompleted(r.sharedId, !r.completed)) {
                                        Toast.makeText(context, tr("Couldn't save reminder change."), Toast.LENGTH_SHORT).show()
                                    }
                                }
                                SmallServiceIconButton(Icons.Rounded.Delete, tr("Delete"), ConduitColors.Destructive) {
                                    Haptics.selection(view)
                                    if (!controller.deleteReminder(r.sharedId)) {
                                        Toast.makeText(context, tr("Couldn't save reminder change."), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (draft.calendar.adds || (draft.reminders && !draft.remindersReadOnly) || draft.alarms) {
                item(key = "phone-changes") {
                    SectionCard(title = tr("Changes from Hermes")) {
                        SettingsToggleRow(
                            title = tr("Add without asking"),
                            subtitle = tr("New events, reminders, and alarms go in right away with an Undo banner; timers start in your Clock app while Conduit is open. Updates, cancellations, and deletions always ask."),
                            icon = Icons.Rounded.AutoAwesome, iconTint = ConduitColors.Accent, checked = draft.autoAdd,
                            onCheckedChange = { applyChoices(draft.copy(autoAdd = it)) },
                        )
                    }
                }
            }

            item(key = "sec-status-focus") {
                SectionCard(title = tr("Focus and phone status")) {
                    SettingsToggleRow(
                        title = tr("Phone status"),
                        subtitle = tr("Battery, charging, Power Save, audio route, network, and car mode."),
                        icon = Icons.Rounded.BatteryChargingFull, iconTint = ConduitColors.Success,
                        checked = draft.status, onCheckedChange = { applyChoices(draft.copy(status = it)) },
                    )
                    ConduitHairlineDivider()
                    SettingsToggleRow(
                        title = tr("Focus"),
                        subtitle = if (ui.systemDndActive) tr("Do Not Disturb") else tr("Share Do Not Disturb and Focus status with Hermes."),
                        icon = Icons.Rounded.DoNotDisturbOn, iconTint = ConduitColors.Scheduled,
                        checked = draft.focus, onCheckedChange = { applyChoices(draft.copy(focus = it)) },
                    )
                    if (draft.focus) {
                        val currentFocus = ui.focus
                        val manual = ui.manualFocus
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = tr("Hold calls from Hermes"),
                            subtitle = tr("Suppress ringing calls from Hermes while Focus or Do Not Disturb is active."),
                            checked = manual?.holdCalls == true,
                            onCheckedChange = { hold -> controller.setManualFocus(manual?.active == true, manual?.label, hold) },
                        )
                        ConduitHairlineDivider()
                        PhoneServiceListRow(
                            title = currentFocus?.label?.takeIf { it.isNotBlank() } ?: if (ui.systemDndActive) tr("Do Not Disturb") else tr("Focus"),
                            subtitle = if (currentFocus?.active == true) tr("Active") else tr("Off"),
                            trailing = {
                                TextButton(onClick = { showFocusDialog = true }) { Text(tr("Edit"), color = ConduitColors.Accent) }
                                TextButton(
                                    onClick = {
                                        val token = app.shortcutInbox.broadcastAuth.token() ?: return@TextButton
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                                            ?.setPrimaryClip(ClipData.newPlainText("Conduit Focus token", token))
                                        Toast.makeText(context, tr("Copied"), Toast.LENGTH_SHORT).show()
                                    },
                                ) { Text(tr("Copy token"), color = ConduitColors.TextSecondary) }
                            },
                        )
                    }
                    if (showsTurnStatus) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = tr("Include with messages"),
                            subtitle = tr("Include your shared battery, Power Save, car mode, and Focus state with messages sent from Conduit."),
                            checked = draft.turnStatus, onCheckedChange = { applyChoices(draft.copy(turnStatus = it)) },
                        )
                    }
                }
            }

            if (showsAlarms) item(key = "sec-alarms") {
                SectionCard(title = tr("Alarms and timers")) {
                    SettingsToggleRow(
                        title = tr("Let Hermes set alarms and timers"),
                        subtitle = tr("Timers run in your Android Clock app. Hermes sees only alarms Conduit set and always asks before cancelling one."),
                        icon = Icons.Rounded.Alarm, iconTint = ConduitColors.Attention,
                        checked = draft.alarms, onCheckedChange = { applyChoices(draft.copy(alarms = it)) },
                    )
                    if (draft.alarms) {
                        val hasClock = remember(ui.canScheduleExactAlarms, ui.syncState.lastAttemptMillis) { controller.alarmSource.hasSystemTimerApp }
                        val canShowTimers = remember(ui.canScheduleExactAlarms, ui.syncState.lastAttemptMillis) { controller.alarmSource.canShowSystemTimers }
                        if (!hasClock) {
                            Column(Modifier.padding(14.dp)) {
                                SettingsNoticeBanner(message = tr("No Clock app on this phone can handle timers."))
                            }
                        } else if (canShowTimers) {
                            ConduitHairlineDivider()
                            PhoneServiceListRow(
                                title = tr("Timers"),
                                subtitle = tr("Managed in your Android Clock app."),
                                trailing = { TextButton(onClick = { controller.alarmSource.openSystemTimers() }) { Text(tr("Clock"), color = ConduitColors.Accent) } },
                            )
                        }
                        if (!ui.canScheduleExactAlarms) {
                            Column(Modifier.padding(14.dp)) {
                                SettingsNoticeBanner(
                                    message = tr("Conduit isn't allowed to set exact alarms. Allow it in Android Settings."),
                                    trailing = {
                                        TextButton(onClick = { controller.alarmSource.exactAlarmSettingsIntent()?.let { runCatching { context.startActivity(it) } } }) {
                                            Text(tr("Settings"), color = ConduitColors.Accent)
                                        }
                                    },
                                )
                            }
                        }
                        ui.alarms.forEach { alarm ->
                            ConduitHairlineDivider()
                            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(alarm.firesAtMs))
                            PhoneServiceListRow(
                                title = alarm.label?.takeIf { it.isNotBlank() } ?: if (alarm.kind == "timer") tr("Timer") else tr("Alarm"),
                                subtitle = listOfNotNull(time, PhoneChangeWording.repeatLabel(alarm.repeats)).joinToString(" · "),
                                trailing = { TextButton(onClick = { controller.cancelAlarm(alarm.id) }) { Text(tr("Cancel"), color = ConduitColors.Destructive) } },
                            )
                        }
                    }
                }
            }

            if (showsPeople) item(key = "sec-people") {
                SectionCard(title = tr("People")) {
                    SettingsToggleRow(
                        title = tr("Share the people you pick"),
                        subtitle = tr("Pick individual people without sharing your whole address book."),
                        icon = Icons.Rounded.People, iconTint = ConduitColors.Accent,
                        checked = draft.contacts, onCheckedChange = { applyChoices(draft.copy(contacts = it)) },
                    )
                    if (draft.contacts && showsContactEdits) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = tr("Let Hermes edit contacts"),
                            subtitle = tr("Hermes can propose adding, updating, or deleting contacts behind a confirmation card."),
                            checked = draft.contactsEdit,
                            onCheckedChange = { on ->
                                if (on && !ui.contactsAccess.canWrite) pendingContactsConsent = true
                                else applyChoices(draft.copy(contactsEdit = on))
                            },
                        )
                    }
                    if (draft.contacts) {
                        if (!ui.contactsAccess.canRead) {
                            Column(Modifier.padding(14.dp)) {
                                SettingsNoticeBanner(
                                    message = tr("Allow Contacts access to keep phone numbers, emails, and birthdays up to date for picked people."),
                                    trailing = {
                                        TextButton(onClick = { pendingContactsConsent = false }) {
                                            Text(tr("Allow"), color = ConduitColors.Accent)
                                        }
                                    },
                                )
                            }
                        }
                        ui.people.forEach { person ->
                            ConduitHairlineDivider()
                            PhoneServiceListRow(
                                title = person.name,
                                subtitle = listOfNotNull(person.relation?.takeIf { it.isNotBlank() }, person.phones.firstOrNull()?.number ?: person.emails.firstOrNull()?.address).joinToString(" · ").takeIf { it.isNotEmpty() },
                                note = ui.peopleProblems[person.id]?.let {
                                    if (it == PhonePersonProblem.NOT_FOUND) tr("No longer in Contacts") else tr("Couldn't refresh from Contacts")
                                },
                                noteColor = ConduitColors.Attention,
                                trailing = {
                                    SmallServiceIconButton(Icons.Rounded.Edit, tr("Edit"), ConduitColors.Accent) { editingPerson = person }
                                    SmallServiceIconButton(Icons.Rounded.Delete, tr("Remove"), ConduitColors.Destructive) { controller.removePerson(person.id) }
                                },
                            )
                        }
                        ConduitHairlineDivider()
                        Row(Modifier.fillMaxWidth().padding(14.dp)) {
                            ConduitAccentButton(tr("Pick a person"), { pickContact.launch(null) }, Modifier.fillMaxWidth(), AccentButtonStyle.TONAL, Icons.Rounded.Add, ui.people.size < PhonePerson.MAXIMUM)
                        }
                    }
                }
            }

            if (showsShortcuts) item(key = "sec-shortcuts") {
                SectionCard(title = tr("Shortcuts")) {
                    SettingsToggleRow(
                        title = tr("Let Hermes run shortcuts you list"),
                        subtitle = tr("Allowlisted Android URI or intent automations run while Conduit is open."),
                        icon = Icons.Rounded.PlayArrow, iconTint = ConduitColors.Voice,
                        checked = draft.shortcuts, onCheckedChange = { applyChoices(draft.copy(shortcuts = it)) },
                    )
                    if (draft.shortcuts) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = tr("Run without asking"),
                            subtitle = tr("When Conduit is open, an allowlisted shortcut runs straight away. Otherwise it waits on a card."),
                            checked = draft.shortcutsAuto, onCheckedChange = { applyChoices(draft.copy(shortcutsAuto = it)) },
                        )
                        draft.shortcutList.forEach { shortcut ->
                            ConduitHairlineDivider()
                            PhoneServiceListRow(
                                title = shortcut.name,
                                subtitle = shortcut.note,
                                note = shortcut.targetValue.takeIf { it.isNotBlank() },
                                noteColor = ConduitColors.TextTertiary,
                                trailing = {
                                    SmallServiceIconButton(Icons.Rounded.Delete, tr("Remove"), ConduitColors.Destructive) {
                                        if (prefs.isOn) controller.removeShortcut(shortcut.id)
                                        else draft = draft.copy(shortcutList = draft.shortcutList.filterNot { it.id == shortcut.id })
                                    }
                                },
                            )
                        }
                        ConduitHairlineDivider()
                        Row(Modifier.fillMaxWidth().padding(14.dp)) {
                            ConduitAccentButton(tr("Add shortcut"), { showAddShortcut = true }, Modifier.fillMaxWidth(), AccentButtonStyle.TONAL, Icons.Rounded.Add, draft.shortcutList.size < PhoneShortcut.MAXIMUM)
                        }
                    }
                }
            }

            if (showsPhotos) item(key = "sec-photos") {
                SectionCard(title = tr("Photos")) {
                    PhotosChoice(
                        on = draft.photos, sharing = prefs.isOn && prefs.photos, access = ui.photosAccess, progress = ui.photosProgress,
                        onChange = { applyChoices(draft.copy(photos = it)) },
                        onAllow = { requestPhotos.launch(MediaStorePhotoCatalog.permissions()) },
                    )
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
            body = tr("Conduit stops sending your calendar, reminders, status, Focus, alarms, people, shortcuts, and photos. Delete what the host already has too?"),
            confirmLabel = tr("Stop sharing and delete"), confirmColor = ConduitColors.Destructive, dismissLabel = tr("Cancel"),
            extraLabel = tr("Turn off, keep it"),
            onExtra = { showTurnOff = false; controller.turnOff(deleteFromHost = false) },
            onConfirm = { showTurnOff = false; controller.turnOff(deleteFromHost = true) },
            onDismiss = { showTurnOff = false },
        )
    }

    pendingContactsConsent?.let { includeWrite ->
        val displayHost = host.ifBlank { tr("your Hermes host") }
        val body = if (includeWrite) {
            trf(
                "Conduit will ask Android for permission to read and edit contacts so it can keep picked people up to date and apply contact edits you approve for the %s profile on %s. Only the people you pick are shared, sealed end to end.",
                profile, displayHost,
            )
        } else {
            trf(
                "Conduit will ask Android for permission to read contacts so it can refresh phone numbers, emails, and birthdays for the people you pick and share them with the %s profile on %s, sealed end to end.",
                profile, displayHost,
            )
        }
        PhoneConfirmDialog(
            title = tr("Contacts access for Hermes"),
            body = body,
            confirmLabel = tr("Continue"), confirmColor = ConduitColors.Accent, dismissLabel = tr("Not now"),
            onConfirm = {
                pendingContactsConsent = null
                if (includeWrite) requestWriteContacts.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS))
                else requestReadContacts.launch(Manifest.permission.READ_CONTACTS)
            },
            onDismiss = { pendingContactsConsent = null },
        )
    }

    editingPerson?.let { person ->
        var relation by remember(person.id) { mutableStateOf(person.relation.orEmpty()) }
        PhoneServiceDialog(person.name, tr("Save"), onDismiss = { editingPerson = null }, onConfirm = { controller.updatePersonRelation(person.id, relation); editingPerson = null }) {
            PhoneDialogField(relation, tr("Relation (e.g. wife, boss)"), PhonePerson.RELATION_LENGTH) { relation = it }
        }
    }

    if (showFocusDialog) {
        val manual = ui.manualFocus
        var label by remember { mutableStateOf(manual?.label.orEmpty()) }
        var active by remember { mutableStateOf(manual?.active == true) }
        var holdCalls by remember { mutableStateOf(manual?.holdCalls == true) }
        PhoneServiceDialog(tr("Focus"), tr("Save"), onDismiss = { showFocusDialog = false }, onConfirm = { controller.setManualFocus(active, label.ifBlank { null }, holdCalls); showFocusDialog = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                PhoneDialogField(label, tr("Name for Hermes"), 40) { label = it }
                SettingsToggleRow(tr("Active"), active, { active = it })
                SettingsToggleRow(tr("Hold calls from Hermes"), holdCalls, { holdCalls = it })
            }
        }
    }

    if (showAddShortcut) {
        AddShortcutDialog(context.packageName, { showAddShortcut = false }) { shortcut ->
            if (prefs.isOn) controller.addOrUpdateShortcut(shortcut)
            else draft = draft.copy(shortcutList = (draft.shortcutList.filterNot { it.id == shortcut.id } + shortcut).take(PhoneShortcut.MAXIMUM))
            showAddShortcut = false
        }
    }
}

@Composable
private fun PhoneServiceListRow(
    title: String,
    subtitle: String? = null,
    note: String? = null,
    noteColor: Color = ConduitColors.TextSecondary,
    stackForLargeText: Boolean = false,
    trailing: @Composable RowScope.() -> Unit,
) {
    val stack = stackForLargeText && LocalDensity.current.fontScale >= 1.35f
    val titleMaxLines = if (stackForLargeText) Int.MAX_VALUE else 1
    val subtitleMaxLines = if (stackForLargeText) Int.MAX_VALUE else 2
    val textContent: @Composable ColumnScope.() -> Unit = {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextPrimary, maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis)
        subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = subtitleMaxLines, overflow = TextOverflow.Ellipsis) }
        note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = noteColor, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
    if (stack) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), content = textContent)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically, content = trailing)
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), content = textContent)
            trailing()
        }
    }
}

@Composable
private fun SmallServiceIconButton(icon: ImageVector, contentDescription: String, tint: Color, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(18.dp)) }
}

@Composable
private fun PhoneServiceDialog(
    title: String,
    confirmLabel: String,
    confirmColor: Color = ConduitColors.Accent,
    confirmEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title) },
        text = content,
        confirmButton = { TextButton(enabled = confirmEnabled, onClick = onConfirm) { Text(confirmLabel, color = if (confirmEnabled) confirmColor else ConduitColors.TextTertiary) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun PhoneDialogField(value: String, label: String, maxChars: Int? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(if (maxChars != null) it.take(maxChars) else it) },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AddShortcutDialog(selfPackageName: String, onDismiss: () -> Unit, onAdd: (PhoneShortcut) -> Unit) {
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var targetType by remember { mutableStateOf(PhoneShortcutTargetType.URI_CALLBACK) }
    var targetValue by remember { mutableStateOf("") }
    var packageName by remember { mutableStateOf("") }
    var expectsCallback by remember { mutableStateOf(true) }
    val trimmedPkg = packageName.trim()
    val valid = name.trim().isNotEmpty() && targetValue.trim().isNotEmpty() &&
        (targetType == PhoneShortcutTargetType.BROADCAST_INTENT && trimmedPkg.isNotEmpty() && !trimmedPkg.equals(selfPackageName, ignoreCase = true) ||
            targetType != PhoneShortcutTargetType.BROADCAST_INTENT && PhoneShortcut.hasAllowedUriScheme(targetValue))

    PhoneServiceDialog(
        title = tr("Add shortcut"), confirmLabel = tr("Add"), confirmEnabled = valid, onDismiss = onDismiss,
        onConfirm = { PhoneShortcut.create(name, note, targetType, targetValue, packageName, expectsCallback)?.let(onAdd) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
            PhoneDialogField(name, tr("Name"), PhoneShortcut.NAME_CHARS) { name = it }
            PhoneDialogField(note, tr("What it does (optional)"), PhoneShortcut.NOTE_CHARS) { note = it }
            SettingsSegmentedBar(
                options = PhoneShortcutTargetType.entries,
                selectedOption = targetType,
                labelOf = {
                    when (it) {
                        PhoneShortcutTargetType.URI_CALLBACK -> tr("Callback URI")
                        PhoneShortcutTargetType.APP_URI -> tr("App URI")
                        PhoneShortcutTargetType.BROADCAST_INTENT -> tr("Broadcast")
                    }
                },
                onSelect = { targetType = it; expectsCallback = it == PhoneShortcutTargetType.URI_CALLBACK },
            )
            PhoneDialogField(targetValue, if (targetType == PhoneShortcutTargetType.BROADCAST_INTENT) tr("Intent action") else tr("URI template")) { targetValue = it }
            PhoneDialogField(packageName, if (targetType == PhoneShortcutTargetType.BROADCAST_INTENT) tr("Target package (required)") else tr("Target package (optional)")) { packageName = it }
            if (targetType == PhoneShortcutTargetType.URI_CALLBACK) {
                SettingsToggleRow(tr("Wait for callback result"), expectsCallback, { expectsCallback = it })
            }
        }
    }
}

/** Photos for Hermes: the choice, what it sends in plain words, and how far describing the library has come. */
@Composable
internal fun PhotosChoice(
    on: Boolean, sharing: Boolean, access: PhonePhotoAccess, progress: PhonePhotoProgress, onChange: (Boolean) -> Unit, onAllow: () -> Unit,
) {
    SettingsToggleRow(
        title = tr("Let Hermes search your photos"),
        icon = Icons.Rounded.PhotoLibrary, iconTint = ConduitColors.Accent,
        checked = on, onCheckedChange = onChange,
    )
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            tr("Conduit describes each photo on this phone, a few at a time while it's open: what's in it (Google's on-device labels), words in the picture, the town or area, and when it was taken. Only that description goes to your Hermes host, for your newest 5,000 photos, never the photo itself."),
            tr("To name the town or area, Conduit looks up the photo's location with this phone's map service, usually Google's. The description also says whether it's a favorite or a screenshot, and its size."),
            tr("When Hermes wants to see a photo, it shows on a card and goes to your host only if you tap Send."),
        ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary) }
        if (on && sharing) {
            if (progress.total > 0) {
                Text(trf("Photos described so far: %s", progress.described), style = MaterialTheme.typography.bodySmall.tabularNumbers(), color = ConduitColors.TextSecondary)
            }
            if (access != PhonePhotoAccess.FULL) {
                SettingsNoticeBanner(
                    message = if (access == PhonePhotoAccess.LIMITED) {
                        tr("Conduit sees only the photos you chose for it. To let Hermes search them all, allow full access for Conduit in Settings.")
                    } else PhoneSettingsText.photosDenied(),
                    trailing = { TextButton(onClick = onAllow) { Text(tr("Allow"), color = ConduitColors.Accent) } },
                )
            }
        }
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
