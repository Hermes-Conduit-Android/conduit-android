package app.conduit.android.ui

import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.conduit.android.ConduitApp
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.messages.*
import app.conduit.android.net.runCatchingDashboard
import app.conduit.android.phone.PhoneSyncPreferences
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.ui.theme.*
import kotlinx.coroutines.flow.MutableStateFlow

/** Watches a conversation for newly settled assistant turns and queues any `text_reply` drafts into [bridge]. */
@Composable
fun ObserveMessageReplyDrafts(
    messages: List<ChatMessage>,
    busy: Boolean,
    streaming: Boolean,
    bridge: MessageBridge,
    key: Any = Unit,
) {
    val last = remember(messages) {
        messages.lastOrNull { it.role == Role.Assistant && it.clarify == null && it.text.isNotBlank() }
    }
    val assistantCount = remember(messages) {
        messages.count { it.role == Role.Assistant && it.clarify == null && it.text.isNotBlank() }
    }
    var primed by remember(key) { mutableStateOf(false) }
    var sawActiveTurn by remember(key) { mutableStateOf(false) }
    var handledKey by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(busy, streaming) {
        if (busy || streaming) sawActiveTurn = true
    }
    LaunchedEffect(last?.id, last?.text, assistantCount, busy, streaming, sawActiveTurn) {
        val msg = last
        val turnKey = msg?.let { "$assistantCount:${it.text.trim()}" }
        if (!primed) {
            primed = true
            if (!busy && !streaming && turnKey != null) handledKey = turnKey
            return@LaunchedEffect
        }
        if (msg == null || turnKey == null || busy || streaming || !sawActiveTurn) return@LaunchedEffect
        if (handledKey == turnKey) return@LaunchedEffect
        if (MessagePrompt.parseReplies(msg.text).isNotEmpty()) {
            handledKey = turnKey
            sawActiveTurn = false
            bridge.handleHermesReply(msg.text, postNotificationForPending = false, sourceKey = "ui:$turnKey")
        }
    }
}

/** App-wide confirmation card overlay for Hermes-drafted text message replies. */
@Composable
fun MessageReplyOverlay(bridge: MessageBridge, modifier: Modifier = Modifier) {
    val drafts by bridge.drafts.collectAsState()
    val pending = remember(drafts) { drafts.firstOrNull { !it.sent } }
    var lastShown by remember { mutableStateOf<MessageReplyDraft?>(null) }
    LaunchedEffect(pending) {
        if (pending != null) lastShown = pending
    }
    val reduceMotion = rememberReduceMotion()
    Box(
        modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        AnimatedVisibility(
            visible = pending != null,
            enter = if (reduceMotion) fadeIn() else fadeIn() + slideInVertically { -it / 2 },
            exit = if (reduceMotion) fadeOut() else fadeOut() + slideOutVertically { -it / 2 },
        ) {
            (pending ?: lastShown)?.let { draft ->
                MessageReplyCard(
                    draft = draft,
                    onSend = { bridge.sendDraft(draft.id, it) },
                    onDismiss = { bridge.dismissDraft(draft.id) },
                    modifier = Modifier.widthIn(max = ConduitReadableWidth.SOLO_BOT_MAX),
                )
            }
        }
    }
}

/** Editable confirmation card for one Hermes-drafted text reply (used in overlay and assistant). */
@Composable
fun MessageReplyCard(
    draft: MessageReplyDraft,
    onSend: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    var editedText by remember(draft.id) { mutableStateOf(draft.replyText) }
    val shape = RoundedCornerShape(ConduitRadius.ChatCard)
    Column(
        modifier.fillMaxWidth().shadow(14.dp, shape).clip(shape)
            .background(ConduitColors.Surface).border(1.dp, ConduitColors.CardStroke, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(32.dp).clip(CircleShape).background(ConduitColors.Accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Sms, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
            }
            Column(Modifier.weight(1f)) {
                val title = if (draft.isCompose) trf("Text %s", draft.target) else trf("Reply to %s", draft.target)
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ConduitColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(draft.appLabel, style = MaterialTheme.typography.labelSmall, color = ConduitColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { Haptics.tap(view); onDismiss() }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.Close, tr("Dismiss"), tint = ConduitColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
        }
        OutlinedTextField(
            value = editedText,
            onValueChange = { editedText = it },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 4,
            placeholder = { Text(tr("Reply message")) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
        )
        if (draft.isCompose && draft.phoneNumber == null) {
            Text(
                tr("No phone number saved for this recipient — you can pick them in Messages."),
                style = MaterialTheme.typography.bodySmall,
                color = ConduitColors.TextSecondary,
            )
        }
        draft.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ConduitColors.Destructive) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { Haptics.tap(view); onDismiss() }) { Text(tr("Dismiss"), color = ConduitColors.TextSecondary) }
            ConduitAccentButton(
                label = if (draft.isCompose) tr("Open Messages") else tr("Send reply"),
                onClick = { Haptics.tap(view); onSend(editedText) },
                modifier = Modifier.heightIn(min = 40.dp),
                icon = Icons.AutoMirrored.Rounded.Send,
                enabled = editedText.isNotBlank(),
            )
        }
    }
}

/** Settings > On this device > Messages & notifications. */
@Composable
fun MessageSettingsScreen(onBack: () -> Unit, onOpenPhoneSettings: (() -> Unit)? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val prefs = remember(context) { app?.messagePrefs ?: MessagePrefs(context) }
    var accessEnabled by remember { mutableStateOf(MessageAccess.isEnabled(context)) }
    LifecycleResumeEffect(Unit) {
        accessEnabled = MessageAccess.isEnabled(context)
        onPauseOrDispose {}
    }

    val activeProfile = remember(app) { app?.connection?.savedCredentials()?.profile?.trim()?.takeIf { it.isNotEmpty() } ?: "default" }
    var mode by remember { mutableStateOf(prefs.handlingMode) }
    var selectedProfile by remember { mutableStateOf(prefs.targetProfile ?: app?.assistantPrefs?.conversationProfile ?: activeProfile) }
    var profileMenuOpen by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var roster by remember { mutableStateOf<Map<String, BotProfile>>(emptyMap()) }
    var includeAppointments by remember { mutableStateOf(prefs.includeAppointmentNotifications) }
    var offerInAssistant by remember { mutableStateOf(prefs.offerInAssistant) }
    var autoAttachOnIntent by remember { mutableStateOf(prefs.autoAttachOnIntent) }
    var autoReply by remember { mutableStateOf(prefs.autoReplyEnabled) }
    var trustedInput by remember { mutableStateOf(MessagePrefs.formatTrustedSenders(prefs.autoReplyTrustedSenders)) }
    var trustedSaved by remember { mutableStateOf(false) }

    val recentMessages by (app?.messageBridge?.messages ?: remember { MutableStateFlow(emptyList()) }).collectAsState()
    val phonePrefs by (app?.phoneSyncController?.preferences ?: remember { MutableStateFlow(PhoneSyncPreferences()) }).collectAsState()
    LaunchedEffect(app, mode) {
        if (mode != MessageHandlingMode.BotChat) return@LaunchedEffect
        val conn = app?.conduitConnection ?: return@LaunchedEffect
        profiles = runCatchingDashboard { conn.profiles() }.getOrDefault(emptyList())
        roster = runCatchingDashboard { conn.botRoster()?.bots.orEmpty() }.getOrDefault(emptyList()).associateBy { it.name }
    }
    val profileChoices = remember(profiles, selectedProfile, activeProfile) {
        SessionsViewModel.orderProfiles(profiles + selectedProfile + activeProfile, fallback = listOf(activeProfile))
    }

    SettingsSubpageScaffold(title = tr("Messages & notifications"), onBack = onBack) {
        item(key = "msg-access") {
            MessageSettingsSection(tr("Notification access")) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(tr("Read & reply to texts"), style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
                        Text(
                            if (accessEnabled) tr("Conduit can read incoming text messages and appointment notifications, and reply through Android's inline notification reply.")
                            else tr("Grant Notification access so Conduit can read SMS, RCS, chat apps, and appointment notifications without restricted SMS permissions."),
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                        )
                    }
                    SettingsStatusPill(if (accessEnabled) tr("Active") else tr("Not enabled"), if (accessEnabled) ConduitColors.Success else ConduitColors.TextSecondary)
                }
                ConduitHairlineDivider(insetStart = 14.dp)
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ConduitAccentButton(
                        if (accessEnabled) tr("Open notification access settings") else tr("Enable notification access"),
                        { MessageAccess.openSettings(context) },
                        Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        style = if (accessEnabled) AccentButtonStyle.TONAL else AccentButtonStyle.PRIMARY,
                    )
                    Footnote(tr("Sign-in codes, 2FA OTPs, and magic login links are filtered out on your phone and never sent to Hermes. Recent messages stay in memory only unless you forward or log them to your own Hermes server."))
                }
            }
        }
        item(key = "msg-handling") {
            MessageSettingsSection(tr("Background handling")) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("When a message arrives"), style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
                    SettingsSegmentedBar(
                        options = MessageHandlingMode.entries,
                        selectedOption = mode,
                        labelOf = {
                            when (it) {
                                MessageHandlingMode.Off -> tr("Off")
                                MessageHandlingMode.Inbox -> tr("Inbox")
                                MessageHandlingMode.BotChat -> tr("Bot Chat")
                            }
                        },
                        onSelect = {
                            mode = it
                            prefs.handlingMode = it
                        },
                    )
                    Footnote(
                        when (mode) {
                            MessageHandlingMode.Off -> tr("Incoming texts stay in memory on this phone only. Use the Messages chip in the assistant overlay when you want Hermes to read or reply to them.")
                            MessageHandlingMode.Inbox -> tr("Incoming texts and appointment alerts are sealed and logged silently to your Shortcuts inbox for Hermes to look up later, with no automatic replies.")
                            MessageHandlingMode.BotChat -> tr("Incoming texts and appointment alerts are sent to your chosen bot right away so Hermes can add upcoming appointments to your calendar, message you a heads-up, or draft a reply.")
                        },
                    )
                }
                if (mode == MessageHandlingMode.BotChat) {
                    ConduitHairlineDivider(insetStart = 14.dp)
                    Box(Modifier.fillMaxWidth()) {
                        SettingsBadgeRow(
                            title = tr("Bot / Profile"),
                            subtitle = tr("The bot whose Bot Chat triages incoming messages and appointment alerts."),
                            icon = Icons.Rounded.SmartToy,
                            iconTint = ConduitColors.Accent,
                            trailingValue = profileDisplayName(selectedProfile, roster),
                            onClick = { profileMenuOpen = true },
                        )
                        ProfileDropdownMenu(profileMenuOpen, selectedProfile, profileChoices, roster, { profileMenuOpen = false }) {
                            selectedProfile = it
                            prefs.targetProfile = it
                            profileMenuOpen = false
                        }
                    }
                    if (!phonePrefs.calendar.adds && onOpenPhoneSettings != null) {
                        Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsNoticeBanner(tr("Turn on Calendar access in Calendar & phone so Hermes can add upcoming appointments from your texts to your calendar."))
                            ConduitAccentButton(
                                tr("Open Calendar & phone"),
                                onOpenPhoneSettings,
                                Modifier.fillMaxWidth().heightIn(min = 44.dp),
                                icon = Icons.Rounded.CalendarMonth,
                                style = AccentButtonStyle.TONAL,
                            )
                        }
                    }
                }
            }
        }
        item(key = "msg-sources") {
            MessageSettingsSection(tr("What to read")) {
                SettingsToggleRow(
                    title = tr("Include appointment notifications"),
                    subtitle = tr("Also read non-chat notifications about upcoming appointments, reservations, check-ins, and reminders."),
                    icon = Icons.Rounded.Event,
                    iconTint = ConduitColors.Accent,
                    checked = includeAppointments,
                    onCheckedChange = { includeAppointments = it; prefs.includeAppointmentNotifications = it },
                )
                ConduitHairlineDivider(insetStart = 14.dp)
                SettingsToggleRow(
                    title = tr("Offer recent messages in assistant"),
                    subtitle = tr("Show a Messages chip in the digital assistant overlay. Nothing is sent unless you turn the chip on for that turn."),
                    icon = Icons.Rounded.AutoAwesome,
                    iconTint = ConduitColors.Voice,
                    checked = offerInAssistant,
                    onCheckedChange = { offerInAssistant = it; prefs.offerInAssistant = it },
                )
                ConduitHairlineDivider(insetStart = 14.dp)
                SettingsToggleRow(
                    title = tr("Auto-attach for texting requests"),
                    subtitle = tr("Off by default. Automatically attach recent messages and picked people across chats and the assistant when you ask to text, SMS, or check phone messages."),
                    icon = Icons.Rounded.Sms,
                    iconTint = ConduitColors.Accent,
                    checked = autoAttachOnIntent,
                    onCheckedChange = { autoAttachOnIntent = it; prefs.autoAttachOnIntent = it },
                )
            }
        }
        item(key = "msg-replies") {
            MessageSettingsSection(tr("Replying to messages")) {
                SettingsToggleRow(
                    title = tr("Auto-send replies without asking"),
                    subtitle = tr("Off by default: Hermes normally shows an editable draft card before anything is sent."),
                    icon = Icons.Rounded.Bolt,
                    iconTint = ConduitColors.Attention,
                    checked = autoReply,
                    onCheckedChange = { autoReply = it; prefs.autoReplyEnabled = it },
                )
                if (autoReply) {
                    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsNoticeBanner(tr("Auto-reply sends replies immediately without confirmation. Untrusted texts could try to steer Hermes, so rate limits, App Lock, automated-sender blocks, and OTP filtering still apply. Listing trusted senders below is strongly recommended."))
                        OutlinedTextField(
                            value = trustedInput,
                            onValueChange = { trustedInput = it; trustedSaved = false },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(tr("Only auto-reply to these senders (optional)")) },
                            placeholder = { Text(tr("Mom, Alex, Dr. Smith")) },
                            singleLine = true,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (trustedSaved) tr("Saved") else tr("Comma-separated names. Leave blank to allow any replyable contact."),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (trustedSaved) ConduitColors.Success else ConduitColors.TextSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { prefs.autoReplyTrustedSenders = MessagePrefs.parseTrustedSenders(trustedInput); trustedSaved = true }) {
                                Text(tr("Save"))
                            }
                        }
                    }
                }
            }
        }
        item(key = "msg-recent") {
            MessageSettingsSection(tr("Recent messages (in memory)")) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (recentMessages.isEmpty()) tr("No recent messages captured yet.") else trf("%s recent in memory", recentMessages.size.toString()),
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                        )
                        if (recentMessages.isNotEmpty()) {
                            TextButton(onClick = { app?.messageBridge?.clearAll() }) { Text(tr("Clear"), color = ConduitColors.Destructive) }
                        }
                    }
                    recentMessages.take(5).forEach { msg ->
                        ConduitHairlineDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(msg.displaySender, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = ConduitColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                val tag = if (msg.isAppointment) " · ${tr("Appointment")}" else if (msg.canReply) " · ${tr("Replyable")}" else ""
                                Text("${msg.appLabel}$tag", style = MaterialTheme.typography.labelSmall, color = ConduitColors.TextSecondary)
                            }
                            Text(msg.text, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageSettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    ConduitSectionHeader(title, horizontalPadding = 0.dp)
    ConduitSettingsCard(Modifier.fillMaxWidth()) { Column(Modifier.fillMaxWidth(), content = content) }
}
