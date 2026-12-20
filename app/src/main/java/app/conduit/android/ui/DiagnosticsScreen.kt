package app.conduit.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.DiagEntry
import app.conduit.android.data.DiagLog
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > Diagnostics: what the app did recently, in an explicit redacted
 * log, with the host-running and last-event read-outs first.
 */
@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by DiagLog.entries.collectAsStateWithLifecycle()
    val chatStatus by DiagLog.chatStatus.collectAsStateWithLifecycle()
    val directStatus by DiagLog.directStatus.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticePositive by remember { mutableStateOf(false) }

    LaunchedEffect(chatStatus.lastHostEventAt != null || directStatus.lastSweepAt != null) {
        if (chatStatus.lastHostEventAt == null && directStatus.lastSweepAt == null) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    fun report(message: String, positive: Boolean) {
        notice = message
        noticePositive = positive
    }

    val savePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val written = withContext(Dispatchers.IO) {
                    runCatching {
                        val text = DiagLog.snapshotText(context)
                        context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                            ?: error("no output stream")
                    }.isSuccess
                }
                report(if (written) tr("Diagnostics saved.") else tr("Couldn't save diagnostics."), written)
            }
        }
    }

    fun share() {
        scope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching {
                    val text = DiagLog.snapshotText(context)
                    val folder = File(context.cacheDir, "diagnostics").apply { mkdirs() }
                    val file = File(folder, "conduit-diagnostics.txt").apply { writeText(text) }
                    FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                }.getOrNull()
            }
            val shared = uri != null && runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, tr("Share")))
            }.isSuccess
            if (!shared) report(tr("Couldn't share diagnostics."), false)
        }
    }

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Diagnostics"),
        onBack = onBack,
        actions = {
            ConduitControlCapsule {
                ConduitCapsuleIconButton(
                    icon = Icons.Rounded.ContentCopy,
                    contentDescription = tr("Copy"),
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        val copied = runCatching {
                            clipboard?.setPrimaryClip(ClipData.newPlainText(tr("Diagnostics"), DiagLog.snapshotText(context)))
                            clipboard != null
                        }.getOrDefault(false)
                        report(if (copied) tr("Diagnostics copied to clipboard.") else tr("Couldn't copy diagnostics."), copied)
                    },
                )
                ConduitCapsuleIconButton(
                    icon = Icons.Rounded.Save,
                    contentDescription = tr("Save to file"),
                    onClick = { savePicker.launch("conduit-diagnostics.txt") },
                )
                ConduitCapsuleIconButton(
                    icon = Icons.Rounded.Share,
                    contentDescription = tr("Share"),
                    onClick = { share() },
                )
                ConduitCapsuleIconButton(
                    icon = Icons.Rounded.DeleteOutline,
                    contentDescription = tr("Clear"),
                    tint = ConduitColors.Destructive,
                    onClick = {
                        DiagLog.clear()
                        (context.applicationContext as? ConduitApp)?.let { app ->
                            DiagLog.setDirectArmed(
                                app.pushService.shouldRunDirectWatcher() &&
                                    (app.connection.savedCredentials() != null || app.credentialStore.load() != null),
                                log = false,
                            )
                        }
                        report(tr("Diagnostics cleared."), true)
                    },
                )
            }
        },
    ) {
        item(key = "diagnostics-readouts") {
            val running = when (chatStatus.hostRunning) {
                true -> tr("yes")
                false -> tr("no")
                null -> tr("unknown")
            }
            val lastHostEvent = chatStatus.lastHostEventAt?.let { at ->
                trf("Last host event: %ss ago", ((now - at).coerceAtLeast(0L) / 1000L).toString())
            } ?: tr("Last host event: —")
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = trf("Host reports running: %s", running),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = ConduitColors.TextPrimary,
                    )
                    Text(
                        text = lastHostEvent,
                        style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                        color = ConduitColors.TextSecondary,
                    )
                    ConduitHairlineDivider(insetStart = 0.dp, insetEnd = 0.dp)
                    Text(
                        text = trf("Direct Connection armed: %s", if (directStatus.armed) tr("yes") else tr("no")),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ConduitColors.TextPrimary,
                    )
                    Text(
                        text = trf("Profiles polled: %s", directStatus.profilesPolled.joinToString(", ").ifEmpty { "—" }),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ConduitColors.TextSecondary,
                    )
                    Text(
                        text = directStatus.lastSweepAt?.let { trf("Last sweep: %ss ago", ((now - it).coerceAtLeast(0L) / 1000L).toString()) }
                            ?: tr("Last sweep: —"),
                        style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                        color = ConduitColors.TextSecondary,
                    )
                    Text(
                        text = trf("Last poll result: %s", directStatus.lastResult ?: "—"),
                        style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                        color = ConduitColors.TextSecondary,
                    )
                    directStatus.lastError?.let { error ->
                        Text(trf("Last error: %s", error), style = MaterialTheme.typography.bodyMedium, color = ConduitColors.Destructive)
                    }
                }
            }
        }

        notice?.let { message ->
            item(key = "diagnostics-notice") {
                SettingsNoticeBanner(message = message, isPositive = noticePositive, isError = !noticePositive)
            }
        }

        if (entries.isEmpty()) {
            item(key = "diagnostics-empty") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = tr("No events yet."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ConduitColors.TextPrimary,
                    )
                    Text(
                        text = tr("The log keeps only explicit, redacted events."),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                    )
                }
            }
        } else {
            items(entries.asReversed()) { entry ->
                EntryRow(entry)
            }
        }
    }
}

@Composable
private fun EntryRow(entry: DiagEntry) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = entry.tag,
            style = MaterialTheme.typography.labelSmall,
            color = ConduitColors.TextSecondary,
            maxLines = 1,
            modifier = Modifier.widthIn(min = 44.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = entry.message,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = ConduitColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
