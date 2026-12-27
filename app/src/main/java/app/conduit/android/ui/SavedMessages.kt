package app.conduit.android.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.ChatCache
import app.conduit.android.data.ChatScope
import app.conduit.android.data.MatchLine
import app.conduit.android.data.SavedChatHit
import app.conduit.android.data.SavedChatResults
import app.conduit.android.data.SavedChatSearch
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.Role
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A pause in typing before the saved chats are read. */
private const val SEARCH_DELAY_MS = 200L

/** What the Chats search finds in the messages saved on this phone; null with nothing to search for, and until the first answer. */
@Composable
internal fun savedMessages(cache: ChatCache?, scopes: List<ChatScope>, query: String): State<SavedChatResults?> {
    // One for each search, so what was found for other words never shows under these.
    val found = remember(cache, scopes, query) { mutableStateOf<SavedChatResults?>(null) }
    LaunchedEffect(found) {
        if (cache == null || query.isBlank()) return@LaunchedEffect
        delay(SEARCH_DELAY_MS)
        found.value = withContext(Dispatchers.IO) { SavedChatSearch.search(cache, scopes, query) { ensureActive() } }
    }
    return found
}

/** What the Chats search finds in saved messages, and how one opens. */
internal class SavedSearch(
    /** Null until the search is done. */
    val results: SavedChatResults?,
    /** The bot a hit is from. */
    val botName: (ChatScope) -> String?,
    val onOpen: (SavedChatHit) -> Unit,
)

/** The "In messages" section below the chats a search found by name. */
internal fun LazyListScope.savedMessageItems(search: SavedSearch) {
    val results = search.results
    item(key = "saved-header") {
        ConduitSectionHeader(title = tr("In messages"), count = results?.hits?.size?.takeIf { it > 0 })
    }
    if (results == null) {
        item(key = "saved-note") {
            Text(
                tr("Searching saved chats…"),
                style = MaterialTheme.typography.bodySmall,
                color = ConduitColors.TextSecondary,
                modifier = Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.XS),
            )
        }
        return
    }
    item(key = "saved-note") {
        Column(Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.XS)) {
            if (results.hits.isEmpty()) {
                Text(tr("Nothing found on this phone"), style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextPrimary)
            }
            Text(savedChatsNote(results), style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
        }
    }
    items(results.hits, key = { "saved-${it.scope}-${it.sessionId}-${it.messageId}" }) { hit ->
        SavedMessageRow(hit, search.botName(hit.scope), onOpen = { search.onOpen(hit) })
    }
}

/** How many saved chats were searched and how old the copy is. */
internal fun savedChatsNote(results: SavedChatResults): String {
    val newest = results.newestCopy ?: return tr("No chats are saved on this phone yet.")
    val searched = trf("Saved chats searched: %s. Last saved: %s.", results.chats, ago(newest))
    return if (results.hasMore) searched + " " + tr("Only the newest messages are listed.") else searched
}

/** "5 minutes ago", and "just now" where the system would say "in 0 minutes". */
internal fun ago(time: Long, now: Long = System.currentTimeMillis()): String =
    if (now - time < DateUtils.MINUTE_IN_MILLIS) tr("just now")
    else DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS).toString()

@Composable
private fun SavedMessageRow(hit: SavedChatHit, botName: String?, onOpen: () -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = SemanticsRole.Button, onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.SM),
        verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XXS),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = hit.title ?: tr("Chat"),
                style = MaterialTheme.typography.titleSmall,
                color = ConduitColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            hit.saidAt?.let { at ->
                Text(
                    text = DateUtils.formatDateTime(context, at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH),
                    style = MaterialTheme.typography.labelMedium,
                    color = ConduitColors.TextSecondary,
                )
            }
        }
        for (line in hit.lines) {
            Text(marked(line), style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextPrimary, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        Text(
            text = listOfNotNull(
                tr("You").takeIf { hit.role == Role.User },
                botName,
                trf("Saved %s", ago(hit.savedAt)),
            ).joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = ConduitColors.TextSecondary,
        )
    }
}

/** Bold as well as tinted, so the words stand out without color too. */
private fun marked(line: MatchLine): AnnotatedString = buildAnnotatedString {
    append(line.text)
    val style = SpanStyle(fontWeight = FontWeight.Bold, background = ConduitColors.Accent.copy(alpha = 0.22f))
    line.marks.forEach { addStyle(style, it.first, it.last + 1) }
}

/** The message a chat opens at, held until that chat's screen takes it. */
internal object ChatMessageHandoff {
    private var pending: Pair<String, String>? = null

    /** [stored] is the chat route's stored id. */
    @Synchronized
    fun put(stored: String, messageId: String) {
        pending = stored to messageId
    }

    /** Whichever chat opens next clears it, so it never turns up in one opened later. */
    @Synchronized
    fun take(stored: String?): String? = pending.also { pending = null }?.takeIf { it.first == stored }?.second
}
