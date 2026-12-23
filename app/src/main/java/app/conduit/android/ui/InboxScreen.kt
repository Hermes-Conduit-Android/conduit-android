package app.conduit.android.ui

import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.AbsoluteUnit
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.MarkEmailRead
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.ArtifactLogic
import app.conduit.android.data.HermesInboxItem
import app.conduit.android.data.HermesInboxReadOutcome
import app.conduit.android.data.HermesInboxStore
import app.conduit.android.data.formattingLocale
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.LocalShellBottomChrome
import app.conduit.android.ui.theme.ReadableContentWidth
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import app.conduit.android.ui.work.BotWorkTextRender
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.abs

/** Shared accessibility label for Inbox shortcuts (Bots Home pill and Chats top bar). */
internal fun inboxContentDescription(unreadCount: Int): String =
    if (unreadCount > 0) trf("Inbox, %s unread", unreadCount) else tr("Inbox")

/** Hermes scheduled-job Inbox (`inbox.list` / `inbox.read`; iOS `V2InboxPage`). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun InboxScreen(
    store: HermesInboxStore,
    connected: Boolean,
    onOpenChat: (storedId: String, profile: String?) -> Unit,
    onBack: (() -> Unit)? = null,
    showBackButton: Boolean = true,
    /** Makes the first Inbox feed; null when this Hermes takes none. */
    onNewFeed: (() -> Unit)? = null,
) {
    val inboxState by store.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val bottomChrome = LocalShellBottomChrome.current
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomClearance = maxOf(bottomChrome, navBarBottom)

    var refreshing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Pair<Int, String>?>(null) }

    val currentScope = inboxState.scope.ifEmpty { store.currentScopeKey() }
    LaunchedEffect(currentScope) { store.refresh() }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(NOTICE_DURATION_MS)
            notice = null
        }
    }

    fun triggerRefresh() {
        if (refreshing || !connected) return
        scope.launch {
            refreshing = true
            try { store.refresh() } finally { refreshing = false }
        }
    }

    fun toggleRead(item: HermesInboxItem) {
        Haptics.selection(view)
        val startScope = store.currentScopeKey()
        scope.launch {
            val outcome = store.markRead(item.sessionId, read = item.unread)
            if (startScope == store.currentScopeKey() && outcome == HermesInboxReadOutcome.FAILED) {
                notice = ((notice?.first ?: 0) + 1) to tr("Couldn't update the read state.")
            }
        }
    }

    ConduitBackdrop(drifts = false) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                ConduitTopBar(
                    title = tr("Inbox"),
                    onBack = if (showBackButton) onBack else null,
                    actions = {
                        ConduitControlCapsule {
                            onNewFeed?.let { ConduitCapsuleIconButton(Icons.Rounded.Add, tr("New Feed"), it) }
                            if (refreshing) {
                                Box(Modifier.size(44.dp), Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(16.dp), ConduitColors.Accent, strokeWidth = 2.dp)
                                }
                            } else {
                                ConduitCapsuleIconButton(
                                    icon = Icons.Rounded.Refresh,
                                    contentDescription = tr("Refresh"),
                                    enabled = connected,
                                    onClick = { Haptics.selection(view); triggerRefresh() },
                                )
                            }
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(Modifier.fillMaxSize().padding(top = innerPadding.calculateTopPadding())) {
                notice?.let { (_, message) ->
                    SettingsNoticeBanner(
                        message = message,
                        modifier = Modifier
                            .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp)
                            .clickable { notice = null },
                    )
                }
                RefreshErrorBanner(inboxState.refreshError)

                when {
                    inboxState.unsupported -> InboxCenteredMessage(
                        icon = Icons.Rounded.Inbox,
                        message = tr("This Hermes doesn't have an Inbox."),
                        bottomClearance = bottomClearance,
                    )
                    !inboxState.loaded && inboxState.loadError != null -> InboxCenteredMessage(
                        icon = Icons.Rounded.WarningAmber,
                        message = inboxState.loadError.orEmpty(),
                        actionLabel = tr("Retry"),
                        actionEnabled = !refreshing && connected,
                        bottomClearance = bottomClearance,
                        onAction = { Haptics.selection(view); triggerRefresh() },
                    )
                    !inboxState.loaded -> Box(Modifier.fillMaxSize().padding(bottom = bottomClearance), Alignment.Center) {
                        CircularProgressIndicator(color = ConduitColors.Accent)
                    }
                    inboxState.items.isEmpty() -> Box(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(bottom = bottomClearance),
                        contentAlignment = Alignment.Center,
                    ) {
                        ConduitEmptyState(
                            icon = Icons.Rounded.Inbox,
                            title = tr("Inbox is empty"),
                            description = tr("Scheduled jobs that deliver to Inbox appear here so you can catch up without cluttering Bot Chat."),
                        )
                    }
                    else -> PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = ::triggerRefresh,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) {
                        ReadableContentWidth(maxWidth = ConduitReadableWidth.LIST_MAX) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize().conduitSoftEdgeFade(top = 8.dp, bottom = 16.dp),
                                contentPadding = PaddingValues(bottom = bottomClearance + 16.dp),
                            ) {
                                inboxDays(inboxState.items).forEach { (day, rows) ->
                                    item(key = "day-$day") {
                                        if (day != null) ConduitSectionHeader(inboxDayTitle(day)) else Spacer(Modifier.height(16.dp))
                                    }
                                    itemsIndexed(rows, key = { _, item -> item.sessionId }) { index, item ->
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = ConduitSpacing.ScreenHorizontal)
                                                .cardSlice(first = index == 0, last = index == rows.lastIndex),
                                        ) {
                                            InboxItemRow(
                                                item = item,
                                                onOpen = { Haptics.selection(view); store.openItem(item, onOpenChat) },
                                                onToggleRead = { toggleRead(item) },
                                            )
                                            if (index > 0) ConduitHairlineDivider(insetStart = 30.dp, insetEnd = 0.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RefreshErrorBanner(error: String?) {
    if (error.isNullOrBlank()) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.WarningAmber, null, Modifier.size(16.dp), tint = ConduitColors.TextSecondary)
        Text(error, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
    }
}

@Composable
internal fun InboxCenteredMessage(
    icon: ImageVector,
    message: String,
    actionLabel: String? = null,
    actionEnabled: Boolean = true,
    bottomClearance: androidx.compose.ui.unit.Dp = 0.dp,
    onAction: (() -> Unit)? = null,
) {
    Box(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 24.dp + bottomClearance), Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(icon, null, Modifier.size(32.dp), tint = ConduitColors.TextSecondary)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextSecondary, textAlign = TextAlign.Center)
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                ConduitAccentButton(actionLabel, style = AccentButtonStyle.TONAL, enabled = actionEnabled, onClick = onAction)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun InboxItemRow(
    item: HermesInboxItem,
    onOpen: () -> Unit,
    onToggleRead: () -> Unit,
) {
    val toggleLabel = if (item.unread) tr("Mark as Read") else tr("Mark as Unread")
    val toggleIcon = if (item.unread) Icons.Rounded.MarkEmailRead else Icons.Rounded.MarkEmailUnread
    val readStateLabel = if (item.unread) tr("Unread") else tr("Read")
    var menuOpen by remember { mutableStateOf(false) }

    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.StartToEnd) {
            onToggleRead()
            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = true,
        enableDismissFromEndToStart = false,
        backgroundContent = {
            if (dismissState.dismissDirection == SwipeToDismissBoxValue.StartToEnd) {
                Row(
                    modifier = Modifier.fillMaxSize().background(ConduitColors.Accent.copy(alpha = 0.20f)).padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(toggleIcon, null, Modifier.size(20.dp), tint = ConduitColors.Accent)
                    Text(toggleLabel, style = MaterialTheme.typography.labelLarge, color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold)
                }
            }
        },
    ) {
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("inbox.row.${item.sessionId}")
                    .semantics(mergeDescendants = true) { stateDescription = readStateLabel }
                    .combinedClickable(onClick = onOpen, onLongClick = { menuOpen = true })
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    Modifier
                        .padding(top = 6.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (item.unread) ConduitColors.Accent else Color.Transparent)
                        .clearAndSetSemantics {},
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = if (item.unread) FontWeight.Bold else FontWeight.Medium),
                                color = ConduitColors.TextPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (item.running) {
                                Text(
                                    text = tr("Running"),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = ConduitColors.Attention,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(ConduitColors.Attention.copy(alpha = 0.18f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (item.deliveredAtSeconds > 0.0) {
                            Text(
                                text = formatInboxRowTime(item.deliveredAtSeconds),
                                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                                color = ConduitColors.TextSecondary,
                                maxLines = 1,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                    val preview = remember(item.preview, item.jobName) { inboxPreviewText(item.preview, item.jobName) }
                    Text(
                        text = preview.ifEmpty { tr("No preview") },
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                @Composable
                fun action(label: String, icon: ImageVector, onClick: () -> Unit) = DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Icon(icon, null, Modifier.size(18.dp)) },
                    onClick = { menuOpen = false; onClick() },
                )
                action(tr("Open"), Icons.Rounded.ChatBubbleOutline, onOpen)
                action(toggleLabel, toggleIcon, onToggleRead)
            }
        }
    }
}

/**
 * A row's slice of its day's card: the rows of one day draw a single rounded card between them,
 * while each stays a list item of its own.
 */
@Composable
internal fun Modifier.cardSlice(first: Boolean, last: Boolean): Modifier {
    val fill = ConduitColors.CardFill
    val stroke = ConduitColors.CardStroke
    val round = ConduitRadius.SettingsCard
    val top = if (first) round else 0.dp
    val bottom = if (last) round else 0.dp
    return clip(RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)).drawBehind {
        val radius = round.toPx()
        val line = 0.5.dp.toPx()
        // Past the slice's own edge where the card goes on, so the clip leaves only its sides.
        val from = if (first) 0f else -2 * radius
        val to = if (last) size.height else size.height + 2 * radius
        drawRoundRect(fill, Offset(0f, from), Size(size.width, to - from), CornerRadius(radius))
        drawRoundRect(
            stroke, Offset(line / 2, from + line / 2), Size(size.width - line, to - from - line), CornerRadius(radius), style = Stroke(line),
        )
    }
}

private fun inboxDate(deliveredAtSeconds: Double, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli((deliveredAtSeconds * 1_000.0).toLong()).atZone(zone).toLocalDate()

/** The rows by the day they arrived, newest first as Hermes lists them; a null day has no time to go by. */
internal fun inboxDays(items: List<HermesInboxItem>, zone: ZoneId = ZoneId.systemDefault()): List<Pair<LocalDate?, List<HermesInboxItem>>> =
    items.groupBy { item -> item.deliveredAtSeconds.takeIf { it > 0.0 }?.let { inboxDate(it, zone) } }.toList()

private fun inboxDayTitle(day: LocalDate): String {
    val zone = ZoneId.systemDefault()
    return ArtifactLogic.dayTitle(day.atStartOfDay(zone).toInstant().toEpochMilli(), locale = formattingLocale(), zone = zone)
}

/** The clock time a report arrived: the heading above it already names the day. */
internal fun formatInboxRowTime(deliveredAtSeconds: Double, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(formattingLocale())
        .format(Instant.ofEpochMilli((deliveredAtSeconds * 1_000.0).toLong()).atZone(zone))

// `inbox.list` sends the report's first 280 characters on one line, with no ellipsis (Hermes `cron/inbox.py`),
// so marks that open a line sit mid-text and the last mark can be cut in half.
private const val HOST_PREVIEW_CHARS = 280
private val CODE_SPAN = Regex("""(`+)(?:(?!\1).)+\1""")
private val TABLE_RULE = Regex("""\|(?: ?(?::?-{2,}:?|:-:?|-:) ?\|)+""")

/** Headings, rules and quotes. A `>` before a number is a comparison, as in "Latency: > 500 ms". */
private val LINE_MARK = Regex("""(^| )(?:#{2,6}|-{3,}|\*{3,})(?= |$)|(^|(?<=[.:!?|][*_]{0,3}) )>(?= [^\d$€£])""")

/** A star that opens a list item, not one between two numbers. */
private val STAR_BULLET = Regex("""(?<![^ ])(?:(?<!\d )\*(?= \S)|\*(?= [^\d ]))""")

/**
 * A row's preview as plain text: Markdown marks dropped, and the job's name too where the report only
 * repeats it above this line. The report itself is never changed.
 */
internal fun inboxPreviewText(preview: String, jobName: String): String {
    var text = preview.trim()
    if (preview.codePointCount(0, preview.length) >= HOST_PREVIEW_CHARS) text += "..."
    text = withoutRepeatedName(text, jobName.trim())
    val table = TABLE_RULE.containsMatchIn(text)
    text = outsideCode(text) { part ->
        val cells = if (table) TABLE_RULE.replace(part, "") else part
        // Not "$1$2": before Android 11 a group that matched nothing is written out as "null".
        val lines = LINE_MARK.replace(cells) { it.groupValues[1] + it.groupValues[2] }
        // Stars in a row are a schedule such as "0 9 * * 1-5", not a list.
        val words = if ("* *" in lines) lines else STAR_BULLET.replace(lines, "•")
        if (table) words.replace(Regex(""" *\| *\| *"""), "; ").replace("|", "·") else words
    }
    return BotWorkTextRender.plainPreview(text).replace(Regex(""" {2,}"""), " ").trim(' ', '·', ';')
}

/** Only a name set apart by bold, a colon or a dash: "Backup check finished" is a sentence, and stays one. */
private fun withoutRepeatedName(text: String, name: String): String {
    if (name.isEmpty()) return text
    val opening = Regex("""^[# ]*(?:\*\*)?${Regex.escape(name)}(?:(?::?\*\*:?|:)(?: [-–—])?| [-–—]) +""", RegexOption.IGNORE_CASE)
    val cut = opening.find(text)?.value ?: return text
    // Bold that goes on past the name keeps its opening mark.
    return (if (cut.split("**").size == 2) "**" else "") + text.substring(cut.length)
}

private fun outsideCode(text: String, change: (String) -> String): String {
    val out = StringBuilder()
    var from = 0
    for (code in CODE_SPAN.findAll(text)) {
        out.append(change(text.substring(from, code.range.first))).append(code.value)
        from = code.range.last + 1
    }
    return out.append(change(text.substring(from))).toString()
}

private val RELATIVE_UNITS = listOf(
    86_400L * 365L to RelativeUnit.YEARS,
    86_400L * 30L to RelativeUnit.MONTHS,
    86_400L to RelativeUnit.DAYS,
    3_600L to RelativeUnit.HOURS,
    60L to RelativeUnit.MINUTES,
)

internal fun formatInboxRelativeTime(
    deliveredAtSeconds: Double,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val deliveredMs = (deliveredAtSeconds * 1_000.0).toLong()
    val deltaSec = (nowMs - deliveredMs) / 1_000L
    val absSec = abs(deltaSec)
    return runCatching {
        val fmt = RelativeDateTimeFormatter.getInstance(formattingLocale())
        val match = RELATIVE_UNITS.firstOrNull { absSec >= it.first }
            ?: return@runCatching fmt.format(Direction.PLAIN, AbsoluteUnit.NOW)
        val dir = if (deltaSec >= 0) Direction.LAST else Direction.NEXT
        fmt.format((absSec / match.first).toDouble(), dir, match.second)
    }.getOrElse {
        DateUtils.getRelativeTimeSpanString(deliveredMs, nowMs, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
    }
}

internal const val NOTICE_DURATION_MS = 3_500L
