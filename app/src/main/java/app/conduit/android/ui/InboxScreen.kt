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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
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
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.LocalShellBottomChrome
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().conduitSoftEdgeFade(top = 8.dp, bottom = 16.dp),
                            contentPadding = PaddingValues(top = 4.dp, bottom = bottomClearance + 16.dp),
                        ) {
                            itemsIndexed(inboxState.items, key = { _, item -> item.sessionId }) { index, item ->
                                InboxItemRow(
                                    item = item,
                                    onOpen = { Haptics.selection(view); store.openItem(item, onOpenChat) },
                                    onToggleRead = { toggleRead(item) },
                                )
                                if (index < inboxState.items.lastIndex) {
                                    ConduitHairlineDivider(insetStart = 34.dp, insetEnd = ConduitSpacing.ScreenHorizontal)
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
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 10.dp),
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = if (item.unread) FontWeight.SemiBold else FontWeight.Medium),
                                color = if (item.unread) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
                                maxLines = 1,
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
                                text = formatInboxRelativeTime(item.deliveredAtSeconds),
                                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                                color = ConduitColors.TextSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                    Text(
                        text = item.trimmedPreview.ifEmpty { tr("No preview") },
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
