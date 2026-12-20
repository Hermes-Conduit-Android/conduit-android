package app.conduit.android.ui

import app.conduit.android.data.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import app.conduit.android.ui.theme.ConduitColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.conduit.android.proto.Approval
import app.conduit.android.proto.ApprovalStatus

/** Choice emitted by the approval buttons. */
sealed interface ApprovalChoice {
    val choice: String

    data object Once : ApprovalChoice { override val choice = "once" }
    data object Session : ApprovalChoice { override val choice = "session" }
    data object Always : ApprovalChoice { override val choice = "always" }
    data object Deny : ApprovalChoice { override val choice = "deny" }

    companion object {
        /** Exactly once / session / always / deny. */
        val ALL = listOf(Once, Session, Always, Deny)
    }
}

/**
 * Pending command approval. Buttons:
 * Once / This session / Always / Deny → `"once"` / `"session"` / `"always"` / `"deny"`;
 * a session authority's prompt shows only the [Approval.choices] it accepts.
 *
 * A card Hermes withdrew keeps its place but loses its buttons and says why,
 * as iOS' expired card does; one whose answer is on the wire takes no taps.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApprovalCard(
    approval: Approval,
    onChoice: (String) -> Unit,
    modifier: Modifier = Modifier,
    bodyMaxHeight: Dp = 160.dp,
) {
    Card(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = ConduitColors.Surface),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Text(text = tr("Approval required"), style = MaterialTheme.typography.titleSmall)
            key(approval.requestId, approval.serverRequestId, approval.command, approval.description) {
                approval.description?.takeIf { it.isNotBlank() }?.let {
                    SelectionContainer {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = bodyMaxHeight)
                                .verticalScroll(rememberScrollState())
                                .padding(top = 4.dp),
                        ) {
                            Text(text = it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (approval.command.isNotBlank()) {
                    SelectionContainer {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = bodyMaxHeight)
                                .verticalScroll(rememberScrollState())
                                .padding(top = 4.dp),
                        ) {
                            Text(
                                text = approval.command,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
            if (approval.status == ApprovalStatus.Expired) {
                approval.notice?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            } else {
                val enabled = approval.status == ApprovalStatus.Pending
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // The authority refuses a choice its prompt doesn't list
                    // (`session_pending_controls.py:23-35`): only those show.
                    val offered = approval.choices
                    fun shows(choice: String) = offered == null || choice in offered
                    if (shows("once")) {
                        FilledTonalButton(onClick = { onChoice("once") }, enabled = enabled) { Text(tr("Once")) }
                    }
                    if (shows("session")) {
                        FilledTonalButton(onClick = { onChoice("session") }, enabled = enabled) { Text(tr("This session")) }
                    }
                    if (shows("always")) {
                        FilledTonalButton(onClick = { onChoice("always") }, enabled = enabled) { Text(tr("Always")) }
                    }
                    if (shows("deny")) {
                        Button(onClick = { onChoice("deny") }, enabled = enabled) { Text(tr("Deny")) }
                    }
                }
            }
        }
    }
}
