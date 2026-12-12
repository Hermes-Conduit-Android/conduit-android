package app.conduit.android.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.conduit.android.ConduitApp
import app.conduit.android.calls.CallVoiceStart
import app.conduit.android.launch.ConduitSessionLink
import app.conduit.android.launch.SessionLinkBus
import app.conduit.android.launch.ShareDraftBus
import app.conduit.android.launch.WidgetLaunchAction
import app.conduit.android.launch.WidgetLaunchBus
import app.conduit.android.data.BotChatGateway
import app.conduit.android.data.BotChatOpener
import app.conduit.android.net.AuthError
import app.conduit.android.push.ChatAlternateIds
import app.conduit.android.push.ChatReplyHandoff
import app.conduit.android.push.NotificationActions
import app.conduit.android.push.PushTapBus
import app.conduit.android.push.VisibleChat
import app.conduit.android.push.WaitingApprovalHandoff
import app.conduit.android.push.WaitingChatOpen

/** Navigation host. All ViewModels created via `viewModel(factory=…)`, scoped to their nav entry. */
@Composable
fun AppNav(
    app: ConduitApp,
    startSignedIn: Boolean = false,
) {
    val connection = app.conduitConnection
    val nav = rememberNavController()

    val pendingLink by ConnectLinkBus.pending.collectAsStateWithLifecycle()
    LaunchedEffect(pendingLink) {
        if (pendingLink != null && nav.currentDestination?.route != ROUTE_SIGNIN) {
            nav.navigate(ROUTE_SIGNIN) { launchSingleTop = true }
        }
    }

    // A notification's tap opens the chat it names, once the app is signed in
    // (iOS routes a push's target to its conversation).
    val pendingTap by PushTapBus.pending.collectAsStateWithLifecycle()
    val currentRoute by nav.currentBackStackEntryAsState()
    LaunchedEffect(pendingTap, currentRoute?.destination?.route) {
        val tap = pendingTap ?: return@LaunchedEffect
        if (currentRoute?.destination?.route == null || currentRoute?.destination?.route == ROUTE_SIGNIN) return@LaunchedEffect
        // A Reply's words outlive the tap: the chat's screen takes them once,
        // after it opens (iOS hands them to the chat its route opened).
        tap.reply?.let { ChatReplyHandoff.put(tap.sessionId, it) }
        // A call answered on the phone: its chat opens its voice conversation
        // once, and its close ends the call (iOS' answer opens voice).
        if (tap.startVoice) CallVoiceStart.put(tap.sessionId, tap.callId)
        // Direct Pulse tap or Pulse quiet-retry tap opens the Pulse screen directly.
        if (NotificationActions.isPulseType(tap.type)) {
            nav.navigate(pulseRoute(showSettings = false)) { launchSingleTop = true }
            PushTapBus.consume()
            return@LaunchedEffect
        }
        // Linked Room invite, Inbox feed report, or room-only surface tap opens the home surface.
        if (tap.type == "room.invite" || tap.type == "feed.report" || tap.sessionId == NotificationActions.SURFACE_SESSION_ID) {
            nav.navigate(ROUTE_SESSIONS) { launchSingleTop = true }
            PushTapBus.consume()
            return@LaunchedEffect
        }
        // A reply Pulse pushed from its own chat opens the Pulse screen,
        // where it is a card (iOS `opensPulseScreen`); decisions, calls and
        // answered replies still open the chat.
        if (tap.mightOpenPulseScreen) {
            val page = try {
                connection.pulseApi()?.feed(proposals = false, looks = false)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                null
            }
            if (tap.isPulseHomeReply(page?.homeChatId, page?.profile)) {
                nav.navigate(pulseRoute(showSettings = false)) { launchSingleTop = true }
                PushTapBus.consume()
                return@LaunchedEffect
            }
        }
        // A bot-workstream approval (#145): Android has no Work-panel
        // destination, so the tap opens the Bot Chat that owns the
        // workstream — the surface iOS' Work panel hangs off — when that
        // chat's approval card can be drawn from the tap itself; otherwise
        // it opens the workstream's own chat below, whose alternate-id
        // fallback and inline card take over from here.
        if (tap.workRef != null) {
            val inline = NotificationActions.waitingApproval(tap, tap.sessionId)
            val botChatId = if (inline != null) resolveBotChatForWorkstream(connection, tap.profile) else null
            if (botChatId != null && inline != null) {
                WaitingApprovalHandoff.put(botChatId, WaitingChatOpen(approval = inline, approvalTap = true))
                nav.navigate(ChatStoredRoute.build(botChatId, tap.profile)) { launchSingleTop = true }
                PushTapBus.consume()
                return@LaunchedEffect
            }
        }
        // A wait named by several ids hands its alternates to ChatViewModel so
        // fallback runs once on resume (and across a cold-launch reconnect, issue #145).
        if (tap.alternateSessionIds.isNotEmpty()) {
            ChatAlternateIds.put(tap.sessionId, tap.alternateSessionIds)
        }
        // An approval tap also hands its inline card (when the tap carries a
        // decision/command) so an exhausted resume chain still leaves the
        // approval answerable in the opened chat (#145).
        val approvalTap = tap.type == "approval.needed" || tap.hasDecision || tap.workRef != null
        val inlineApproval = NotificationActions.waitingApproval(tap, tap.sessionId)
        if (approvalTap || inlineApproval != null) {
            WaitingApprovalHandoff.put(
                tap.sessionId,
                WaitingChatOpen(approval = inlineApproval, approvalTap = approvalTap),
            )
        }
        nav.navigate(ChatStoredRoute.build(tap.sessionId, tap.profile)) { launchSingleTop = true }
        PushTapBus.consume()
    }
    val profile = app.credentialStore.load()?.profile

    // The home-screen widget, a launcher shortcut or a conduit://widget link
    // (iOS `WidgetLaunchCoordinator`): open, resume a chat, a new chat, or talk.
    // Held until the app is signed in.
    val launchLink by WidgetLaunchBus.pending.collectAsStateWithLifecycle()
    LaunchedEffect(launchLink, currentRoute?.destination?.route) {
        val link = launchLink ?: return@LaunchedEffect
        val route = currentRoute?.destination?.route
        if (route == null || route == ROUTE_SIGNIN) return@LaunchedEffect
        when (link.action) {
            WidgetLaunchAction.Open -> Unit
            WidgetLaunchAction.Resume -> link.reference?.let {
                nav.navigate(ChatStoredRoute.build(it.sessionId, it.scopeProfile)) { launchSingleTop = true }
            }
            WidgetLaunchAction.NewChat -> nav.navigate(ROUTE_CHAT_NEW) { launchSingleTop = true }
            WidgetLaunchAction.Talk ->
                if (route.startsWith("chat") || route.startsWith("project-chat")) {
                    VoiceLaunch.requests.tryEmit(Unit)
                } else {
                    VoiceLaunch.request()
                    nav.navigate(ROUTE_CHAT_NEW) { launchSingleTop = true }
                }
        }
        WidgetLaunchBus.consume()
    }

    // A conduit://session link (#167): another app's intent or an "Open Wn"
    // tap in a chat opens that chat in its own profile, as a notification tap
    // does, but without the tap's approval or alternate-id handoffs. Held
    // until the app is signed in.
    val sessionLink by SessionLinkBus.pending.collectAsStateWithLifecycle()
    LaunchedEffect(sessionLink, currentRoute?.destination?.route) {
        if (sessionLink == null) return@LaunchedEffect
        val route = currentRoute?.destination?.route
        if (route == null || route == ROUTE_SIGNIN) return@LaunchedEffect
        val onScreen = currentRoute?.takeIf { route == ROUTE_CHAT_STORED }?.arguments?.getString(ARG_STORED)
        // No launchSingleTop here: the Bot Chat and the workstream share
        // chat/{stored}, so singleTop would replace the Bot Chat's entry
        // with the workstream's and Back would no longer return to it.
        openSessionLink(onScreen) { nav.navigate(it) }
    }

    // Something shared from another app waits in a new chat's composer; nothing
    // is sent (iOS puts a Chat-about-it share in the composer).
    val shareWaiting by ShareDraftBus.pending.collectAsStateWithLifecycle()
    LaunchedEffect(shareWaiting, currentRoute?.destination?.route) {
        if (shareWaiting == null) return@LaunchedEffect
        val route = currentRoute?.destination?.route
        if (route == null || route == ROUTE_SIGNIN || route == ROUTE_CHAT_NEW) return@LaunchedEffect
        nav.navigate(ROUTE_CHAT_NEW) { launchSingleTop = true }
    }

    // A wake phrase opens the voice conversation: in the chat on screen, else in a new one
    // (iOS continues the chat you were in last unless "Start a new conversation" is on).
    LaunchedEffect(Unit) {
        app.wake.detections.collect {
            val route = nav.currentDestination?.route.orEmpty()
            when {
                route == ROUTE_SIGNIN || route.isEmpty() -> Unit
                route.startsWith("chat") || route.startsWith("project-chat") -> VoiceLaunch.requests.tryEmit(Unit)
                else -> { VoiceLaunch.request(); nav.navigate(ROUTE_CHAT_NEW) }
            }
        }
    }

    NavHost(
        navController = nav,
        startDestination = signInStartDestination(startSignedIn),
    ) {
        // --- Sign-in ---
        composable(ROUTE_SIGNIN) {
            // An existing session below this screen (Add Dashboard, or a
            // `conduit://connect` link while signed in) makes this attempt
            // cancellable back to it (#149). A restored sign-in entry that
            // is alone in the back stack (process death on the old trapped
            // screen) is cancellable too while saved credentials exist —
            // cancelling there goes to Sessions — except when
            // the sign-in is here because they were refused
            // (BadCredentials), where returning only bounces straight back.
            // At a true root — fresh install, signed out — there is nothing
            // to return to: the form prefills from the remembered dashboard
            // and Back exits the app as before.
            val hasExistingSessionBelow = nav.previousBackStackEntry != null
            val lastError by connection.lastError.collectAsStateWithLifecycle()
            val canReturnToExistingSession = signInCanReturnToExistingSession(
                previousRoute = nav.previousBackStackEntry?.destination?.route,
                hasSavedCredentials = connection.savedCredentials() != null ||
                    app.credentialStore.load() != null,
                isBadCredentials = lastError == AuthError.BadCredentials,
            )
            val vm: SignInViewModel = viewModel(
                key = "signin",
                factory = viewModelFactory {
                    initializer {
                        SignInViewModel(
                            connection, OkHttpDashboardAuthSource(app.httpClient), app.credentialStore, app.chatCache,
                            biometricsAvailable = BiometricAuth.isAvailable(app),
                            startEmptyForNewDashboard = hasExistingSessionBelow,
                        )
                    }
                },
            )
            val pending by ConnectLinkBus.pending.collectAsStateWithLifecycle()
            LaunchedEffect(pending) {
                pending?.let {
                    vm.applyConnectLink(it)
                    ConnectLinkBus.consume()
                }
            }
            SignInScreen(
                viewModel = vm,
                onSignedIn = {
                    // A fresh Sessions on the dashboard just signed in to,
                    // whether sign-in was the root or sat above the previous
                    // session (a cancelled-or-completed Add Dashboard, #149).
                    nav.navigate(ROUTE_SESSIONS) { popUpTo(0); launchSingleTop = true }
                },
                onCancelToExistingSession = if (canReturnToExistingSession) {
                    {
                        if (nav.previousBackStackEntry != null) {
                            nav.popBackStack()
                        } else {
                            nav.navigate(ROUTE_SESSIONS) {
                                popUpTo(ROUTE_SIGNIN) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    }
                } else {
                    null
                },
            )
        }

        // --- Sessions ---
        composable(ROUTE_SESSIONS) {
            val vm: SessionsViewModel = viewModel(
                key = "sessions",
                factory = viewModelFactory {
                    initializer { SessionsViewModel(connection, app.credentialStore, app.chatCache) }
                },
            )
            val socketState by connection.state.collectAsStateWithLifecycle()
            val lastError by connection.lastError.collectAsStateWithLifecycle()

            // BadCredentials -> navigate to Sign-in
            LaunchedEffect(lastError) {
                if (lastError is AuthError.BadCredentials) {
                    nav.navigate(ROUTE_SIGNIN) { popUpTo(0); launchSingleTop = true }
                }
            }

            SessionsScreen(
                viewModel = vm,
                connection = connection,
                socketState = socketState,
                pushClient = app.pushClient,
                appUpdater = app.appUpdater,
                dashboardUrl = connection.savedCredentials()?.baseUrl ?: app.credentialStore.load()?.baseUrl ?: "",
                // chat route carries data as nav args; open existing chat by STORED id
                onOpenChat = { stored, chatProfile ->
                    nav.navigate(ChatStoredRoute.build(stored, chatProfile))
                },
                // "chat/new": VM factory calls createSession()
                onNewChat = { nav.navigate(ROUTE_CHAT_NEW) },
                onSignOut = {
                    vm.signOut()
                    nav.navigate(ROUTE_SIGNIN) { popUpTo(0) }
                },
                onProjects = { nav.navigate(ROUTE_PROJECTS) },
                onPulse = { nav.navigate(pulseRoute(showSettings = false)) },
                onPulseSettings = { nav.navigate(pulseRoute(showSettings = true)) },
                // A saved dashboard opened: a fresh Chats list loads from its own sign-in.
                onSwitched = { nav.navigate(ROUTE_SESSIONS) { popUpTo(0) } },
                // Add Dashboard (#149): sign-in goes ON TOP of the live
                // session, never replacing it — Back (or cancelling there)
                // returns to the dashboard that is open now, untouched, and
                // a force-stop mid-attempt relaunches onto that session
                // because nothing was signed out or cleared to get here.
                onAddDashboard = { nav.navigate(ROUTE_SIGNIN) { launchSingleTop = true } },
                // Opening a saved dashboard whose sign-in is gone: it fills
                // the sign-in screen as the root, as before — the previous
                // dashboard was already signed out to switch to it.
                onSignInForSavedDashboard = {
                    nav.navigate(ROUTE_SIGNIN) { popUpTo(0); launchSingleTop = true }
                },
            )
        }

        // --- Projects (plan 2, task 2.7 slice B) ---
        composable(ROUTE_PROJECTS) {
            val vm: ProjectsViewModel = viewModel(
                key = "projects",
                factory = viewModelFactory {
                    initializer { ProjectsViewModel(connection, app.credentialStore) }
                },
            )
            ProjectsScreen(
                viewModel = vm,
                onBack = { nav.popBackStack() },
                onOpenChat = { stored, chatProfile ->
                    nav.navigate(ChatStoredRoute.build(stored, chatProfile))
                },
                // New conversation on a project's page: a chat that starts in its folder.
                onNewChatIn = { cwd, chatProfile -> nav.navigate(projectChatRoute(cwd, chatProfile)) },
                onNewChat = { nav.navigate(ROUTE_CHAT_NEW) },
            )
        }

        // --- Pulse: what Hermes promised, reports and the morning brief (iOS `V2PulsePage`, a tab there) ---
        composable(
            route = ROUTE_PULSE,
            arguments = listOf(
                navArgument(ARG_SETTINGS) { type = NavType.BoolType; defaultValue = false },
            ),
        ) { entry ->
            val showSettings = entry.arguments?.getBoolean(ARG_SETTINGS) ?: false
            PulseScreen(
                connection = connection,
                onBack = { nav.popBackStack() },
                onOpenChat = { stored, chatProfile ->
                    nav.navigate(ChatStoredRoute.build(stored, chatProfile))
                },
                onNewChat = { nav.navigate(ROUTE_CHAT_NEW) },
                initialShowSettings = showSettings,
            )
        }

        // --- Chat started in a project's folder (iOS `createNewSession(cwd:inProfile:)`) ---
        composable(
            route = ROUTE_CHAT_IN_FOLDER,
            arguments = listOf(
                navArgument(ARG_CWD) { type = NavType.StringType },
                navArgument(ARG_PROFILE) { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val cwd = entry.arguments?.getString(ARG_CWD).orEmpty()
            val folderProfile = entry.arguments?.getString(ARG_PROFILE).orEmpty().ifBlank { null }
            val vm: ChatViewModel = viewModel(
                key = "$ROUTE_CHAT_IN_FOLDER:$cwd:$folderProfile",
                factory = viewModelFactory {
                    initializer { ChatViewModel.forNew(connection, cwd = cwd, profile = folderProfile) }
                },
            )
            ChatRoute(viewModel = vm, connection = connection, nav = nav, profile = profile)
        }

        // --- Chat: new chat "chat/new"; VM factory calls createSession() ---
        composable(ROUTE_CHAT_NEW) {
            val vm: ChatViewModel = viewModel(
                key = ROUTE_CHAT_NEW,
                factory = viewModelFactory {
                    initializer { ChatViewModel.forNew(connection) }
                },
            )
            ChatRoute(viewModel = vm, connection = connection, nav = nav, profile = profile, takesShare = true)
        }

        // --- Chat: existing chat "chat/{stored}?profile={profile}" ---
        composable(
            route = ROUTE_CHAT_STORED,
            arguments = listOf(
                navArgument(ARG_STORED) { type = NavType.StringType },
                navArgument(ARG_PROFILE) { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val stored = entry.arguments?.getString(ARG_STORED).orEmpty()
            // The chat's own profile (a bot's chat lives in the bot profile's
            // state.db); null opens it on the dashboard's.
            val chatProfile = ChatStoredRoute.profile(entry.arguments?.getString(ARG_PROFILE))
            val vm: ChatViewModel = viewModel(
                key = "chat-$stored",
                factory = viewModelFactory {
                    initializer {
                        ChatViewModel.forStored(
                            connection,
                            stored,
                            app.chatCache,
                            profile = chatProfile,
                            alternateSessionIds = ChatAlternateIds.take(stored),
                        )
                    }
                },
            )
            ChatRoute(viewModel = vm, connection = connection, nav = nav, profile = profile, stored = stored)
        }

        // --- Folder: the chat's (or a project's) host files (iOS ⋯ › Artifacts › Folder) ---
        composable(
            route = ROUTE_WORKSPACE,
            arguments = listOf(
                navArgument(ARG_PATH) { type = NavType.StringType; defaultValue = "" },
                navArgument(ARG_PROFILE) { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val path = entry.arguments?.getString(ARG_PATH).orEmpty().ifBlank { null }
            val folderProfile = entry.arguments?.getString(ARG_PROFILE).orEmpty().ifBlank { null }
            WorkspaceScreen(
                connection = connection,
                profile = folderProfile ?: profile.orEmpty(),
                initialPath = path,
                onBack = { nav.popBackStack() },
                onOpenArtifacts = { nav.navigate(artifactsRoute(emptyList(), path, folderProfile ?: profile.orEmpty())) },
            )
        }

        // --- Artifacts: what the open chat (or the profile's chats) produced ---
        composable(
            route = ROUTE_ARTIFACTS,
            arguments = listOf(
                navArgument(ARG_SESSIONS) { type = NavType.StringType; defaultValue = "" },
                navArgument(ARG_FOLDER) { type = NavType.StringType; defaultValue = "" },
                navArgument(ARG_PROFILE) { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val ids = entry.arguments?.getString(ARG_SESSIONS).orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val folder = entry.arguments?.getString(ARG_FOLDER).orEmpty().ifBlank { null }
            val artifactsProfile = entry.arguments?.getString(ARG_PROFILE).orEmpty().ifBlank { null }
                ?: profile.orEmpty()
            ArtifactsScreen(
                connection = connection,
                profile = artifactsProfile,
                sessionIds = ids,
                chatFolder = folder,
                onBack = { nav.popBackStack() },
                onOpenFolder = { path -> nav.navigate(workspaceRoute(path, artifactsProfile)) },
            )
        }

    }
}

@Composable
private fun ChatRoute(
    viewModel: ChatViewModel,
    connection: ConduitConnection,
    nav: NavHostController,
    profile: String?,
    stored: String? = null,
    takesShare: Boolean = false,
) {
    // The chat on screen, so a push about it never interrupts it (iOS keeps
    // every remote push quiet while the app is in front).
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val resolvedIds by viewModel.resolvedIds.collectAsStateWithLifecycle()
    var chatStarted by remember { mutableStateOf(false) }
    LifecycleStartEffect(viewModel) {
        chatStarted = true
        onStopOrDispose {
            chatStarted = false
            VisibleChat.clear()
            (nav.context.applicationContext as? ConduitApp)?.chatOnScreenSync?.clear()
        }
    }
    LaunchedEffect(chatStarted, viewModel, loading, resolvedIds) {
        if (!chatStarted) return@LaunchedEffect
        val visibleIds = listOfNotNull(resolvedIds.live, resolvedIds.stored)
        VisibleChat.show(
            live = resolvedIds.live,
            stored = resolvedIds.stored,
            profile = viewModel.activeProfile,
        )
        // Clear delivered non-waiting notifications for this chat and tell the host it is on screen.
        (nav.context.applicationContext as? ConduitApp)?.let { app ->
            app.pushNotifier.clearForChat(viewModel.activeProfile, visibleIds)
            app.chatOnScreenSync.show(viewModel.activeProfile, visibleIds)
        }
    }
    // A Reply's words for THIS chat, taken once (iOS issue 3607): the effect
    // survives recomposition, and a chat another push named never sees them.
    val waitingReplies by ChatReplyHandoff.pending.collectAsStateWithLifecycle()
    LaunchedEffect(waitingReplies, viewModel, stored) {
        if (stored == null) return@LaunchedEffect
        val reply = ChatReplyHandoff.take(stored) ?: return@LaunchedEffect
        viewModel.sendNotificationReply(reply)
    }
    // A share's words and files go into this new chat's composer, once.
    val shared by ShareDraftBus.pending.collectAsStateWithLifecycle()
    LaunchedEffect(shared, loading, takesShare) {
        if (!takesShare || loading || shared == null) return@LaunchedEffect
        val draft = ShareDraftBus.take() ?: return@LaunchedEffect
        if (draft.text.isNotEmpty()) viewModel.onComposerChange(draft.text)
        draft.attachments.forEach { viewModel.addAttachment(it) }
        draft.problems.firstOrNull()?.let { viewModel.attachmentFailed(draft.problems.joinToString("\n")) }
    }
    // A call answered on the phone waits for THIS chat (one about another chat
    // never opens its voice here), taken once: a rotation or a recomposition
    // doesn't start it again.
    val waitingCalls by CallVoiceStart.pending.collectAsStateWithLifecycle()
    var answeredCall by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(waitingCalls, stored) {
        if (stored == null) return@LaunchedEffect
        CallVoiceStart.take(stored)?.let { answeredCall = it.callId }
    }
    if (loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else {
        ChatScreen(
            viewModel = viewModel,
            connection = connection,
            onBack = { nav.popBackStack() },
            onOpenChat = { stored, chatProfile ->
                nav.navigate(ChatStoredRoute.build(stored, chatProfile))
            },
            answeredCall = answeredCall,
            onOpenArtifacts = { ids, folder -> nav.navigate(artifactsRoute(ids, folder, profile)) },
        )
    }
}


/**
 * The stored id of the Bot Chat owning [profile]'s workstreams, opened the
 * way Bots Home opens it (`BotChatOpener` over this connection), or null
 * when no such bot/chat can be confirmed — a workstream tap then falls
 * back to the workstream's own chat and its resume chain (#145).
 */
internal suspend fun resolveBotChatForWorkstream(connection: ConduitConnection, profile: String?): String? {
    val name = profile?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val bot = try {
        connection.botRoster()?.bots?.firstOrNull { it.name == name }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    } ?: return null
    val gateway = object : BotChatGateway {
        override suspend fun find(profile: String) = connection.findBotChatSession(profile)
        override suspend fun create(profile: String) = connection.createBotChat(profile)
    }
    return try {
        BotChatOpener(gateway).open(bot).getOrNull()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}

/**
 * Cold-start route (#149): saved credentials land on Sessions, never on a
 * sign-in screen. A restored in-progress sign-in entry (back-stack saved
 * state) can still cover this destination after process death — it stays
 * escapable through [signInCanReturnToExistingSession].
 */
internal fun signInStartDestination(startSignedIn: Boolean): String =
    if (startSignedIn) ROUTE_SESSIONS else ROUTE_SIGNIN

/**
 * Whether the sign-in screen may offer returning to the existing session
 * (#149): a destination sits below it in the back stack (Add Dashboard,
 * a connect link while signed in), or it was restored alone while saved
 * credentials exist. Not when the saved sign-in itself was refused
 * ([isBadCredentials]) — Sessions sends the app straight back here — and
 * not on a first run or after a sign-out, where no credentials exist.
 */
internal fun signInCanReturnToExistingSession(
    previousRoute: String?,
    hasSavedCredentials: Boolean,
    isBadCredentials: Boolean,
): Boolean =
    previousRoute != null || (hasSavedCredentials && !isBadCredentials)

/**
 * The route a `conduit://session` link opens (#167), or null when that chat
 * is already the one on screen ([onScreenStored]), so a second tap or intent
 * does not stack a copy of it.
 */
internal fun sessionLinkRoute(link: ConduitSessionLink, onScreenStored: String?): String? =
    if (link.sessionId == onScreenStored) null else ChatStoredRoute.build(link.sessionId, link.profile)

/** Opens the waiting session link through [navigate], if it needs opening, and consumes it either way. */
internal fun openSessionLink(onScreenStored: String?, navigate: (String) -> Unit) {
    val link = SessionLinkBus.pending.value ?: return
    sessionLinkRoute(link, onScreenStored)?.let(navigate)
    SessionLinkBus.consume()
}

private fun pulseRoute(showSettings: Boolean = false): String =
    "pulse?$ARG_SETTINGS=$showSettings"

private fun workspaceRoute(path: String?, profile: String?): String =
    "workspace?$ARG_PATH=${Uri.encode(path.orEmpty())}&$ARG_PROFILE=${Uri.encode(profile.orEmpty())}"

/**
 * The Artifacts screen for a chat: its ids comma-joined (iOS reads a chat by
 * every id it's known by), and its folder for the Folder screen's way in.
 */
private fun artifactsRoute(sessionIds: List<String>, folder: String?, profile: String?): String =
    "artifacts?$ARG_SESSIONS=${Uri.encode(sessionIds.joinToString(","))}" +
        "&$ARG_FOLDER=${Uri.encode(folder.orEmpty())}&$ARG_PROFILE=${Uri.encode(profile.orEmpty())}"

private fun projectChatRoute(cwd: String, profile: String?): String =
    "project-chat?$ARG_CWD=${Uri.encode(cwd)}&$ARG_PROFILE=${Uri.encode(profile.orEmpty())}"

private const val ARG_SETTINGS = "settings"
private const val ARG_PATH = "path"
private const val ARG_SESSIONS = "sessions"
private const val ARG_FOLDER = "folder"

private const val ROUTE_SIGNIN = "signin"
private const val ROUTE_SESSIONS = "sessions"
private const val ROUTE_PROJECTS = "projects"
private const val ROUTE_PULSE = "pulse?$ARG_SETTINGS={$ARG_SETTINGS}"
private const val ROUTE_CHAT_STORED = ChatStoredRoute.PATTERN
private const val ROUTE_CHAT_NEW = "chat/new"
private const val ARG_STORED = ChatStoredRoute.ARG_STORED
private const val ARG_CWD = "cwd"
private const val ARG_PROFILE = ChatStoredRoute.ARG_PROFILE
private const val ROUTE_WORKSPACE = "workspace?$ARG_PATH={$ARG_PATH}&$ARG_PROFILE={$ARG_PROFILE}"
private const val ROUTE_ARTIFACTS = "artifacts?$ARG_SESSIONS={$ARG_SESSIONS}&$ARG_FOLDER={$ARG_FOLDER}&$ARG_PROFILE={$ARG_PROFILE}"
private const val ROUTE_CHAT_IN_FOLDER = "project-chat?$ARG_CWD={$ARG_CWD}&$ARG_PROFILE={$ARG_PROFILE}"
