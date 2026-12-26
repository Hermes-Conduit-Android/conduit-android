package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.conduit.android.data.SessionSubtitle
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.SessionSummary
import app.conduit.android.ui.orbs.ConduitOrb
import app.conduit.android.ui.orbs.OrbState
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitUnreadDot
import app.conduit.android.ui.theme.NeedsYouCountBadge
import app.conduit.android.ui.theme.SettingsSegmentedBar

@Composable
internal fun CategoryDisplay(useFolders: Boolean, onChange: (Boolean) -> Unit) {
    Column(Modifier.padding(ConduitSpacing.SM)) {
        Text(tr("Category display"), style = MaterialTheme.typography.labelMedium, color = ConduitColors.TextSecondary)
        SettingsSegmentedBar(
            options = listOf(false, true),
            selectedOption = useFolders,
            labelOf = { if (it) tr("Folders") else tr("Sections") },
            onSelect = onChange,
        )
    }
}

@Composable
internal fun HiddenChatMarks(chats: List<SessionSummary>, needsApproval: (SessionSummary) -> Boolean) {
    if (chats.any { it.unread == true }) {
        val unread = tr("Unread")
        ConduitUnreadDot(modifier = Modifier.semantics { contentDescription = unread })
    }
    val waiting = chats.count(needsApproval)
    if (waiting > 0) NeedsYouCountBadge(count = waiting)
}

@Composable
internal fun ChatFolderRow(
    name: String,
    chats: List<SessionSummary>,
    closed: Boolean,
    needsApproval: (SessionSummary) -> Boolean,
    working: (SessionSummary) -> Boolean,
    previews: Map<String, String>,
    showPreview: Boolean,
    names: List<String>,
    actions: ChatCategoryActions,
) {
    val view = LocalView.current
    val tint = ConduitColors.folder()
    val count = if (chats.size == 1) tr("1 chat") else trf("%s chats", chats.size)
    val state = if (closed) tr("Closed") else tr("Open")
    val description = trf("%s folder, %s, %s", name, count, state)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clickable(role = Role.Button) {
                Haptics.tap(view)
                actions.onToggleFolder(name)
            }.semantics { contentDescription = description }
                .padding(start = ConduitSpacing.ScreenHorizontal, top = ConduitSpacing.MD, bottom = ConduitSpacing.MD),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
        ) {
            Box(
                Modifier.size(38.dp).background(tint.copy(alpha = 0.14f), RoundedCornerShape(ConduitRadius.RowHighlight)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(folderIcon(name), null, Modifier.size(20.dp), tint)
            }
            Column(Modifier.weight(1f)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                        color = ConduitColors.TextPrimary)
                    Text(chats.size.toString(), style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                        color = ConduitColors.TextSecondary)
                    if (closed) HiddenChatMarks(chats, needsApproval)
                    chats.first().updatedAt?.let {
                        Text(sessionTime(LocalContext.current, it), style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                            color = ConduitColors.TextSecondary)
                    }
                }
                if (closed) {
                    val chat = chats.firstOrNull(needsApproval) ?: chats.firstOrNull(working) ?: chats.first()
                    val waiting = needsApproval(chat)
                    val running = !waiting && working(chat)
                    val detail = when {
                        waiting -> tr("Awaiting your approval")
                        running -> tr("Working")
                        else -> SessionSubtitle.derive(chat.copy(model = null), previews[chat.id], showPreview)
                    }
                    val color = when {
                        waiting -> ConduitColors.Attention
                        running -> ConduitColors.WorkingOrb
                        else -> ConduitColors.TextSecondary
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (running) ConduitOrb(state = OrbState.Working, displaySize = 14.dp)
                        Text(
                            buildAnnotatedString {
                                append(chat.title.ifBlank { tr("Untitled chat") })
                                if (detail != null) withStyle(SpanStyle(color)) { append(" · $detail") }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                            maxLines = if (waiting || running || LocalDensity.current.fontScale > 1.3f) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Icon(
                if (closed) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
                null, Modifier.size(20.dp), ConduitColors.TextSecondary,
            )
        }
        ChatCategoryOptions(name, names, actions)
    }
}
