package app.conduit.android.assistant

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.ChatState
import app.conduit.android.data.tr
import app.conduit.android.launch.SharedPictureKind
import app.conduit.android.proto.ApprovalStatus
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.Role as MessageRole
import app.conduit.android.ui.BotPictureFace
import app.conduit.android.ui.CallControlButton
import app.conduit.android.ui.CallControlStyle
import app.conduit.android.ui.CallPushToTalkControl
import app.conduit.android.ui.ChatViewModel
import app.conduit.android.ui.ConduitIcons
import app.conduit.android.ui.LiquidOrb
import app.conduit.android.ui.MarkdownContent
import app.conduit.android.ui.ProfileDropdownMenu
import app.conduit.android.ui.blockTouches
import app.conduit.android.ui.createVoiceCall
import app.conduit.android.ui.orbTargetOpacity
import app.conduit.android.ui.orbs.ConduitOrb
import app.conduit.android.ui.orbs.OrbSize
import app.conduit.android.ui.orbs.OrbState
import app.conduit.android.ui.profileDisplayName
import app.conduit.android.ui.rememberBotPictures
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitChatCard
import app.conduit.android.ui.theme.ConduitCircleButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.rememberReduceMotion
import app.conduit.android.ui.toLiquidOrbState
import app.conduit.android.ui.voiceStatusCopy
import app.conduit.android.voice.ReplySpeaker
import app.conduit.android.voice.VoiceCall
import app.conduit.android.voice.VoiceChatPort
import app.conduit.android.voice.VoiceMode
import app.conduit.android.voice.VoiceState
import app.conduit.android.voice.live.GeminiLiveConversationController
import app.conduit.android.voice.live.GeminiLiveInstructions
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map

@Composable
internal fun AssistantOverlay(activity: AssistantActivity) {
    BackHandler(onBack = activity::closeOverlay)
    when (activity.gate) {
        AssistantGate.Checking -> Box(Modifier.fillMaxSize())
        AssistantGate.SignedOut -> AssistantGateSheet(
            tr("Conduit isn't signed in"), tr("Sign in to Conduit to use the assistant."),
            tr("Open Conduit"), activity::openInConduit, activity::closeOverlay,
        )
        AssistantGate.Locked -> AssistantGateSheet(
            tr("Unlock Conduit"), tr("Unlock with biometrics to use the assistant."),
            tr("Unlock Conduit"), activity::unlock, activity::closeOverlay, enabled = !activity.unlocking,
        )
        AssistantGate.Ready -> AssistantReadyOverlay(activity)
    }
}

@Composable
private fun AssistantGateSheet(
    title: String, message: String, actionLabel: String,
    onAction: () -> Unit, onClose: () -> Unit, enabled: Boolean = true,
) {
    AssistantScaffold(onClose) {
        AssistantTitleRow(title, onClose)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextSecondary)
        ConduitAccentButton(actionLabel, onAction, Modifier.fillMaxWidth().heightIn(min = 44.dp), enabled = enabled)
    }
}

@Composable
private fun AssistantReadyOverlay(activity: AssistantActivity) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp ?: return
    val session = activity.session
    if (session == null) {
        AssistantScaffold(activity::closeOverlay) {
            AssistantTitleRow(tr("Digital assistant"), activity::closeOverlay)
            activity.errorMessage?.let { SettingsNoticeBanner(message = it, isError = true) }
            if (activity.loadingConversation || activity.errorMessage == null) WorkingRow(tr("Preparing the assistant…"))
        }
        return
    }
    val chat = session.chat
    val state by chat.state.collectAsStateWithLifecycle()
    val roster by chat.botRoster.collectAsStateWithLifecycle()
    val rosterByName = remember(roster) { roster.associateBy { it.name } }
    val prefs = app.assistantPrefs
    val lock = activity.lockScreenMode
    var mode by remember(session.chat, lock) {
        mutableStateOf(if (!lock && prefs.startWith == AssistantStart.Keyboard) AssistantMode.Keyboard else AssistantMode.Voice)
    }
    val store = activity.contextStore
    var snapshot by remember { mutableStateOf<AssistantContextSnapshot?>(null) }
    LaunchedEffect(store, activity.token) {
        snapshot = store?.forToken(activity.token)
        store?.state?.collect { snapshot = store.forToken(activity.token) }
    }
    LaunchedEffect(store, snapshot?.token) {
        val id = snapshot?.token ?: return@LaunchedEffect
        store?.extendSession(id)
    }
    LaunchedEffect(snapshot?.token, snapshot?.expiresAtMs) {
        val expiresAt = snapshot?.expiresAtMs ?: return@LaunchedEffect
        val wait = expiresAt - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        snapshot = null
    }
    var systemScreenAccess by remember { mutableStateOf(AssistantRole.systemScreenAccess(context)) }
    LifecycleResumeEffect(Unit) {
        systemScreenAccess = AssistantRole.systemScreenAccess(context)
        onPauseOrDispose {}
    }
    var attachScreenshot by remember(session.chat) { mutableStateOf(false) }
    var attachText by remember(session.chat) { mutableStateOf(false) }
    val currentSnapshot = snapshot
    val screen = currentSnapshot?.screen
    val hasScreenshot = currentSnapshot?.screenshot != null
    val offer = prefs.offerScreenContext && !lock
    LaunchedEffect(hasScreenshot) { if (!hasScreenshot) attachScreenshot = false }
    LaunchedEffect(screen) { if (screen == null || !screen.hasContent) attachText = false }
    val canAttachScreenshot = offer && hasScreenshot
    val canAttachText = offer && screen != null && screen.hasContent
    val useText = attachText && canAttachText
    val useShot = attachScreenshot && canAttachScreenshot
    val systemContextBlocked = offer && !canAttachScreenshot && !canAttachText && (
        systemScreenAccess.allDisabled ||
            (currentSnapshot != null && currentSnapshot.complete && !currentSnapshot.expectAssist && !currentSnapshot.expectScreenshot)
        )
    val waitingForContext = offer && !canAttachScreenshot && !canAttachText && currentSnapshot != null && !currentSnapshot.complete
    val toggleScreenshot: () -> Unit = {
        attachScreenshot = !attachScreenshot
        if (attachScreenshot) activity.token?.let { store?.extendSession(it) }
    }
    val toggleText: () -> Unit = {
        attachText = !attachText
        if (attachText) activity.token?.let { store?.extendSession(it) }
    }
    val latestUseText = rememberUpdatedState(useText)
    val latestUseShot = rememberUpdatedState(useShot)
    val latestClearContext = rememberUpdatedState { attachScreenshot = false; attachText = false }
    val voiceChatPort = remember(activity, chat) {
        object : VoiceChatPort {
            override val updates = chat.state.map { it.messages to it.busy }
            override fun send(text: String) {
                activity.sendPrompt(
                    question = text,
                    attachScreenText = latestUseText.value,
                    attachScreenshot = latestUseShot.value,
                    onSent = { latestClearContext.value.invoke() },
                    onError = { activity.activeVoice?.interrupt() },
                )
            }
            override fun stop() = chat.stop()
        }
    }
    val controller: VoiceCall? = remember(session.chat, mode) {
        if (mode == AssistantMode.Voice) {
            createVoiceCall(
                context = context,
                app = app,
                viewModel = chat,
                chatPort = voiceChatPort,
                pendingPictureKind = { if (latestUseShot.value) SharedPictureKind.SCREENSHOT else null },
            )
        } else {
            null
        }
    }
    val liveController = controller as? GeminiLiveConversationController
    var notifiedLiveShot by remember(controller) { mutableStateOf(false) }
    LaunchedEffect(controller, useShot) {
        if (liveController == null) return@LaunchedEffect
        if (useShot && !notifiedLiveShot) {
            notifiedLiveShot = true
            liveController.notePendingPicture(GeminiLiveInstructions.pendingPictureNotice(SharedPictureKind.SCREENSHOT))
        } else if (!useShot && notifiedLiveShot) {
            notifiedLiveShot = false
            liveController.notePendingPicture(GeminiLiveInstructions.pictureRemovedNotice(SharedPictureKind.SCREENSHOT))
        }
    }
    var permissionDenied by remember { mutableStateOf(false) }
    var permissionTick by remember { mutableIntStateOf(0) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { permissionDenied = false; permissionTick++ } else { permissionDenied = true; if (!lock) mode = AssistantMode.Keyboard }
    }
    LaunchedEffect(controller, permissionTick) {
        if (controller == null) return@LaunchedEffect
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) { activity.activeVoice = controller; activity.setVoiceActive(true); controller.start() }
        else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
    DisposableEffect(controller) {
        onDispose {
            if (activity.activeVoice === controller) activity.activeVoice = null
            activity.setVoiceActive(false); controller?.release()
        }
    }
    val bot = rosterByName[session.profile] ?: BotProfile(name = session.profile)
    val pictures = rememberBotPictures(read = { chat.botPicture(it) }, store = app.botPictureStore)
    val headerTitle = profileDisplayName(session.profile, rosterByName)
    val canSwitchProfile = !lock && state.messages.isEmpty() && !state.busy && activity.profiles.size > 1
    val statusLabel = when {
        lock -> tr("Lock screen · voice only")
        mode == AssistantMode.Keyboard -> tr("Keyboard")
        else -> tr("Voice") + " · " + tr(app.voicePrefs.voiceMode.title)
    }
    AssistantScaffold(activity::closeOverlay) {
        ClampedFontScale(maxFontScale = 1.35f) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BotPictureFace(bot = bot, size = 32.dp, pictures = pictures)
                Column(Modifier.weight(1f)) {
                    if (canSwitchProfile) ProfileSwitcher(session.profile, headerTitle, activity.profiles, rosterByName, activity::selectProfile)
                    else Text(headerTitle, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(statusLabel, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OpenInConduitButton(activity::openInConduit)
                ConduitCircleButton(ConduitIcons.Xmark, tr("Close"), activity::closeOverlay, iconSize = 18.dp, tint = ConduitColors.TextSecondary)
            }
        }
        activity.errorMessage?.let { SettingsNoticeBanner(message = it, isError = true) }
        if (permissionDenied) SettingsNoticeBanner(message = tr("Allow Microphone for Conduit to use voice."))
        if (mode == AssistantMode.Voice && controller != null) {
            VoiceAssistantBody(
                activity = activity,
                controller = controller,
                state = controller.state,
                voiceMode = app.voicePrefs.voiceMode,
                animateOrb = app.voicePrefs.animateCallOrb,
                lockScreenMode = lock,
                canAttachScreenshot = canAttachScreenshot,
                canAttachText = canAttachText,
                attachScreenshot = attachScreenshot,
                attachText = attachText,
                onToggleScreenshot = toggleScreenshot,
                onToggleText = toggleText,
                systemContextBlocked = systemContextBlocked,
                waitingForContext = waitingForContext,
                onOpenAssistantSettings = { AssistantRole.openSettings(context) },
                onKeyboard = { mode = AssistantMode.Keyboard },
            )
        } else KeyboardAssistantBody(
            activity = activity,
            app = app,
            chat = chat,
            state = state,
            canAttachScreenshot = canAttachScreenshot,
            canAttachText = canAttachText,
            attachScreenshot = attachScreenshot,
            attachText = attachText,
            onToggleScreenshot = toggleScreenshot,
            onToggleText = toggleText,
            onClearAttachments = { attachScreenshot = false; attachText = false },
            systemContextBlocked = systemContextBlocked,
            waitingForContext = waitingForContext,
            onOpenAssistantSettings = { AssistantRole.openSettings(context) },
            onVoice = { mode = AssistantMode.Voice },
        )
    }
}

@Composable
private fun AssistantScaffold(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().statusBarsPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.45f)).clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null, role = Role.Button, onClickLabel = tr("Close assistant"), onClick = onClose,
            ),
        )
        val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        Column(
            Modifier.widthIn(max = ConduitReadableWidth.CHAT_BASE).fillMaxWidth().clip(shape)
                .background(ConduitColors.ComposerSurface, shape).border(1.dp, ConduitColors.glassBorderBrush(), shape)
                .navigationBarsPadding().blockTouches().verticalScroll(rememberScrollState())
                .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.MD),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
            content = content,
        )
    }
}

@Composable
private fun AssistantTitleRow(title: String, onClose: () -> Unit) {
    ClampedFontScale(maxFontScale = 1.35f) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
            ConduitCircleButton(ConduitIcons.Xmark, tr("Close"), onClose, iconSize = 18.dp, tint = ConduitColors.TextSecondary)
        }
    }
}

@Composable
private fun WorkingRow(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ConduitOrb(state = OrbState.Working, size = OrbSize.Px20, displaySize = 18.dp, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
    }
}

@Composable
private fun OpenInConduitButton(onClick: () -> Unit) {
    ConduitGlassControl(onClick = onClick, cornerRadius = 20.dp, modifier = Modifier.heightIn(min = 44.dp)) {
        Row(Modifier.padding(horizontal = 11.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(ConduitIcons.ArrowUpRight, null, tint = ConduitColors.TextPrimary, modifier = Modifier.size(15.dp))
            Text(tr("Open in Conduit"), color = ConduitColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ProfileSwitcher(
    current: String, title: String, profiles: List<String>,
    rosterByName: Map<String, BotProfile>, onPick: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val reduceMotion = rememberReduceMotion()
    Box {
        Row(
            Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp))
                .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) { open = true }
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Rounded.KeyboardArrowDown, tr("Switch profile"), tint = ConduitColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
        ProfileDropdownMenu(open, current, profiles, rosterByName, { open = false }) {
            open = false
            onPick(it)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceAssistantBody(
    activity: AssistantActivity, controller: VoiceCall, state: VoiceState, voiceMode: VoiceMode,
    animateOrb: Boolean, lockScreenMode: Boolean,
    canAttachScreenshot: Boolean, canAttachText: Boolean,
    attachScreenshot: Boolean, attachText: Boolean,
    onToggleScreenshot: () -> Unit, onToggleText: () -> Unit,
    systemContextBlocked: Boolean, waitingForContext: Boolean,
    onOpenAssistantSettings: () -> Unit,
    onKeyboard: () -> Unit,
) {
    val paused = controller.isMicrophonePaused
    val (statusTitle, statusDetail) = voiceStatusCopy(controller, voiceMode)
    val connecting = controller.isConnecting
    val orbState = state.toLiquidOrbState(paused = paused, connecting = connecting)
    val orbOpacity = orbTargetOpacity(state = state, paused = paused, connecting = connecting)
    var speakingLevel by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(state == VoiceState.Speaking) {
        if (state == VoiceState.Speaking) {
            while (true) { speakingLevel = controller.outputLevel; delay(33L) }
        } else {
            speakingLevel = 0f
        }
    }
    val orbLevel = when {
        state == VoiceState.Speaking -> speakingLevel
        state == VoiceState.Listening && !paused -> controller.level
        else -> 0f
    }
    val micIdle = paused || state == VoiceState.Idle || state is VoiceState.Failed
    val micLabel = when {
        state == VoiceState.Transcribing -> tr("Transcribing")
        state is VoiceState.Failed -> tr("Try again")
        micIdle -> tr("Listen")
        else -> tr("Mute")
    }
    val micIcon = when {
        state == VoiceState.Transcribing -> ConduitIcons.Waveform
        state is VoiceState.Failed -> ConduitIcons.Refresh
        micIdle -> Icons.Outlined.MicOff
        else -> Icons.Outlined.Mic
    }
    val captions = listOf(controller.lastHeard.trim(), controller.lastReply.trim()).filter { it.isNotEmpty() }.takeLast(2)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LiquidOrb(orbState, Modifier.size(104.dp), orbLevel, animateOrb, state is VoiceState.Failed, orbOpacity)
        Text(statusTitle, style = MaterialTheme.typography.titleMedium, color = ConduitColors.TextPrimary, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (statusDetail.isNotEmpty()) {
            Text(statusDetail, style = MaterialTheme.typography.bodySmall, color = if (state is VoiceState.Failed) ConduitColors.Destructive else ConduitColors.TextSecondary, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.Bottom), horizontalAlignment = Alignment.CenterHorizontally) {
            captions.forEachIndexed { index, line ->
                val latest = index == captions.lastIndex
                Text(
                    line, color = if (latest) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
                    fontSize = if (latest) 15.sp else 13.sp, lineHeight = if (latest) 20.sp else 17.sp,
                    textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        ScreenContextStatusNotice(systemContextBlocked, waitingForContext, onOpenAssistantSettings)
        if (canAttachScreenshot || canAttachText) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (canAttachScreenshot) AssistantChip(tr("Screenshot"), Icons.Rounded.PhotoCamera, attachScreenshot, onToggleScreenshot)
                if (canAttachText) AssistantChip(tr("Screen text"), ConduitIcons.DocText, attachText, onToggleText)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Top) {
            if (controller.isPushToTalk && state !is VoiceState.Failed) {
                CallPushToTalkControl(
                    held = controller.isPushToTalkHeld,
                    enabled = state != VoiceState.Transcribing && state != VoiceState.Thinking,
                    onPress = { controller.beginPushToTalk() },
                    onRelease = { send -> controller.endPushToTalk(send) },
                )
            } else {
                CallControlButton(micLabel, micIcon, CallControlStyle.Normal, { if (micIdle) controller.listen() else controller.pauseMicrophone() }, state != VoiceState.Transcribing)
            }
            CallControlButton(tr("Interrupt"), ConduitIcons.Stop, CallControlStyle.Normal, controller::interrupt, controller.interruptAvailable)
            if (!lockScreenMode) CallControlButton(tr("Keyboard"), Icons.Rounded.Keyboard, CallControlStyle.Normal, onKeyboard)
            CallControlButton(tr("End"), ConduitIcons.Phone, CallControlStyle.Destructive, activity::closeOverlay, destructiveColor = ConduitColors.CallEndRed)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyboardAssistantBody(
    activity: AssistantActivity, app: ConduitApp, chat: ChatViewModel,
    state: ChatState,
    canAttachScreenshot: Boolean, canAttachText: Boolean,
    attachScreenshot: Boolean, attachText: Boolean,
    onToggleScreenshot: () -> Unit, onToggleText: () -> Unit,
    onClearAttachments: () -> Unit,
    systemContextBlocked: Boolean, waitingForContext: Boolean,
    onOpenAssistantSettings: () -> Unit,
    onVoice: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = app.assistantPrefs
    var draft by rememberSaveable(chat) { mutableStateOf("") }
    var speak by remember { mutableStateOf(prefs.speakTypedReplies) }
    val useText = attachText && canAttachText
    val useShot = attachScreenshot && canAttachScreenshot
    val lastAssistant = state.messages.lastOrNull { it.role == MessageRole.Assistant && it.clarify == null && it.text.isNotBlank() }
    val lastUser = state.messages.lastOrNull { it.role == MessageRole.User && it.text.isNotBlank() }
    val needsAttention = state.approval?.status == ApprovalStatus.Pending ||
        state.clarifies.any { it.needsAnswer } || state.inputPrompts.any { it.isAnswerable }
    val replyScroll = rememberScrollState()
    LaunchedEffect(state.messages.size, lastAssistant?.text, state.busy) { replyScroll.scrollTo(replyScroll.maxValue) }
    val speaker = remember(chat, app) { ReplySpeaker(context) { app.voiceBackend } }
    DisposableEffect(speaker) { onDispose { speaker.shutdown() } }
    var primed by remember(chat) { mutableStateOf(false) }
    var lastSpokenId by remember(chat) { mutableStateOf<String?>(null) }
    var submittedTurn by remember(chat) { mutableStateOf(false) }
    var sawBusySinceSubmit by remember(chat) { mutableStateOf(false) }
    LaunchedEffect(state.busy, submittedTurn) {
        if (state.busy && submittedTurn) sawBusySinceSubmit = true
    }
    LaunchedEffect(chat, lastAssistant?.id, lastAssistant?.text, state.busy, state.streaming, speak, submittedTurn, sawBusySinceSubmit) {
        val message = lastAssistant
        if (!primed) { primed = true; lastSpokenId = message?.id; return@LaunchedEffect }
        if (!submittedTurn) { lastSpokenId = message?.id; return@LaunchedEffect }
        if (message == null || state.busy || state.streaming) return@LaunchedEffect
        if (!speak) { lastSpokenId = message.id; return@LaunchedEffect }
        if (!sawBusySinceSubmit || lastSpokenId == message.id) return@LaunchedEffect
        lastSpokenId = message.id
        app.readAloud.stop()
        speaker.speak(message.text, app.voicePrefs.speaksWithHermes, app.voicePrefs.readAloudSpeed.rate, onEnd = {})
    }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focusRequester.requestFocus(); keyboard?.show() }
    fun submit() {
        val question = draft.trim()
        if (question.isEmpty() && !useText && !useShot) return
        submittedTurn = true
        sawBusySinceSubmit = false
        activity.sendPrompt(question, useText, useShot, onSent = { draft = ""; onClearAttachments() })
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (needsAttention) {
            SettingsNoticeBanner(
                message = tr("Hermes is waiting for your approval or input."),
                trailing = { ConduitAccentButton(tr("Open in Conduit"), activity::openInConduit, Modifier.heightIn(min = 44.dp), style = AccentButtonStyle.TONAL) },
            )
        }
        state.error?.let { SettingsNoticeBanner(message = it, isError = true) }
        ConduitChatCard(Modifier.fillMaxWidth().heightIn(min = 88.dp, max = 320.dp).verticalScroll(replyScroll)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.messages.isEmpty() && !state.busy) Text(tr("Ask Hermes anything. Your reply shows here and continues in Conduit."), style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
                lastUser?.let { Text(it.text, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                lastAssistant?.let { MarkdownContent(content = it.text, isComplete = !state.busy && !state.streaming, modifier = Modifier.fillMaxWidth()) }
                if (state.busy || state.streaming) WorkingRow(tr("Thinking"))
            }
        }
        ScreenContextStatusNotice(systemContextBlocked, waitingForContext, onOpenAssistantSettings)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (canAttachScreenshot) AssistantChip(tr("Screenshot"), Icons.Rounded.PhotoCamera, attachScreenshot, onToggleScreenshot)
            if (canAttachText) AssistantChip(tr("Screen text"), ConduitIcons.DocText, attachText, onToggleText)
            AssistantChip(tr("Speak replies"), if (speak) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff, speak) {
                speak = !speak
                prefs.speakTypedReplies = speak
                if (!speak) speaker.stop()
            }
        }
        val composerShape = RoundedCornerShape(ConduitRadius.Composer)
        val voiceInteraction = remember { MutableInteractionSource() }
        val sendInteraction = remember { MutableInteractionSource() }
        val reduceMotion = rememberReduceMotion()
        Row(
            Modifier.fillMaxWidth().clip(composerShape).background(ConduitColors.ComposerSurface, composerShape)
                .border(0.5.dp, ConduitColors.ComposerStroke, composerShape).padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .conduitPressable(interactionSource = voiceInteraction, reduceMotion = reduceMotion)
                    .clickable(interactionSource = voiceInteraction, indication = null, role = Role.Button, onClick = onVoice)
                    .semantics { contentDescription = tr("Voice") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Mic, null, tint = ConduitColors.TextSecondary, modifier = Modifier.size(20.dp))
            }
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                if (draft.isEmpty()) Text(tr("Ask anything…"), style = MaterialTheme.typography.bodyLarge, color = ConduitColors.TextTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicTextField(
                    value = draft, onValueChange = { draft = it }, modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = ConduitColors.TextPrimary),
                    cursorBrush = SolidColor(ConduitColors.Accent), maxLines = 4,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                )
            }
            val busy = state.busy
            val sendEnabled = busy || (!activity.sendingPrompt && (draft.isNotBlank() || useText || useShot))
            Box(
                Modifier.size(44.dp).clip(CircleShape).alpha(if (sendEnabled) 1f else 0.45f)
                    .background(if (busy) ConduitColors.CardFill else ConduitColors.Accent, CircleShape)
                    .conduitPressable(interactionSource = sendInteraction, enabled = sendEnabled, reduceMotion = reduceMotion)
                    .clickable(interactionSource = sendInteraction, indication = null, enabled = sendEnabled, role = Role.Button) { if (busy) chat.stop() else submit() }
                    .semantics { contentDescription = if (busy) tr("Stop") else tr("Send") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (busy) ConduitIcons.Stop else ConduitIcons.Send, null, tint = if (busy) ConduitColors.TextPrimary else ConduitColors.OnAccent, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ScreenContextStatusNotice(
    systemContextBlocked: Boolean,
    waitingForContext: Boolean,
    onOpenSettings: () -> Unit,
) {
    when {
        systemContextBlocked -> SettingsNoticeBanner(
            message = tr("Android's screen context is off for Conduit. Turn on screen text or screenshot access in Digital assistant settings."),
            trailing = { ConduitAccentButton(tr("Settings"), onOpenSettings, Modifier.heightIn(min = 44.dp), style = AccentButtonStyle.TONAL) },
        )
        waitingForContext -> WorkingRow(tr("Checking screen…"))
    }
}

@Composable
private fun AssistantChip(label: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val interaction = remember { MutableInteractionSource() }
    val reduceMotion = rememberReduceMotion()
    Row(
        Modifier.heightIn(min = 44.dp).clip(shape)
            .background(if (selected) ConduitColors.Accent.copy(alpha = 0.15f) else ConduitColors.CardFill, shape)
            .border(0.5.dp, if (selected) ConduitColors.Accent.copy(alpha = 0.40f) else ConduitColors.CardStroke, shape)
            .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = if (selected) ConduitColors.Accent else ConduitColors.TextSecondary, modifier = Modifier.size(16.dp))
        Text(label, color = if (selected) ConduitColors.Accent else ConduitColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
