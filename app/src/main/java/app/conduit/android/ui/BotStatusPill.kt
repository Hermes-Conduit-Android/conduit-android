package app.conduit.android.ui

import app.conduit.android.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.BotPortraitStatus
import app.conduit.android.ui.theme.ConduitColors

/**
 * The capsule under a bot's name that says what it is doing (iOS
 * `BotStatusPill`, V2BotsHome.swift:1978): a colored capsule with the words
 * of [BotPortraitStatus.title]. An idle bot says nothing.
 */
@Composable
fun BotStatusPill(
    status: BotPortraitStatus,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val title = status.title
    if (title.isEmpty()) return
    val tint = when (status.tone) {
        BotPortraitStatus.Tone.Orange -> Color(0xFFFF9F0A)
        BotPortraitStatus.Tone.Blue -> Color(0xFF0A84FF)
        BotPortraitStatus.Tone.Accent -> ConduitColors.Accent
        BotPortraitStatus.Tone.Secondary -> ConduitColors.TextSecondary
    }
    Text(
        text = tr(title),
        color = tint,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.14f), CircleShape)
            .border(1.dp, tint.copy(alpha = 0.35f), CircleShape)
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier,
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}
