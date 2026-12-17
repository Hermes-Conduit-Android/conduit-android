package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.conduit.android.data.GroupRoomSession
import app.conduit.android.data.GroupRoomSettings
import app.conduit.android.data.tr
import app.conduit.android.proto.GroupMember
import app.conduit.android.proto.GroupRoomContext
import app.conduit.android.proto.GroupRouting
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Group Settings (iOS `GroupRoomSettingsSheet`): purpose, shared notes, and
 * where the host routes, who answers (Everyone, a Lead, or Auto).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupRoomSettingsSheet(
    session: GroupRoomSession,
    initial: GroupRoomContext,
    hostModes: List<String>?,
    members: List<GroupMember>,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    val original = remember { initial }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    // The save's retry key, kept while the settings sent with it are.
    var attempt by remember { mutableStateOf<Pair<String, GroupRoomContext>?>(null) }
    val scope = rememberCoroutineScope()
    val modes = GroupRoomSettings.modes(hostModes, original)
    val canSave = GroupRoomSettings.canSave(draft, original, members, saving)

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = ConduitColors.Background,
    ) {
        Column(
            Modifier.padding(horizontal = 16.dp).navigationBarsPadding().verticalScroll(rememberScrollState()),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss, enabled = !saving) { Text(tr("Cancel")) }
                Text(
                    tr("Group Settings"), color = ConduitColors.TextPrimary, style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                if (saving) {
                    CircularProgressIndicator(Modifier.size(22.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                } else {
                    TextButton(
                        enabled = canSave,
                        onClick = {
                            val context = GroupRoomSettings.normalized(draft)
                            val key = attempt?.takeIf { it.second == context }?.first
                                ?: "context-${UUID.randomUUID().toString().lowercase()}"
                            attempt = key to context
                            saving = true
                            failure = null
                            scope.launch {
                                val error = session.saveSettings(context, key, original)
                                saving = false
                                if (error != null) failure = "${tr("Could not save this group chat's settings:")} $error" else onDismiss()
                            }
                        },
                    ) { Text(tr("Save")) }
                }
            }
            failure?.let { Text(it, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall) }

            SectionTitle(tr("Purpose"))
            TextBox(draft.purpose, tr("What this room is for, in one line"), singleLine = true) { draft = draft.copy(purpose = it) }
            if (GroupRoomSettings.purposeTooLong(draft)) {
                Text(tr("Keep the purpose under 500 characters."), color = ConduitColors.Attention, style = MaterialTheme.typography.labelSmall)
            }

            SectionTitle(tr("Shared notes"))
            TextBox(draft.notes, tr("Facts every member should keep in mind"), singleLine = false) { draft = draft.copy(notes = it) }
            if (GroupRoomSettings.notesTooLong(draft)) {
                Text(tr("Shared notes are too long. Keep them under 4 KB."), color = ConduitColors.Attention, style = MaterialTheme.typography.labelSmall)
            }
            Text(
                tr("Every member reads the purpose and notes with each message. A change applies from the next message."),
                color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp),
            )

            if (modes.isNotEmpty()) {
                SectionTitle(tr("Who answers"))
                if (original.newerRouting.isNotEmpty()) {
                    ChoiceRow(
                        trfNewer(original.newerRouting), draft.newerRouting.isNotEmpty(),
                    ) { draft = draft.copy(routing = GroupRouting.Everyone, leadMemberId = "", newerRouting = original.newerRouting) }
                }
                modes.forEach { mode ->
                    ChoiceRow(GroupRoomSettings.modeTitle(mode), draft.newerRouting.isEmpty() && draft.routing == mode) {
                        draft = GroupRoomSettings.withMode(draft, mode, members)
                    }
                }
                Text(
                    GroupRoomSettings.modeCaption(draft), color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp),
                )
                if (draft.routing == GroupRouting.Lead && draft.newerRouting.isEmpty()) {
                    SectionTitle(tr("Lead"))
                    members.forEach { m ->
                        ChoiceRow(m.label, m.memberId.equals(draft.leadMemberId, ignoreCase = true) && !m.memberId.isNullOrEmpty()) {
                            draft = draft.copy(leadMemberId = m.memberId.orEmpty())
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun trfNewer(raw: String) = app.conduit.android.data.trf("As set elsewhere (%s)", raw)

@Composable
private fun SectionTitle(text: String) {
    Text(
        text, color = ConduitColors.TextPrimary, fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp),
    )
}

@Composable
private fun TextBox(value: String, hint: String, singleLine: Boolean, onChange: (String) -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(ConduitColors.ComposerSurface)
            .border(1.dp, ConduitColors.ComposerStroke, shape)
            .padding(12.dp),
    ) {
        if (value.isEmpty()) Text(hint, color = ConduitColors.TextSecondary)
        BasicTextField(
            value = value, onValueChange = onChange, singleLine = singleLine, minLines = if (singleLine) 1 else 3,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
            cursorBrush = SolidColor(ConduitColors.Accent), modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ChoiceRow(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
        if (selected) Text("✓", color = ConduitColors.Accent, fontWeight = FontWeight.Bold)
    }
}
