package app.conduit.android.assistant

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.material.icons.rounded.GraphicEq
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.ChatState
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.ApprovalStatus
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role as MessageRole
import app.conduit.android.ui.BotPictureFace
import app.conduit.android.ui.ChatViewModel
import app.conduit.android.ui.ConduitIcons
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.LiquidOrb
import app.conduit.android.ui.LiquidOrbState
import app.conduit.android.ui.MarkdownContent
import app.conduit.android.ui.ProfileDropdownMenu
import app.conduit.android.ui.blockTouches
import app.conduit.android.ui.orbs.ConduitOrb
import app.conduit.android.ui.orbs.OrbSize
import app.conduit.android.ui.orbs.OrbState
import app.conduit.android.ui.profileDisplayName
import app.conduit.android.ui.rememberBotPictures
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitCircleButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import app.conduit.android.ui.theme.rememberReduceMotion
import app.conduit.android.voice.DictationCustomWords
import app.conduit.android.voice.ReplySpeaker
import app.conduit.android.voice.VoiceChatPort
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map

private const val REDUCED_EXIT_MS = 120L
private val SWIPE_UP_TRIGGER_DP = 56.dp
private val SWIPE_UP_MAX_LIFT_DP = 36.dp

internal data class ParsedUserPrompt(val screenContextApp: String?, val body: String)

internal fun parseScreenContextBubble(text: String): ParsedUserPrompt {
    val prefix = "[Screen context — App: "
    if (!text.startsWith(prefix)) return ParsedUserPrompt(null, text)
    val endHeader = text.indexOf(']')
    if (endHeader <= prefix.length) return ParsedUserPrompt(null, text)
    val appLabel = text.substring(prefix.length, endHeader).substringBefore(" | URL:").trim().ifEmpty { null }
    val rest = text.substring(endHeader + 1).trimStart('\n')
    val split = rest.indexOf("\n\n")
    val body = if (split >= 0) rest.substring(split + 2).trim() else ""
    return ParsedUserPrompt(appLabel, body)
}

@Composable
internal fun AssistantOverlay(activity: AssistantActivity) {
    val reduceMotion = rememberReduceMotion()
    val generation = activity.launchGeneration
    val gate = activity.gate
    var visible by remember(generation) { mutableStateOf(false) }
    var dismissing by remember(generation) { mutableStateOf(false) }

    fun requestDismiss() {
        if (dismissing) return
        dismissing = true
        visible = false
        activity.stopVoiceForDismiss()
    }

    LaunchedEffect(generation, gate != AssistantGate.Checking) {
        if (gate != AssistantGate.Checking && !dismissing) visible = true
    }
    LaunchedEffect(dismissing, generation) {
        if (!dismissing) return@LaunchedEffect
        delay(if (reduceMotion) REDUCED_EXIT_MS else ConduitMotion.PROFILE_FADE_OUT_MS.toLong())
        activity.closeOverlay()
    }

    BackHandler {
        if (dismissing) activity.closeOverlay() else requestDismiss()
    }

    if (gate == AssistantGate.Checking) {
        Box(Modifier.fillMaxSize())
        return
    }

    val stageKey = gate to (gate == AssistantGate.Ready && activity.session != null)
    AssistantScaffold(
        visible = visible,
        triggerGeneration = generation,
        reduceMotion = reduceMotion,
        emphasizeTrigger = gate == AssistantGate.Ready,
        onClose = ::requestDismiss,
        onSwipeUp = if (gate == AssistantGate.Ready) activity::openInConduit else null,
    ) {
        StageReveal(stageKey, reduceMotion) {
            when (gate) {
                AssistantGate.SignedOut -> AssistantGateBody(
                    title = tr("Conduit isn't signed in"),
                    message = tr("Sign in to Conduit to use the assistant."),
                    actionLabel = tr("Open Conduit"),
                    onAction = activity::openInConduit,
                    onClose = ::requestDismiss,
                )
                AssistantGate.Locked -> AssistantGateBody(
                    title = tr("Unlock Conduit"),
                    message = tr("Unlock with biometrics to use the assistant."),
                    actionLabel = tr("Unlock Conduit"),
                    onAction = activity::unlock,
                    onClose = ::requestDismiss,
                    enabled = !activity.unlocking,
                )
                AssistantGate.Ready -> AssistantReadyContent(activity, generation, reduceMotion, ::requestDismiss)
                AssistantGate.Checking -> Unit
            }
        }
    }
}

@Composable
internal fun AssistantGateBody(
    title: String,
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
    onClose: () -> Unit,
    enabled: Boolean = true,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD)) {
        AssistantTitleRow(title, onClose)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextSecondary)
        ConduitAccentButton(actionLabel, onAction, Modifier.fillMaxWidth().heightIn(min = 44.dp), enabled = enabled)
    }
}

@Composable
private fun AssistantReadyContent(
    activity: AssistantActivity,
    triggerGeneration: Int,
    reduceMotion: Boolean,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp ?: return
    val session = activity.session
    if (session == null) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD)) {
            AssistantTitleRow(tr("Digital assistant"), onClose)
            activity.errorMessage?.let { SettingsNoticeBanner(message = it, isError = true) }
            if (activity.loadingConversation || activity.errorMessage == null) {
                WorkingRow(tr("Preparing the assistant…"))
            }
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
    val clearContext: () -> Unit = { attachScreenshot = false; attachText = false }
    val latestUseText = rememberUpdatedState(useText)
    val latestUseShot = rememberUpdatedState(useShot)
    val latestClearContext = rememberUpdatedState(clearContext)
    var dictationRef by remember(session.chat) { mutableStateOf<AssistantDictationController?>(null) }
    val voiceChatPort = remember(activity, chat) {
        object : VoiceChatPort {
            override val updates = chat.state.map { it.messages to it.busy }
            override fun send(text: String) {
                activity.sendPrompt(
                    question = text,
                    attachScreenText = latestUseText.value,
                    attachScreenshot = latestUseShot.value,
                    onSent = { latestClearContext.value.invoke() },
                    onError = { dictationRef?.onSendFailed() },
                )
            }
            override fun stop() = chat.stop()
        }
    }
    val controller: AssistantDictationController? = remember(session.chat, mode) {
        if (mode == AssistantMode.Voice) {
            AssistantDictationController.create(
                context = context,
                prefs = app.voicePrefs,
                backend = { app.voiceBackend },
                chat = voiceChatPort,
                words = { DictationCustomWords.load(context) },
                onBeforeSpeak = { app.readAloud.stop() },
            )
        } else {
            null
        }
    }
    dictationRef = controller
    var permissionDenied by remember { mutableStateOf(false) }
    var permissionTick by remember { mutableIntStateOf(0) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            permissionDenied = false
            permissionTick++
        } else {
            permissionDenied = true
            if (!lock) mode = AssistantMode.Keyboard
        }
    }
    LaunchedEffect(controller, permissionTick) {
        if (controller == null) return@LaunchedEffect
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            activity.activeDictation = controller
            activity.setVoiceActive(true)
            controller.start()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    DisposableEffect(controller) {
        onDispose {
            if (activity.activeDictation === controller) activity.activeDictation = null
            activity.setVoiceActive(false)
            controller?.release()
        }
    }

    val bot = rosterByName[session.profile] ?: BotProfile(name = session.profile)
    val pictures = rememberBotPictures(read = { chat.botPicture(it) }, store = app.botPictureStore)
    val headerTitle = profileDisplayName(session.profile, rosterByName)
    val canSwitchProfile = !lock && state.messages.isEmpty() && !state.busy && activity.profiles.size > 1
    var draft by rememberSaveable(chat) { mutableStateOf("") }
    var speakTyped by remember { mutableStateOf(prefs.speakTypedReplies) }

    // Typed-mode reply playback (only active while in Keyboard mode).
    val typedSpeaker = remember(chat, app, mode) {
        if (mode == AssistantMode.Keyboard) ReplySpeaker(context) { app.voiceBackend } else null
    }
    DisposableEffect(typedSpeaker) { onDispose { typedSpeaker?.shutdown() } }
    val lastAssistant = state.messages.lastOrNull { it.role == MessageRole.Assistant && it.clarify == null && it.text.isNotBlank() }
    var primed by remember(chat, mode) { mutableStateOf(false) }
    var lastSpokenId by remember(chat, mode) { mutableStateOf<String?>(null) }
    var submittedTurn by remember(chat, mode) { mutableStateOf(false) }
    var sawBusySinceSubmit by remember(chat, mode) { mutableStateOf(false) }
    LaunchedEffect(state.busy, submittedTurn) {
        if (state.busy && submittedTurn) sawBusySinceSubmit = true
    }
    LaunchedEffect(typedSpeaker, lastAssistant?.id, lastAssistant?.text, state.busy, state.streaming, speakTyped, submittedTurn, sawBusySinceSubmit) {
        val speaker = typedSpeaker ?: return@LaunchedEffect
        val message = lastAssistant
        if (!primed) { primed = true; lastSpokenId = message?.id; return@LaunchedEffect }
        if (!submittedTurn) { lastSpokenId = message?.id; return@LaunchedEffect }
        if (message == null || state.busy || state.streaming) return@LaunchedEffect
        if (!speakTyped) { lastSpokenId = message.id; return@LaunchedEffect }
        if (!sawBusySinceSubmit || lastSpokenId == message.id) return@LaunchedEffect
        lastSpokenId = message.id
        app.readAloud.stop()
        speaker.speak(message.text, app.voicePrefs.speaksWithHermes, app.voicePrefs.readAloudSpeed.rate, onEnd = {})
    }

    val activeMode = if (mode == AssistantMode.Voice && controller != null) AssistantMode.Voice else AssistantMode.Keyboard
    AssistantReadyStage(
        mode = activeMode,
        headerTitle = headerTitle,
        lockScreenMode = lock,
        headerLeading = { BotPictureFace(bot = bot, size = 28.dp, pictures = pictures) },
        profileSwitcher = if (canSwitchProfile) {
            {
                ProfileSwitcher(
                    current = session.profile,
                    title = headerTitle,
                    profiles = activity.profiles,
                    rosterByName = rosterByName,
                    onPick = activity::selectProfile,
                    modifier = Modifier.weight(1f),
                )
            }
        } else null,
        chatState = state,
        errorMessage = activity.errorMessage,
        permissionDenied = permissionDenied,
        dictationPhase = controller?.phase ?: AssistantDictationPhase.Idle,
        isListeningReady = controller?.isListeningReady == true,
        isManuallyMuted = controller?.isManuallyMuted == true,
        isAutoMuted = controller?.isAutoMuted == true,
        isMicMuted = controller?.isMicMuted != false,
        micLevel = controller?.level ?: 0f,
        liveTranscript = controller?.liveTranscript.orEmpty(),
        pendingUserText = controller?.pendingUserText.orEmpty(),
        animateOrb = app.voicePrefs.animateCallOrb,
        reduceMotion = reduceMotion,
        triggerGeneration = triggerGeneration,
        canAttachScreenshot = canAttachScreenshot,
        canAttachText = canAttachText,
        attachScreenshot = attachScreenshot,
        attachText = attachText,
        onToggleScreenshot = toggleScreenshot,
        onToggleText = toggleText,
        systemContextBlocked = systemContextBlocked,
        waitingForContext = waitingForContext,
        onOpenAssistantSettings = { AssistantRole.openSettings(context) },
        onToggleMic = { controller?.toggleMic() },
        onInterruptSpeech = { controller?.interruptSpeech() },
        onOpenLiveCall = activity::openLiveCallInConduit,
        onOpenInConduit = activity::openInConduit,
        onSwitchToKeyboard = { mode = AssistantMode.Keyboard },
        onSwitchToVoice = { mode = AssistantMode.Voice },
        onClose = onClose,
        draft = draft,
        onDraftChange = { draft = it },
        sendingPrompt = activity.sendingPrompt,
        speakTypedReplies = speakTyped,
        onToggleSpeakTyped = {
            speakTyped = !speakTyped
            prefs.speakTypedReplies = speakTyped
            if (!speakTyped) typedSpeaker?.stop()
        },
        onSubmitTyped = {
            val question = draft.trim()
            if (question.isNotEmpty() || useText || useShot) {
                submittedTurn = true
                sawBusySinceSubmit = false
                activity.sendPrompt(question, useText, useShot, onSent = { draft = ""; clearContext() })
            }
        },
        onStopChat = chat::stop,
    )
}

/**
 * Unbounded dictation-first assistant surface: screen context chips above a fading
 * Conduit text conversation, anchored over the glowing bottom orb with Mic and Live controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AssistantReadyStage(
    mode: AssistantMode,
    headerTitle: String,
    lockScreenMode: Boolean,
    chatState: ChatState,
    dictationPhase: AssistantDictationPhase,
    isListeningReady: Boolean,
    isManuallyMuted: Boolean,
    isAutoMuted: Boolean,
    isMicMuted: Boolean,
    micLevel: Float,
    liveTranscript: String,
    pendingUserText: String,
    animateOrb: Boolean,
    reduceMotion: Boolean,
    canAttachScreenshot: Boolean,
    canAttachText: Boolean,
    attachScreenshot: Boolean,
    attachText: Boolean,
    onToggleScreenshot: () -> Unit,
    onToggleText: () -> Unit,
    systemContextBlocked: Boolean,
    waitingForContext: Boolean,
    onOpenAssistantSettings: () -> Unit,
    onToggleMic: () -> Unit,
    onOpenLiveCall: () -> Unit,
    onOpenInConduit: () -> Unit,
    onInterruptSpeech: () -> Unit = {},
    onSwitchToKeyboard: () -> Unit,
    onSwitchToVoice: () -> Unit,
    onClose: () -> Unit,
    headerLeading: (@Composable () -> Unit)? = null,
    profileSwitcher: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
    errorMessage: String? = null,
    permissionDenied: Boolean = false,
    draft: String = "",
    onDraftChange: (String) -> Unit = {},
    sendingPrompt: Boolean = false,
    speakTypedReplies: Boolean = false,
    onToggleSpeakTyped: () -> Unit = {},
    onSubmitTyped: () -> Unit = {},
    onStopChat: () -> Unit = {},
    triggerGeneration: Int = 0,
) {
    val view = LocalView.current
    val ignition = rememberAssistantOrbIgnition(triggerGeneration = triggerGeneration, reduceMotion = reduceMotion)
    val needsAttention = chatState.approval?.status == ApprovalStatus.Pending ||
        chatState.clarifies.any { it.needsAnswer } || chatState.inputPrompts.any { it.isAnswerable }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
    ) {
        // Quiet top strip: bot name / optional profile switcher, keyboard switch, close.
        ClampedFontScale(maxFontScale = 1.35f) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion)
                        alpha = frame.chromeAlpha
                        translationY = frame.chromeLiftFraction * 10.dp.toPx()
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
            ) {
                headerLeading?.invoke()
                if (profileSwitcher != null) {
                    profileSwitcher()
                } else {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            headerTitle,
                            style = MaterialTheme.typography.titleSmall,
                            color = ConduitColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (lockScreenMode) {
                            Text(
                                tr("Lock screen · voice only"),
                                style = MaterialTheme.typography.labelSmall,
                                color = ConduitColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (!lockScreenMode && mode == AssistantMode.Voice) {
                    ConduitCircleButton(
                        icon = Icons.Rounded.Keyboard,
                        contentDescription = tr("Keyboard"),
                        onClick = {
                            Haptics.tap(view)
                            onSwitchToKeyboard()
                        },
                        iconSize = 18.dp,
                        tint = ConduitColors.TextSecondary,
                    )
                }
                ConduitCircleButton(
                    icon = ConduitIcons.Xmark,
                    contentDescription = tr("Close"),
                    onClick = onClose,
                    iconSize = 18.dp,
                    tint = ConduitColors.TextSecondary,
                )
            }
        }

        // Screen context buttons and notices sit above the chat conversation.
        ScreenContextStatusNotice(systemContextBlocked, waitingForContext, onOpenAssistantSettings)
        val showChips = canAttachScreenshot || canAttachText || mode == AssistantMode.Keyboard
        if (showChips) {
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        val frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion)
                        alpha = frame.chromeAlpha
                        translationY = frame.chromeLiftFraction * 8.dp.toPx()
                    },
                horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
                verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
            ) {
                if (canAttachScreenshot) {
                    AssistantChip(tr("Screenshot"), Icons.Rounded.PhotoCamera, attachScreenshot, reduceMotion, onToggleScreenshot)
                }
                if (canAttachText) {
                    AssistantChip(tr("Screen text"), ConduitIcons.DocText, attachText, reduceMotion, onToggleText)
                }
                if (mode == AssistantMode.Keyboard) {
                    AssistantChip(
                        label = tr("Speak replies"),
                        icon = if (speakTypedReplies) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
                        selected = speakTypedReplies,
                        reduceMotion = reduceMotion,
                        onClick = onToggleSpeakTyped,
                    )
                }
            }
        }

        // Inline notices / errors / approvals.
        if (needsAttention) {
            SettingsNoticeBanner(
                message = tr("Hermes is waiting for your approval or input."),
                trailing = {
                    ConduitAccentButton(
                        tr("Open in Conduit"),
                        onOpenInConduit,
                        Modifier.heightIn(min = 44.dp),
                        style = AccentButtonStyle.TONAL,
                    )
                },
            )
        }
        errorMessage?.let { SettingsNoticeBanner(message = it, isError = true) }
        chatState.error?.let { SettingsNoticeBanner(message = it, isError = true) }
        if (permissionDenied) SettingsNoticeBanner(message = tr("Allow Microphone for Conduit to use voice."))

        // Text-message conversation stream above the orb (fades upward into the gradient).
        AssistantConversationStream(
            messages = chatState.messages,
            busy = chatState.busy,
            streaming = chatState.streaming,
            dictationPhase = if (mode == AssistantMode.Voice) dictationPhase else AssistantDictationPhase.Idle,
            liveTranscript = if (mode == AssistantMode.Voice) liveTranscript else "",
            pendingUserText = if (mode == AssistantMode.Voice) pendingUserText else "",
            reduceMotion = reduceMotion,
            maxHeightDp = if (mode == AssistantMode.Keyboard) 240 else 300,
            onSwipeUp = onOpenInConduit,
        )

        // Bottom controls: glowing orb + Mic & Live (Voice), or solid composer (Keyboard).
        if (mode == AssistantMode.Voice) {
            DictationOrbDock(
                phase = dictationPhase,
                isListeningReady = isListeningReady,
                isManuallyMuted = isManuallyMuted,
                isAutoMuted = isAutoMuted,
                isMicMuted = isMicMuted,
                micLevel = micLevel,
                animateOrb = animateOrb,
                reduceMotion = reduceMotion,
                ignition = ignition,
                onToggleMic = onToggleMic,
                onInterruptSpeech = onInterruptSpeech,
                onOpenLiveCall = onOpenLiveCall,
                onOpenInConduit = onOpenInConduit,
            )
        } else {
            AssistantKeyboardComposer(
                draft = draft,
                onDraftChange = onDraftChange,
                busy = chatState.busy,
                sendingPrompt = sendingPrompt,
                canSendEmptyWithContext = (attachText && canAttachText) || (attachScreenshot && canAttachScreenshot),
                reduceMotion = reduceMotion,
                ignition = ignition,
                onVoice = onSwitchToVoice,
                onSubmit = onSubmitTyped,
                onStop = onStopChat,
                onOpenInConduit = onOpenInConduit,
            )
        }
    }
}

@Composable
internal fun AssistantScaffold(
    visible: Boolean,
    reduceMotion: Boolean,
    onClose: () -> Unit,
    onSwipeUp: (() -> Unit)? = null,
    triggerGeneration: Int = 0,
    emphasizeTrigger: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isDark = AppearanceSettings.isDark
    val view = LocalView.current
    val density = LocalDensity.current
    val triggerPx = with(density) { SWIPE_UP_TRIGGER_DP.toPx() }
    val maxLiftPx = with(density) { SWIPE_UP_MAX_LIFT_DP.toPx() }
    val latestOnSwipeUp by rememberUpdatedState(onSwipeUp)
    var dragLiftPx by remember { mutableFloatStateOf(0f) }

    val motion = rememberAssistantScaffoldMotion(
        visible = visible,
        triggerGeneration = triggerGeneration,
        reduceMotion = reduceMotion,
        emphasizeTrigger = emphasizeTrigger,
    )

    val canvasBase = if (isDark) Color.Black else ConduitColors.Background
    val aura = ConduitColors.Aura
    val accent = ConduitColors.Accent
    val accentSoft = ConduitColors.AccentSoft
    val gradientStops = remember(isDark, canvasBase) {
        arrayOf(
            0.00f to Color.Transparent,
            0.10f to canvasBase.copy(alpha = if (isDark) 0.42f else 0.50f),
            0.24f to canvasBase.copy(alpha = if (isDark) 0.84f else 0.88f),
            0.44f to canvasBase.copy(alpha = if (isDark) 0.96f else 0.97f),
            0.62f to canvasBase,
            1.00f to canvasBase,
        )
    }

    val swipeModifier = if (onSwipeUp != null) {
        Modifier.pointerInput(triggerPx, maxLiftPx) {
            var upwardTotal = 0f
            var triggered = false
            detectVerticalDragGestures(
                onDragStart = {
                    upwardTotal = 0f
                    triggered = false
                },
                onDragCancel = {
                    upwardTotal = 0f
                    dragLiftPx = 0f
                },
                onDragEnd = {
                    val fire = !triggered && upwardTotal >= triggerPx
                    upwardTotal = 0f
                    dragLiftPx = 0f
                    if (fire) {
                        Haptics.tap(view)
                        latestOnSwipeUp?.invoke()
                    }
                },
                onVerticalDrag = { _, dragAmount ->
                    if (dragAmount < 0f) {
                        upwardTotal += -dragAmount
                    } else {
                        upwardTotal = (upwardTotal - dragAmount).coerceAtLeast(0f)
                    }
                    dragLiftPx = if (reduceMotion) 0f else -(upwardTotal * 0.35f).coerceAtMost(maxLiftPx)
                    if (!triggered && upwardTotal >= triggerPx * 1.8f) {
                        triggered = true
                        dragLiftPx = 0f
                        Haptics.tap(view)
                        latestOnSwipeUp?.invoke()
                    }
                },
            )
        }
    } else {
        Modifier
    }

    Box(Modifier.fillMaxSize()) {
        // Transparent upper area keeps the underlying app visible; tapping dismisses the overlay.
        Box(
            Modifier.matchParentSize()
                .then(swipeModifier)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = visible,
                    role = Role.Button,
                    onClickLabel = tr("Close assistant"),
                    onClick = onClose,
                ),
        )
        // Unbounded fade-to-black bottom canvas (no floating card, border, or panel chrome).
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .graphicsLayer {
                    alpha = motion.fadeAlpha.coerceIn(0f, 1f)
                    if (!reduceMotion) {
                        translationY = (1f - motion.riseProgress) * 28.dp.toPx() + dragLiftPx
                    }
                }
                .drawBehind {
                    drawAssistantTriggerBackdrop(
                        gradientStops = gradientStops,
                        aura = aura,
                        accent = accent,
                        isDark = isDark,
                        frame = AssistantTriggerFrame.evaluate(motion.triggerProgress, reduceMotion),
                    )
                }
                .then(swipeModifier)
                .blockTouches(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier
                    .widthIn(max = ConduitReadableWidth.SOLO_BOT_MAX)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                    .padding(top = 64.dp, bottom = ConduitSpacing.SM)
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal),
                verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
                content = content,
            )
        }
        // Full-screen non-blocking prismatic wave washing across the screen transition.
        AssistantFullScreenWaveOverlay(
            motion = motion,
            reduceMotion = reduceMotion,
            aura = aura,
            accent = accent,
            accentSoft = accentSoft,
            isDark = isDark,
            modifier = Modifier.matchParentSize(),
        )
    }
}

@Composable
private fun AssistantConversationStream(
    messages: List<ChatMessage>,
    busy: Boolean,
    streaming: Boolean,
    dictationPhase: AssistantDictationPhase,
    liveTranscript: String,
    pendingUserText: String,
    reduceMotion: Boolean,
    maxHeightDp: Int,
    onSwipeUp: () -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val triggerPx = with(density) { SWIPE_UP_TRIGGER_DP.toPx() }
    val latestOnSwipeUp by rememberUpdatedState(onSwipeUp)
    val visibleMessages = remember(messages) {
        messages.filter { msg ->
            (msg.role == MessageRole.User && (msg.text.isNotBlank() || msg.attachments.isNotEmpty())) ||
                (msg.role == MessageRole.Assistant && msg.clarify == null && msg.text.isNotBlank())
        }
    }
    val showPendingUser = pendingUserText.isNotBlank() &&
        visibleMessages.lastOrNull()?.let { it.role == MessageRole.User && it.text.contains(pendingUserText) } != true
    val showLiveWords = liveTranscript.isNotBlank()
    val lastMessage = visibleMessages.lastOrNull()
    val showThinkingRow = (busy || dictationPhase == AssistantDictationPhase.Thinking) &&
        !(streaming && lastMessage?.role == MessageRole.Assistant)
    val showTranscribingRow = dictationPhase == AssistantDictationPhase.Transcribing
    val scrollState = rememberScrollState()

    LaunchedEffect(visibleMessages.size, lastMessage?.text?.length, liveTranscript, pendingUserText, busy, streaming) {
        if (reduceMotion) scrollState.scrollTo(scrollState.maxValue)
        else scrollState.animateScrollTo(scrollState.maxValue)
    }

    // Unconsumed upward drag at the bottom of the chat stream opens the conversation in Conduit.
    val swipeUpNested = remember(triggerPx) {
        object : NestedScrollConnection {
            var upwardUnconsumed = 0f
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (available.y < 0f) upwardUnconsumed += -available.y
                    else if (available.y > 0f || consumed.y != 0f) upwardUnconsumed = 0f
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (upwardUnconsumed >= triggerPx) {
                    upwardUnconsumed = 0f
                    Haptics.tap(view)
                    latestOnSwipeUp()
                } else {
                    upwardUnconsumed = 0f
                }
                return Velocity.Zero
            }
        }
    }

    val hasAnyContent = visibleMessages.isNotEmpty() || showPendingUser || showLiveWords || showThinkingRow || showTranscribingRow
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (hasAnyContent) 72.dp else 28.dp, max = maxHeightDp.dp)
            .nestedScroll(swipeUpNested)
            .conduitSoftEdgeFade(top = 44.dp, bottom = 10.dp),
        contentAlignment = Alignment.BottomStart,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(top = 28.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD, Alignment.Bottom),
        ) {
            visibleMessages.forEachIndexed { index, message ->
                when (message.role) {
                    MessageRole.User -> AssistantUserBubble(message)
                    MessageRole.Assistant -> {
                        val isStreamingThis = streaming && index == visibleMessages.lastIndex
                        MarkdownContent(
                            content = message.text,
                            isComplete = !isStreamingThis && !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    else -> Unit
                }
            }
            if (showPendingUser) {
                AssistantLiveUserBubble(text = pendingUserText, live = false)
            }
            if (showLiveWords) {
                AssistantLiveUserBubble(text = liveTranscript, live = true)
            }
            if (showTranscribingRow) {
                WorkingRow(tr("Transcribing"))
            } else if (showThinkingRow) {
                WorkingRow(tr("Thinking"))
            }
        }
    }
}

@Composable
private fun AssistantUserBubble(message: ChatMessage) {
    val parsed = remember(message.text) { parseScreenContextBubble(message.text) }
    val shape = RoundedCornerShape(ConduitRadius.UserBubble)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Box(
            Modifier
                .padding(start = 44.dp)
                .shadow(
                    elevation = 10.dp,
                    shape = shape,
                    ambientColor = ConduitColors.Accent.copy(alpha = 0.16f),
                    spotColor = ConduitColors.Accent.copy(alpha = 0.18f),
                )
                .clip(shape)
                .background(Brush.linearGradient(listOf(ConduitColors.UserBubble, ConduitColors.UserBubbleShade)), shape)
                .border(1.dp, Color.White.copy(alpha = 0.20f), shape)
                .padding(horizontal = 17.dp, vertical = 11.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (parsed.screenContextApp != null || message.attachments.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (message.attachments.isNotEmpty()) {
                            BubbleContextTag(Icons.Rounded.PhotoCamera, tr("Screenshot"))
                        }
                        parsed.screenContextApp?.let { appLabel ->
                            BubbleContextTag(ConduitIcons.DocText, trf("Screen text · %s", appLabel))
                        }
                    }
                }
                if (parsed.body.isNotBlank()) {
                    Text(
                        text = parsed.body,
                        style = MaterialTheme.typography.bodyLarge,
                        color = ConduitColors.OnUserBubble,
                    )
                }
            }
        }
    }
}

@Composable
private fun BubbleContextTag(icon: ImageVector, label: String) {
    Row(
        Modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.18f))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, null, tint = ConduitColors.OnUserBubble, modifier = Modifier.size(12.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = ConduitColors.OnUserBubble,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AssistantLiveUserBubble(text: String, live: Boolean) {
    val shape = RoundedCornerShape(ConduitRadius.UserBubble)
    val fill = if (live) ConduitColors.UserBubble.copy(alpha = 0.28f) else ConduitColors.UserBubble
    val border = if (live) ConduitColors.Accent.copy(alpha = 0.50f) else Color.White.copy(alpha = 0.20f)
    val textColor = if (live) ConduitColors.TextPrimary else ConduitColors.OnUserBubble
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Box(
            Modifier
                .padding(start = 44.dp)
                .clip(shape)
                .background(fill, shape)
                .border(1.dp, border, shape)
                .padding(horizontal = 17.dp, vertical = 11.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                color = textColor,
            )
        }
    }
}

@Composable
private fun DictationOrbDock(
    phase: AssistantDictationPhase,
    isListeningReady: Boolean,
    isManuallyMuted: Boolean,
    isAutoMuted: Boolean,
    isMicMuted: Boolean,
    micLevel: Float,
    animateOrb: Boolean,
    reduceMotion: Boolean,
    ignition: AssistantOrbIgnitionState,
    onToggleMic: () -> Unit,
    onInterruptSpeech: () -> Unit,
    onOpenLiveCall: () -> Unit,
    onOpenInConduit: () -> Unit,
) {
    val view = LocalView.current
    val isDark = AppearanceSettings.isDark
    val aura = ConduitColors.Aura
    val accent = ConduitColors.Accent
    val accentSoft = ConduitColors.AccentSoft
    val rtlSign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val orbInteraction = remember { MutableInteractionSource() }
    val listeningLive = phase == AssistantDictationPhase.Listening && !isManuallyMuted
    val orbWarmingUp = listeningLive && !isListeningReady
    LaunchedEffect(listeningLive && isListeningReady) {
        if (listeningLive && isListeningReady) Haptics.selection(view)
    }
    val orbState = when {
        phase is AssistantDictationPhase.Failed -> LiquidOrbState.IDLE
        phase == AssistantDictationPhase.Speaking -> LiquidOrbState.SPEAKING
        isManuallyMuted -> LiquidOrbState.IDLE
        phase == AssistantDictationPhase.Listening ||
            phase == AssistantDictationPhase.Transcribing ||
            phase == AssistantDictationPhase.Thinking -> LiquidOrbState.LISTENING
        else -> LiquidOrbState.IDLE
    }
    val orbOpacity = when {
        phase is AssistantDictationPhase.Failed -> 0.90f
        phase == AssistantDictationPhase.Speaking -> 1.0f
        orbWarmingUp -> 0.65f
        isManuallyMuted -> 0.72f
        phase == AssistantDictationPhase.Listening -> 1.0f
        phase == AssistantDictationPhase.Thinking || phase == AssistantDictationPhase.Transcribing -> 0.86f
        else -> 0.78f
    }
    val orbAudioLevel = when {
        phase == AssistantDictationPhase.Speaking -> 0.58f
        listeningLive && isListeningReady -> micLevel
        else -> 0f
    }

    val statusText = when {
        phase is AssistantDictationPhase.Failed -> tr(phase.detail)
        phase == AssistantDictationPhase.Speaking -> tr("Hermes is speaking · Mic muted")
        phase == AssistantDictationPhase.Thinking && isManuallyMuted -> tr("Thinking · Mic muted")
        phase == AssistantDictationPhase.Thinking -> tr("Hermes is thinking")
        phase == AssistantDictationPhase.Transcribing -> tr("Transcribing")
        orbWarmingUp -> tr("Starting microphone…")
        listeningLive -> tr("Listening")
        isManuallyMuted -> tr("Mic muted")
        else -> tr("Tap mic to speak")
    }
    val statusColor = if (phase is AssistantDictationPhase.Failed) ConduitColors.Destructive else ConduitColors.TextSecondary

    val micIcon = when {
        phase is AssistantDictationPhase.Failed -> ConduitIcons.Refresh
        phase == AssistantDictationPhase.Transcribing -> ConduitIcons.Waveform
        isMicMuted -> Icons.Outlined.MicOff
        else -> Icons.Outlined.Mic
    }
    val micLabel = when {
        phase is AssistantDictationPhase.Failed -> tr("Try again")
        isAutoMuted -> tr("Muted")
        isMicMuted -> tr("Unmute")
        else -> tr("Mute")
    }
    val micDescription = when {
        phase is AssistantDictationPhase.Failed -> tr("Try again")
        isMicMuted -> tr("Unmute microphone")
        else -> tr("Mute microphone")
    }
    val micFill = when {
        isManuallyMuted -> ConduitColors.Destructive.copy(alpha = 0.18f)
        listeningLive -> ConduitColors.Aura.copy(alpha = 0.20f)
        else -> ConduitColors.CardFill
    }
    val micBorder = when {
        isManuallyMuted -> ConduitColors.Destructive.copy(alpha = 0.45f)
        listeningLive -> ConduitColors.Aura.copy(alpha = 0.48f)
        else -> ConduitColors.CardStroke
    }
    val micTint = when {
        isManuallyMuted -> ConduitColors.Destructive
        isAutoMuted -> ConduitColors.TextSecondary
        else -> ConduitColors.TextPrimary
    }

    Column(
        Modifier.fillMaxWidth().padding(top = ConduitSpacing.XS),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
    ) {
        ClampedFontScale(maxFontScale = 1.35f) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.SM),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrbSideButton(
                    icon = micIcon,
                    label = micLabel,
                    contentDescription = micDescription,
                    fill = micFill,
                    border = micBorder,
                    tint = micTint,
                    reduceMotion = reduceMotion,
                    modifier = Modifier.graphicsLayer {
                        val frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion)
                        alpha = frame.sideAlpha
                        scaleX = frame.sideScale
                        scaleY = frame.sideScale
                        translationX = frame.sideOffsetXFraction * 8.dp.toPx() * rtlSign
                        translationY = frame.sideLiftFraction * 10.dp.toPx()
                    },
                    onClick = {
                        Haptics.selection(view)
                        onToggleMic()
                    },
                )
                val canInterrupt = phase == AssistantDictationPhase.Speaking
                Box(
                    Modifier
                        .size(96.dp)
                        .drawBehind {
                            drawAssistantOrbWake(
                                aura = aura,
                                accent = accent,
                                accentSoft = accentSoft,
                                isDark = isDark,
                                frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion),
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion)
                                val scale = if (reduceMotion) 1f else ignition.orbScale
                                scaleX = scale
                                scaleY = scale
                                alpha = frame.orbRevealAlpha
                                translationY = frame.orbLiftFraction * 14.dp.toPx()
                            }
                            .then(
                                if (canInterrupt) {
                                    Modifier.clip(CircleShape)
                                        .conduitPressable(interactionSource = orbInteraction, reduceMotion = reduceMotion)
                                        .clickable(interactionSource = orbInteraction, indication = null, role = Role.Button) {
                                            Haptics.tap(view)
                                            onInterruptSpeech()
                                        }
                                        .semantics { contentDescription = tr("Interrupt") }
                                } else {
                                    Modifier
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        LiquidOrb(
                            state = orbState,
                            modifier = Modifier.fillMaxSize(),
                            audioLevel = orbAudioLevel,
                            animates = animateOrb,
                            failed = phase is AssistantDictationPhase.Failed,
                            targetAlpha = orbOpacity,
                        )
                    }
                }
                OrbSideButton(
                    icon = Icons.Rounded.GraphicEq,
                    label = tr("Live"),
                    contentDescription = tr("Open live call in Conduit"),
                    fill = ConduitColors.Accent.copy(alpha = 0.16f),
                    border = ConduitColors.Accent.copy(alpha = 0.44f),
                    tint = ConduitColors.Accent,
                    reduceMotion = reduceMotion,
                    modifier = Modifier.graphicsLayer {
                        val frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion)
                        alpha = frame.sideAlpha
                        scaleX = frame.sideScale
                        scaleY = frame.sideScale
                        translationX = -frame.sideOffsetXFraction * 8.dp.toPx() * rtlSign
                        translationY = frame.sideLiftFraction * 10.dp.toPx()
                    },
                    onClick = {
                        Haptics.tap(view)
                        onOpenLiveCall()
                    },
                )
            }
        }
        AnimatedContent(
            targetState = statusText,
            transitionSpec = {
                (fadeIn(ConduitMotion.settleSpec(reduceMotion)) togetherWith
                    fadeOut(ConduitMotion.profileFadeOutSpec(reduceMotion))).using(null)
            },
            label = "assistantDictationStatus",
        ) { label ->
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                color = statusColor,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SwipeUpConduitHint(reduceMotion = reduceMotion, onClick = onOpenInConduit)
    }
}

@Composable
private fun OrbSideButton(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    fill: Color,
    border: Color,
    tint: Color,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val spec = ConduitMotion.settleSpec<Color>(reduceMotion)
    val animatedFill by animateColorAsState(fill, spec, label = "orbSideFill")
    val animatedBorder by animateColorAsState(border, spec, label = "orbSideBorder")
    val animatedTint by animateColorAsState(tint, spec, label = "orbSideTint")
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
        modifier = modifier
            .widthIn(min = 64.dp)
            .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
            .clip(RoundedCornerShape(ConduitRadius.GlassSurface))
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .padding(horizontal = ConduitSpacing.XS, vertical = ConduitSpacing.XS),
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(animatedFill, CircleShape)
                .border(1.dp, animatedBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = animatedTint, modifier = Modifier.size(22.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = ConduitColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SwipeUpConduitHint(reduceMotion: Boolean, onClick: () -> Unit) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    ClampedFontScale(maxFontScale = 1.35f) {
        Column(
            Modifier
                .heightIn(min = 44.dp)
                .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
                .clip(CircleShape)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                    Haptics.tap(view)
                    onClick()
                }
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            Box(
                Modifier
                    .width(32.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(ConduitColors.TextTertiary.copy(alpha = 0.7f)),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(ConduitIcons.ArrowUp, null, tint = ConduitColors.TextSecondary, modifier = Modifier.size(13.dp))
                Text(
                    tr("Swipe up to open in Conduit"),
                    style = MaterialTheme.typography.labelSmall,
                    color = ConduitColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AssistantKeyboardComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    busy: Boolean,
    sendingPrompt: Boolean,
    canSendEmptyWithContext: Boolean,
    reduceMotion: Boolean,
    ignition: AssistantOrbIgnitionState,
    onVoice: () -> Unit,
    onSubmit: () -> Unit,
    onStop: () -> Unit,
    onOpenInConduit: () -> Unit,
) {
    val view = LocalView.current
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focusRequester.requestFocus(); keyboard?.show() }
    val composerShape = RoundedCornerShape(ConduitRadius.Composer)
    val voiceInteraction = remember { MutableInteractionSource() }
    val sendInteraction = remember { MutableInteractionSource() }
    val sendEnabled = busy || (!sendingPrompt && (draft.isNotBlank() || canSendEmptyWithContext))
    val sendAlpha by animateFloatAsState(
        targetValue = if (sendEnabled) 1f else 0.45f,
        animationSpec = ConduitMotion.settleSpec(reduceMotion),
        label = "assistantSendAlpha",
    )
    val sendFill by animateColorAsState(
        targetValue = if (busy) ConduitColors.Error else ConduitColors.Accent,
        animationSpec = ConduitMotion.settleSpec(reduceMotion),
        label = "assistantSendFill",
    )

    Column(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val frame = AssistantTriggerFrame.evaluate(ignition.progress, reduceMotion)
                alpha = frame.chromeAlpha
                translationY = frame.chromeLiftFraction * 16.dp.toPx()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(composerShape)
                .background(ConduitColors.ComposerSurface, composerShape)
                .border(1.dp, ConduitColors.ComposerStroke, composerShape)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Box(
                Modifier
                    .size(44.dp)
                    .conduitPressable(interactionSource = voiceInteraction, reduceMotion = reduceMotion)
                    .clip(CircleShape)
                    .clickable(interactionSource = voiceInteraction, indication = null, role = Role.Button) {
                        Haptics.tap(view)
                        onVoice()
                    }
                    .semantics { contentDescription = tr("Voice") },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(ConduitColors.CardFill),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.Mic, null, tint = ConduitColors.TextSecondary, modifier = Modifier.size(19.dp))
                }
            }
            Box(Modifier.weight(1f).padding(horizontal = 6.dp, vertical = 8.dp)) {
                if (draft.isEmpty()) {
                    Text(
                        tr("Ask anything…"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = ConduitColors.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = ConduitColors.TextPrimary),
                    cursorBrush = SolidColor(ConduitColors.Accent),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = {
                        if (sendEnabled && !busy) {
                            Haptics.tap(view)
                            onSubmit()
                        }
                    }),
                )
            }
            Box(
                Modifier
                    .size(44.dp)
                    .graphicsLayer { alpha = sendAlpha }
                    .conduitPressable(interactionSource = sendInteraction, enabled = sendEnabled, reduceMotion = reduceMotion)
                    .clip(CircleShape)
                    .clickable(interactionSource = sendInteraction, indication = null, enabled = sendEnabled, role = Role.Button) {
                        Haptics.tap(view)
                        if (busy) onStop() else onSubmit()
                    }
                    .semantics { contentDescription = if (busy) tr("Stop") else tr("Send") },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(sendFill, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (busy) ConduitIcons.Stop else ConduitIcons.Send,
                        null,
                        tint = if (busy) Color.White else ConduitColors.OnAccent,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
        SwipeUpConduitHint(reduceMotion = reduceMotion, onClick = onOpenInConduit)
    }
}

@Composable
private fun StageReveal(key: Any, reduceMotion: Boolean, content: @Composable () -> Unit) {
    var previousKey by remember { mutableStateOf(key) }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(key, reduceMotion) {
        if (key != previousKey) {
            previousKey = key
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = if (reduceMotion) ConduitMotion.settleSpec(true) else ConduitMotion.responseSpec(false),
            )
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) },
    ) {
        content()
    }
}

@Composable
private fun AssistantTitleRow(title: String, onClose: () -> Unit) {
    ClampedFontScale(maxFontScale = 1.35f) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = ConduitColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            ConduitCircleButton(
                icon = ConduitIcons.Xmark,
                contentDescription = tr("Close"),
                onClick = onClose,
                iconSize = 18.dp,
                tint = ConduitColors.TextSecondary,
            )
        }
    }
}

@Composable
private fun WorkingRow(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
        ConduitOrb(state = OrbState.Working, size = OrbSize.Px20, displaySize = 18.dp, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
    }
}

@Composable
private fun ProfileSwitcher(
    current: String,
    title: String,
    profiles: List<String>,
    rosterByName: Map<String, BotProfile>,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val reduceMotion = rememberReduceMotion()
    Box(modifier) {
        Row(
            Modifier
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(ConduitRadius.RowHighlight))
                .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) { open = true }
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = ConduitColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                tr("Switch profile"),
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        ProfileDropdownMenu(open, current, profiles, rosterByName, { open = false }) {
            open = false
            onPick(it)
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
private fun AssistantChip(label: String, icon: ImageVector, selected: Boolean, reduceMotion: Boolean, onClick: () -> Unit) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val spec = ConduitMotion.settleSpec<Color>(reduceMotion)
    val fill by animateColorAsState(if (selected) ConduitColors.Accent.copy(alpha = 0.16f) else ConduitColors.CardFill, spec, label = "chipFill")
    val border by animateColorAsState(if (selected) ConduitColors.Accent.copy(alpha = 0.42f) else ConduitColors.CardStroke, spec, label = "chipBorder")
    val tint by animateColorAsState(if (selected) ConduitColors.Accent else ConduitColors.TextSecondary, spec, label = "chipTint")
    val textColor by animateColorAsState(if (selected) ConduitColors.Accent else ConduitColors.TextPrimary, spec, label = "chipText")
    Box(
        Modifier.heightIn(min = 44.dp)
            .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) { Haptics.selection(view); onClick() }
            .semantics { this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.heightIn(min = 34.dp).clip(CircleShape)
                .background(fill, CircleShape).border(0.5.dp, border, CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(15.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
