package app.conduit.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.tr
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesNotice
import app.conduit.android.proto.NoticeLevel
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.conduitMenuItemColors
import app.conduit.android.ui.theme.rememberReduceMotion

/** Muted in-chat row for a Hermes notice (`notification.show`) with optional tap-to-expand detail. */
@Composable
fun HermesNoticeRow(
    message: ChatMessage,
    level: NoticeLevel,
    canRemove: Boolean,
    onCopy: (String) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val device by ChatDeviceSettings.values.collectAsStateWithLifecycle()
    val detail = message.detail?.trim()?.ifEmpty { null }
    var showsDetail by rememberSaveable(message.id) { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (showsDetail) 180f else 0f,
        animationSpec = ConduitMotion.responseSpec(rememberReduceMotion()),
        label = "hermesNoticeChevron",
    )
    val (symbol, tint) = when (level) {
        NoticeLevel.Info -> Icons.Rounded.Info to ConduitColors.TextSecondary
        NoticeLevel.Warn -> Icons.Rounded.Warning to ConduitColors.Attention
        NoticeLevel.Error -> Icons.Rounded.Cancel to ConduitColors.Destructive
        NoticeLevel.Success -> Icons.Rounded.CheckCircle to ConduitColors.Success
    }
    fun TextStyle.scaled() = copy(
        fontFamily = device.fontStyle.fontFamily(),
        fontWeight = device.fontStyle.bodyFontWeight(),
        fontSize = fontSize * device.textSize.scale,
        lineHeight = lineHeight * device.textSize.scale,
    )
    val interactionSource = remember { MutableInteractionSource() }
    val expandedState = if (detail != null) {
        if (showsDetail) tr("Expanded") else tr("Collapsed")
    } else {
        null
    }

    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = if (detail != null) LocalIndication.current else null,
                    onClickLabel = if (detail != null) tr("Details") else null,
                    role = if (detail != null) SemanticsRole.Button else null,
                    onClick = {
                        if (detail != null) {
                            Haptics.selection(view)
                            showsDetail = !showsDetail
                        }
                    },
                    onLongClick = {
                        Haptics.longPress(view)
                        menuOpen = true
                    },
                )
                .semantics(mergeDescendants = true) {
                    if (expandedState != null) stateDescription = expandedState
                }
                .defaultMinSize(minHeight = 44.dp)
                .padding(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.Top) {
                Icon(symbol, contentDescription = null, tint = tint, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                Text(
                    text = HermesNotice.shownText(message.text),
                    style = MaterialTheme.typography.bodySmall.scaled(),
                    color = ConduitColors.TextSecondary,
                    modifier = Modifier.weight(1f),
                )
                if (detail != null) {
                    Icon(
                        ConduitIcons.ChevronDown,
                        contentDescription = null,
                        tint = ConduitColors.TextTertiary,
                        modifier = Modifier.padding(top = 2.dp).size(14.dp).rotate(chevronRotation),
                    )
                }
            }
            if (showsDetail && detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelMedium.scaled(),
                    color = ConduitColors.TextSecondary,
                    modifier = Modifier.padding(start = 22.dp),
                )
            }
        }
        ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(tr("Copy")) },
                leadingIcon = { Icon(ConduitIcons.Copy, contentDescription = null, modifier = Modifier.size(18.dp)) },
                colors = conduitMenuItemColors(),
                onClick = {
                    menuOpen = false
                    onCopy(listOfNotNull(message.text, detail).joinToString("\n\n"))
                },
            )
            if (canRemove) {
                DropdownMenuItem(
                    text = { Text(tr("Remove")) },
                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    colors = conduitMenuItemColors(destructive = true),
                    onClick = {
                        menuOpen = false
                        onRemove()
                    },
                )
            }
        }
    }
}
