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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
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
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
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
import app.conduit.android.ui.Haptics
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
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitChatCard
import app.conduit.android.ui.theme.ConduitCircleButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.conduitSoftEdgeFade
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

private const val REDUCED_EXIT_MS = 120L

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
        reduceMotion = reduceMotion,
        onClose = ::requestDismiss,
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
                AssistantGate.Ready -> AssistantReadyContent(activity, reduceMotion, ::requestDismiss)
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
            activity.activeVoice = controller
            activity.setVoiceActive(true)
            controller.start()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    DisposableEffect(controller) {
        onDispose {
            if (activity.activeVoice === controller) activity.activeVoice = null
            activity.setVoiceActive(false)
            controller?.release()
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

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD)) {
        ClampedFontScale(maxFontScale = 1.35f) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BotPictureFace(bot = bot, size = 36.dp, pictures = pictures)
                if (canSwitchProfile) {
                    ProfileSwitcher(
                        current = session.profile,
                        title = headerTitle,
                        subtitle = statusLabel,
                        profiles = activity.profiles,
                        rosterByName = rosterByName,
                        onPick = activity::selectProfile,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            headerTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = ConduitColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            statusLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = ConduitColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                OpenInConduitButton(activity::openInConduit)
                ConduitCircleButton(
                    icon = ConduitIcons.Xmark,
                    contentDescription = tr("Close"),
                    onClick = onClose,
                    iconSize = 18.dp,
                    tint = ConduitColors.TextSecondary,
                )
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
        activity.errorMessage?.let { SettingsNoticeBanner(message = it, isError = true) }
        if (permissionDenied) SettingsNoticeBanner(message = tr("Allow Microphone for Conduit to use voice."))
        val activeStage = if (mode == AssistantMode.Voice && controller != null) AssistantMode.Voice else AssistantMode.Keyboard
        StageReveal(activeStage, reduceMotion) {
            if (activeStage == AssistantMode.Voice && controller != null) {
                VoiceAssistantBody(
                    controller = controller,
                    state = controller.state,
                    voiceMode = app.voicePrefs.voiceMode,
                    animateOrb = app.voicePrefs.animateCallOrb,
                    lockScreenMode = lock,
                    reduceMotion = reduceMotion,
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
                    onClose = onClose,
                )
            } else {
                KeyboardAssistantBody(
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
                    reduceMotion = reduceMotion,
                    onVoice = { mode = AssistantMode.Voice },
                )
            }
        }
    }
}

@Composable
internal fun AssistantScaffold(
    visible: Boolean,
    reduceMotion: Boolean,
    onClose: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isDark = AppearanceSettings.isDark
    val fadeSpec = if (visible) ConduitMotion.settleSpec<Float>(reduceMotion) else ConduitMotion.profileFadeOutSpec(reduceMotion)
    val fadeAlpha by animateFloatAsState(if (visible) 1f else 0f, fadeSpec, label = "assistantFadeAlpha")
    val cardProgress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = when {
            reduceMotion -> ConduitMotion.settleSpec(true)
            visible -> ConduitMotion.responseSpec(false)
            else -> ConduitMotion.profileFadeOutSpec(false)
        },
        label = "assistantCardProgress",
    )

    val shape = RoundedCornerShape(ConduitRadius.Sheet)
    val panelFill = ConduitColors.GlassBarFill.copy(alpha = if (isDark) 0.94f else 0.96f)
    val shadowColor = Color.Black.copy(alpha = if (isDark) 0.48f else 0.16f)
    val warmGlow = ConduitColors.Accent.copy(alpha = if (isDark) 0.09f else 0.06f)
    val auraGlow = ConduitColors.Aura.copy(alpha = if (isDark) 0.07f else 0.05f)
    val topSheen = Color.White.copy(alpha = if (isDark) 0.06f else 0.35f)

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.matchParentSize()
                .graphicsLayer { alpha = fadeAlpha }
                .background(Color.Black.copy(alpha = if (isDark) 0.48f else 0.34f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = visible,
                    role = Role.Button,
                    onClickLabel = tr("Close assistant"),
                    onClick = onClose,
                ),
        )
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = ConduitSpacing.MD, vertical = ConduitSpacing.MD),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.widthIn(max = ConduitReadableWidth.SOLO_BOT_MAX).fillMaxWidth()
                    .graphicsLayer {
                        alpha = fadeAlpha.coerceIn(0f, 1f)
                        if (!reduceMotion) {
                            val scale = 0.95f + 0.05f * cardProgress
                            scaleX = scale
                            scaleY = scale
                            translationY = (1f - cardProgress) * 28.dp.toPx()
                            transformOrigin = TransformOrigin(0.5f, 1f)
                        }
                    }
                    .shadow(if (isDark) 16.dp else 10.dp, shape, ambientColor = shadowColor, spotColor = shadowColor)
                    .clip(shape)
                    .background(panelFill, shape)
                    .drawBehind {
                        val reach = size.maxDimension.coerceAtLeast(1f) * 0.85f
                        val warmCenter = Offset(size.width * 0.18f, size.height * 0.08f)
                        val auraCenter = Offset(size.width * 0.88f, size.height * 0.96f)
                        drawCircle(Brush.radialGradient(listOf(warmGlow, Color.Transparent), warmCenter, reach), reach, warmCenter)
                        drawCircle(Brush.radialGradient(listOf(auraGlow, Color.Transparent), auraCenter, reach), reach, auraCenter)
                        drawRect(Brush.verticalGradient(0.0f to topSheen, 0.35f to Color.Transparent))
                    }
                    .border(1.dp, ConduitColors.glassBorderBrush(), shape)
                    .blockTouches()
                    .verticalScroll(rememberScrollState())
                    .padding(ConduitSpacing.ScreenHorizontal),
                verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
                content = content,
            )
        }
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
            .graphicsLayer {
                val p = progress.value
                alpha = p.coerceIn(0f, 1f)
                if (!reduceMotion) {
                    val scale = 0.985f + 0.015f * p
                    scaleX = scale
                    scaleY = scale
                }
            },
    ) {
        content()
    }
}

@Composable
private fun AssistantTitleRow(title: String, onClose: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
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
        HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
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
private fun OpenInConduitButton(onClick: () -> Unit) {
    val view = LocalView.current
    ConduitGlassControl(
        onClick = {
            Haptics.tap(view)
            onClick()
        },
        cornerRadius = ConduitRadius.ControlCapsule,
        modifier = Modifier.heightIn(min = 44.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(ConduitIcons.ArrowUpRight, null, tint = ConduitColors.TextPrimary, modifier = Modifier.size(15.dp))
            Text(
                tr("Open in Conduit"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = ConduitColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ProfileSwitcher(
    current: String,
    title: String,
    subtitle: String,
    profiles: List<String>,
    rosterByName: Map<String, BotProfile>,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val reduceMotion = rememberReduceMotion()
    Box(modifier) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(ConduitRadius.RowHighlight))
                .conduitPressable(interactionSource = interaction, reduceMotion = reduceMotion)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) { open = true }
                .padding(horizontal = 4.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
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
            Text(
                subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = ConduitColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
    controller: VoiceCall,
    state: VoiceState,
    voiceMode: VoiceMode,
    animateOrb: Boolean,
    lockScreenMode: Boolean,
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
    onKeyboard: () -> Unit,
    onClose: () -> Unit,
) {
    val view = LocalView.current
    val paused = controller.isMicrophonePaused
    val (statusTitle, statusDetail) = voiceStatusCopy(controller, voiceMode)
    val connecting = controller.isConnecting
    val orbState = state.toLiquidOrbState(paused = paused, connecting = connecting)
    val orbOpacity = orbTargetOpacity(state = state, paused = paused, connecting = connecting)
    var speakingLevel by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(state == VoiceState.Speaking) {
        if (state == VoiceState.Speaking) {
            while (true) {
                speakingLevel = controller.outputLevel
                delay(33L)
            }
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
    Column(
        Modifier.fillMaxWidth().padding(top = ConduitSpacing.XS),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
    ) {
        LiquidOrb(orbState, Modifier.size(136.dp), orbLevel, animateOrb, state is VoiceState.Failed, orbOpacity)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.SM),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
        ) {
            AnimatedContent(
                targetState = statusTitle,
                transitionSpec = {
                    (fadeIn(ConduitMotion.settleSpec(reduceMotion)) togetherWith
                        fadeOut(ConduitMotion.profileFadeOutSpec(reduceMotion))).using(null)
                },
                label = "assistantVoiceStatus",
            ) { label ->
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    color = ConduitColors.TextPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (statusDetail.isNotEmpty()) {
                Text(
                    statusDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is VoiceState.Failed) ConduitColors.Destructive else ConduitColors.TextSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = ConduitSpacing.SM),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS, Alignment.Bottom),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            captions.forEachIndexed { index, line ->
                val latest = index == captions.lastIndex
                Text(
                    line,
                    style = if (latest) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                    color = if (latest) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = if (latest) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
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
                if (canAttachScreenshot) AssistantChip(tr("Screenshot"), Icons.Rounded.PhotoCamera, attachScreenshot, reduceMotion, onToggleScreenshot)
                if (canAttachText) AssistantChip(tr("Screen text"), ConduitIcons.DocText, attachText, reduceMotion, onToggleText)
            }
        }
        ClampedFontScale(maxFontScale = 1.35f) {
            Row(
                Modifier.fillMaxWidth().padding(top = ConduitSpacing.XS, bottom = ConduitSpacing.XXS),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                if (controller.isPushToTalk && state !is VoiceState.Failed) {
                    CallPushToTalkControl(
                        held = controller.isPushToTalkHeld,
                        enabled = state != VoiceState.Transcribing && state != VoiceState.Thinking,
                        onPress = { controller.beginPushToTalk() },
                        onRelease = { send -> controller.endPushToTalk(send) },
                    )
                } else {
                    CallControlButton(
                        label = micLabel,
                        icon = micIcon,
                        style = if (paused && state !is VoiceState.Failed) CallControlStyle.Selected else CallControlStyle.Normal,
                        onClick = { if (micIdle) controller.listen() else controller.pauseMicrophone() },
                        enabled = state != VoiceState.Transcribing,
                    )
                }
                CallControlButton(
                    label = tr("Interrupt"),
                    icon = ConduitIcons.Stop,
                    style = CallControlStyle.Normal,
                    onClick = controller::interrupt,
                    enabled = controller.interruptAvailable,
                )
                if (!lockScreenMode) {
                    CallControlButton(
                        label = tr("Keyboard"),
                        icon = Icons.Rounded.Keyboard,
                        style = CallControlStyle.Normal,
                        onClick = {
                            Haptics.tap(view)
                            onKeyboard()
                        },
                    )
                }
                CallControlButton(
                    label = tr("End"),
                    icon = ConduitIcons.Phone,
                    style = CallControlStyle.Destructive,
                    onClick = onClose,
                    destructiveColor = ConduitColors.CallEndRed,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyboardAssistantBody(
    activity: AssistantActivity,
    app: ConduitApp,
    chat: ChatViewModel,
    state: ChatState,
    canAttachScreenshot: Boolean,
    canAttachText: Boolean,
    attachScreenshot: Boolean,
    attachText: Boolean,
    onToggleScreenshot: () -> Unit,
    onToggleText: () -> Unit,
    onClearAttachments: () -> Unit,
    systemContextBlocked: Boolean,
    waitingForContext: Boolean,
    onOpenAssistantSettings: () -> Unit,
    reduceMotion: Boolean,
    onVoice: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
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
        Haptics.tap(view)
        submittedTurn = true
        sawBusySinceSubmit = false
        activity.sendPrompt(question, useText, useShot, onSent = { draft = ""; onClearAttachments() })
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD)) {
        if (needsAttention) {
            SettingsNoticeBanner(
                message = tr("Hermes is waiting for your approval or input."),
                trailing = { ConduitAccentButton(tr("Open in Conduit"), activity::openInConduit, Modifier.heightIn(min = 44.dp), style = AccentButtonStyle.TONAL) },
            )
        }
        state.error?.let { SettingsNoticeBanner(message = it, isError = true) }
        ConduitChatCard(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 92.dp, max = 320.dp)
                .conduitSoftEdgeFade(top = 8.dp, bottom = 12.dp)
                .verticalScroll(replyScroll),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.messages.isEmpty() && !state.busy) {
                    Text(
                        tr("Ask Hermes anything. Your reply shows here and continues in Conduit."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ConduitColors.TextSecondary,
                    )
                }
                lastUser?.let {
                    Text(
                        it.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (lastUser != null && (lastAssistant != null || state.busy || state.streaming)) {
                    HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
                }
                lastAssistant?.let {
                    MarkdownContent(content = it.text, isComplete = !state.busy && !state.streaming, modifier = Modifier.fillMaxWidth())
                }
                if (state.busy || state.streaming) WorkingRow(tr("Thinking"))
            }
        }
        ScreenContextStatusNotice(systemContextBlocked, waitingForContext, onOpenAssistantSettings)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
        ) {
            if (canAttachScreenshot) {
                AssistantChip(tr("Screenshot"), Icons.Rounded.PhotoCamera, attachScreenshot, reduceMotion, onToggleScreenshot)
            }
            if (canAttachText) {
                AssistantChip(tr("Screen text"), ConduitIcons.DocText, attachText, reduceMotion, onToggleText)
            }
            AssistantChip(
                label = tr("Speak replies"),
                icon = if (speak) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
                selected = speak,
                reduceMotion = reduceMotion,
            ) {
                speak = !speak
                prefs.speakTypedReplies = speak
                if (!speak) speaker.stop()
            }
        }
        val composerShape = RoundedCornerShape(ConduitRadius.Composer)
        val voiceInteraction = remember { MutableInteractionSource() }
        val sendInteraction = remember { MutableInteractionSource() }
        val busy = state.busy
        val sendEnabled = busy || (!activity.sendingPrompt && (draft.isNotBlank() || useText || useShot))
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
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = ConduitColors.TextPrimary),
                    cursorBrush = SolidColor(ConduitColors.Accent),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                )
            }
            Box(
                Modifier
                    .size(44.dp)
                    .graphicsLayer { alpha = sendAlpha }
                    .conduitPressable(interactionSource = sendInteraction, enabled = sendEnabled, reduceMotion = reduceMotion)
                    .clip(CircleShape)
                    .clickable(interactionSource = sendInteraction, indication = null, enabled = sendEnabled, role = Role.Button) {
                        if (busy) {
                            Haptics.tap(view)
                            chat.stop()
                        } else {
                            submit()
                        }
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
