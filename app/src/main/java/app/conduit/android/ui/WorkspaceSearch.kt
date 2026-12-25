package app.conduit.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.WorkspaceSearchMatch
import app.conduit.android.data.WorkspaceSearchResult
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.WorkspaceEntry
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard

internal const val CUT_FOLDERS = "Some folders here hold more than Conduit lists. Search finds the rest."
private const val FIRST_MATCHES = "Showing the first matches. Search for something more specific to find the rest."
private const val NOT_ALL_SEARCHED = "This folder is too big to search all of it. There may be more in files that weren't reached."

/** The plugin's cap on names, and on files whose text matches. */
private const val MAX_RESULTS = 200

/** Why [result] is cut short: more matches than the host lists, or more files than it looks through. */
private fun cutNote(result: WorkspaceSearchResult): String =
    tr(if (maxOf(result.names.size, result.matches.size) >= MAX_RESULTS) FIRST_MATCHES else NOT_ALL_SEARCHED)

/** What a search for [words] under [root] found, or why it failed. [round] is the folder's state it was asked in. */
internal class WorkspaceFound(
    val root: String,
    val words: String,
    val round: Int,
    val result: WorkspaceSearchResult?,
    val error: String?,
)

/** A search's rows (iOS `searchResults`). While [searching], what was [found] before for the same words stays. */
internal fun LazyListScope.workspaceResults(
    found: WorkspaceFound?,
    searching: Boolean,
    location: (WorkspaceEntry) -> String,
    names: @Composable (List<WorkspaceEntry>) -> Unit,
    onOpen: (WorkspaceEntry, line: Int) -> Unit,
    onRetry: () -> Unit,
) {
    val spoken = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (searching) {
        item(key = "searching") {
            Row(
                spoken.fillMaxWidth().padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
                Text(tr("Loading…"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val result = found?.result
    if (result == null) {
        if (found != null && !searching) item(key = "search-error") {
            ConduitEmptyState(
                icon = Icons.Rounded.ErrorOutline,
                title = tr("Couldn't search this folder"),
                description = found.error.orEmpty(),
                modifier = spoken,
                actionLabel = tr("Try Again"),
                actionIcon = Icons.Rounded.Refresh,
                onAction = onRetry,
            )
        }
        return
    }
    if (result.names.isEmpty() && result.matches.isEmpty()) {
        if (!searching) item(key = "search-empty") {
            ConduitEmptyState(
                icon = Icons.Rounded.Search,
                title = tr("No Results"),
                // Cut short, the search can't say that nothing matches.
                description = if (result.truncated) cutNote(result) else tr("Nothing in this folder matches."),
                modifier = spoken,
            )
        }
        return
    }
    if (result.names.isNotEmpty()) {
        item(key = "names-header") { ConduitSectionHeader(tr("Names"), spoken, count = result.names.size, horizontalPadding = 2.dp) }
        item(key = "names-card") { names(result.names) }
    }
    if (result.matches.isNotEmpty()) {
        item(key = "matches-header") {
            ConduitSectionHeader(tr("Inside Files"), spoken, count = result.matches.size, horizontalPadding = 2.dp)
        }
        items(result.matches, key = { "match:" + it.entry.path }) { match ->
            WorkspaceMatchCard(match, found.words, location(match.entry)) { onOpen(match.entry, it) }
        }
    }
    if (result.truncated) item(key = "search-cut") { WorkspaceNote(cutNote(result)) }
}

/** A file whose text matched, and its lines, which open it there (iOS `matchRow`). */
@Composable
private fun WorkspaceMatchCard(match: WorkspaceSearchMatch, words: String, location: String, onOpen: (line: Int) -> Unit) {
    ConduitSettingsCard(Modifier.fillMaxWidth(), cornerRadius = ConduitRadius.SettingsCard) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(
                match.entry.name,
                color = ConduitColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
            Text(
                location,
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
            match.lines.forEach { line ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { onOpen(line.number) }
                        .semantics { contentDescription = trf("Line %s: %s", line.number, line.text) }
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    Text(
                        "${line.number}",
                        color = ConduitColors.TextSecondary,
                        style = style,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 28.dp),
                    )
                    // Never cut: the host already keeps it to 160 characters, and the words may come last.
                    Text(highlighted(line.text, words), color = ConduitColors.TextPrimary, style = style)
                }
            }
        }
    }
}

/** [text] with [words] in it bold and tinted. */
private fun highlighted(text: String, words: String): AnnotatedString = buildAnnotatedString {
    append(text)
    val at = text.indexOf(words, ignoreCase = true)
    if (at >= 0) addStyle(SpanStyle(color = ConduitColors.Accent, fontWeight = FontWeight.Bold), at, at + words.length)
}

/** A quiet line under a list. */
@Composable
internal fun WorkspaceNote(text: String) {
    Text(
        text,
        color = ConduitColors.TextSecondary,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 6.dp),
    )
}
