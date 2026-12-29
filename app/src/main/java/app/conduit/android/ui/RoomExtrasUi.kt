package app.conduit.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.Attachment
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.RoomChoices
import app.conduit.android.data.RoomFiles
import app.conduit.android.data.RoomInvite
import app.conduit.android.data.RoomInviteAgent
import app.conduit.android.data.RoomInviteLimits
import app.conduit.android.data.RoomInviteText
import app.conduit.android.data.RoomInvitesApi
import app.conduit.android.data.StageResult
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.BotProfile
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Room files: the paperclip beside a room's composer, and the chips of what is
 * staged (iOS `GroupRoomComposer` attach menu and staged strip). Files go to the
 * notifier plugin's `room-files` route when the message is sent ([app.conduit.android.data.RoomFilesClient]).
 */
class RoomFilePicker(val open: () -> Unit)

@Composable
fun rememberRoomFilePicker(
    capMegabytes: Int,
    onStaged: (Attachment) -> Unit,
    onProblem: (String) -> Unit,
): RoomFilePicker {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scope.launch {
            val preference = ChatDeviceSettings.attachmentLimitMegabytes()
            val limit = RoomFiles.stagingLimit(preference, capMegabytes)
            val results = withContext(Dispatchers.IO) { uris.map { AttachmentStaging.stage(context, it, limit) } }
            val tooLarge = ArrayList<String>()
            results.forEach { result ->
                when (result) {
                    is StageResult.Staged -> onStaged(result.attachment)
                    is StageResult.TooLarge -> tooLarge += result.name
                    is StageResult.Failed -> onProblem(result.message)
                }
            }
            if (tooLarge.isNotEmpty()) onProblem(RoomFiles.tooLargeMessage(tooLarge, preference, capMegabytes))
        }
    }
    return remember(launcher) { RoomFilePicker { launcher.launch(arrayOf("*/*")) } }
}

/** The staged files above the room's text field, each with a remove cross. */
@Composable
fun StagedRoomFiles(files: List<Attachment>, onRemove: (Attachment) -> Unit) {
    if (files.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        files.forEach { file ->
            Row(
                Modifier.clip(RoundedCornerShape(14.dp)).background(ConduitColors.Surface).padding(start = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ConduitIcons.DocText, null, tint = ConduitColors.Accent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(file.displayName, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(110.dp))
                IconButton(onClick = { onRemove(file) }) {
                    Icon(ConduitIcons.Xmark, tr("Remove"), tint = ConduitColors.TextSecondary, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** One invite as Group Chats lists it: who asked, where it stands, tap to open its card. */
@Composable
fun RoomInviteRow(invite: RoomInvite, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(ConduitColors.Accent.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) { Icon(ConduitIcons.PersonAdd, null, tint = ConduitColors.Accent, modifier = Modifier.size(22.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(invite.name, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(RoomInviteText.rowLine(invite), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (invite.status == "waiting") {
            Box(Modifier.size(10.dp).clip(CircleShape).background(ConduitColors.Accent))
        }
    }
}

/**
 * The join card of an invite (iOS `RoomInviteViews`): who is in the room, a pick of
 * your bots (up to the places and 5), each bot's choices for the room, Join / Just me /
 * Decline; a finished invite shows only its words and Remove.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomInviteSheet(
    invite: RoomInvite,
    api: RoomInvitesApi,
    roster: suspend () -> List<BotProfile>,
    onChanged: (RoomInvite) -> Unit,
    onRemoved: (RoomInvite) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var bots by remember { mutableStateOf<List<BotProfile>?>(null) }
    var picked by remember { mutableStateOf<List<String>>(emptyList()) }
    var edited by remember { mutableStateOf(invite.choices) }
    var editing by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(invite.id) {
        bots = try {
            roster().filter { !it.isHiddenByMeta && it.name in invite.profiles }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            emptyList()
        }
    }

    fun answer(joining: Boolean, justMe: Boolean = false) {
        busy = true
        message = null
        scope.launch {
            try {
                val chosen = if (joining && !justMe) picked.mapNotNull { n -> bots?.firstOrNull { it.name == n } } else emptyList()
                val agents = if (joining && !justMe) {
                    RoomInviteAgent.agents(chosen, edited) ?: run {
                        message = tr("Two of these bots would claim the same @handle. Rename one bot's title, then try again.")
                        return@launch
                    }
                } else {
                    emptyList()
                }
                onChanged(api.answer(invite, agents, justMe))
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                message = RoomInviteText.answerRefusal(e, joining)
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = ConduitColors.Background,
    ) {
        Column(Modifier.padding(horizontal = 16.dp).navigationBarsPadding().verticalScroll(rememberScrollState())) {
            Text(invite.name, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.titleMedium)
            Text(RoomInviteText.line(invite), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
            if (invite.people.isNotEmpty()) {
                Text(trf("With %s", invite.people.joinToString(", ")), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
            if (invite.hostAgents.isNotEmpty()) {
                Text(trf("Their agents: %s", invite.hostAgents.joinToString(", ")), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(12.dp))

            if (invite.status == "waiting") {
                Text(
                    trf("Bring up to %s of your bots", minOf(invite.places, RoomInviteLimits.MAX_AGENTS).toString()),
                    color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium,
                )
                val roster = bots
                if (roster == null) {
                    CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp))
                } else if (roster.isEmpty()) {
                    Text(tr("None of your bots can join this one."), color = ConduitColors.TextSecondary, modifier = Modifier.padding(vertical = 8.dp))
                }
                roster?.forEach { bot ->
                    val on = bot.name in picked
                    Column {
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                picked = when {
                                    on -> picked - bot.name
                                    RoomInviteLimits.canPick(picked.size, invite.places) -> picked + bot.name
                                    else -> picked
                                }
                            }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(tr(bot.displayLabel), color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
                            if (on) {
                                Text(
                                    if (editing == bot.name) tr("Done") else tr("Choices"), color = ConduitColors.Accent,
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.clickable { editing = if (editing == bot.name) null else bot.name }.padding(end = 12.dp),
                                )
                                Icon(Icons.Rounded.Check, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
                            }
                        }
                        val choices = edited[bot.name]
                        if (on && editing == bot.name && choices != null) {
                            RoomChoicesEditor(choices) { edited = edited + (bot.name to it) }
                        }
                    }
                }
                message?.let { Text(it, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
                Spacer(Modifier.height(10.dp))
                val canJoin = RoomInviteLimits.canJoin(picked.size, invite.places) && !busy
                InviteButton(tr("Join"), canJoin, primary = true) { answer(joining = true) }
                if (invite.justMeOffered) {
                    Spacer(Modifier.height(8.dp))
                    InviteButton(tr("Just me"), !busy, primary = false) { answer(joining = true, justMe = true) }
                }
                Spacer(Modifier.height(8.dp))
                InviteButton(tr("Decline"), !busy, primary = false, danger = true) { answer(joining = false) }
            } else {
                if (invite.joined.isNotEmpty()) {
                    Text(trf("Your agents: %s", invite.joined.joinToString(", ") { it.displayName }), color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
                }
                if (invite.gone.isNotEmpty()) {
                    Text(trf("Out of it: %s", invite.gone.joinToString(", ") { it.displayName }), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
                message?.let { Text(it, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
                if (app.conduit.android.data.RoomInviteRows.canRemove(invite)) {
                    Spacer(Modifier.height(10.dp))
                    InviteButton(tr("Remove"), !busy, primary = false, danger = true) {
                        busy = true
                        scope.launch {
                            try {
                                onRemoved(api.remove(invite))
                                onDismiss()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                message = e.message
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun InviteButton(text: String, enabled: Boolean, primary: Boolean, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (danger) ConduitColors.Destructive else ConduitColors.Accent
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (primary) tint.copy(alpha = if (enabled) 1f else 0.3f) else ConduitColors.ComposerSurface)
            .then(if (primary) Modifier else Modifier.border(1.dp, ConduitColors.ComposerStroke, shape))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (primary) Color.White else tint.copy(alpha = if (enabled) 1f else 0.4f), fontWeight = FontWeight.SemiBold)
    }
}

/** One bot's choices for the room (iOS `RoomChoicesView`, the join card's set). */
@Composable
private fun RoomChoicesEditor(choices: RoomChoices, onChange: (RoomChoices) -> Unit) {
    val cardShape = RoundedCornerShape(12.dp)
    val noteShape = RoundedCornerShape(10.dp)
    Column(
        Modifier.fillMaxWidth()
            .clip(cardShape)
            .background(ConduitColors.ComposerSurface)
            .border(1.dp, ConduitColors.CardStroke, cardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ChoiceRow(
            tr("Takes part"), choices.takesPart,
            listOf("joins" to tr("Joins in"), "asked" to tr("When asked"), "listens" to tr("Listens only")),
        ) { onChange(choices.copy(takesPart = it)) }
        ChoiceRow(
            tr("Tools"), choices.tools,
            listOf("talk" to tr("Talk only"), "look" to tr("Look things up"), "data" to tr("Use my data")),
        ) { onChange(choices.copy(tools = it)) }
        ChoiceRow(
            tr("Shares"), choices.share,
            listOf("helps" to tr("What helps"), "ask" to tr("Asks first"), "nothing" to tr("Nothing")),
        ) { onChange(choices.copy(share = it)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Search past chats"), color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
            Switch(checked = choices.searchChats, onCheckedChange = { onChange(choices.copy(searchChats = it)) })
        }
        choices.runWork?.let { runWork ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Run work"), color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
                Switch(checked = runWork, onCheckedChange = { onChange(choices.copy(runWork = it)) })
            }
        }
        val steps = RoomChoices.dailyLimitSteps(choices.dailyLimit)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(trf("Turns a day: %s", choices.dailyLimit.toString()), color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
            Text(
                "−", color = ConduitColors.Accent, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.clickable { steps.lastOrNull { it < choices.dailyLimit }?.let { onChange(choices.copy(dailyLimit = it)) } }.padding(12.dp),
            )
            Text(
                "+", color = ConduitColors.Accent, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.clickable { steps.firstOrNull { it > choices.dailyLimit }?.let { onChange(choices.copy(dailyLimit = it)) } }.padding(12.dp),
            )
        }
        Box(
            Modifier.fillMaxWidth()
                .clip(noteShape)
                .background(ConduitColors.Background)
                .border(1.dp, ConduitColors.CardStroke, noteShape)
                .padding(10.dp),
        ) {
            if (choices.note.isEmpty()) Text(tr("A private note for this room"), color = ConduitColors.TextSecondary)
            BasicTextField(
                value = choices.note, onValueChange = { onChange(choices.copy(note = RoomChoices.clippedNote(it))) },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                cursorBrush = SolidColor(ConduitColors.Accent), modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ChoiceRow(title: String, selected: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    Column {
        Text(title, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium)
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, label) ->
                val on = value == selected
                Text(
                    label, color = if (on) Color.White else ConduitColors.TextPrimary, style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp))
                        .background(if (on) ConduitColors.Accent else ConduitColors.Background)
                        .clickable { onPick(value) }.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}
