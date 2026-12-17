package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Handshake
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.BotPortraitStatus
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.orbs.ConduitOrb
import app.conduit.android.ui.theme.ConduitColors

internal data class BotStatusVisual(val tint: Color, val icon: ImageVector, val label: String)

/** Shared color, fallback icon, and localized label for [BotPortraitStatus] pills and list rows. */
@Composable
internal fun botStatusVisual(status: BotPortraitStatus): BotStatusVisual? = when (status) {
    is BotPortraitStatus.NeedsYou -> BotStatusVisual(
        ConduitColors.Attention,
        Icons.Rounded.NotificationsActive,
        if (status.count > 1) trf("%s needs you", status.count) else tr("Needs you"),
    )
    is BotPortraitStatus.Helping -> BotStatusVisual(ConduitColors.Accent, Icons.Rounded.Handshake, trf("Helping %s", status.name))
    is BotPortraitStatus.Working -> BotStatusVisual(
        ConduitColors.WorkingOrb,
        Icons.Rounded.Sync,
        if (status.count > 1) trf("%s working", status.count) else tr("Working"),
    )
    is BotPortraitStatus.Agents -> BotStatusVisual(ConduitColors.Accent, Icons.Rounded.Hub, trf("%s agents", status.count))
    is BotPortraitStatus.InRooms -> BotStatusVisual(
        ConduitColors.Accent,
        Icons.Rounded.Forum,
        if (status.rooms.size == 1) trf("In %s", status.rooms.first()) else trf("In %s rooms", status.rooms.size),
    )
    is BotPortraitStatus.Replying -> BotStatusVisual(
        ConduitColors.WorkingOrb,
        Icons.Rounded.ChatBubbleOutline,
        status.step?.takeIf { it.isNotBlank() } ?: tr("Replying"),
    )
    is BotPortraitStatus.WaitingOn -> BotStatusVisual(ConduitColors.TextSecondary, Icons.Rounded.HourglassTop, trf("Waiting on %s", status.name))
    BotPortraitStatus.Idle -> null
}

/**
 * 8-level strict-priority status pill matching iOS `BotStatusPill` (`V2BotsHome.swift:1978`):
 * shows a [ConduitOrb] while working/replying (unless waiting on the user), else its symbol.
 */
@Composable
fun BotStatusPill(
    status: BotPortraitStatus,
    modifier: Modifier = Modifier,
    onFace: Boolean = false,
    moving: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val visual = botStatusVisual(status) ?: return
    val orbState = ConduitOrb.stateForPortrait(status)
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = if (onFace) 22.dp else 28.dp)
            .clip(shape)
            .background(ConduitColors.Background, shape)
            .background(visual.tint.copy(alpha = 0.14f), shape)
            .border(1.dp, visual.tint.copy(alpha = 0.50f), shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = if (onFace) 3.dp else 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (orbState != null) {
            ConduitOrb(state = orbState, displaySize = if (onFace) 13.dp else 16.dp, moving = moving)
        } else {
            Icon(visual.icon, contentDescription = null, tint = visual.tint, modifier = Modifier.size(11.dp))
        }
        Text(
            text = visual.label,
            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
            color = visual.tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
