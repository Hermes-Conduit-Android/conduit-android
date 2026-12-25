package app.conduit.android.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.ShortcutEvent
import app.conduit.android.launch.ShortcutInboxBrowser
import app.conduit.android.launch.ShortcutInboxEntry
import app.conduit.android.launch.ShortcutInboxScope
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.location.SealedHostClient
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Settings > Shortcuts inbox: reads back and deletes what this phone logged. */
@Composable
fun ShortcutInboxScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val controller = (context.applicationContext as ConduitApp).shortcutInbox
    val snapshot by controller.localState.snapshot.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }

    var scope by remember { mutableStateOf<ShortcutInboxScope?>(null) }
    var entries by remember { mutableStateOf<List<ShortcutInboxEntry>>(emptyList()) }
    var next by remember { mutableStateOf<ShortcutInboxBrowser.Cursor?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var isWorking by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showsDeleteAll by remember { mutableStateOf(false) }
    var tokenLoaded by remember { mutableStateOf(false) }
    var requireToken by remember { mutableStateOf(true) }
    var broadcastToken by remember { mutableStateOf<String?>(null) }
    var tokenCopied by remember { mutableStateOf(false) }
    var showsRegenerateToken by remember { mutableStateOf(false) }
    val waitingCount = scope?.let { snapshot.waiting[it.storageId] } ?: 0

    fun runTask(isDelete: Boolean = false, markLoaded: Boolean = false, block: suspend () -> Unit) {
        coroutineScope.launch {
            isWorking = true
            try {
                block()
                errorMessage = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                errorMessage = errorMessageFor(e, isDelete)
            } finally {
                isWorking = false
                if (markLoaded) loaded = true
            }
        }
    }

    fun load(before: ShortcutInboxBrowser.Cursor?) {
        if (before == null) { scope = controller.activeScope(); loaded = false }
        val current = scope
        val request = current?.let { controller.request(it) }
        if (current == null || request == null) {
            if (current != null) coroutineScope.launch { controller.loadLocalState(current) }
            loaded = true
            errorMessage = tr("Connect to your Hermes dashboard to see what was logged.")
            return
        }
        runTask(markLoaded = true) {
            controller.loadLocalState(current)
            val page = controller.gate.run { controller.browser(current).page(before, request) }
            entries = if (before == null) page.entries else entries + page.entries
            next = page.next
        }
    }

    fun delete(entry: ShortcutInboxEntry) {
        val current = scope ?: return
        runTask(isDelete = true) {
            controller.gate.run { controller.browser(current).delete(listOf(entry.id), controller.request(current)) }
            entries = entries.filterNot { it.id == entry.id }
        }
    }

    fun deleteAll() {
        val current = scope ?: return
        runTask(isDelete = true) {
            controller.gate.run { controller.browser(current).deleteAll(controller.request(current)) }
            entries = emptyList()
            next = null
        }
    }

    fun setRequireToken(required: Boolean) {
        coroutineScope.launch {
            val (saved, token) = withContext(Dispatchers.IO) {
                val ok = controller.broadcastAuth.setTokenRequired(required)
                val currentToken = if (required) controller.broadcastAuth.token() else broadcastToken
                ok to currentToken
            }
            if (saved) requireToken = required
            if (token != null) broadcastToken = token
        }
    }

    fun regenerateToken() {
        coroutineScope.launch {
            val fresh = withContext(Dispatchers.IO) { controller.broadcastAuth.regenerateToken() }
            if (fresh != null) {
                broadcastToken = fresh
                tokenCopied = false
            }
        }
    }

    fun copyToken(token: String) {
        val clip = ClipData.newPlainText(tr("Broadcast token"), token)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        tokenCopied = true
    }

    LaunchedEffect(Unit) {
        val (required, token) = withContext(Dispatchers.IO) {
            val req = controller.broadcastAuth.isTokenRequired()
            req to (if (req) controller.broadcastAuth.token() else controller.broadcastAuth.existingToken())
        }
        requireToken = required
        broadcastToken = token
        tokenLoaded = true
        if (!loaded) load(null)
    }

    LaunchedEffect(tokenCopied) {
        if (tokenCopied) {
            delay(1_500)
            tokenCopied = false
        }
    }

    SettingsSubpageScaffold(
        title = tr("Shortcuts inbox"),
        onBack = onBack,
        anchorItemKeys = mapOf(
            tr("Shortcuts inbox") to "shortcuts-overview",
            tr("Broadcast access") to "shortcuts-broadcast",
            tr("Logged") to "shortcuts-logged-header",
            tr("Delete") to "shortcuts-delete",
        ),
    ) {
        item(key = "shortcuts-overview-header") { ConduitSectionHeader(title = tr("Shortcuts inbox"), horizontalPadding = 0.dp) }
        item(key = "shortcuts-overview") {
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(ConduitSpacing.MD), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                    Text(
                        tr("What your Shortcuts automations logged with Log to Hermes. Hermes can look these up, and Pulse reads them when it's on. Only this phone's events show here, and they're deleted after 30 days."),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                    )
                    if (waitingCount > 0) {
                        SettingsStatusPill(trf("%s waiting on this phone for the next run", waitingCount), ConduitColors.Attention)
                    }
                }
            }
        }

        item(key = "shortcuts-broadcast-header") { ConduitSectionHeader(title = tr("Broadcast access"), horizontalPadding = 0.dp) }
        item(key = "shortcuts-broadcast") {
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        title = tr("Require broadcast token"),
                        subtitle = if (requireToken) {
                            tr("Pass this token in the extra_token extra when sending Log to Hermes broadcasts.")
                        } else {
                            tr("Any app on this phone can send Log to Hermes broadcasts without a token.")
                        },
                        checked = requireToken,
                        onCheckedChange = ::setRequireToken,
                        icon = Icons.Rounded.Key,
                        iconTint = if (requireToken) ConduitColors.Accent else ConduitColors.Attention,
                        enabled = tokenLoaded,
                    )
                    val token = broadcastToken
                    if (requireToken && token != null) {
                        ConduitHairlineDivider(insetStart = ConduitSpacing.MD, insetEnd = ConduitSpacing.MD)
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(ConduitSpacing.MD),
                            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
                        ) {
                            Text(
                                text = token,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = ConduitColors.TextPrimary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(ConduitRadius.RowHighlight))
                                    .background(ConduitColors.TextPrimary.copy(alpha = 0.06f))
                                    .padding(ConduitSpacing.SM),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
                            ) {
                                ConduitAccentButton(
                                    label = if (tokenCopied) tr("Copied") else tr("Copy"),
                                    onClick = { copyToken(token) },
                                    modifier = Modifier.weight(1f),
                                    style = AccentButtonStyle.TONAL,
                                    icon = if (tokenCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                )
                                ConduitAccentButton(
                                    label = tr("Regenerate"),
                                    onClick = { showsRegenerateToken = true },
                                    modifier = Modifier.weight(1f),
                                    style = AccentButtonStyle.TONAL,
                                    icon = Icons.Rounded.Refresh,
                                )
                            }
                        }
                    }
                }
            }
        }

        errorMessage?.let { error ->
            item(key = "shortcuts-error") {
                SettingsNoticeBanner(
                    message = error,
                    isError = true,
                    trailing = { ConduitAccentButton(tr("Try Again"), onClick = { load(null) }, style = AccentButtonStyle.TONAL, enabled = !isWorking) },
                )
            }
        }

        item(key = "shortcuts-logged-header") { ConduitSectionHeader(title = tr("Logged"), horizontalPadding = 0.dp) }

        when {
            !loaded -> item(key = "shortcuts-loading") {
                ConduitSettingsCard(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().padding(vertical = ConduitSpacing.XL), Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = tr("Loading") }, color = ConduitColors.Accent, strokeWidth = 2.dp)
                    }
                }
            }
            entries.isEmpty() && next == null -> item(key = "shortcuts-empty") {
                ConduitEmptyState(
                    icon = Icons.Rounded.Notifications,
                    title = tr("Nothing logged yet"),
                    description = tr("Nothing logged from this phone. Add Log to Hermes to an automation."),
                )
            }
            else -> item(key = "shortcuts-logged") {
                ConduitSettingsCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        entries.forEachIndexed { index, entry ->
                            if (index > 0) ConduitHairlineDivider(insetStart = ConduitSpacing.LG + ConduitSpacing.XL, insetEnd = ConduitSpacing.MD)
                            ShortcutInboxRow(entry, dateFormat, isWorking) { delete(entry) }
                        }
                        if (next != null) {
                            if (entries.isNotEmpty()) ConduitHairlineDivider(insetStart = ConduitSpacing.MD, insetEnd = ConduitSpacing.MD)
                            Box(Modifier.fillMaxWidth().padding(ConduitSpacing.MD)) {
                                ConduitAccentButton(tr("Load More"), onClick = { next?.let(::load) }, modifier = Modifier.fillMaxWidth(), style = AccentButtonStyle.TONAL, enabled = !isWorking)
                            }
                        }
                    }
                }
            }
        }

        if (entries.isNotEmpty() || next != null || waitingCount > 0) {
            item(key = "shortcuts-delete-header") { ConduitSectionHeader(title = tr("Delete"), horizontalPadding = 0.dp) }
            item(key = "shortcuts-delete") {
                ConduitSettingsCard(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().padding(ConduitSpacing.MD)) {
                        ConduitAccentButton(
                            label = tr("Delete Everything From This Phone"),
                            onClick = { showsDeleteAll = true },
                            modifier = Modifier.fillMaxWidth(),
                            style = AccentButtonStyle.DESTRUCTIVE,
                            enabled = !isWorking,
                            icon = Icons.Rounded.DeleteOutline,
                        )
                    }
                }
            }
        }
    }

    if (showsDeleteAll) {
        ConfirmationDialog(
            title = tr("Delete everything this phone logged?"),
            message = tr("Hermes and Pulse can no longer read it. Your automations keep logging new events."),
            confirmLabel = tr("Delete Everything"),
            onConfirm = { showsDeleteAll = false; deleteAll() },
            onDismiss = { showsDeleteAll = false },
            isDestructive = true,
        )
    }

    if (showsRegenerateToken) {
        ConfirmationDialog(
            title = tr("Regenerate broadcast token?"),
            message = tr("Automations using the old token will fail until you update them."),
            confirmLabel = tr("Regenerate"),
            onConfirm = { showsRegenerateToken = false; regenerateToken() },
            onDismiss = { showsRegenerateToken = false },
            isDestructive = true,
        )
    }
}

@Composable
private fun ShortcutInboxRow(entry: ShortcutInboxEntry, dateFormat: DateFormat, isWorking: Boolean, onDelete: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = ConduitSpacing.MD, end = ConduitSpacing.XXS, top = ConduitSpacing.SM, bottom = ConduitSpacing.SM),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
    ) {
        Row(
            modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
        ) {
            Icon(kindIcon(entry.kind), contentDescription = null, tint = ConduitColors.TextSecondary, modifier = Modifier.padding(top = ConduitSpacing.XXS).size(18.dp))
            Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XXS)) {
                val primary = listOfNotNull(
                    entry.source?.takeIf(String::isNotBlank),
                    entry.title?.takeIf(String::isNotBlank),
                ).joinToString(" · ")
                if (primary.isNotEmpty()) {
                    Text(primary, style = MaterialTheme.typography.bodyLarge, color = ConduitColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                entry.text?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                val amount = entry.amount?.takeIf(String::isNotBlank)
                if (entry.atEpochMs != null || amount != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                        entry.atEpochMs?.let {
                            Text(dateFormat.format(Date(it)), style = MaterialTheme.typography.labelSmall.tabularNumbers(), color = ConduitColors.TextSecondary)
                        }
                        amount?.let { Text(it, style = MaterialTheme.typography.labelSmall.tabularNumbers(), color = ConduitColors.TextSecondary) }
                    }
                }
            }
        }
        ConduitCapsuleIconButton(Icons.Rounded.DeleteOutline, tr("Delete this event"), onClick = onDelete, tint = ConduitColors.Destructive, enabled = !isWorking)
    }
}

private fun kindIcon(kind: ShortcutEvent.Kind) = when (kind) {
    ShortcutEvent.Kind.Notification -> Icons.Rounded.Notifications
    ShortcutEvent.Kind.Message -> Icons.Rounded.ChatBubbleOutline
    ShortcutEvent.Kind.Email -> Icons.Rounded.Email
    ShortcutEvent.Kind.Transaction -> Icons.Rounded.CreditCard
    ShortcutEvent.Kind.Nfc -> Icons.Rounded.Nfc
    ShortcutEvent.Kind.Sound -> Icons.Rounded.Hearing
    ShortcutEvent.Kind.Other -> Icons.AutoMirrored.Rounded.Notes
}

private fun errorMessageFor(error: Throwable, isDelete: Boolean): String {
    if (error is DashboardHttpException) {
        if (error.status == 404) SealedHostClient.pluginOffRemedy(error.detail)?.let { return it }
        if (error.status == 404 || (error.status == 409 && HostKeyConflict.isNewerPluginStore(error.detail))) {
            return tr("Update the Conduit plugin on your Hermes host to see and delete what was logged.")
        }
    }
    return if (isDelete) tr("Conduit couldn't reach Hermes, so what it keeps wasn't deleted. Try again once you're connected.")
    else tr("Conduit couldn't reach the inbox on your Hermes host. Try again in a moment.")
}
