package app.conduit.android.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.format.DateUtils
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import app.conduit.android.ConduitApp
import app.conduit.android.data.BotScreenApi
import app.conduit.android.data.BotScreenAvailability
import app.conduit.android.data.BotScreenKey
import app.conduit.android.data.BotScreenModel
import app.conduit.android.data.BotScreenPage
import app.conduit.android.data.BotScreenPageMessage
import app.conduit.android.data.BotScreenStatus
import app.conduit.android.data.BotScreenStream
import app.conduit.android.data.BotScreenStreamOpener
import app.conduit.android.data.BotScreenUiState
import app.conduit.android.data.BotScreenUse
import app.conduit.android.data.BotWorkRefresh
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.BotProfile
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Keeps [BotScreenModel] alive across configuration changes (such as rotating into
 * full-screen landscape) while clearing it on normal dismissal.
 */
internal class BotScreenViewModel : ViewModel() {
    private var key: Triple<String, String?, Int>? = null
    var model: BotScreenModel? = null
        private set

    fun obtain(
        profile: String,
        dashboardId: String?,
        connectionId: Int,
        api: BotScreenApi,
        opener: BotScreenStreamOpener,
        releaseScope: CoroutineScope,
    ): BotScreenModel {
        val nextKey = Triple(profile, dashboardId, connectionId)
        val existing = model
        if (existing != null && key == nextKey) return existing
        existing?.close(reconnecting = key?.first == profile && key?.second == dashboardId)
        return BotScreenModel(profile, api, opener, viewModelScope, releaseScope, dashboardId = dashboardId).also {
            key = nextKey
            model = it
        }
    }

    fun clearIfMatches(target: BotScreenModel) {
        if (model === target) {
            model = null
            key = null
        }
    }
}

/**
 * A bot's screen (iOS `BotScreenSheet`): watch the headless desktop the bot's computer use and
 * browser act on, install host packages with a live log and sudo prompt, switch sandbox images,
 * see which chat is using the screen, pinch to zoom and pan, enter rotatable full-screen mode,
 * take over for a sign-in or CAPTCHA, and hand back reliably.
 */
@Composable
fun BotScreenScreen(
    connection: ConduitConnection,
    bot: BotProfile,
    onBack: () -> Unit,
    botWorkStore: BotWorkStore? = null,
    chatSessionIds: Set<String> = emptySet(),
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val app = context.applicationContext as? ConduitApp
    val scope = rememberCoroutineScope()
    val api = remember(connection) { connection.botScreenApi() }
    val opener = remember(connection) { connection.botScreenOpener() }
    val releaseScope = remember(app, scope) { app?.appScope ?: scope }
    val dashboardId = remember(app, connection) {
        runCatching { app?.dashboardRegistry?.activeId()?.takeIf { it.isNotBlank() } }.getOrNull()
    }

    val vm: BotScreenViewModel? = if (LocalViewModelStoreOwner.current != null) viewModel(key = "bot-screen-${bot.name}") else null
    val model = remember(bot.name, dashboardId, connection, api, opener, vm) {
        if (api == null || opener == null) null
        else vm?.obtain(bot.name, dashboardId, System.identityHashCode(connection), api, opener, releaseScope)
            ?: BotScreenModel(bot.name, api, opener, scope, releaseScope, dashboardId = dashboardId)
    }

    var confirmsStop by rememberSaveable(bot.name) { mutableStateOf(false) }
    var showsFullScreen by rememberSaveable(bot.name) { mutableStateOf(false) }
    var typed by remember(bot.name) { mutableStateOf("") }
    var typesSecret by rememberSaveable(bot.name) { mutableStateOf(true) }
    val owner = LocalLifecycleOwner.current

    BackHandler(enabled = !showsFullScreen, onBack = onBack)
    if (model == null) {
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(16.dp)) {
            ScreenHeader(bot.displayLabel, onBack)
            Text(tr("Not connected to Hermes."), color = ConduitColors.TextSecondary)
        }
        return
    }
    val state by model.state.collectAsStateWithLifecycle()
    val screenUse = botWorkStore?.state?.collectAsStateWithLifecycle()?.value?.snapshot(bot.name)?.screen

    LaunchedEffect(botWorkStore, bot.name) {
        val store = botWorkStore ?: return@LaunchedEffect
        while (true) {
            store.refresh(bot.name)
            val snapshot = store.state.value.snapshot(bot.name)
            if (snapshot?.isOn == false) return@LaunchedEffect
            delay(BotWorkRefresh.intervalMs(snapshot))
        }
    }
    LaunchedEffect(model) { model.load() }
    val isRunning = state.status?.isRunning == true
    LaunchedEffect(isRunning) { if (!isRunning) showsFullScreen = false }

    DisposableEffect(owner, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> if (activity?.isChangingConfigurations != true) model.backgrounded()
                Lifecycle.Event.ON_START -> if (model.foregrounded()) scope.launch { model.load() }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            val rotating = activity?.isChangingConfigurations == true
            model.close(reconnecting = rotating)
            if (!rotating) vm?.clearIfMatches(model)
        }
    }

    val movableViewer = remember(model, bot.displayLabel) {
        movableContentOf { currentState: BotScreenUiState, mod: Modifier ->
            ScreenViewerFrame(
                model = model,
                state = currentState,
                botLabel = bot.displayLabel,
                modifier = mod,
            )
        }
    }

    val typeBarSlot: @Composable (Boolean) -> Unit = { showSpacer ->
        TypeBar(
            model = model,
            typed = typed,
            onTypedChange = { typed = it },
            secret = typesSecret,
            onToggleSecret = { typesSecret = !typesSecret },
            showSpacer = showSpacer,
        )
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().padding(horizontal = 16.dp)) {
            ScreenHeader(bot.displayLabel, onBack)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (val availability = state.availability) {
                    BotScreenAvailability.Loading -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    BotScreenAvailability.Unsupported -> Message(
                        tr("No screen on this host"),
                        tr("A bot's screen needs Hermes on a Linux host and a recent Hermes."),
                    )
                    is BotScreenAvailability.Failed -> {
                        Message(tr("Couldn't read the screen"), availability.message)
                        TextButton(onClick = { scope.launch { model.load() } }) { Text(tr("Try Again")) }
                    }
                    BotScreenAvailability.Available -> when (val status = state.status) {
                        null -> Unit
                        else -> when {
                            state.isInstalling || state.installLog.isNotEmpty() -> InstallProgress(
                                status = status,
                                state = state,
                                onAnswerSudo = { pwd -> scope.launch { model.answerSudo(pwd) } },
                                onContinue = { scope.launch { model.continueAfterInstall() } },
                            )
                            status.imageSwitch != null -> ImageSwitchCard(
                                image = status.imageSwitch,
                                busy = state.busy,
                                onApprove = { scope.launch { model.switchImage(approve = true) } },
                                onKeep = { scope.launch { model.switchImage(approve = false) } },
                            )
                            !status.isInstalled -> InstallCard(status, state.busy) { scope.launch { model.install() } }
                            !status.isRunning -> OffCard(status.blocker, state.busy, screenUse, chatSessionIds) { scope.launch { model.start() } }
                            else -> LiveView(
                                model = model,
                                state = state,
                                aspectRatio = status.aspectRatio,
                                botLabel = bot.displayLabel,
                                screenUse = screenUse,
                                chatSessionIds = chatSessionIds,
                                showsFullScreen = showsFullScreen,
                                viewer = { mod -> movableViewer(state, mod) },
                                onOpenFullScreen = { showsFullScreen = true },
                                onStop = { confirmsStop = true },
                                typeBar = typeBarSlot,
                            )
                        }
                    }
                }
                state.error?.let {
                    Text(
                        it,
                        color = ConduitColors.Destructive,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.clickable { model.dismissError() },
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        val runningStatus = state.status
        if (showsFullScreen && runningStatus != null && runningStatus.isRunning) {
            BotScreenFullScreenOverlay(
                model = model,
                state = state,
                aspectRatio = runningStatus.aspectRatio,
                botName = bot.name,
                viewer = { mod -> movableViewer(state, mod) },
                typeBar = typeBarSlot,
                onExit = { showsFullScreen = false },
            )
        }
    }

    if (confirmsStop) {
        AlertDialog(
            onDismissRequest = { confirmsStop = false },
            title = { Text(tr("Stop the screen?")) },
            text = { Text(tr("The bot's open windows close. It starts again the next time it's needed.")) },
            confirmButton = {
                TextButton(onClick = { confirmsStop = false; scope.launch { model.stop() } }) {
                    Text(tr("Stop Screen"), color = ConduitColors.Destructive)
                }
            },
            dismissButton = { TextButton(onClick = { confirmsStop = false }) { Text(tr("Cancel")) } },
        )
    }
}

private fun Modifier.borderedBox(fill: Color, radius: Dp = 10.dp): Modifier {
    val shape = RoundedCornerShape(radius)
    return clip(shape).background(fill).border(0.5.dp, ConduitColors.CardStroke, shape)
}

@Composable
private fun ScreenHeader(botLabel: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
            Icon(ConduitIcons.ChevronBack, tr("Back"), tint = ConduitColors.TextPrimary, modifier = Modifier.size(20.dp))
        }
        Text(trf("%s's Screen", botLabel), color = ConduitColors.TextPrimary, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun Message(title: String, detail: String, icon: ImageVector? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) Icon(icon, contentDescription = null, tint = ConduitColors.TextPrimary, modifier = Modifier.size(20.dp))
            Text(title, color = ConduitColors.TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
        }
        Text(detail, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun InstallCard(status: BotScreenStatus, busy: Boolean, onInstall: () -> Unit) {
    Message(
        title = tr("The screen isn't set up on this host yet"),
        detail = tr("Installing adds a small desktop and its packages on the Hermes host (about 1 GB of disk). Hermes asks for the host's password if it needs one."),
        icon = ConduitIcons.Desktop,
    )
    if (status.missing.isNotEmpty()) {
        Text(status.missing.joinToString(", "), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium)
    }
    ScreenButton(
        text = tr("Install on Host"),
        icon = ConduitIcons.ArrowDownCircle,
        enabled = !busy && status.installCommand != null,
        onClick = onInstall,
    )
    val command = status.installCommand
    if (command == null) {
        Text(tr("This host has no package manager Hermes knows (apt, dnf or pacman)."), color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall)
    } else {
        CommandBox(command)
    }
}

@Composable
private fun InstallProgress(
    status: BotScreenStatus,
    state: BotScreenUiState,
    onAnswerSudo: (String) -> Unit,
    onContinue: () -> Unit,
) {
    // Transient remember keyed by sudoRequestId: cleared automatically on new/cancelled requests, never saved to state.
    var sudoPassword by remember(state.sudoRequestId) { mutableStateOf("") }
    fun submitSudo() {
        val pwd = sudoPassword
        sudoPassword = ""
        if (pwd.isNotEmpty()) onAnswerSudo(pwd)
    }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (state.isInstalling) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ConduitColors.Accent)
        Text(
            if (state.isInstalling) tr("Installing on the host…") else tr("Install finished"),
            color = ConduitColors.TextPrimary,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleMedium,
        )
    }

    if (state.sudoRequestId != null) {
        Column(Modifier.fillMaxWidth().borderedBox(ConduitColors.Surface, 12.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("The host's sudo password"), color = ConduitColors.TextPrimary, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
            Text(tr("It goes to the Hermes host only, for this install, and isn't kept."), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ScreenTextField(
                    value = sudoPassword,
                    onValueChange = { sudoPassword = it },
                    placeholder = tr("Password"),
                    secret = true,
                    onSend = ::submitSudo,
                    modifier = Modifier.weight(1f),
                )
                ScreenButton(text = tr("Send"), enabled = sudoPassword.isNotEmpty(), fullWidth = false, onClick = ::submitSudo)
            }
            TextButton(onClick = { sudoPassword = ""; onAnswerSudo("") }) {
                Text(tr("Cancel Install"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(state.installLog.size) {
        if (state.installLog.isNotEmpty()) listState.animateScrollToItem(state.installLog.lastIndex)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth().height(220.dp).borderedBox(ConduitColors.CardFill).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(state.installLog) { _, line ->
            Text(line, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        }
    }

    if (!state.isInstalling) {
        ScreenButton(text = tr("Continue"), enabled = true, fullWidth = false, onClick = onContinue)
        if (!status.isInstalled && status.installCommand != null) CommandBox(status.installCommand)
    }
}

@Composable
private fun CommandBox(command: String) {
    val context = LocalContext.current
    val view = LocalView.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("Or run this on the host:"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium)
        Row(Modifier.fillMaxWidth().borderedBox(ConduitColors.CardFill).padding(10.dp), verticalAlignment = Alignment.Top) {
            SelectionContainer(Modifier.weight(1f)) {
                Text(command, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            }
            IconButton(
                onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("command", command))
                    Haptics.success(view)
                },
                modifier = Modifier.size(44.dp),
            ) {
                Icon(ConduitIcons.Copy, tr("Copy Command"), tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ImageSwitchCard(image: BotScreenStatus.ImageSwitch, busy: Boolean, onApprove: () -> Unit, onKeep: () -> Unit) {
    Message(
        title = tr("The bot's sandbox needs the desktop image"),
        detail = trf(
            "Its sandbox runs %s. The screen needs %s. Switching keeps its files; packages installed inside it come back on use.",
            image.current,
            image.target,
        ),
        icon = ConduitIcons.PackageBox,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        ScreenButton(text = tr("Switch Image"), enabled = !busy, fullWidth = false, onClick = onApprove)
        ScreenButton(text = tr("Keep Current Image"), enabled = !busy, fill = null, fullWidth = false, onClick = onKeep)
    }
}

@Composable
private fun OffCard(blocker: String?, busy: Boolean, screenUse: BotScreenUse?, chatSessionIds: Set<String>, onStart: () -> Unit) {
    Message(
        title = tr("The screen is off"),
        detail = tr("It starts when you start it here, and stops after a while nobody uses it."),
        icon = ConduitIcons.Desktop,
    )
    if (blocker != null) Text(blocker, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall)
    else ScreenButton(text = tr("Start Screen"), icon = ConduitIcons.Play, enabled = !busy, onClick = onStart)
    UseLine(screenUse, chatSessionIds)
}

@Composable
private fun ControlChip(state: BotScreenUiState, botLabel: String) {
    val (dotColor, label) = when {
        state.iHold -> ConduitColors.Destructive to tr("You're in control")
        state.someoneElseHolds -> ConduitColors.Attention to tr("Someone else is in control")
        else -> ConduitColors.Success to trf("%s is in control", botLabel)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Text(label, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun UseLine(screenUse: BotScreenUse?, chatSessionIds: Set<String>) {
    val line = remember(screenUse, chatSessionIds) {
        val controlling = screenUse?.controlling
        val last = screenUse?.last
        when {
            controlling != null -> BotScreenUse.controllingLine(controlling, chatSessionIds)
            last?.at != null -> {
                val relative = DateUtils.getRelativeTimeSpanString(
                    (last.at * 1000).toLong(),
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS,
                    DateUtils.FORMAT_ABBREV_RELATIVE,
                ).toString()
                trf("Nobody is using it now. Last used by %s, %s.", BotScreenUse.name(last, chatSessionIds), relative)
            }
            else -> null
        }
    }
    if (line != null) Text(line, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun LiveView(
    model: BotScreenModel,
    state: BotScreenUiState,
    aspectRatio: Float,
    botLabel: String,
    screenUse: BotScreenUse?,
    chatSessionIds: Set<String>,
    showsFullScreen: Boolean,
    viewer: @Composable (Modifier) -> Unit,
    onOpenFullScreen: () -> Unit,
    onStop: () -> Unit,
    typeBar: @Composable (showSpacer: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    var moreOpen by remember { mutableStateOf(false) }
    val live = !state.busy && state.stream == BotScreenStream.Live

    ControlChip(state, botLabel)

    if (showsFullScreen) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 120.dp).borderedBox(ConduitColors.CardFill),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(ConduitIcons.Expand, contentDescription = null, tint = ConduitColors.TextSecondary, modifier = Modifier.size(18.dp))
            Text(tr("Showing in full screen"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        viewer(Modifier.fillMaxWidth().aspectRatio(aspectRatio))
        Text(
            tr("Pinch to zoom in. Drag with two fingers to look around."),
            color = ConduitColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
    }

    UseLine(screenUse, chatSessionIds)

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        ScreenButton(
            text = if (state.iHold) tr("Hand Back") else tr("Take Over"),
            icon = if (state.iHold) ConduitIcons.HandBack else ConduitIcons.HandTap,
            enabled = if (state.iHold) !state.busy else live,
            fill = if (state.iHold) ConduitColors.Accent else ConduitColors.Destructive,
            modifier = Modifier.weight(1f),
            onClick = {
                Haptics.tap(view)
                scope.launch { if (state.iHold) model.handBack() else model.takeOver() }
            },
        )
        IconButton(onClick = onOpenFullScreen, enabled = live, modifier = Modifier.size(44.dp)) {
            Icon(ConduitIcons.Expand, tr("Full Screen"), tint = ConduitColors.TextPrimary.copy(alpha = if (live) 1f else 0.4f), modifier = Modifier.size(20.dp))
        }
        Box {
            IconButton(onClick = { moreOpen = true }, enabled = !state.busy, modifier = Modifier.size(44.dp)) {
                Icon(
                    ConduitIcons.EllipsisCircle,
                    tr("More"),
                    tint = ConduitColors.TextPrimary.copy(alpha = if (!state.busy) 1f else 0.4f),
                    modifier = Modifier.size(22.dp),
                )
            }
            ConduitDropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                if (state.someoneElseHolds) {
                    DropdownMenuItem(
                        text = { Text(tr("Hand Back for Them")) },
                        onClick = { moreOpen = false; scope.launch { model.handBack(force = true) } },
                    )
                }
                DropdownMenuItem(
                    text = { Text(tr("Stop Screen"), color = ConduitColors.Destructive) },
                    onClick = { moreOpen = false; onStop() },
                )
            }
        }
    }

    if (state.iHold && !showsFullScreen) typeBar(true)
}

@Composable
private fun ScreenViewerFrame(
    model: BotScreenModel,
    state: BotScreenUiState,
    botLabel: String,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var isZoomed by remember(model) { mutableStateOf(false) }
    var resetZoom by remember(model) { mutableIntStateOf(0) }
    var webViewKey by remember(model) { mutableIntStateOf(0) }
    var rendererCrashed by remember(model) { mutableStateOf(false) }
    val cornerRadius = 10.dp
    val cornerRadiusPx = with(LocalDensity.current) { cornerRadius.toPx() }
    val screenLabel = trf("%s's Screen", botLabel)

    // Native ViewOutlineProvider inside BotScreenZoomContainer handles rounded clipping
    // so Compose doesn't force an offscreen graphicsLayer clip over the hardware WebView.
    Box(
        modifier.background(Color.Black, RoundedCornerShape(cornerRadius)).semantics { contentDescription = screenLabel },
        contentAlignment = Alignment.Center,
    ) {
        key(webViewKey) {
            BotScreenWebView(
                model = model,
                oneFingerPans = !state.iHold,
                resetZoom = resetZoom,
                cornerRadiusPx = cornerRadiusPx,
                onZoomChanged = { isZoomed = it },
                onRenderProcessGone = { rendererCrashed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (state.iHold) {
            Box(Modifier.fillMaxSize().border(3.dp, ConduitColors.Destructive, RoundedCornerShape(cornerRadius)))
        }
        when (val stream = state.stream) {
            BotScreenStream.Idle, BotScreenStream.Connecting -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.White)
            is BotScreenStream.Lost -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(14.dp),
            ) {
                Text(stream.reason, color = Color.White, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                ScreenButton(text = tr("Reconnect"), enabled = true, fullWidth = false) {
                    if (rendererCrashed) {
                        rendererCrashed = false
                        isZoomed = false
                        model.detach()
                        webViewKey++
                    } else {
                        scope.launch { model.attach() }
                    }
                }
            }
            BotScreenStream.Live -> Unit
        }
        if (isZoomed) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(44.dp)
                    .clickable { resetZoom++ }
                    .semantics { contentDescription = tr("Show Whole Screen") },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                    Icon(ConduitIcons.Collapse, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@SuppressLint("SourceLockedOrientationActivity")
@Composable
private fun BotScreenFullScreenOverlay(
    model: BotScreenModel,
    state: BotScreenUiState,
    aspectRatio: Float,
    botName: String,
    viewer: @Composable (Modifier) -> Unit,
    typeBar: @Composable (showSpacer: Boolean) -> Unit,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = remember(context) { context.findActivity() }
    val isPhone = LocalConfiguration.current.smallestScreenWidthDp < 600
    var savedOrientation by rememberSaveable(botName) { mutableStateOf<Int?>(null) }
    var fullScreenTyping by rememberSaveable(botName) { mutableStateOf(false) }

    LaunchedEffect(state.iHold) { if (!state.iHold) fullScreenTyping = false }
    BackHandler(onBack = onExit)

    DisposableEffect(view, activity, isPhone) {
        val window = (view.parent as? DialogWindowProvider)?.window ?: activity?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())

        if (isPhone && activity != null && savedOrientation == null) {
            savedOrientation = activity.requestedOrientation
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                savedOrientation?.let { prev -> activity?.requestedOrientation = prev }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth > maxHeight
            val controls: @Composable () -> Unit = {
                FullScreenControls(model, state, wide, fullScreenTyping, { fullScreenTyping = !fullScreenTyping }, onExit)
            }
            if (wide) {
                Row(Modifier.fillMaxSize().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.Center) { viewer(Modifier.aspectRatio(aspectRatio)) }
                    controls()
                }
            } else {
                Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { viewer(Modifier.aspectRatio(aspectRatio)) }
                    controls()
                }
            }
        }
        if (fullScreenTyping && state.iHold) {
            Column(Modifier.fillMaxWidth().background(ConduitColors.Surface).padding(12.dp)) { typeBar(false) }
        }
    }
}

@Composable
private fun FullScreenControls(
    model: BotScreenModel,
    state: BotScreenUiState,
    wide: Boolean,
    fullScreenTyping: Boolean,
    onToggleTyping: () -> Unit,
    onExit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val buttons: @Composable () -> Unit = {
        FullScreenCircleButton(tr("Exit Full Screen"), ConduitIcons.Xmark, onClick = onExit)
        if (state.iHold) {
            FullScreenCircleButton(tr("Hand Back"), ConduitIcons.HandBack, enabled = !state.busy, tint = ConduitColors.Destructive) {
                Haptics.tap(view)
                scope.launch { model.handBack() }
            }
            FullScreenCircleButton(
                label = if (fullScreenTyping) tr("Hide Keyboard") else tr("Type on the screen"),
                icon = ConduitIcons.Keyboard,
                enabled = !state.busy,
                selected = fullScreenTyping,
                onClick = onToggleTyping,
            )
        } else {
            FullScreenCircleButton(tr("Take Over"), ConduitIcons.HandTap, enabled = !state.busy && state.stream == BotScreenStream.Live) {
                Haptics.tap(view)
                scope.launch { model.takeOver() }
            }
        }
    }
    if (wide) Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) { buttons() }
    else Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) { buttons() }
}

@Composable
private fun FullScreenCircleButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    tint: Color? = null,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val alpha = if (enabled) 1f else 0.45f
    val bg = when {
        selected -> Color.White.copy(alpha = alpha)
        tint != null -> tint.copy(alpha = alpha)
        else -> Color.White.copy(alpha = 0.18f * alpha)
    }
    val fg = (if (selected) Color.Black else Color.White).copy(alpha = alpha)
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(bg).clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun ScreenButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    fill: Color? = ConduitColors.Accent,
    fullWidth: Boolean = true,
    onClick: () -> Unit,
) {
    val alpha = if (enabled) 1f else 0.45f
    val contentColor = (if (fill != null) ConduitColors.markColorOn(fill) else ConduitColors.Accent).copy(alpha = alpha)
    val surface = if (fill != null) {
        Modifier.clip(RoundedCornerShape(12.dp)).background(fill.copy(alpha = alpha))
    } else {
        Modifier.borderedBox(ConduitColors.Surface, 12.dp)
    }
    Row(
        modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = 44.dp)
            .then(surface)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (fill != null) 16.dp else 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(18.dp))
        Text(text, color = contentColor, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ScreenTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    secret: Boolean,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.borderedBox(ConduitColors.ComposerSurface, 12.dp).padding(horizontal = 12.dp, vertical = 10.dp)) {
        if (value.isEmpty()) Text(placeholder, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                imeAction = ImeAction.Send,
            ),
            keyboardActions = KeyboardActions(onSend = { if (value.isNotEmpty()) onSend() }),
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
            cursorBrush = SolidColor(ConduitColors.Accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Typing on the screen (iOS type bar): hidden by default; plus Return, Tab, Delete, Esc. */
@Composable
private fun TypeBar(
    model: BotScreenModel,
    typed: String,
    onTypedChange: (String) -> Unit,
    secret: Boolean,
    onToggleSecret: () -> Unit,
    showSpacer: Boolean = true,
) {
    fun sendTyped() {
        val text = typed
        onTypedChange("")
        if (text.isNotEmpty()) model.type(text)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScreenTextField(
                value = typed,
                onValueChange = onTypedChange,
                placeholder = tr("Type on the screen"),
                secret = secret,
                onSend = ::sendTyped,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onToggleSecret, modifier = Modifier.size(44.dp)) {
                Icon(
                    if (secret) ConduitIcons.Eye else ConduitIcons.EyeOff,
                    contentDescription = if (secret) tr("Show Typing") else tr("Hide Typing"),
                    tint = ConduitColors.Accent,
                    modifier = Modifier.size(20.dp),
                )
            }
            ScreenButton(text = tr("Send"), enabled = typed.isNotEmpty(), fill = null, fullWidth = false, onClick = ::sendTyped)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            listOf(
                BotScreenKey.Enter to tr("Return"),
                BotScreenKey.Tab to tr("Tab"),
                BotScreenKey.Backspace to tr("Delete"),
                BotScreenKey.Escape to tr("Esc"),
            ).forEach { (key, label) ->
                ScreenButton(label, enabled = true, fill = null, modifier = Modifier.weight(1f)) { model.press(key) }
            }
        }
        Text(
            tr("Tap the screen to click. What you type in this bar lands as you typed it, whatever your keyboard's layout."),
            color = ConduitColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
        if (showSpacer) Spacer(Modifier.height(12.dp))
    }
}

/**
 * The page that draws the screen: the bundled noVNC viewer inside [BotScreenZoomContainer],
 * with the iOS message-handler shim and Android WebView WebCodecs guard injected into `<head>`.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BotScreenWebView(
    model: BotScreenModel,
    oneFingerPans: Boolean,
    resetZoom: Int,
    cornerRadiusPx: Float,
    onZoomChanged: (Boolean) -> Unit,
    onRenderProcessGone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val page = remember(model) { WebBotScreenPage(model, scope) }
    var lastResetZoom by remember(page) { mutableIntStateOf(resetZoom) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val webView = WebView(ctx).apply {
                // Opaque black matches the screen frame and avoids transparent-WebView blanking inside Dialogs.
                setBackgroundColor(android.graphics.Color.BLACK)
                isHorizontalScrollBarEnabled = false
                isVerticalScrollBarEnabled = false
                settings.apply {
                    javaScriptEnabled = true
                    blockNetworkLoads = true
                    loadsImagesAutomatically = true
                    allowFileAccess = false
                    allowContentAccess = false
                    domStorageEnabled = false
                    setSupportZoom(false)
                    builtInZoomControls = false
                    useWideViewPort = false
                    loadWithOverviewMode = false
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?) = false
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            Log.w(TAG, "viewer JS error line ${consoleMessage.lineNumber()}: ${consoleMessage.message()}")
                        }
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        onRenderProcessGone()
                        page.renderProcessGone()
                        return true
                    }
                }
                addJavascriptInterface(page, JS_BRIDGE_NAME)
                page.webView = this
                onResume()
                val raw = ctx.assets.open("botscreen/viewer.html").bufferedReader().use { it.readText() }
                loadDataWithBaseURL("https://conduit.invalid/", buildBotScreenHtml(raw), "text/html", "utf-8", null)
            }
            BotScreenZoomContainer(ctx, webView)
        },
        update = { container ->
            container.oneFingerPans = oneFingerPans
            container.setCornerRadiusPx(cornerRadiusPx)
            container.onZoomChanged = onZoomChanged
            if (lastResetZoom != resetZoom) {
                lastResetZoom = resetZoom
                container.resetZoom()
            }
        },
        onRelease = { container ->
            val view = container.webView
            page.gone()
            container.onZoomChanged = null
            container.removeView(view)
            view.removeJavascriptInterface(JS_BRIDGE_NAME)
            view.stopLoading()
            view.destroy()
        },
    )
}

/**
 * Injects the Android message-handler shim and disables `window.VideoDecoder` before noVNC's
 * module script runs its top-level H.264 probe, keeping `viewer.html` byte-for-byte identical to iOS.
 */
internal fun buildBotScreenHtml(rawHtml: String): String =
    rawHtml.replaceFirst("<head>", "<head><script>$BOT_SCREEN_SHIM</script>")

private const val TAG = "BotScreen"
private const val JS_BRIDGE_NAME = "ConduitBotScreen"
private val mainHandler = Handler(Looper.getMainLooper())

internal const val BOT_SCREEN_SHIM =
    "window.webkit={messageHandlers:{screen:{postMessage:function(o){$JS_BRIDGE_NAME.post(JSON.stringify(o));}}}};" +
        "try{delete window.VideoDecoder;}catch(e){}" +
        "if(typeof window.VideoDecoder==='function'){try{window.VideoDecoder.isConfigSupported=function(){return Promise.resolve({supported:false});};}catch(e){}}"

internal class WebBotScreenPage(
    private val model: BotScreenModel,
    private val scope: CoroutineScope,
    private val postToMain: (Runnable) -> Unit = { mainHandler.post(it) },
    private val evalJs: (WebView, String) -> Unit = { view, script -> view.evaluateJavascript(script, null) },
) : BotScreenPage {
    @Volatile var webView: WebView? = null
    @Volatile private var ready = false
    @Volatile private var gone = false

    fun gone(crashed: Boolean = false) {
        gone = true
        ready = false
        if (crashed) model.pageRenderProcessGone(this) else model.pageGone(this)
        webView = null
    }

    fun renderProcessGone() = gone(crashed = true)

    /** Called by the page on WebView's JavaBridge thread. */
    @JavascriptInterface
    fun post(json: String) {
        val message = try {
            BotScreenPageMessage.parse(Json.parseToJsonElement(json) as JsonObject)
        } catch (_: Exception) {
            null
        } ?: return
        postToMain(Runnable { if (!gone) received(message) })
    }

    private fun received(message: BotScreenPageMessage) {
        when (message) {
            BotScreenPageMessage.Ready -> {
                ready = true
                scope.launch { if (!gone) model.pageReady(this@WebBotScreenPage) }
            }
            is BotScreenPageMessage.Send -> model.pageSent(message.base64, message.stream)
            is BotScreenPageMessage.Connected -> model.pageConnected(message.stream)
            is BotScreenPageMessage.Close -> model.pageClosedStream(message.stream)
            is BotScreenPageMessage.Failed -> model.pageFailed(message.reason, message.stream)
            is BotScreenPageMessage.Disconnected -> Unit
        }
    }

    private fun call(script: String) {
        postToMain(Runnable { if (!gone && ready) webView?.let { evalJs(it, script) } })
    }

    override fun startStream(viewOnly: Boolean, tag: Int) = call("conduitScreen.start({viewOnly: $viewOnly, stream: $tag})")
    override fun streamOpened() = call("conduitScreen.opened()")
    override fun streamData(base64: String) = call("conduitScreen.data('$base64')")
    override fun streamClosed(code: Int) = call("conduitScreen.closed($code, '')")
    override fun stopStream() = call("conduitScreen.stop()")
    override fun setViewOnly(viewOnly: Boolean) = call("conduitScreen.setViewOnly($viewOnly)")
    override fun sendKeysyms(keysyms: List<Int>) = call("conduitScreen.keysyms([${keysyms.joinToString(",")}])")
}
