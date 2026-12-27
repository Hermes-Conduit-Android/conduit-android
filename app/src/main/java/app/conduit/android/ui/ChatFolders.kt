package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.unit.sp
import app.conduit.android.data.SessionSubtitle
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.SessionSummary
import app.conduit.android.ui.orbs.ConduitOrb
import app.conduit.android.ui.orbs.OrbState
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitUnreadDot
import app.conduit.android.ui.theme.NeedsYouCountBadge
import app.conduit.android.ui.theme.SettingsSegmentedBar

/** The shared display choice in the Chats filter menu and Manage Categories. */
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

/** Unread and waiting marks for chats behind Show more or the folded Folders heading. */
@Composable
internal fun HiddenChatMarks(chats: List<SessionSummary>, needsApproval: (SessionSummary) -> Boolean) {
    if (chats.any { it.unread == true }) {
        val unread = tr("Unread")
        ConduitUnreadDot(modifier = Modifier.semantics { contentDescription = unread })
    }
    val waiting = chats.count(needsApproval)
    if (waiting > 0) NeedsYouCountBadge(count = waiting)
}

/** A category folder with its newest activity, disclosure and category menu. */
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
    Row(
        Modifier.fillMaxWidth().padding(end = ConduitSpacing.ScreenHorizontal, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).clickable(role = Role.Button) {
                Haptics.tap(view)
                actions.onToggleFolder(name)
            }.semantics { contentDescription = description }
                .padding(start = ConduitSpacing.ScreenHorizontal, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                Icon(
                    folderIcon(name), null,
                    Modifier.size(38.dp).background(tint.copy(alpha = 0.14f), RoundedCornerShape(ConduitRadius.RowHighlight))
                        .padding(9.5.dp),
                    tint,
                )
                if (closed && chats.any { it.unread == true }) {
                    val unread = tr("Unread")
                    ConduitUnreadDot(
                        Modifier.align(Alignment.TopEnd).offset(x = 1.dp, y = (-1).dp)
                            .semantics { contentDescription = unread },
                    )
                }
            }
            Spacer(Modifier.width(ConduitSpacing.MD))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            name,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = ConduitColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            chats.size.toString(),
                            modifier = Modifier.width(IntrinsicSize.Min),
                            style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                            color = ConduitColors.TextSecondary,
                            maxLines = 1,
                        )
                        if (closed) {
                            val waiting = chats.count(needsApproval)
                            if (waiting > 0) NeedsYouCountBadge(count = waiting)
                        }
                    }
                    chats.first().updatedAt?.let { updatedAt ->
                        ClampedFontScale {
                            val style = MaterialTheme.typography.labelLarge.tabularNumbers()
                            Text(
                                sessionTime(LocalContext.current, updatedAt),
                                modifier = Modifier.widthIn(max = 112.dp),
                                style = style,
                                color = ConduitColors.TextTertiary,
                                autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = style.fontSize),
                                maxLines = 1,
                            )
                        }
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
            Spacer(Modifier.width(ConduitSpacing.XS))
            Icon(
                if (closed) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
                null, Modifier.size(20.dp), ConduitColors.TextSecondary,
            )
        }
        ChatCategoryOptions(name, names, actions)
    }
    ConduitHairlineDivider(insetStart = 66.dp, insetEnd = 16.dp)
}
