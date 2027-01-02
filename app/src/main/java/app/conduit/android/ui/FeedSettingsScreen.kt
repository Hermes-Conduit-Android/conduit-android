package app.conduit.android.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.PersistableBundle
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Numbers
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.Feed
import app.conduit.android.data.FeedDot
import app.conduit.android.data.FeedDots
import app.conduit.android.data.FeedIcon
import app.conduit.android.data.FeedIcons
import app.conduit.android.data.FeedListener
import app.conduit.android.data.FeedLook
import app.conduit.android.data.FeedPush
import app.conduit.android.data.FeedRow
import app.conduit.android.data.FeedsApi
import app.conduit.android.data.FeedsState
import app.conduit.android.data.FeedsStore
import app.conduit.android.data.feedErrorText
import app.conduit.android.data.feedTestCommand
import app.conduit.android.data.formattingLocale
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.SettingsBadgeRow
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.DateFormat
import java.util.Date

/** One change at a time on a feed page, and why the last one failed. The feeds themselves are the store's. */
internal class FeedChangesViewModel(private val store: FeedsStore, private val dashboard: String?) : ViewModel() {
    data class State(
        val busy: Boolean = false,
        val failure: String? = null,
        /** The feed just made, with its profile. Kept here so a rotation meanwhile still leads to it. */
        val created: Pair<String, Feed>? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private fun <T> run(why: (Throwable) -> String = ::feedErrorText, onDone: (T) -> Unit, work: suspend () -> Result<T>) {
        if (_state.value.busy) return
        _state.value = State(busy = true)
        viewModelScope.launch {
            val result = work()
            _state.value = State(failure = result.exceptionOrNull()?.let(why))
            result.onSuccess(onDone)
        }
    }

    fun refresh() {
        viewModelScope.launch { store.refresh() }
    }

    fun <T> change(onDone: (T) -> Unit = {}, work: suspend FeedsApi.() -> T) = run(onDone = onDone) { store.change(dashboard, work) }

    fun create(profile: String, name: String, push: FeedPush) =
        run(onDone = { feed: Feed -> _state.update { it.copy(created = profile to feed) } }) { store.create(dashboard, profile, name, push) }

    fun saveListener(profile: String, changes: JsonObject) = run<Unit>(
        why = { if (it is DashboardHttpException && it.status == 403) listenerOwner else feedErrorText(it) },
        onDone = {},
    ) { store.change(dashboard) { saveListener(profile, changes) } }

    /** Reads the sender token for one copy, with the listener as it is now; the token goes to [onToken] and nowhere else. */
    fun token(row: FeedRow, onToken: (Pair<String, FeedListener?>) -> Unit) = run(onDone = onToken) {
        runCatching { store.api(dashboard).token(row.source.profile, row.feed.id) }
    }
}

private val listenerOwner: String
    get() = tr("One listener on the Hermes host takes every feed's reports. Only the host's owner can change it.")

/** A feed's name, notifications and history, what its senders need, and the host's listener (iOS `V2FeedSettingsForm`). */
@Composable
internal fun FeedSettingsScreen(
    store: FeedsStore,
    changes: FeedChangesViewModel,
    dashboard: String?,
    profile: String,
    feedId: String,
    /** The dashboard's address, whose host senders use when the listener takes the network's. */
    dashboardUrl: String?,
    onDeleted: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val feeds by store.state.collectAsStateWithLifecycle()
    val state by changes.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(changes) {
        changes.refresh()
        onPauseOrDispose {}
    }
    val row = feeds.row(profile, feedId).takeIf { feeds.dashboardId == dashboard }
    // The row may be from before a read that failed: say so, or it passes for current.
    val stale = feeds.failed[profile].takeIf { row != null }
    SettingsSubpageScaffold(
        title = row?.feed?.name ?: tr("Settings"),
        subtitle = row?.source?.label,
        onBack = onBack,
        listState = failureListState(state.failure ?: stale),
        actions = { ConduitControlCapsule { ConduitCapsuleIconButton(Icons.Rounded.Refresh, tr("Refresh"), changes::refresh) } },
    ) {
        (state.failure ?: stale)?.let { item(key = "failure") { SettingsNoticeBanner(it, isError = true) } }
        if (row == null) {
            val why = feeds.failed[profile] ?: tr("This feed is gone from its host.").takeIf { profile in feeds.answered }
            if (why != null) item(key = "gone") { Note(why) }
            return@SettingsSubpageScaffold
        }
        val listener = feeds.listeners[profile]
        val folders = feeds.rows.map { it.feed.group }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.sorted()
        fun save(change: JsonObject) = changes.change<Feed> { update(profile, feedId, change) }
        val dotKey = feeds.dotKey(row)
        item(key = "feed") { FeedSection(feeds, row, rememberFeedLooks(feeds.rows).of(row.feed), folders, !state.busy, ::save) }
        row.feed.hermesReports?.let { allowed ->
            item(key = "hermes") {
                ConduitSettingsCard(Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        tr("Let Hermes file reports"), allowed, { save(buildJsonObject { put("hermes_reports", it) }) },
                        icon = Icons.Rounded.SmartToy, enabled = !state.busy,
                    )
                }
                Note(tr("Hermes can add its own reports to this feed without asking each time, from chats and scheduled jobs. Turn this off to stop it."))
            }
        }
        section("sending", tr("Sending reports")) { SendingSection(row, listener, dashboardUrl, !state.busy, changes) }
        if (listener != null) section("listener", tr("Listener")) {
            ListenerSection(listener, !state.busy) { changes.saveListener(profile, it) }
        }
        item(key = "danger") { DangerSection(!state.busy, { keep -> changes.change<Feed> { rotate(profile, feedId, keep) } }) {
            changes.change({ _: Unit ->
                FeedIcons.choose(context, feedId, null)
                FeedDots.choose(context, dotKey, null)
                onDeleted()
            }) { delete(profile, feedId) }
        } }
    }
}

/** Failures show first on the page, so one brings the top back into view. */
@Composable
private fun failureListState(failure: String?): LazyListState = rememberLazyListState().also { list ->
    LaunchedEffect(failure) { if (failure != null) list.scrollToItem(0) }
}

private fun LazyListScope.section(key: String, title: String, content: @Composable () -> Unit) {
    item(key = "$key-header") { ConduitSectionHeader(title, horizontalPadding = 0.dp) }
    item(key = key) { content() }
}

@Composable
private fun FeedSection(
    feeds: FeedsState,
    row: FeedRow,
    look: FeedLook,
    folders: List<String>,
    enabled: Boolean,
    save: (JsonObject) -> Unit,
) = Column {
    val feed = row.feed
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column {
            EditRow(tr("Name"), Icons.Rounded.Edit, feed.name, feed.name, enabled) { save(buildJsonObject { put("name", it) }) }
            ConduitHairlineDivider()
            EditRow(
                tr("Folder"), Icons.Rounded.Folder, feed.group.ifEmpty { tr("None") }, feed.group, enabled,
                mayBeEmpty = true, suggestions = folders,
            ) { save(buildJsonObject { put("group", it) }) }
            ConduitHairlineDivider()
            IconRow(feed, look)
            ConduitHairlineDivider()
            SettingsToggleRow(
                tr("Pinned"), feed.pinned, { save(buildJsonObject { put("pinned", it) }) },
                icon = Icons.Rounded.PushPin, enabled = enabled,
            )
            ConduitHairlineDivider()
            SettingsToggleRow(
                tr("Muted"), feed.muted, { save(buildJsonObject { put("muted", it) }) },
                icon = Icons.Rounded.NotificationsOff, enabled = enabled,
                subtitle = tr("A muted feed sends no notifications and stays out of All unread."),
            )
            ConduitHairlineDivider()
            if (feed.inboxDot != null) {
                ChoiceRow(
                    tr("Inbox dot"), Icons.Rounded.MarkEmailUnread, feed.inboxDot.wire,
                    FeedDot.entries.map { it.wire to it.title }, enabled, stackValue = true,
                ) { save(buildJsonObject { put("inbox_dot", it) }) }
                Note(tr("Which unread reports light the dot on Inbox. The feed's own count and its notifications don't change."))
                ConduitHairlineDivider()
            } else if (feed.dotUnread == null) {
                DotRow(feeds, row)
                ConduitHairlineDivider()
            }
            PushRow(feed.push, enabled) { save(buildJsonObject { put("push", it.wire) }) }
            ConduitHairlineDivider()
            EditRow(
                tr("Keep reports"), Icons.Rounded.History, daysText(feed.keepDays), "${feed.keepDays}", enabled,
                numbers = 1..365,
                note = { days ->
                    if ((days.toIntOrNull() ?: feed.keepDays) < feed.keepDays) {
                        tr("Reports older than this are deleted from the host now, for every device.")
                    } else {
                        tr("In days, from 1 to 365.")
                    }
                },
            ) { save(buildJsonObject { put("keep_days", it.toInt()) }) }
        }
    }
    Note(tr("A critical report notifies on Badge only too."))
}

@Composable
private fun SendingSection(
    row: FeedRow,
    listener: FeedListener?,
    dashboardUrl: String?,
    enabled: Boolean,
    changes: FeedChangesViewModel,
) = Column {
    val path = row.feed.path
    if (path == null || listener == null) {
        Note(tr("The host's listener can't take reports for this profile."))
        return@Column
    }
    val context = LocalContext.current
    val address = listener.address(path, dashboardUrl)
    var copied by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1_500)
            copied = null
        }
    }

    @Composable
    fun copyRow(title: String, icon: ImageVector, subtitle: String? = null, onCopy: () -> Unit) = SettingsBadgeRow(
        title, icon, onCopy,
        subtitle = subtitle,
        trailingValue = if (copied == title) tr("Copied") else tr("Copy").takeIf { subtitle != null },
        showChevron = false,
        enabled = enabled,
    )
    if (!listener.enabled) Note(tr("The host isn't listening for reports. Turn it on below."))
    else if (listener.state != "listening") {
        Note(trf("The host isn't listening on port %s. Another program may have it: choose another port below.", "${listener.port}"))
    }
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column {
            val (addressTitle, tokenTitle, commandTitle) = Triple(tr("Address"), tr("Token"), tr("Copy a Test Command"))
            copyRow(addressTitle, Icons.Rounded.Link, address) {
                // As it is now, like the token it goes with: the port may have moved since this was read.
                changes.token(row) { (_, now) ->
                    context.copyText(addressTitle, (now ?: listener).address(path, dashboardUrl))
                    copied = addressTitle
                    if (now != listener) changes.refresh()
                }
            }
            ConduitHairlineDivider()
            copyRow(tokenTitle, Icons.Rounded.Key, "••••••••••••") {
                changes.token(row) { (token, _) ->
                    context.copyText(tokenTitle, token, secret = true)
                    copied = tokenTitle
                }
            }
            // It sends the token: only to a port the notifier says is its own.
            if (listener.listening) {
                ConduitHairlineDivider()
                copyRow(commandTitle, Icons.Rounded.Terminal) {
                    changes.token(row) { (token, now) ->
                        if (now?.listening == true) {
                            context.copyText(commandTitle, feedTestCommand(now.address(path, dashboardUrl), token), secret = true)
                            copied = commandTitle
                        } else {
                            changes.refresh()
                        }
                    }
                }
            }
        }
    }
    row.feed.oldTokenUntil?.takeIf { it * 1000 > System.currentTimeMillis() }?.let { until ->
        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, formattingLocale())
        Note(trf("The old token works until %s.", time.format(Date((until * 1000).toLong()))))
    }
    Note(
        if (listener.hostOnly) tr("Only programs on the Hermes host itself can post to this address.")
        else tr("Senders must reach the Hermes host itself on this port. A proxy in front of the dashboard doesn't pass it on."),
    )
    Note(tr("Post JSON with a title, and optionally a body in Markdown, a severity (info, warning or critical) and links, with the token as a Bearer token."))
}

@Composable
private fun ListenerSection(listener: FeedListener, enabled: Boolean, save: (JsonObject) -> Unit) = Column {
    // Each one changes every feed on the host, so each asks first.
    var turning by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var binding by rememberSaveable { mutableStateOf<String?>(null) }
    val binds = listOf("auto" to tr("Like the dashboard"), "local" to tr("This host only"), "network" to tr("The network"))
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column {
            SettingsToggleRow(tr("Take reports"), listener.enabled, { turning = it }, icon = Icons.Rounded.Sensors, enabled = enabled)
            ConduitHairlineDivider()
            SettingsInfoRow(
                tr("Status"),
                when (listener.state) {
                    "listening" -> trf("Listening on port %s", "${listener.port}")
                    "taken" -> trf("Port %s is in use", "${listener.port}")
                    // On, but nothing answers: just turned on, or a program that isn't a web server has the port.
                    else -> if (listener.enabled) tr("Not listening") else tr("Off")
                },
            )
            ConduitHairlineDivider()
            ChoiceRow(tr("Reachable from"), Icons.Rounded.Lan, listener.bind, binds, enabled) { binding = it }
            ConduitHairlineDivider()
            EditRow(
                tr("Port"), Icons.Rounded.Numbers, "${listener.port}", "${listener.port}", enabled,
                numbers = FeedListener.PORTS,
                note = { trf("From %s to %s. Every feed's address changes, so give each sender its new one.", "1024", "65535") },
            ) { save(buildJsonObject { put("port", it.toInt()) }) }
        }
    }
    Note(listenerOwner)
    turning?.let { on ->
        ConfirmationDialog(
            title = if (on) tr("Take reports on this host?") else tr("Stop taking reports on this host?"),
            message = if (on) listenerReach(listener.port, listener.hostOnly)
            else tr("Every feed on this host stops taking reports, and senders get an error."),
            confirmLabel = if (on) tr("Turn On") else tr("Turn Off"),
            isDestructive = !on,
            onConfirm = { turning = null; save(buildJsonObject { put("enabled", on) }) },
            onDismiss = { turning = null },
        )
    }
    binding?.let { bind ->
        ConfirmationDialog(
            title = binds.first { it.first == bind }.second,
            message = when (bind) {
                "auto" -> tr("The listener takes the same addresses as the dashboard. If the network reaches the dashboard, it reaches this port too.")
                else -> listenerReach(listener.port, hostOnly = bind == "local")
            },
            confirmLabel = tr("Change"),
            onConfirm = { binding = null; save(buildJsonObject { put("bind", bind) }) },
            onDismiss = { binding = null },
        )
    }
}

private fun listenerReach(port: Int, hostOnly: Boolean): String =
    if (hostOnly) trf("Hermes listens on port %s for programs on its own host. Each report needs its feed's token.", "$port")
    else trf("Hermes listens on port %s for every device that can reach its host, over plain HTTP. Each report needs its feed's token.", "$port")

@Composable
private fun DangerSection(enabled: Boolean, rotate: (keepOld: Boolean) -> Unit, delete: () -> Unit) {
    var rotating by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column {
            SettingsBadgeRow(tr("New Token…"), Icons.Rounded.Key, { rotating = true }, showChevron = false, enabled = enabled)
            ConduitHairlineDivider()
            SettingsBadgeRow(
                tr("Delete Feed…"), Icons.Rounded.DeleteOutline, { deleting = true },
                iconTint = ConduitColors.Destructive, showChevron = false, enabled = enabled,
            )
        }
    }
    if (rotating) FeedDialog(
        title = tr("Make a new token?"),
        onDismiss = { rotating = false },
        actions = {
            DialogAction(tr("Replace Now"), ConduitColors.Destructive) { rotating = false; rotate(false) }
            DialogAction(tr("Keep the Old One for a Day")) { rotating = false; rotate(true) }
        },
    ) { Text(tr("Senders using the old token are refused once it stops working."), style = MaterialTheme.typography.bodySmall) }
    if (deleting) ConfirmationDialog(
        title = tr("Delete this feed?"),
        message = tr("Its reports are deleted too. Senders are told the feed is gone."),
        confirmLabel = tr("Delete"),
        isDestructive = true,
        onConfirm = { deleting = false; delete() },
        onDismiss = { deleting = false },
    )
}

/** New Feed: a name, how it notifies and, with several profiles, which one keeps it (iOS `V2FeedCreateSheet`). */
@Composable
internal fun FeedCreateScreen(
    store: FeedsStore,
    changes: FeedChangesViewModel,
    onCreated: (profile: String, feed: Feed) -> Unit,
    onBack: () -> Unit,
) {
    val feeds by store.state.collectAsStateWithLifecycle()
    val state by changes.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.created) { state.created?.let { (profile, feed) -> onCreated(profile, feed) } }
    var name by rememberSaveable { mutableStateOf("") }
    var push by rememberSaveable { mutableStateOf(FeedPush.BADGE) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val profile = feeds.sources.firstOrNull { it.profile == chosen }?.profile ?: feeds.sources.firstOrNull()?.profile
    SettingsSubpageScaffold(title = tr("New Feed"), onBack = onBack, listState = failureListState(state.failure)) {
        state.failure?.let { item(key = "failure") { SettingsNoticeBanner(it, isError = true) } }
        item(key = "name") {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(NAME_CHARS) },
                    label = { Text(tr("Name")) },
                    singleLine = true,
                    enabled = !state.busy,
                    colors = editorFieldColors(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    modifier = Modifier.fillMaxWidth(),
                )
                Note(tr("For example Backups, Home Assistant or Server checks."))
            }
        }
        item(key = "push") {
            Column {
                ConduitSettingsCard(Modifier.fillMaxWidth()) { PushRow(push, !state.busy) { push = it } }
                Note(tr("A critical report notifies on Badge only too."))
            }
        }
        if (feeds.sources.size > 1 && profile != null) item(key = "profile") {
            Column {
                ConduitSettingsCard(Modifier.fillMaxWidth()) {
                    val choices = feeds.sources.map { it.profile to (it.label ?: it.profile) }
                    ChoiceRow(tr("Keep in"), Icons.Rounded.Person, profile, choices, !state.busy) { chosen = it }
                }
                Note(tr("Hermes in that profile can read this feed's reports."))
            }
        }
        feeds.listeners[profile]?.takeIf { !it.enabled }?.let { listener ->
            item(key = "listener") {
                Note(
                    tr("The first feed also turns on the host's listener, unless its owner turned it off.") + " " +
                        listenerReach(listener.port, listener.hostOnly),
                )
            }
        }
        item(key = "create") {
            ConduitAccentButton(
                label = tr("Create"),
                enabled = !state.busy && name.isNotBlank() && profile != null,
                modifier = Modifier.fillMaxWidth(),
                style = AccentButtonStyle.PRIMARY,
                onClick = { profile?.let { changes.create(it, name.trim(), push) } },
            )
        }
    }
}

/** Pin, Mute and Settings, in a feed's row menu and on its page. */
@Composable
internal fun FeedManageMenuItems(feed: Feed, close: () -> Unit, onChange: (JsonObject) -> Unit, onSettings: () -> Unit) {
    FeedMenuItem(if (feed.pinned) tr("Unpin") else tr("Pin"), Icons.Rounded.PushPin) {
        close()
        onChange(buildJsonObject { put("pinned", !feed.pinned) })
    }
    FeedMenuItem(
        if (feed.muted) tr("Unmute") else tr("Mute"),
        if (feed.muted) Icons.Rounded.Notifications else Icons.Rounded.NotificationsOff,
    ) {
        close()
        onChange(buildJsonObject { put("muted", !feed.muted) })
    }
    FeedMenuItem(tr("Settings"), Icons.Rounded.Settings) { close(); onSettings() }
}

/** The feed's mark in the Inbox. The notifier keeps none, so it is this phone's own and needs no connection. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IconRow(feed: Feed, look: FeedLook) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsBadgeRow(tr("Icon"), Icons.Rounded.Palette, { open = true }, trailingValue = look.icon.title)
    if (!open) return
    fun pick(icon: FeedIcon?) {
        open = false
        FeedIcons.choose(context, feed.id, icon)
    }
    FeedDialog(tr("Icon"), { open = false }, { DialogAction(tr("Automatic")) { pick(null) } }) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            FlowRow(Modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(4.dp), Arrangement.spacedBy(4.dp)) {
                FeedIcon.entries.forEach { icon ->
                    val picked = icon == look.icon
                    Box(
                        Modifier.size(52.dp).clip(CircleShape)
                            .then(if (picked) Modifier.border(2.dp, ConduitColors.Accent, CircleShape) else Modifier)
                            .selectable(picked, role = Role.RadioButton) { pick(icon) }
                            .semantics { contentDescription = icon.title },
                        Alignment.Center,
                    ) { FeedMarkCircle(look.copy(icon = icon)) }
                }
            }
            Note(tr("Only this phone uses it."))
        }
    }
}

/** Whether ordinary reports light the Inbox dot. This phone's own, like [IconRow]. */
@Composable
private fun DotRow(feeds: FeedsState, row: FeedRow) {
    val context = LocalContext.current
    val saved by FeedDots.criticalOnly.collectAsStateWithLifecycle()
    val dot = if (feeds.isCriticalOnly(row, saved)) FeedDot.CRITICAL else FeedDot.ALL
    ChoiceRow(
        tr("Inbox dot"), Icons.Rounded.MarkEmailUnread, dot.wire, listOf(FeedDot.ALL, FeedDot.CRITICAL).map { it.wire to it.title },
        enabled = true, subtitle = tr("Critical only leaves ordinary reports waiting without lighting the dot."),
    ) { picked -> FeedDots.choose(context, feeds.dotKey(row), FeedDot.of(picked)) }
}

@Composable
private fun PushRow(push: FeedPush, enabled: Boolean, onPick: (FeedPush) -> Unit) = ChoiceRow(
    tr("Notifications"), Icons.Rounded.Notifications, push.wire, FeedPush.entries.map { it.wire to it.title }, enabled,
) { onPick(FeedPush.of(it)) }

@Composable
private fun ChoiceRow(
    title: String,
    icon: ImageVector,
    value: String,
    choices: List<Pair<String, String>>,
    enabled: Boolean,
    subtitle: String? = null,
    stackValue: Boolean = false,
    onPick: (String) -> Unit,
) {
    val label = choices.firstOrNull { it.first == value }?.second ?: value
    var open by remember { mutableStateOf(false) }
    Box {
        SettingsBadgeRow(
            title, icon, { open = true },
            subtitle = if (stackValue) label else subtitle,
            // The chosen value narrows the row: let the line under the title wrap in full.
            subtitleMaxLines = Int.MAX_VALUE,
            trailingValue = label.takeUnless { stackValue },
            enabled = enabled,
        )
        ConduitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { (id, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; if (id != value) onPick(id) })
            }
        }
    }
}

/** A row whose value is typed in a dialog: text, or a whole number within [numbers]. */
@Composable
private fun EditRow(
    title: String,
    icon: ImageVector,
    shown: String,
    value: String,
    enabled: Boolean,
    mayBeEmpty: Boolean = false,
    numbers: IntRange? = null,
    suggestions: List<String> = emptyList(),
    note: ((typed: String) -> String)? = null,
    onSave: (String) -> Unit,
) {
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsBadgeRow(title, icon, { typed = value }, trailingValue = shown, enabled = enabled)
    val text = typed ?: return
    val wanted = text.trim()
    val fits = if (numbers == null) mayBeEmpty || wanted.isNotEmpty() else wanted.toIntOrNull()?.let { it in numbers } == true
    FeedDialog(
        title = title,
        onDismiss = { typed = null },
        actions = {
            DialogAction(tr("Save"), enabled = fits && wanted != value) { typed = null; onSave(wanted) }
        },
    ) {
        Column {
            OutlinedTextField(
                value = text,
                onValueChange = { typed = if (numbers == null) it.take(NAME_CHARS) else it.filter(Char::isDigit).take(5) },
                singleLine = true,
                colors = editorFieldColors(),
                keyboardOptions = if (numbers == null) KeyboardOptions(capitalization = KeyboardCapitalization.Words)
                else KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            suggestions.filterNot { it == wanted }.take(MAX_SUGGESTIONS).forEach { DialogAction(it) { typed = it } }
            note?.let { Note(it(wanted)) }
        }
    }
}

@Composable
private fun FeedDialog(title: String, onDismiss: () -> Unit, actions: @Composable () -> Unit, content: @Composable () -> Unit) =
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = ConduitColors.TextPrimary,
        textContentColor = ConduitColors.TextSecondary,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = content,
        confirmButton = actions,
        dismissButton = { DialogAction(tr("Cancel"), ConduitColors.TextSecondary, onClick = onDismiss) },
    )

@Composable
private fun DialogAction(
    label: String,
    color: androidx.compose.ui.graphics.Color = ConduitColors.Accent,
    enabled: Boolean = true,
    onClick: () -> Unit,
) = TextButton(onClick, enabled = enabled) { Text(label, color = if (enabled) color else ConduitColors.TextTertiary) }

@Composable
private fun Note(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = ConduitColors.TextSecondary,
    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
)

private fun Context.copyText(label: String, text: String, secret: Boolean = false) {
    val clip = ClipData.newPlainText(label, text)
    // Keeps the token out of the clipboard preview; Android before 13 ignores it.
    if (secret) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

/** "30 days", in the app's language. */
private fun daysText(days: Int): String =
    MeasureFormat.getInstance(formattingLocale(), MeasureFormat.FormatWidth.WIDE).format(Measure(days, MeasureUnit.DAY))

/** The plugin cuts a longer name or folder. */
private const val NAME_CHARS = 60
private const val MAX_SUGGESTIONS = 5
