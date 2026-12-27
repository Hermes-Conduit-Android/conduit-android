package app.conduit.android.ui.work

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.ui.LocalFarDashboard
import app.conduit.android.data.BotWorkAction
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.BotWorkStoreState
import app.conduit.android.data.ChatCronReports
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.ChatIds
import app.conduit.android.data.ChatReducer
import app.conduit.android.data.ChatState
import app.conduit.android.data.SilenceMarkerStreamFilter
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.SocketState
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.StreamEvent
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.BotPictureCache
import app.conduit.android.ui.ChatWorkingLine
import app.conduit.android.ui.ConduitConnection
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.MessageItem
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSpacing
import coil3.ImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Pure routing and state helpers for [BotWorkBesidePane] (matches iOS `AppState+WorkBeside.swift`). */
object BotWorkBesideLogic {
    /** Maximum newest transcript rows drawn inside the beside pane (iOS `V2BesideChatRows.rowLimit`). */
    const val ROW_LIMIT: Int = 60

    /**
     * Whether a workstream can open inside the Bot Chat's trailing Work panel instead of replacing
     * the main column: requires wide layout, an active connection, a non-empty session id, and the
     * same bot profile currently open on screen.
     */
    fun canOpenBeside(
        sessionId: String,
        targetProfile: String,
        activeProfile: String,
        isWide: Boolean,
        isConnected: Boolean,
    ): Boolean = isWide &&
        isConnected &&
        sessionId.isNotEmpty() &&
        targetProfile.equals(activeProfile, ignoreCase = true)

    /** Latest open or resolved row for the beside workstream, falling back to the initial row if unlisted. */
    fun liveItem(
        state: BotWorkStoreState,
        profile: String,
        initial: BotWorkItem,
    ): BotWorkItem =
        state.snapshot(profile)?.items?.firstOrNull { it.sessionId == initial.sessionId }
            ?: state.resolvedList(profile)?.items?.firstOrNull { it.sessionId == initial.sessionId }
            ?: initial

    /**
     * Whether the beside workstream currently waits on the user according to the live snapshot.
     * Returns false once resolved or answered elsewhere so the waiting banner clears automatically.
     */
    fun waitsOnUser(
        state: BotWorkStoreState,
        profile: String,
        sessionId: String,
    ): Boolean {
        if (sessionId.isEmpty()) return false
        return state.snapshot(profile)?.items?.firstOrNull { it.sessionId == sessionId }?.needsYou == true
    }

    /** Newest settled + live rows capped at [ROW_LIMIT]. */
    fun newestRows(messages: List<ChatMessage>): List<ChatMessage> =
        if (messages.size <= ROW_LIMIT) messages else messages.takeLast(ROW_LIMIT)

    /** Strips bare or trailing silence markers from assistant rows returned by resume. */
    internal fun sanitizeResumedMessages(messages: List<ChatMessage>): List<ChatMessage> =
        messages.mapNotNull { message ->
            if (message.role != Role.Assistant) return@mapNotNull message
            val shown = SilenceMarkerStreamFilter.shown(message.text)
            if (shown.isEmpty() &&
                message.tools.isEmpty() &&
                message.reasoning.isNullOrBlank() &&
                message.clarify == null
            ) {
                null
            } else if (shown != message.text) {
                message.copy(text = shown)
            } else {
                message
            }
        }
}

/**
 * Embedded live workstream chat rendered inside the Bot Chat's trailing Work panel on wide screens,
 * matching iOS `BotWorkBesideChat` + `V2BesideChatPane(inWorkPanel: true)`:
 * - [BotWorkBesideHeader] with Back-to-list and Open Chat (promote to main column)
 * - Live-updating [BotWorkBesideBanner] (`"Waiting on you. Open Chat to answer."`) when `needsYou`
 * - Live streaming transcript (up to 60 newest rows) with silence-marker filtering
 * - Compact plain message composer + Stop control
 */
@Composable
fun BotWorkBesidePane(
    workStore: BotWorkStore,
    connection: ConduitConnection,
    profile: String,
    item: BotWorkItem,
    onBack: () -> Unit,
    onOpenChat: (sessionId: String, profile: String) -> Unit,
    modifier: Modifier = Modifier,
    agentName: String = profile,
    agentBot: BotProfile? = null,
    botPictures: BotPictureCache? = null,
    imageLoader: ImageLoader? = null,
    resolvePicture: (String) -> String? = { it },
    pictureBaseUrl: String? = null,
    onOpenPicture: (String) -> Unit = {},
    readPreview: (suspend (String) -> String?)? = null,
    videoClient: okhttp3.OkHttpClient? = null,
    readVideoBytes: (suspend (String) -> ByteArray?)? = null,
    downloadVideoFile: (suspend (String, java.io.File) -> Boolean)? = null,
    onOpenFailure: ((String) -> Unit)? = null,
) {
    val workState by workStore.state.collectAsStateWithLifecycle()
    val socketState by connection.state.collectAsStateWithLifecycle()
    val deviceSettings by ChatDeviceSettings.values.collectAsStateWithLifecycle()
    val isConnected = socketState == SocketState.Open

    val liveItem = remember(workState, profile, item) {
        BotWorkBesideLogic.liveItem(workState, profile, item)
    }
    val waitsOnUser = remember(workState, profile, item.sessionId) {
        BotWorkBesideLogic.waitsOnUser(workState, profile, item.sessionId)
    }

    var isOpening by remember(item.sessionId, profile) { mutableStateOf(true) }
    var chatIds by remember(item.sessionId, profile) { mutableStateOf(ChatIds(live = null, stored = item.sessionId)) }
    var chatState by remember(item.sessionId, profile) { mutableStateOf(ChatState.EMPTY) }
    var draft by remember(item.sessionId, profile) { mutableStateOf("") }
    var sending by remember(item.sessionId, profile) { mutableStateOf(false) }

    val silenceFilter = remember(item.sessionId, profile) { SilenceMarkerStreamFilter() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current
    val paneOwner = remember(item.sessionId, profile) { Any() }
    var paneStarted by remember { mutableStateOf(false) }

    LifecycleStartEffect(item.sessionId, profile) {
        paneStarted = true
        onStopOrDispose {
            paneStarted = false
            VisibleChat.clearBeside(owner = paneOwner)
        }
    }
    val far = LocalFarDashboard.current
    LaunchedEffect(paneStarted, chatIds, profile, item.ref, item.sessionId) {
        if (!paneStarted) return@LaunchedEffect
        val visibleIds = listOfNotNull(chatIds.live, chatIds.stored, item.sessionId)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val app = (context.applicationContext as? ConduitApp)?.takeIf { far == null }
        VisibleChat.showBeside(
            live = chatIds.live,
            stored = chatIds.stored.ifBlank { item.sessionId },
            profile = profile,
            extraSessionIds = visibleIds,
            workRef = item.ref,
            dashboardId = (context.applicationContext as? ConduitApp)?.pushIdOf(far),
            owner = paneOwner,
        )
        app?.pushNotifier?.clearForChat(
            profile = profile,
            sessionIds = visibleIds,
            workRef = item.ref,
        )
        app?.liveTurnController?.clearFinishedForChat(visibleIds)
    }

    BackHandler(onBack = onBack)

    // Resume the workstream chat on entry, then stream live events and handle reconnects.
    LaunchedEffect(item.sessionId, profile, connection) {
        isOpening = true
        silenceFilter.reset()
        val resumed = try {
            connection.resume(item.sessionId, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            onOpenFailure?.invoke(tr("Couldn't open that chat. Try again."))
            onBack()
            return@LaunchedEffect
        }
        chatIds = resumed.ids
        val seeded = ChatState(
            messages = BotWorkBesideLogic.sanitizeResumedMessages(resumed.messages),
            busy = resumed.running,
            streaming = false,
            error = null,
            approval = resumed.approval,
        )
        chatState = resumed.pendingClarify?.let { ChatReducer.upsertClarify(seeded, it) } ?: seeded
        isOpening = false

        launch {
            connection.events.collect { event ->
                val ids = chatIds
                if (event.sessionId != ids.live && event.sessionId != ids.stored) return@collect
                val filtered = silenceFilter.filter(event)
                if (filtered.isEmpty()) return@collect
                var next = chatState
                for (released in filtered) {
                    next = ChatReducer.reduce(next, ids, released)
                    if (released is StreamEvent.MessageComplete) {
                        val tail = next.messages.lastOrNull()
                        if (tail != null &&
                            tail.role == Role.Assistant &&
                            tail.text.isEmpty() &&
                            tail.tools.isEmpty() &&
                            tail.reasoning.isNullOrBlank() &&
                            tail.clarify == null
                        ) {
                            next = next.copy(messages = next.messages.dropLast(1))
                        }
                    }
                }
                chatState = next
            }
        }

        launch {
            connection.reconnected.collect {
                try {
                    val fresh = connection.resume(item.sessionId, profile)
                    silenceFilter.reset()
                    chatIds = fresh.ids
                    val clean = BotWorkBesideLogic.sanitizeResumedMessages(fresh.messages)
                    val refreshed = ChatState(
                        messages = clean,
                        busy = fresh.running,
                        streaming = fresh.running && clean.lastOrNull()?.role == Role.Assistant,
                        error = null,
                        approval = fresh.approval,
                    )
                    chatState = fresh.pendingClarify?.let { ChatReducer.upsertClarify(refreshed, it) } ?: refreshed
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Keep last rendered transcript if reconnect resume fails.
                }
            }
        }
    }

    val visibleMessages = remember(chatState.messages, deviceSettings.cronReports) {
        BotWorkBesideLogic.newestRows(
            ChatCronReports.visibleMessages(chatState.messages, deviceSettings.cronReports),
        )
    }
    val streamingId = if (chatState.streaming) chatState.messages.lastOrNull()?.id else null
    val showWorkingTail = chatState.busy && (chatState.messages.lastOrNull()?.role != Role.Assistant || streamingId == null)
    val turnStartedAtMillis = remember(chatState.messages) { ChatReducer.turnStartMillis(chatState.messages) }

    LaunchedEffect(visibleMessages.size, visibleMessages.lastOrNull()?.text?.length, showWorkingTail) {
        val total = visibleMessages.size + if (showWorkingTail) 1 else 0
        if (total > 0) {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            if (info.totalItemsCount == 0 || lastVisible >= info.totalItemsCount - 2) {
                listState.scrollToItem(total - 1)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ConduitColors.Background),
    ) {
        if (isOpening) {
            BotWorkBesideHeader(
                title = liveItem.shownTitle,
                onBack = onBack,
                onOpenChat = null,
            )
            ConduitHairlineDivider()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = ConduitColors.Accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(28.dp),
                )
            }
            return@Column
        }

        BotWorkBesideHeader(
            title = liveItem.shownTitle,
            onBack = onBack,
            onOpenChat = { onOpenChat(item.sessionId, profile) },
        )
        ConduitHairlineDivider()

        if (waitsOnUser) {
            BotWorkBesideBanner(
                onOpenChat = { onOpenChat(item.sessionId, profile) },
            )
        }

        chatState.error?.takeIf { it.isNotBlank() }?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = WorkPalette.Orange,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(
                horizontal = ConduitSpacing.TranscriptHorizontal,
                vertical = 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.TranscriptRowGap),
        ) {
            items(items = visibleMessages, key = { it.id }) { msg ->
                if (msg.role != Role.Clarify && msg.role != Role.InputPrompt && msg.role != Role.Connection) {
                    MessageItem(
                        message = msg,
                        canReact = false,
                        isComplete = msg.id != streamingId,
                        turnStartedAtMillis = turnStartedAtMillis,
                        imageLoader = imageLoader,
                        resolvePicture = resolvePicture,
                        pictureBaseUrl = pictureBaseUrl,
                        onOpenPicture = onOpenPicture,
                        readPreview = readPreview,
                        videoClient = videoClient,
                        readVideoBytes = readVideoBytes,
                        downloadVideoFile = downloadVideoFile,
                        agentName = agentName,
                        agentBot = agentBot,
                        agentProfileName = profile,
                        botPictures = botPictures,
                    )
                }
            }

            if (showWorkingTail) {
                item(key = "__beside_working_tail__") {
                    ChatWorkingLine(
                        agentName = agentName,
                        agentBot = agentBot,
                        agentProfileName = profile,
                        botPictures = botPictures,
                        turnStartedAtMillis = turnStartedAtMillis,
                    )
                }
            }
        }

        ConduitHairlineDivider()

        val canStopWorkstream = !liveItem.isClosed && liveItem.canAct(BotWorkAction.STOP)
        val showStop = draft.isBlank() && (chatState.busy || canStopWorkstream)
        val canSend = draft.isNotBlank() && isConnected && !sending

        val sendDraft: () -> Unit = {
            val trimmed = draft.trim()
            val targetId = chatIds.live ?: chatIds.stored
            if (trimmed.isNotEmpty() && targetId.isNotBlank() && isConnected && !sending) {
                draft = ""
                sending = true
                chatState = ChatReducer.userSent(chatState, trimmed)
                scope.launch {
                    val app = (context.applicationContext as? ConduitApp)?.takeIf { far == null }
                    val sessionIds = setOf(targetId, chatIds.stored, item.sessionId).filter { it.isNotBlank() }.toSet()
                    try {
                        app?.liveTurnController?.turnSubmitting(sessionIds)
                        connection.send(targetId, trimmed)
                        app?.liveTurnController?.turnStarted(
                            sessionIds = sessionIds,
                            primaryId = targetId,
                            linkId = chatIds.stored.ifBlank { item.sessionId }.ifBlank { targetId },
                            title = liveItem.shownTitle,
                            profile = profile,
                            profileName = agentName,
                            dashboardId = app.pushService.signedInDashboardId(),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        draft = trimmed
                        chatState = chatState.copy(
                            busy = false,
                            error = dashboardErrorMessage(t),
                        )
                    } finally {
                        sending = false
                    }
                }
            }
        }

        val stopTurn: () -> Unit = {
            val targetId = chatIds.live ?: chatIds.stored
            scope.launch {
                if (chatState.busy && targetId.isNotBlank()) {
                    try {
                        connection.interrupt(targetId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Best-effort interrupt; socket state reflects any disconnect.
                    }
                } else if (canStopWorkstream) {
                    workStore.act(profile = profile, ref = liveItem.ref, action = BotWorkAction.STOP)
                }
            }
        }

        BesidePlainComposer(
            draft = draft,
            placeholder = trf("Message %s…", liveItem.shownTitle),
            showStop = showStop,
            canSend = canSend,
            isConnected = isConnected,
            onDraftChange = { draft = it },
            onSend = {
                Haptics.tap(view)
                sendDraft()
            },
            onStop = {
                Haptics.tap(view)
                stopTurn()
            },
        )
    }
}

@Composable
private fun BesidePlainComposer(
    draft: String,
    placeholder: String,
    showStop: Boolean,
    canSend: Boolean,
    isConnected: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ConduitGlassControl(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 42.dp),
            cornerRadius = 21.dp,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ConduitColors.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                    cursorBrush = SolidColor(ConduitColors.Accent),
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = { if (canSend) onSend() },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (showStop) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .alpha(if (isConnected) 1f else 0.45f)
                    .clip(CircleShape)
                    .background(WorkPalette.Red.copy(alpha = 0.16f), CircleShape)
                    .border(1.dp, WorkPalette.Red.copy(alpha = 0.35f), CircleShape)
                    .clickable(enabled = isConnected, role = SemanticsRole.Button, onClick = onStop)
                    .semantics { contentDescription = tr("Stop") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Stop,
                    contentDescription = null,
                    tint = WorkPalette.Red,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .alpha(if (canSend) 1f else 0.4f)
                    .clip(shape)
                    .background(
                        if (canSend) ConduitColors.Accent else ConduitColors.overlay(0.10f),
                        CircleShape,
                    )
                    .clickable(enabled = canSend, role = SemanticsRole.Button, onClick = onSend)
                    .semantics { contentDescription = tr("Send") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowUpward,
                    contentDescription = null,
                    tint = if (canSend) Color.White else ConduitColors.TextTertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
