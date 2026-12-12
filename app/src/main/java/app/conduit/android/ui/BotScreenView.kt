package app.conduit.android.ui

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.BotScreenAvailability
import app.conduit.android.data.BotScreenKey
import app.conduit.android.data.BotScreenModel
import app.conduit.android.data.BotScreenPage
import app.conduit.android.data.BotScreenPageMessage
import app.conduit.android.data.BotScreenStream
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.BotProfile
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * A bot's screen (iOS `BotScreenSheet`): watch the headless desktop the bot's computer use and
 * browser act on, take it over for a sign-in or a CAPTCHA, hand it back. The noVNC viewer page
 * draws; [BotScreenModel] owns the stream. Not built yet: the in-app install with its sudo
 * password, the sandbox image switch, "who is using it", pinch zoom, full screen.
 */
@Composable
fun BotScreenScreen(connection: ConduitConnection, bot: BotProfile, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val api = remember(connection) { connection.botScreenApi() }
    val opener = remember(connection) { connection.botScreenOpener() }
    val model = remember(bot.name, api, opener) {
        if (api == null || opener == null) null else BotScreenModel(bot.name, api, opener, scope)
    }
    var confirmsStop by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current

    BackHandler(onBack = onBack)
    if (model == null) {
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(16.dp)) {
            ScreenHeader(bot, onBack)
            Text(tr("Not connected to Hermes."), color = ConduitColors.TextSecondary)
        }
        return
    }
    val state by model.state.collectAsStateWithLifecycle()

    LaunchedEffect(model) { model.load() }
    // In the background nothing watches the screen: a takeover is handed back and the stream closes
    // (WebView pauses the page), then the read after the return watches again.
    DisposableEffect(owner, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> model.backgrounded()
                Lifecycle.Event.ON_START -> { model.foregrounded(); scope.launch { model.load() } }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            model.close()
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().padding(horizontal = 16.dp)) {
        ScreenHeader(bot, onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (val availability = state.availability) {
                BotScreenAvailability.Loading -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                BotScreenAvailability.Unsupported -> Message(
                    tr("No screen on this host"),
                    tr("A bot's screen needs Hermes on a Linux host and a recent Hermes."),
                )
                is BotScreenAvailability.Failed -> {
                    Message(tr("Couldn't read the screen"), availability.message)
                    TextButton(onClick = { scope.launch { model.load() } }) { Text(tr("Try Again")) }
                }
                BotScreenAvailability.Available -> {
                    val status = state.status
                    when {
                        status == null -> Unit
                        !status.isInstalled -> Install(status.installCommand, status.missing)
                        !status.isRunning -> Off(status.blocker, state.busy) { scope.launch { model.start() } }
                        else -> Live(model, state, bot, onStop = { confirmsStop = true })
                    }
                }
            }
            state.error?.let {
                Text(it, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall, modifier = Modifier.clickable { model.dismissError() })
            }
        }
    }

    if (confirmsStop) {
        AlertDialog(
            onDismissRequest = { confirmsStop = false },
            title = { Text(tr("Stop the screen?")) },
            text = { Text(tr("The bot's open windows close. It starts again the next time it's needed.")) },
            confirmButton = {
                TextButton(onClick = { confirmsStop = false; scope.launch { model.stop() } }) {
                    Text(tr("Stop Screen"), color = ConduitColors.Attention)
                }
            },
            dismissButton = { TextButton(onClick = { confirmsStop = false }) { Text(tr("Cancel")) } },
        )
    }
}

@Composable
private fun ScreenHeader(bot: BotProfile, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
            Icon(ConduitIcons.ChevronBack, tr("Back"), tint = ConduitColors.TextPrimary, modifier = Modifier.size(20.dp))
        }
        Text(trf("%s's Screen", bot.displayLabel), color = ConduitColors.TextPrimary, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun Message(title: String, detail: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = ConduitColors.TextPrimary, fontWeight = FontWeight.SemiBold)
        Text(detail, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The screen isn't set up on the host: what's missing and the command to type there (iOS install card, without the in-app install). */
@Composable
private fun Install(command: String?, missing: List<String>) {
    Message(
        tr("The screen isn't set up on this host yet"),
        tr("Installing adds a small desktop and its packages on the Hermes host (about 1 GB of disk). Hermes asks for the host's password if it needs one."),
    )
    if (missing.isNotEmpty()) Text(missing.joinToString(", "), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium)
    if (command == null) {
        Text(tr("This host has no package manager Hermes knows (apt, dnf or pacman)."), color = ConduitColors.Attention)
    } else {
        Text(tr("Or run this on the host:"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium)
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ConduitColors.Surface).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(command, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Text(
                tr("Copy Command"), color = ConduitColors.Accent, style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.clickable { clipboard.setText(androidx.compose.ui.text.AnnotatedString(command)) }.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun Off(blocker: String?, busy: Boolean, onStart: () -> Unit) {
    Message(tr("The screen is off"), tr("It starts when you start it here, and stops after a while nobody uses it."))
    if (blocker != null) {
        Text(blocker, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall)
    } else {
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(ConduitColors.Accent.copy(alpha = if (busy) 0.4f else 1f))
                .clickable(enabled = !busy, onClick = onStart).padding(vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) { Text(tr("Start Screen"), color = Color.White, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun Live(model: BotScreenModel, state: app.conduit.android.data.BotScreenUiState, bot: BotProfile, onStop: () -> Unit) {
    val scope = rememberCoroutineScope()
    val status = state.status ?: return
    Box(
        Modifier.fillMaxWidth().aspectRatio(status.aspectRatio).clip(RoundedCornerShape(12.dp)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        BotScreenWebView(model, Modifier.fillMaxSize())
        when (val stream = state.stream) {
            // Idle waits for the page like Connecting does (iOS shows its spinner for both):
            // a plain black box here reads as a broken screen with nothing to retry.
            BotScreenStream.Idle, BotScreenStream.Connecting -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.White)
            is BotScreenStream.Lost -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.background(Color(0xAA000000)).padding(12.dp)) {
                Text(stream.reason, color = Color.White, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { scope.launch { model.attach() } }) { Text(tr("Reconnect")) }
            }
            else -> Unit
        }
    }
    // Who holds it (iOS lease caption).
    Text(
        when {
            state.iHold -> tr("You're in control")
            state.someoneElseHolds -> tr("Someone else is in control")
            else -> trf("%s is in control", bot.displayLabel)
        },
        color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelLarge,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        if (state.iHold) {
            ActionButton(tr("Hand Back"), !state.busy, danger = true, modifier = Modifier.weight(1f)) { scope.launch { model.handBack() } }
        } else {
            ActionButton(tr("Take Over"), !state.busy && state.stream == BotScreenStream.Live, modifier = Modifier.weight(1f)) { scope.launch { model.takeOver() } }
        }
        if (state.someoneElseHolds) {
            ActionButton(tr("Hand Back for Them"), !state.busy, modifier = Modifier.weight(1f)) { scope.launch { model.handBack(force = true) } }
        }
        ActionButton(tr("Stop Screen"), !state.busy, danger = true, modifier = Modifier.weight(1f), onClick = onStop)
    }
    if (state.iHold) TypeBar(model)
}

@Composable
private fun ActionButton(text: String, enabled: Boolean, modifier: Modifier = Modifier, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (danger) ConduitColors.Attention else ConduitColors.Accent
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(ConduitColors.Surface)
            .clickable(enabled = enabled, onClick = onClick).padding(vertical = 12.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = tint.copy(alpha = if (enabled) 1f else 0.4f), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold) }
}

/** Typing on the screen (iOS type bar): what you type lands as typed, whatever the keyboard's layout; plus Return, Tab, Delete, Esc. */
@Composable
private fun TypeBar(model: BotScreenModel) {
    var typed by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(ConduitColors.Surface).padding(12.dp)) {
            if (typed.isEmpty()) Text(tr("Type on the screen"), color = ConduitColors.TextSecondary)
            BasicTextField(
                value = typed, onValueChange = { typed = it },
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                cursorBrush = SolidColor(ConduitColors.Accent), modifier = Modifier.fillMaxWidth(),
            )
        }
        Text(
            if (secret) tr("Show Typing") else tr("Hide Typing"), color = ConduitColors.Accent, style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.clickable { secret = !secret },
        )
        Text(
            tr("Send"), color = if (typed.isEmpty()) ConduitColors.TextSecondary else ConduitColors.Accent, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.clickable(enabled = typed.isNotEmpty()) { model.type(typed); typed = "" },
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        listOf(
            BotScreenKey.Enter to tr("Return"), BotScreenKey.Tab to tr("Tab"),
            BotScreenKey.Backspace to tr("Delete"), BotScreenKey.Escape to tr("Esc"),
        ).forEach { (key, label) ->
            ActionButton(label, true, Modifier.weight(1f)) { model.press(key) }
        }
    }
    Text(
        tr("Tap the screen to click. What you type in this bar lands as you typed it, whatever your keyboard's layout."),
        color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp),
    )
    Spacer(Modifier.height(12.dp))
}

/**
 * The page that draws the screen: the bundled noVNC viewer in a WebView, with iOS' message-handler name
 * defined in front of it so the page runs as it is (`window.webkit.messageHandlers.screen`), and
 * `conduitScreen.*` called from here (iOS `BotScreenWebView`).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BotScreenWebView(model: BotScreenModel, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val page = remember(model) { WebBotScreenPage(model, scope) }
    AndroidView(
        modifier = modifier,
        factory = {
            WebView(context).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                settings.javaScriptEnabled = true
                settings.blockNetworkLoads = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.setSupportZoom(false)
                webViewClient = WebViewClient()
                addJavascriptInterface(page, "ConduitBotScreen")
                page.webView = this
                val html = context.assets.open("botscreen/viewer.html").bufferedReader().use { it.readText() }
                    .replaceFirst("<head>", "<head><script>$MESSAGE_HANDLER_SHIM</script>")
                loadDataWithBaseURL("https://conduit.invalid/", html, "text/html", "utf-8", null)
            }
        },
        onRelease = { view ->
            page.gone()
            view.removeJavascriptInterface("ConduitBotScreen")
            view.destroy()
        },
    )
}

/** iOS posts to `webkit.messageHandlers.screen`; here that name hands the message to [WebBotScreenPage.post]. */
private const val MESSAGE_HANDLER_SHIM =
    "window.webkit={messageHandlers:{screen:{postMessage:function(o){ConduitBotScreen.post(JSON.stringify(o));}}}};"

private class WebBotScreenPage(private val model: BotScreenModel, private val scope: kotlinx.coroutines.CoroutineScope) : BotScreenPage {
    var webView: WebView? = null
    private var ready = false
    private var gone = false

    fun gone() {
        gone = true
        ready = false
        model.pageGone(this)
        webView = null
    }

    /** Called by the page on its own thread. */
    @JavascriptInterface
    fun post(json: String) {
        val message = try {
            BotScreenPageMessage.parse(Json.parseToJsonElement(json) as JsonObject)
        } catch (_: Exception) {
            null
        } ?: return
        webView?.post { received(message) }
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
        if (!ready) return
        val view = webView ?: return
        view.post { view.evaluateJavascript(script, null) }
    }

    override fun startStream(viewOnly: Boolean, tag: Int) = call("conduitScreen.start({viewOnly: $viewOnly, stream: $tag})")
    override fun streamOpened() = call("conduitScreen.opened()")
    override fun streamData(base64: String) = call("conduitScreen.data('$base64')")
    override fun streamClosed(code: Int) = call("conduitScreen.closed($code, '')")
    override fun stopStream() = call("conduitScreen.stop()")
    override fun setViewOnly(viewOnly: Boolean) = call("conduitScreen.setViewOnly($viewOnly)")
    override fun sendKeysyms(keysyms: List<Int>) = call("conduitScreen.keysyms([${keysyms.joinToString(",")}])")
}
