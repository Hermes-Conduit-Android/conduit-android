package app.conduit.android.ui

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoAwesomeMosaic
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.calls.ConduitCallManager
import app.conduit.android.data.AttachmentKind
import app.conduit.android.data.ChatCronReports
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.ChatReducer
import app.conduit.android.data.ConnectionStatus
import app.conduit.android.data.PinnedReplies
import app.conduit.android.data.ReasoningLevel
import app.conduit.android.data.ReplyPictures
import app.conduit.android.data.composerAction
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotMode
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.Cards
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.ui.cards.CardActions
import app.conduit.android.ui.cards.ProvideCardActions
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitGlassSurface
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.ProfileGlowAssignment
import app.conduit.android.ui.theme.ProfileGlowColors
import app.conduit.android.ui.theme.ProfileGlowRgb
import app.conduit.android.ui.theme.ReadableContentWidth
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.conduitMenuItemColors
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import app.conduit.android.ui.theme.rememberReduceMotion
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

private const val LIVE_WORKING_TAIL_KEY = "__conduit_live_working_tail__"

/**
 * Chat screen:
 * non-floating `ConduitTopBar` with `ConduitControlCapsule`, compact cycling `PinnedRepliesBar`,
 * `EmptyConversationView` with bot hero mark + starter prompt chips, `ReadableContentWidth`
 * transcript with `conduitSoftEdgeFade`, floating jump-to-waiting / jump-to-bottom pills, and
 * full-width `Composer`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    connection: ConduitConnection,
    title: String = tr("Chat"),
    onBack: () -> Unit,
    /** Open another chat (a Branch): its STORED session id and the profile it lives in. */
    onOpenChat: (String, String?) -> Unit = { _, _ -> },
    /**
     * A call from Hermes this phone answered, about this chat: its voice
     * conversation opens once, and closing it hangs the call up. Null for a chat
     * opened any other way.
     */
    answeredCall: Int? = null,
    /**
     * Opens the Artifacts screen on this chat: its every id (live and stored),
     * and its folder for the Folder screen's way in.
     */
    onOpenArtifacts: (sessionIds: List<String>, folder: String?) -> Unit = { _, _ -> },
) {
    var voiceOpen by remember { mutableStateOf(VoiceLaunch.take()) }
    LaunchedEffect(Unit) { VoiceLaunch.requests.collect { voiceOpen = true } }
    LaunchedEffect(answeredCall) { if (answeredCall != null) voiceOpen = true }

    val state by viewModel.state.collectAsStateWithLifecycle()
    val composerText by viewModel.composer.collectAsStateWithLifecycle()
    val socketState by viewModel.socketState.collectAsStateWithLifecycle()
    val connectionStatus by viewModel.connectionStatus.collectAsStateWithLifecycle()
    val slashSuggestions by viewModel.slashSuggestions.collectAsStateWithLifecycle()
    val mentionSuggestions by viewModel.mentionSuggestions.collectAsStateWithLifecycle()
    val chatTitle by viewModel.title.collectAsStateWithLifecycle()
    val pinned by viewModel.pinned.collectAsStateWithLifecycle()
    val done by viewModel.done.collectAsStateWithLifecycle()
    val closed by viewModel.closed.collectAsStateWithLifecycle()
    val replyReference by viewModel.replyReference.collectAsStateWithLifecycle()
    val busyInputMode by viewModel.busyInputMode.collectAsStateWithLifecycle()
    val attachments by viewModel.attachments.collectAsStateWithLifecycle()
    val contextMeter by viewModel.contextMeter.collectAsStateWithLifecycle()
    val chatFolder by viewModel.folder.collectAsStateWithLifecycle()
    val deviceSettings by ChatDeviceSettings.values.collectAsStateWithLifecycle()

    // The rows the transcript draws: the ViewModel's state keeps every row
    // (and the offline copy is saved from it), so hiding scheduled-job
    // reports here is display only and toggling back shows them again.
    // Filtering the list itself, not the row renderer, leaves no empty
    // LazyColumn slot (and its spacedBy gap) behind a hidden report.
    val displayMessages = remember(state.messages, deviceSettings.cronReports) {
        ChatCronReports.visibleMessages(state.messages, deviceSettings.cronReports)
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current
    val reduceMotion = rememberReduceMotion()
    val pinnedRepliesBySession by PinnedReplies.bySession.collectAsStateWithLifecycle()
    var pinnedCycleIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(viewModel) {
        viewModel.openChat.collect { stored -> onOpenChat(stored, viewModel.activeProfile) }
    }

    val liveRows = remember(state.messages.map { it.id to it.tools }) {
        if (state.messages.none { message -> message.tools.any { it.name.lowercase() == Cards.ToolName } }) {
            emptyMap()
        } else {
            Cards.latestLiveRows(state.messages)
        }
    }

    val replySpeeds by viewModel.replySpeeds.collectAsStateWithLifecycle()
    val latestAssistantId = remember(state.messages) {
        state.messages.lastOrNull { it.role == Role.Assistant && it.clarify == null }?.id
    }

    val chatKey = viewModel.ids.stored.ifBlank { viewModel.ids.live.orEmpty() }
    val pinnedReplyIds = pinnedRepliesBySession[chatKey].orEmpty()
    val pinnedMessages = remember(state.messages, pinnedReplyIds) {
        state.messages.filter { it.id in pinnedReplyIds }
    }

    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }
    var contextSheetOpen by remember { mutableStateOf(false) }
    var modelPickerOpen by remember { mutableStateOf(false) }
    var botScreenOpen by remember { mutableStateOf(false) }
    var workspaceOpen by remember { mutableStateOf(false) }
    var dismissedError by remember(state.error) { mutableStateOf(false) }

    LaunchedEffect(closed) { if (closed) onBack() }

    val botRoster by viewModel.botRoster.collectAsStateWithLifecycle()
    val modelState by viewModel.modelState.collectAsStateWithLifecycle()
    val profileName = viewModel.activeProfile
    val chatBot = remember(botRoster, profileName) {
        botRoster.firstOrNull { it.name.equals(profileName, ignoreCase = true) }
            ?: if (BotMode.isDefaultProfile(profileName)) {
                botRoster.firstOrNull { it.isDefault || BotMode.isDefaultProfile(it.name) }
            } else {
                null
            }
    }
    val botScreenSupported = rememberChatBotScreenSupport(
        connection,
        chatBot,
        connected = socketState == SocketState.Open,
    )
    val agentName = remember(botRoster, profileName) {
        ComposerPlaceholder.agentName(profileName, botRoster)
    }
    val shownTitle = remember(chatTitle, title, agentName) {
        val raw = chatTitle?.trim().orEmpty()
        when {
            raw.isEmpty() -> title
            raw == BotMode.CANONICAL_CHAT_TITLE -> agentName
            else -> raw
        }
    }
    val botPictures = rememberBotPictures(
        { name -> viewModel.botPicture(name) },
        (context.applicationContext as? app.conduit.android.ConduitApp)?.botPictureStore,
    )
    val activePictureKey = chatBot?.name ?: profileName
    val activePicture = botPictures.pictures[activePictureKey]
    val avatarGlow by produceState<ProfileGlowRgb?>(
        initialValue = null,
        key1 = activePictureKey,
        key2 = activePicture,
    ) {
        value = activePicture?.let { picture ->
            withContext(Dispatchers.Default) {
                runCatching {
                    ProfileGlowColors.extractPalette(picture.asAndroidBitmap()).firstOrNull()
                }.getOrNull()
            }
        }
    }
    val isDefaultProfile = chatBot?.isDefault == true || BotMode.isDefaultProfile(profileName)
    val backdropGlowTint = ProfileGlowAssignment.resolveGlowColor(
        pickedHex = chatBot?.appearanceColor,
        assignedFromAvatar = avatarGlow,
        botColorHex = if (isDefaultProfile) chatBot?.appearanceColor else chatBot?.shownColor,
        fallbackAccent = ConduitColors.Accent,
    )
    val activeModel = remember(modelState.model, chatBot?.model) {
        modelState.model.trim().ifEmpty { chatBot?.model?.trim().orEmpty() }.takeIf { it.isNotEmpty() }
    }
    val modelShort = remember(activeModel) {
        activeModel?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    }
    val topBarSubtitle = remember(shownTitle, agentName, modelShort, connectionStatus) {
        val parts = listOfNotNull(
            agentName.takeIf { !it.equals(shownTitle, ignoreCase = true) },
            modelShort,
        )
        when {
            parts.isNotEmpty() -> parts.joinToString(" · ")
            !connectionStatus.connected -> connectionStatusWord(connectionStatus)
            else -> null
        }
    }

    val action = composerAction(
        hasText = composerText.isNotBlank() || attachments.isNotEmpty(),
        busy = state.busy,
        busyInputMode = busyInputMode,
    )

    val pictures = remember(state.messages) {
        state.messages.flatMap { message ->
            val local = message.attachments
                .filter { it.kind == AttachmentKind.Image }
                .map { Picture(it.uri, it.displayName) }
            val replies = if (message.role == Role.Assistant) {
                ReplyPictures.pictures(message.text).mapNotNull { (raw, alt) ->
                    viewModel.pictureUrl(raw)?.let { Picture(it, alt.ifBlank { tr("Picture") }) }
                }
            } else {
                emptyList()
            }
            local + replies
        }
    }
    var viewer by remember { mutableStateOf<ViewerRequest?>(null) }
    val openViewer: (String) -> Unit = { url ->
        val index = pictures.indexOfFirst { it.url == url }
        viewer = if (index >= 0) {
            ViewerRequest(pictures, index)
        } else {
            ViewerRequest(listOf(Picture(url, tr("Picture"))), 0)
        }
    }

    var pictureClient by remember { mutableStateOf<OkHttpClient?>(null) }
    LaunchedEffect(viewModel) { pictureClient = viewModel.pictureClient() }
    val pictureLoader = remember(pictureClient) {
        ImageLoader.Builder(context)
            .components {
                add(GatewayPictureFetcherFactory { path -> viewModel.pictureBytes(path) })
                pictureClient?.let { client ->
                    add(OkHttpNetworkFetcherFactory(callFactory = { client }))
                }
            }
            .build()
    }

    val streamingId = if (state.streaming) state.messages.lastOrNull()?.id else null
    val showWorkingTail = state.busy && (state.messages.lastOrNull()?.role != Role.Assistant || streamingId == null)

    val density = LocalDensity.current
    val nearBottomTolerance = remember(density) { with(density) { 40.dp.toPx() } }
    fun nearEnd(): Boolean {
        val info = listState.layoutInfo
        if (info.totalItemsCount == 0) return true
        val last = info.visibleItemsInfo.lastOrNull() ?: return true
        if (last.index < info.totalItemsCount - 1) return false
        return last.offset + last.size - info.viewportEndOffset <= nearBottomTolerance
    }
    var follow by rememberSaveable(
        stateSaver = listSaver<TranscriptFollow, Boolean>(
            save = { listOf(it.followsNewest) },
            restore = { TranscriptFollow(followsNewest = it[0]) },
        ),
    ) { mutableStateOf(TranscriptFollow()) }
    val dragged by listState.interactionSource.collectIsDraggedAsState()

    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            if (info.totalItemsCount == 0) {
                true
            } else {
                val last = info.visibleItemsInfo.lastOrNull()
                last != null &&
                    last.index >= info.totalItemsCount - 1 &&
                    (last.offset + last.size - info.viewportEndOffset) <= nearBottomTolerance
            }
        }
    }

    val pendingClarifyIndex = remember(displayMessages) {
        displayMessages.indexOfLast { it.role == Role.Clarify && it.clarify?.needsAnswer == true }
    }
    val waitingClarifyVisible by remember(pendingClarifyIndex) {
        derivedStateOf {
            if (pendingClarifyIndex < 0) {
                true
            } else {
                listState.layoutInfo.visibleItemsInfo.any { it.index == pendingClarifyIndex }
            }
        }
    }

    val readPreview: suspend (String) -> String? = remember(viewModel) {
        { path: String -> viewModel.readPreview(path) }
    }
    val cardActions = remember(
        viewModel,
        composerText,
        attachments,
        state.busy,
        connectionStatus.connected,
    ) {
        CardActions(
            composerEmpty = composerText.isBlank() && attachments.isEmpty(),
            canSend = connectionStatus.connected && !state.busy,
            tap = { body, message -> viewModel.sendReviewTap(body, message) },
            send = { text -> viewModel.send(text) },
            chat = viewModel.cardChat,
        )
    }

    suspend fun scrollToNewest() {
        val last = listState.layoutInfo.totalItemsCount - 1
        if (last >= 0) listState.scrollToItem(last, scrollOffset = Int.MAX_VALUE)
    }

    LaunchedEffect(dragged) {
        follow = if (dragged) follow.dragBegan() else follow.dragEnded(nearEnd())
        if (follow.pinToNewest() && listState.canScrollForward) scrollToNewest()
    }
    LaunchedEffect(listState) {
        var previous: Pair<Int, Int>? = null
        snapshotFlow { listState.layoutInfo to listState.isScrollInProgress }
            .collect { (info, scrolling) ->
                val first = info.visibleItemsInfo.firstOrNull()
                val position = first?.let { it.index to it.offset }
                val last = previous
                if (info.totalItemsCount > 0) {
                    if (scrolling && !dragged && last != null && position != null &&
                        scrolledUp(last, position)
                    ) {
                        follow = follow.flingingUp(nearEnd())
                    } else if (!scrolling) {
                        follow = follow.restedAtEnd(nearEnd())
                        if (follow.pinToNewest() && listState.canScrollForward) scrollToNewest()
                    }
                }
                previous = position ?: last
            }
    }

    ConduitBackdrop(drifts = true, glowTint = backdropGlowTint) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize().imePadding()) {
                // 1. ConduitTopBar with ConduitControlCapsule
                ConduitTopBar(
                    title = tr(shownTitle),
                    subtitle = topBarSubtitle,
                    onBack = onBack,
                    actions = {
                        ConduitControlCapsule {
                            ConduitCapsuleIconButton(
                                icon = Icons.Rounded.AutoAwesomeMosaic,
                                contentDescription = tr("Artifacts"),
                                onClick = {
                                    Haptics.tap(view)
                                    onOpenArtifacts(
                                        listOfNotNull(viewModel.ids.live, viewModel.ids.stored).filter { it.isNotBlank() },
                                        chatFolder,
                                    )
                                },
                            )
                            ConduitCapsuleIconButton(
                                icon = Icons.Rounded.FolderOpen,
                                contentDescription = tr("Workspace files"),
                                onClick = {
                                    Haptics.tap(view)
                                    workspaceOpen = true
                                },
                            )
                            if (botScreenSupported && chatBot != null) {
                                ConduitCapsuleIconButton(
                                    icon = Icons.Rounded.DesktopWindows,
                                    contentDescription = tr("Bot's Screen"),
                                    enabled = connectionStatus.connected,
                                    onClick = {
                                        Haptics.tap(view)
                                        botScreenOpen = true
                                    },
                                )
                            }
                            Box(modifier = Modifier.wrapContentSize(Alignment.TopEnd)) {
                                ConduitCapsuleIconButton(
                                    icon = Icons.Rounded.MoreVert,
                                    contentDescription = tr("Conversation options"),
                                    dotColor = chatMenuAttentionDotColor(connectionStatus),
                                    onClick = {
                                        Haptics.tap(view)
                                        menuOpen = true
                                    },
                                )
                                ConduitDropdownMenu(
                                    expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false },
                                    offset = DpOffset(0.dp, 8.dp),
                                    modifier = Modifier.widthIn(min = 216.dp),
                                ) {
                                    val menuColors = conduitMenuItemColors()
                                    val destructiveColors = conduitMenuItemColors(destructive = true)
                                    val statusDot = connectionDotColor(connectionStatus)
                                    val statusLabel = connectionStatusWord(connectionStatus)

                                    if (!connectionStatus.connected) {
                                        val canReconnect = connection.savedCredentials() != null
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Box(
                                                    modifier = Modifier.size(18.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(8.dp)
                                                            .clip(CircleShape)
                                                            .background(statusDot),
                                                    )
                                                }
                                            },
                                            text = {
                                                Column {
                                                    Text(
                                                        text = statusLabel,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        color = ConduitColors.TextPrimary,
                                                    )
                                                    if (canReconnect) {
                                                        Text(
                                                            text = tr("Reconnect"),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = ConduitColors.Accent,
                                                        )
                                                    }
                                                }
                                            },
                                            trailingIcon = if (canReconnect) {
                                                {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Refresh,
                                                        contentDescription = null,
                                                        tint = ConduitColors.Accent,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            } else {
                                                null
                                            },
                                            enabled = canReconnect,
                                            colors = menuColors,
                                            onClick = {
                                                menuOpen = false
                                                Haptics.tap(view)
                                                connection.endQuietReturn()
                                                connection.savedCredentials()?.let { connection.resumeSaved(it) }
                                                (connection as? ConnectionAdapter)?.inner?.foregrounded()
                                            },
                                        )
                                    } else {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                        ) {
                                            Box(
                                                modifier = Modifier.size(18.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(statusDot),
                                                )
                                            }
                                            Text(
                                                text = statusLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = ConduitColors.TextSecondary,
                                            )
                                        }
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(tr("Refresh")) },
                                        enabled = socketState == SocketState.Open,
                                        colors = menuColors,
                                        onClick = { menuOpen = false; viewModel.refresh() },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(if (pinned) tr("Unpin chat") else tr("Pin chat")) },
                                        colors = menuColors,
                                        onClick = { menuOpen = false; viewModel.togglePin() },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.TaskAlt, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(if (done) tr("Reopen chat") else tr("Mark done")) },
                                        colors = menuColors,
                                        onClick = { menuOpen = false; viewModel.toggleDone() },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(tr("Rename")) },
                                        colors = menuColors,
                                        onClick = { menuOpen = false; renameOpen = true },
                                    )
                                    HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(tr("Model")) },
                                        colors = menuColors,
                                        onClick = { menuOpen = false; modelPickerOpen = true },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.DataUsage, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(tr("Context window")) },
                                        colors = menuColors,
                                        onClick = { menuOpen = false; contextSheetOpen = true },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(tr("Compress now")) },
                                        enabled = viewModel.canCompress,
                                        colors = menuColors,
                                        onClick = { menuOpen = false; viewModel.compressNow() },
                                    )
                                    HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.Archive, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                        text = { Text(tr("Archive")) },
                                        colors = menuColors,
                                        onClick = { menuOpen = false; viewModel.archive() },
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        text = { Text(tr("Delete")) },
                                        colors = destructiveColors,
                                        onClick = { menuOpen = false; deleteOpen = true },
                                    )
                                }
                            }
                        }
                    },
                )

                // 2. Compact cycling Pinned Replies bar
                if (pinnedMessages.isNotEmpty()) {
                    val safeIdx = pinnedCycleIndex.coerceIn(0, pinnedMessages.lastIndex)
                    val activePinned = pinnedMessages[safeIdx]
                    PinnedRepliesBar(
                        message = activePinned,
                        index = safeIdx,
                        total = pinnedMessages.size,
                        onJump = {
                            Haptics.tap(view)
                            val rowIdx = displayMessages.indexOfFirst { it.id == activePinned.id }
                            if (rowIdx >= 0) {
                                follow = TranscriptFollow(followsNewest = false)
                                scope.launch { listState.animateScrollToItem(rowIdx) }
                            }
                            if (pinnedMessages.size > 1) {
                                pinnedCycleIndex = (safeIdx + 1) % pinnedMessages.size
                            }
                        },
                        onUnpin = {
                            Haptics.tap(view)
                            if (chatKey.isNotBlank()) {
                                PinnedReplies.toggle(context, chatKey, activePinned.id)
                            }
                            if (pinnedCycleIndex >= pinnedMessages.size - 1) pinnedCycleIndex = 0
                        },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }

                // 3. Transient error banner
                val errorMessage = state.error
                if (!errorMessage.isNullOrBlank() && !dismissedError) {
                    ConduitGlassSurface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        cornerRadius = 16.dp,
                        tint = ConduitColors.Error.copy(alpha = 0.12f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = ConduitColors.Error,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = ConduitColors.TextPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable(role = SemanticsRole.Button) { dismissedError = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = tr("Dismiss error"),
                                    tint = ConduitColors.TextSecondary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }

                // 4. Scrollable Transcript inside ReadableContentWidth + Floating Jump Pills
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    ReadableContentWidth(
                        maxWidth = ConduitReadableWidth.CHAT_MAX,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (displayMessages.isEmpty() && !state.busy) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                EmptyConversationView(
                                    agentName = agentName,
                                    isBotChat = !isDefaultProfile,
                                    agentBot = chatBot,
                                    agentProfileName = profileName,
                                    botPictures = botPictures,
                                    onPickStarter = { prompt ->
                                        Haptics.tap(view)
                                        viewModel.onComposerChange(prompt)
                                    },
                                )
                            }
                        } else {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .conduitSoftEdgeFade(top = 14.dp, bottom = 16.dp),
                                contentPadding = PaddingValues(
                                    horizontal = ConduitSpacing.TranscriptHorizontal,
                                    vertical = 16.dp,
                                ),
                                verticalArrangement = Arrangement.spacedBy(ConduitSpacing.TranscriptRowGap),
                            ) {
                                items(items = displayMessages, key = { it.id }) { msg ->
                                    if (msg.role == Role.Clarify) {
                                        msg.clarify?.let { clarify ->
                                            ClarifyCard(
                                                clarify = clarify,
                                                onAnswer = { questionId, answer ->
                                                    viewModel.answerClarify(clarify.requestId, questionId, answer)
                                                },
                                                onSkip = { questionId -> viewModel.skipClarify(clarify.requestId, questionId) },
                                                onSendForm = { answers -> viewModel.submitClarifyForm(clarify.requestId, answers) },
                                                onSkipAll = { viewModel.skipRemainingClarify(clarify.requestId) },
                                            )
                                        }
                                    } else {
                                        ProvideCardActions(cardActions) {
                                            MessageItem(
                                                message = msg,
                                                canReact = ChatReducer.canReact(state, msg),
                                                onQuote = viewModel::quote,
                                                onReply = viewModel::replyTo,
                                                onReact = { emoji -> viewModel.react(msg.id, emoji) },
                                                onBranch = viewModel::branch,
                                                onRetry = viewModel::retry,
                                                onPinReply = { id ->
                                                    if (chatKey.isNotBlank()) PinnedReplies.toggle(context, chatKey, id)
                                                },
                                                onEditAndResend = viewModel::editAndResend,
                                                canRetry = msg.id == latestAssistantId,
                                                pinned = msg.id in pinnedReplyIds,
                                                readPreview = readPreview,
                                                isComplete = msg.id != streamingId,
                                                imageLoader = pictureLoader,
                                                resolvePicture = viewModel::pictureUrl,
                                                onOpenPicture = openViewer,
                                                liveRows = liveRows,
                                                replySpeed = replySpeeds?.speedFor(
                                                    rowId = msg.rowId,
                                                    isLatestAssistant = msg.id == latestAssistantId,
                                                    busy = state.busy,
                                                ),
                                                agentName = agentName,
                                                agentBot = chatBot,
                                                agentProfileName = profileName,
                                                botPictures = botPictures,
                                            )
                                        }
                                    }
                                }

                                if (showWorkingTail) {
                                    item(key = LIVE_WORKING_TAIL_KEY) {
                                        ChatWorkingLine(
                                            agentName = agentName,
                                            agentBot = chatBot,
                                            agentProfileName = profileName,
                                            botPictures = botPictures,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Floating Jump-to-Waiting or Jump-to-Bottom glass pill
                    val showWaitingJump = pendingClarifyIndex >= 0 && !waitingClarifyVisible
                    val showBottomJump = !showWaitingJump && !isNearBottom && displayMessages.isNotEmpty()

                    androidx.compose.animation.AnimatedVisibility(
                        visible = showWaitingJump || showBottomJump,
                        enter = fadeIn(ConduitMotion.settleSpec(reduceMotion)) + slideInVertically { it / 2 },
                        exit = fadeOut(ConduitMotion.settleSpec(reduceMotion)) + slideOutVertically { it / 2 },
                        modifier = Modifier
                            .align(if (showWaitingJump) Alignment.BottomCenter else Alignment.BottomEnd)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        if (showWaitingJump) {
                            ConduitGlassControl(
                                cornerRadius = 20.dp,
                                tint = ConduitColors.Attention.copy(alpha = 0.18f),
                                onClick = {
                                    Haptics.tap(view)
                                    if (pendingClarifyIndex in displayMessages.indices) {
                                        follow = TranscriptFollow(followsNewest = false)
                                        scope.launch { listState.animateScrollToItem(pendingClarifyIndex) }
                                    }
                                },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ArrowDownward,
                                        contentDescription = null,
                                        tint = ConduitColors.Attention,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = tr("Go to your question"),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = ConduitColors.TextPrimary,
                                    )
                                }
                            }
                        } else {
                            ConduitGlassControl(
                                modifier = Modifier.size(44.dp),
                                cornerRadius = 22.dp,
                                onClick = {
                                    Haptics.tap(view)
                                    follow = TranscriptFollow(followsNewest = true)
                                    scope.launch {
                                        val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                        listState.animateScrollToItem(target)
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = tr("Jump to bottom"),
                                    tint = ConduitColors.TextPrimary,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }

                // 5. Approvals, autocomplete overlays, read-aloud bar & full-width Composer
                ReadableContentWidth(maxWidth = ConduitReadableWidth.CHAT_MAX) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        state.approval?.let { approval ->
                            ApprovalCard(
                                approval = approval,
                                onChoice = viewModel::answerApproval,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            )
                        }

                        if (slashSuggestions.isNotEmpty()) {
                            SlashSuggestions(
                                commands = slashSuggestions,
                                onPick = viewModel::pickSuggestion,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }

                        if (slashSuggestions.isEmpty() && mentionSuggestions.isNotEmpty()) {
                            MentionSuggestions(
                                candidates = mentionSuggestions,
                                onPick = viewModel::pickMention,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }

                        ReadAloudPlayerBar(
                            controller = (LocalContext.current.applicationContext as app.conduit.android.ConduitApp).readAloud,
                        )

                        Composer(
                            text = composerText,
                            placeholder = trf("Message %s…", agentName),
                            replyReference = replyReference,
                            action = action,
                            isSlashCommand = app.conduit.android.proto.Parse.parseSlashCommand(composerText) != null,
                            attachments = attachments,
                            onTextChange = viewModel::onComposerChange,
                            onSend = { viewModel.sendComposer() },
                            onStop = viewModel::stop,
                            onSubmitMode = { mode -> viewModel.submitInMode(composerText, mode) },
                            onPickChoice = { choice -> viewModel.submitChoice(composerText, choice) },
                            onRemoveReply = viewModel::clearReply,
                            onAttachmentAdded = viewModel::addAttachment,
                            onAttachmentRemoved = viewModel::removeAttachment,
                            onAttachmentFailed = viewModel::attachmentFailed,
                            onOpenAttachment = { attachment ->
                                val index = pictures.indexOfFirst { it.url == attachment.uri }
                                viewer = if (index >= 0) {
                                    ViewerRequest(pictures, index)
                                } else {
                                    ViewerRequest(listOf(Picture(attachment.uri, attachment.displayName)), 0)
                                }
                            },
                            contextPercent = contextMeter.percent,
                            onOpenContext = { contextSheetOpen = true },
                            onVoice = { voiceOpen = true },
                            modelName = activeModel ?: if (connectionStatus.connected) tr("Model") else null,
                            onOpenModelPicker = { modelPickerOpen = true },
                        )
                    }
                }
            }

            ComingSoonHost()
        }
    }

    if (renameOpen) {
        RenameSessionDialog(
            initialTitle = chatTitle.orEmpty(),
            onDismiss = { renameOpen = false },
            onRename = { newTitle ->
                renameOpen = false
                viewModel.rename(newTitle)
            },
        )
    }

    if (deleteOpen) {
        DeleteSessionDialog(
            onDismiss = { deleteOpen = false },
            onDelete = {
                deleteOpen = false
                viewModel.delete()
            },
        )
    }

    viewer?.let { request ->
        PictureViewer(
            pictures = request.pictures,
            startIndex = request.index,
            imageLoader = pictureLoader,
            onBytes = { url -> viewModel.pictureBytes(url) },
            onClose = { viewer = null },
        )
    }

    if (contextSheetOpen) {
        ContextSheet(viewModel = viewModel, onDismiss = { contextSheetOpen = false })
    }

    if (modelPickerOpen) {
        ChatModelPickerSheet(viewModel = viewModel, onDismiss = { modelPickerOpen = false })
    }

    if (botScreenOpen) {
        chatBot?.let { bot ->
            ChatBotScreenDialog(connection, bot, onDismiss = { botScreenOpen = false })
        }
    }

    if (workspaceOpen) {
        Dialog(
            onDismissRequest = { workspaceOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            WorkspaceScreen(
                connection = connection,
                profile = profileName,
                initialPath = chatFolder,
                onBack = { workspaceOpen = false },
                onOpenArtifacts = {
                    workspaceOpen = false
                    onOpenArtifacts(
                        listOfNotNull(viewModel.ids.live, viewModel.ids.stored).filter { it.isNotBlank() },
                        chatFolder,
                    )
                },
            )
        }
    }

    if (voiceOpen) {
        DisposableEffect(answeredCall) {
            onDispose { answeredCall?.let { ConduitCallManager.end(it) } }
        }
        VoiceConversationSheet(
            viewModel = viewModel,
            profileName = agentName,
            onClose = { voiceOpen = false },
        )
    }
}

private data class ViewerRequest(val pictures: List<Picture>, val index: Int)

private fun scrolledUp(previous: Pair<Int, Int>, now: Pair<Int, Int>): Boolean =
    now.first < previous.first || (now.first == previous.first && now.second < previous.second - 1)

/**
 * Compact cycling Pinned Replies bar:
 * frosted glass card with `Icons.Rounded.PushPin`, index indicator, 1-line excerpt,
 * tap to jump & cycle, and trailing `Icons.Rounded.Close` to unpin.
 */
@Composable
private fun PinnedRepliesBar(
    message: ChatMessage,
    index: Int,
    total: Int,
    onJump: () -> Unit,
    onUnpin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ConduitGlassSurface(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        tint = ConduitColors.Accent.copy(alpha = 0.08f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = SemanticsRole.Button, onClick = onJump)
                .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.PushPin,
                contentDescription = null,
                tint = ConduitColors.Accent,
                modifier = Modifier.size(16.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (total > 1) trf("Pinned (%s/%s)", index + 1, total) else tr("Pinned reply"),
                    style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                    color = ConduitColors.Accent,
                )
                Text(
                    text = message.text.replace('\n', ' ').trim().ifEmpty { tr("Reply") },
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = SemanticsRole.Button, onClick = onUnpin),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = tr("Unpin message"),
                    tint = ConduitColors.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * Empty conversation hero:
 * frosted glass card with bot hero mark (or sparkle emblem) + tappable frosted starter prompt chips.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyConversationView(
    agentName: String,
    isBotChat: Boolean,
    agentBot: BotProfile?,
    agentProfileName: String?,
    botPictures: BotPictureCache?,
    onPickStarter: (String) -> Unit,
) {
    val starters = if (isBotChat) {
        listOf(
            tr("What are you working on?"),
            tr("Summarize recent updates"),
            tr("Plan our next steps"),
        )
    } else {
        listOf(
            tr("Summarize my workspace"),
            tr("Help me debug an issue"),
            tr("Draft a plan for today"),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ConduitGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = ConduitRadius.TabBar,
            tint = ConduitColors.Accent.copy(alpha = 0.06f),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (isBotChat || agentBot != null) {
                    ConduitAgentMark(
                        name = agentName,
                        agentBot = agentBot,
                        agentProfileName = agentProfileName,
                        botPictures = botPictures,
                        size = 56.dp,
                        active = false,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(ConduitColors.Accent.copy(alpha = 0.14f))
                            .border(1.dp, ConduitColors.Accent.copy(alpha = 0.28f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = ConduitColors.Accent,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                val hasCustomAgentName = !agentName.equals(ChatViewModel.AGENT_NAME, ignoreCase = true)
                Text(
                    text = if (isBotChat || hasCustomAgentName) trf("Chat with %s", agentName) else tr("Ready when you are"),
                    style = MaterialTheme.typography.titleLarge,
                    color = ConduitColors.TextPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (isBotChat) {
                        trf("Ask %s to coordinate tasks, inspect files, or run tools.", agentName)
                    } else {
                        trf("Ask %s anything, attach files or photos, or type / to browse commands.", agentName)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
        ) {
            starters.forEach { starter ->
                val shape = RoundedCornerShape(50)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(shape)
                        .background(ConduitColors.CardFill, shape)
                        .border(0.5.dp, ConduitColors.CardStroke, shape)
                        .clickable(role = SemanticsRole.Button) { onPickStarter(starter) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = starter,
                        style = MaterialTheme.typography.labelMedium,
                        color = ConduitColors.TextPrimary,
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        tint = ConduitColors.Accent,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
    }
}

/** A 40 pt glass circle kept for shared toolbar callers (`ArtifactsScreen`, `ProjectsScreen`, `WorkspaceScreen`). */
@Composable
fun GlassCircleButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val fillColor = ConduitColors.Surface.copy(
        alpha = if (AppearanceSettings.isDark) 0.62f else 0.78f,
    )
    Box(
        modifier = modifier
            .size(40.dp)
            .conduitPressable(interactionSource = interactionSource)
            .clip(CircleShape)
            .background(fillColor, CircleShape)
            .border(1.dp, ConduitColors.glassBorderBrush(), CircleShape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** The dot color representing [status] (`ConnectionStatusUiTest`). */
internal fun connectionDotColor(status: ConnectionStatus): Color = when {
    status.connected -> Color(0xFF34C759)                        // .green
    status.hidesBriefReconnect -> ConduitColors.TextSecondary    // .secondary
    status.recovering -> Color(0xFFFF9F0A)                       // .orange
    else -> ConduitColors.Destructive                            // .red
}

/**
 * The attention dot on the top-right `⋯` button: only shown when the connection actually needs
 * attention (amber while reconnecting, red while disconnected). Hidden when connected or during
 * a quiet brief reconnect return so healthy chats don't display a perpetual badge.
 */
internal fun chatMenuAttentionDotColor(status: ConnectionStatus): Color? =
    if (!status.connected && !status.hidesBriefReconnect) {
        connectionDotColor(status)
    } else {
        null
    }

/** The menu's connection status word (`ConnectionStatusUiTest`). */
internal fun connectionStatusWord(status: ConnectionStatus): String = when {
    status.connected -> tr("Connected")
    status.recovering -> tr("Reconnecting…")
    else -> tr("Disconnected")
}

/** Shared simple empty-state placeholder used by other screens. */
@Composable
fun EmptyState(text: String) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text = text, color = ConduitColors.TextSecondary)
    }
}

/**
 * In-chat Model & Reasoning Effort picker bottom sheet: loads available providers & models
 * from the gateway, highlights the active model with [Icons.Rounded.Check], supports searching
 * or entering a custom model ID, and switches the active chat/profile model immediately.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatModelPickerSheet(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
) {
    val modelState by viewModel.modelState.collectAsStateWithLifecycle()
    val view = LocalView.current
    var query by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) {
        viewModel.loadModelCatalog(force = true)
    }

    val trimmedQuery = query.trim()
    val filteredProviders = remember(modelState.providers, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            modelState.providers.filter { it.models.isNotEmpty() }
        } else {
            modelState.providers.mapNotNull { provider ->
                val providerMatches = provider.title.contains(trimmedQuery, ignoreCase = true) ||
                    provider.name.contains(trimmedQuery, ignoreCase = true)
                val matchingModels = if (providerMatches) {
                    provider.models
                } else {
                    provider.models.filter { model ->
                        model.id.contains(trimmedQuery, ignoreCase = true) ||
                            model.label?.contains(trimmedQuery, ignoreCase = true) == true
                    }
                }
                if (matchingModels.isNotEmpty()) provider.copy(models = matchingModels) else null
            }
        }
    }
    val hasExactListedMatch = remember(modelState.providers, trimmedQuery) {
        trimmedQuery.isNotEmpty() && modelState.providers.any { provider ->
            provider.models.any { it.id.equals(trimmedQuery, ignoreCase = true) }
        }
    }
    val activeShort = remember(modelState.model) {
        modelState.model.substringAfterLast('/').trim().takeIf { it.isNotEmpty() }
    }
    val activeReasoningLevel = remember(modelState.reasoning) {
        ReasoningLevel.fromWord(modelState.reasoning)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .navigationBarsPadding(),
        ) {
            ConduitSheetHeader(
                title = tr("Model"),
                subtitle = activeShort,
                onDismiss = onDismiss,
                dismissLabel = tr("Done"),
            )

            // Search or enter a custom model ID
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 8.dp),
            ) {
                ConduitGlassControl(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = ConduitRadius.ControlCapsule,
                ) {
                    TextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text(
                                text = tr("Search models or enter ID"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = ConduitColors.TextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = ConduitColors.TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        trailingIcon = if (query.isNotEmpty()) {
                            {
                                IconButton(onClick = { query = "" }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = tr("Clear search"),
                                        tint = ConduitColors.TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                        singleLine = true,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            cursorColor = ConduitColors.Accent,
                            focusedTextColor = ConduitColors.TextPrimary,
                            unfocusedTextColor = ConduitColors.TextPrimary,
                        ),
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(
                    start = ConduitSpacing.ScreenHorizontal,
                    end = ConduitSpacing.ScreenHorizontal,
                    top = 4.dp,
                    bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Reasoning effort selector
                item(key = "reasoning-effort") {
                    ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Psychology,
                                    contentDescription = null,
                                    tint = ConduitColors.Scheduled,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = tr("Reasoning effort"),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = ConduitColors.TextSecondary,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ReasoningLevel.entries.forEach { level ->
                                    val isSelected = activeReasoningLevel == level
                                    val pillShape = RoundedCornerShape(50)
                                    Box(
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 32.dp)
                                            .clip(pillShape)
                                            .background(
                                                if (isSelected) {
                                                    ConduitColors.Accent.copy(alpha = 0.16f)
                                                } else {
                                                    ConduitColors.overlay(0.05f)
                                                },
                                                pillShape,
                                            )
                                            .border(
                                                width = if (isSelected) 1.dp else 0.5.dp,
                                                color = if (isSelected) ConduitColors.Accent else ConduitColors.CardStroke,
                                                shape = pillShape,
                                            )
                                            .clickable(
                                                enabled = !modelState.saving,
                                                role = SemanticsRole.RadioButton,
                                            ) {
                                                Haptics.tap(view)
                                                viewModel.selectReasoning(level.word)
                                            }
                                            .semantics { selected = isSelected }
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = level.title,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (isSelected) ConduitColors.Accent else ConduitColors.TextPrimary,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Error banner (non-blocking when providers are cached, retry CTA when empty)
                modelState.error?.takeIf { it.isNotBlank() }?.let { err ->
                    item(key = "model-error") {
                        ConduitGlassSurface(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 16.dp,
                            tint = ConduitColors.Error.copy(alpha = 0.12f),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = ConduitColors.Error,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ConduitColors.TextPrimary,
                                    modifier = Modifier.weight(1f),
                                )
                                if (modelState.providers.isEmpty()) {
                                    ConduitAccentButton(
                                        label = tr("Try Again"),
                                        style = AccentButtonStyle.TONAL,
                                        onClick = { viewModel.loadModelCatalog(force = true) },
                                    )
                                }
                            }
                        }
                    }
                }

                // Custom model ID row when user types a model ID not already listed
                if (trimmedQuery.isNotEmpty() && !hasExactListedMatch) {
                    item(key = "custom-model-$trimmedQuery") {
                        ConduitSettingsCard(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !modelState.saving,
                            onClick = {
                                Haptics.tap(view)
                                val customProvider = modelState.provider.ifBlank {
                                    modelState.providers.firstOrNull { it.isCurrent }?.name
                                        ?: modelState.providers.firstOrNull()?.name.orEmpty()
                                }
                                viewModel.selectModel(
                                    provider = customProvider,
                                    model = trimmedQuery,
                                    reasoning = modelState.reasoning,
                                    onSuccess = onDismiss,
                                )
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = ConduitColors.Accent,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = trf("Use \"%s\"", trimmedQuery),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = ConduitColors.Accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                SettingsStatusPill(label = tr("Custom"), color = ConduitColors.Accent)
                            }
                        }
                    }
                }

                // Loading indicator while first catalog load is in flight
                if (modelState.loading && modelState.providers.isEmpty()) {
                    item(key = "models-loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                color = ConduitColors.Accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                } else if (filteredProviders.isEmpty() && modelState.error == null) {
                    item(key = "models-empty") {
                        Text(
                            text = if (trimmedQuery.isNotEmpty()) {
                                tr("No matching models found.")
                            } else {
                                tr("No models available.")
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = ConduitColors.TextSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                        )
                    }
                } else {
                    items(items = filteredProviders, key = { it.name }) { provider ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            ConduitSectionHeader(
                                title = provider.title,
                                count = provider.models.size,
                                horizontalPadding = 4.dp,
                            )
                            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    provider.models.forEachIndexed { index, item ->
                                        if (index > 0) {
                                            ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                        }
                                        val isActive = item.id.equals(modelState.model.trim(), ignoreCase = true) &&
                                            (modelState.provider.isBlank() || provider.matches(modelState.provider))
                                        val primaryLabel = item.label?.trim()?.takeIf { it.isNotEmpty() } ?: item.id
                                        val secondaryLabel = if (primaryLabel != item.id) item.id else null

                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = 48.dp)
                                                .clickable(
                                                    enabled = !modelState.saving,
                                                    role = SemanticsRole.RadioButton,
                                                ) {
                                                    Haptics.tap(view)
                                                    viewModel.selectModel(
                                                        provider = provider.name,
                                                        model = item.id,
                                                        reasoning = modelState.reasoning,
                                                        onSuccess = onDismiss,
                                                    )
                                                }
                                                .semantics { selected = isActive }
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Text(
                                                    text = primaryLabel,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = if (isActive) ConduitColors.Accent else ConduitColors.TextPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (secondaryLabel != null) {
                                                    Text(
                                                        text = secondaryLabel,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = ConduitColors.TextTertiary,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            if (item.reasoningCapable) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Psychology,
                                                    contentDescription = tr("Supports reasoning"),
                                                    tint = ConduitColors.TextTertiary,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                            if (isActive) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = tr("Active model"),
                                                    tint = ConduitColors.Accent,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    modelState.confirmPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissModelConfirm() },
            title = { Text(tr("Confirm model switch")) },
            text = { Text(prompt.message) },
            confirmButton = {
                TextButton(
                    onClick = {
                        Haptics.tap(view)
                        viewModel.confirmPendingModel(onSuccess = onDismiss)
                    },
                ) {
                    Text(tr("Switch"), color = ConduitColors.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissModelConfirm() }) {
                    Text(tr("Cancel"))
                }
            },
        )
    }
}
