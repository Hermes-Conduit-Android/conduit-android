package app.conduit.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.MarkEmailRead
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import app.conduit.android.ConduitApp
import app.conduit.android.data.FeedGoneException
import app.conduit.android.data.FeedReport
import app.conduit.android.data.FeedReportRow
import app.conduit.android.data.FeedsStore
import app.conduit.android.data.feedErrorText
import app.conduit.android.data.feedReportPrompt
import app.conduit.android.data.formattingLocale
import app.conduit.android.data.tr
import app.conduit.android.net.BoundDestinationChangedException
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitChatCard
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.ReadableContentWidth
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.voice.ReadAloudController
import app.conduit.android.voice.faceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal sealed interface FeedReportPhase {
    data object Loading : FeedReportPhase
    data class Shown(val row: FeedReportRow) : FeedReportPhase

    /** Nothing to show, with why. [canRetry] false: asking again can't help. */
    data class Failed(val message: String, val canRetry: Boolean) : FeedReportPhase
}

/**
 * One report, read when it opens: a list keeps only excerpts, and a notification names only ids.
 * It shows only if [feed] holds it on [dashboard], the one it was listed or notified from.
 */
internal class FeedReportViewModel(
    private val store: FeedsStore,
    private val dashboard: String?,
    private val profile: String,
    private val feed: String,
    private val report: String,
) : ViewModel() {
    private val _phase = MutableStateFlow<FeedReportPhase>(FeedReportPhase.Loading)
    val phase: StateFlow<FeedReportPhase> = _phase.asStateFlow()
    private var reading: Job? = null

    init {
        viewModelScope.launch {
            store.marks.collect { mark ->
                _phase.update { if (it is FeedReportPhase.Shown) FeedReportPhase.Shown(mark.applyTo(it.row)) else it }
            }
        }
        load()
    }

    fun load() {
        if (reading?.isActive == true || _phase.value is FeedReportPhase.Shown) return
        _phase.value = FeedReportPhase.Loading
        reading = viewModelScope.launch {
            _phase.value = try {
                val read = store.api(dashboard).report(profile, report)
                if (read.feedId != feed || read.id != report) throw FeedGoneException()
                FeedReportPhase.Shown(FeedReportRow(profile, read))
            } catch (e: CancellationException) {
                throw e
            } catch (_: FeedGoneException) {
                FeedReportPhase.Failed(tr("This report is no longer on its host. It may have been deleted, or its feed's time limit passed."), canRetry = false)
            } catch (_: BoundDestinationChangedException) {
                FeedReportPhase.Failed(tr("This report is on another dashboard. Open that dashboard in Settings, then try again."), canRetry = true)
            } catch (e: Exception) {
                FeedReportPhase.Failed(feedErrorText(e), canRetry = true)
            }
        }
    }

    suspend fun mark(row: FeedReportRow, read: Boolean): Boolean = store.mark(dashboard, row, read)

    /** The report's dashboard is still the one signed in, so a new chat would be on it. */
    fun onItsDashboard(): Boolean = store.isSignedInTo(dashboard)
}

@Composable
internal fun FeedReportScreen(
    viewModel: FeedReportViewModel,
    /** Hermes is connected: a report that couldn't be read before is asked for again. */
    connected: Boolean,
    onAsk: (profile: String, words: String) -> Unit,
    onBack: () -> Unit,
    /** Reads the report aloud on tap; null hides its speaker. */
    player: ReadAloudController? = (LocalContext.current.applicationContext as? ConduitApp)?.readAloud,
) {
    val phase by viewModel.phase.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var notice by remember { mutableStateOf<String?>(null) }
    // Once per opening: a report marked unread again stays so through a rotation.
    var markedOnOpen by rememberSaveable { mutableStateOf(false) }

    val elsewhere = tr("This report is on another dashboard. Open that dashboard in Settings, then try again.")
    fun mark(row: FeedReportRow, read: Boolean) {
        scope.launch { if (!viewModel.mark(row, read)) notice = tr("Couldn't update the read state.") }
    }
    LaunchedEffect(connected) { if (connected) viewModel.load() }
    val shown = (phase as? FeedReportPhase.Shown)?.row
    LaunchedEffect(shown?.key) {
        if (shown == null || markedOnOpen) return@LaunchedEffect
        // Read means seen: not one opened behind the lock screen or another app.
        lifecycle.withResumed { markedOnOpen = true }
        if (!shown.report.read) mark(shown, true)
    }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(NOTICE_DURATION_MS)
            notice = null
        }
    }
    ConduitBackdrop(drifts = false) {
        Column(Modifier.fillMaxSize()) {
            ConduitTopBar(title = shown?.report?.feedName ?: tr("Report"), onBack = onBack)
            ReadableContentWidth(Modifier.weight(1f), ConduitReadableWidth.LIST_MAX) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()
                        .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    notice?.let { SettingsNoticeBanner(it) }
                    when (val now = phase) {
                        FeedReportPhase.Loading -> Box(Modifier.fillMaxWidth().padding(48.dp), Alignment.Center) {
                            CircularProgressIndicator(color = ConduitColors.Accent)
                        }
                        is FeedReportPhase.Failed -> InboxCenteredMessage(
                            Icons.Rounded.WarningAmber, now.message, tr("Try Again").takeIf { now.canRetry }, onAction = viewModel::load,
                        )
                        is FeedReportPhase.Shown -> FeedReportCard(
                            report = now.row.report,
                            onAsk = {
                                if (viewModel.onItsDashboard()) onAsk(now.row.profile, feedReportPrompt(now.row.report))
                                else notice = elsewhere
                            },
                            player = player,
                            // The signed-in dashboard speaks, so it only reads its own reports.
                            onReadAloud = { id, words ->
                                if (player?.isPaused == true && player.isActive(id)) player.togglePause()
                                else if (viewModel.onItsDashboard()) player?.toggle(id, words)
                                else notice = elsewhere
                            },
                            onToggleRead = { mark(now.row, !now.row.report.read) },
                        )
                    }
                }
            }
            player?.let { ReadAloudPlayerBar(it, Modifier.navigationBarsPadding()) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedReportCard(
    report: FeedReport,
    onAsk: () -> Unit,
    player: ReadAloudController?,
    onReadAloud: (id: String, words: String) -> Unit,
    onToggleRead: () -> Unit,
) {
    val context = LocalContext.current
    ConduitChatCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(report.severity.icon, null, Modifier.size(18.dp), tint = report.severity.tint)
                Text(report.severity.title, style = MaterialTheme.typography.labelLarge, color = report.severity.tint, modifier = Modifier.weight(1f))
                Text(formatFeedDateTime(report.at), style = MaterialTheme.typography.labelMedium, color = ConduitColors.TextSecondary)
                if (player != null) {
                    val id = "feed-report:${report.id}"
                    ReadAloudButton(player.faceOf(id)) { onReadAloud(id, report.readAloudText) }
                }
            }
            SelectionContainer {
                Text(
                    report.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = ConduitColors.TextPrimary,
                    modifier = Modifier.semantics { heading() },
                )
            }
            report.filedBy?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = ConduitColors.TextSecondary) }
            report.shownBody.takeIf { it.isNotBlank() }?.let { ReportMarkdown(it) }
            report.links.forEach { link ->
                // Level with the words above; the button's own padding would set it in.
                TextButton(modifier = Modifier.widthIn(min = 1.dp), contentPadding = PaddingValues(vertical = 8.dp), onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url))) } }) {
                    Text(link.title, color = ConduitColors.Accent, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.padding(start = 6.dp).size(16.dp), tint = ConduitColors.Accent)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ConduitAccentButton(tr("Ask Hermes"), onAsk, icon = Icons.Rounded.ChatBubbleOutline)
                ConduitAccentButton(tr("Copy"), {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(report.feedName, copyText(report)))
                }, Modifier.heightIn(min = 40.dp), style = AccentButtonStyle.TONAL, icon = Icons.Rounded.ContentCopy)
                ConduitAccentButton(
                    if (report.read) tr("Mark as Unread") else tr("Mark as Read"),
                    onToggleRead,
                    Modifier.heightIn(min = 40.dp),
                    style = AccentButtonStyle.TONAL,
                    icon = if (report.read) Icons.Rounded.MarkEmailUnread else Icons.Rounded.MarkEmailRead,
                )
            }
        }
    }
}

private fun copyText(report: FeedReport): String =
    (listOfNotNull(report.title, report.filedBy, report.shownBody.trim()) + report.links.map { it.url }).filter { it.isNotEmpty() }.joinToString("\n\n")

private fun formatFeedDateTime(atSeconds: Double): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(formattingLocale())
        .format(Instant.ofEpochMilli((atSeconds * 1000).toLong()).atZone(ZoneId.systemDefault()))
