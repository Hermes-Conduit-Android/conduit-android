package app.conduit.android.ui

import app.conduit.android.data.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ui.theme.ConduitColors

/**
 * Reorder Bots (iOS `Reorder Bots`, the list Bots Home's menu opens): the bots
 * in the order Bots Home shows them, each with Move Earlier and Move Later.
 * iOS also drags a portrait in the grid; that is not built, so this list is
 * how the order is set. Every list of bots follows it.
 */
@Composable
fun BotReorderScreen(viewModel: BotsViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // The bots as the order puts them, pinned or not: the order is by name.
    val shown = state.visible
    val names = shown.map(state::orderKey)
    InfoPage(title = tr("Reorder Bots"), onBack = onBack) {
        Footnote("Bots Home, New Group Chat and Mention a Bot follow this order. Pinned bots stay first.")
        InfoSection(tr("Bots")) {
            shown.forEachIndexed { index, bot ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BotFace(bot, size = 40.dp, picture = state.pictureOf(bot))
                    state.combined?.mark(bot)?.let { DashboardBadge(it, Modifier.padding(start = 6.dp)) }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        tr(bot.displayLabel),
                        color = ConduitColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        enabled = index > 0 && shown[index - 1].isPinned == bot.isPinned,
                        onClick = { viewModel.stepBot(state.orderKey(bot), -1, names) },
                    ) {
                        Icon(ConduitIcons.ArrowUp, tr("Move Earlier"), tint = ConduitColors.TextPrimary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(
                        enabled = index < shown.lastIndex && shown[index + 1].isPinned == bot.isPinned,
                        onClick = { viewModel.stepBot(state.orderKey(bot), 1, names) },
                    ) {
                        Icon(ConduitIcons.ArrowUp, tr("Move Later"), tint = ConduitColors.TextPrimary, modifier = Modifier.size(20.dp).rotate(180f))
                    }
                }
            }
        }
    }
}
