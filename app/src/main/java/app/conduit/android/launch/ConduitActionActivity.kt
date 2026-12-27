package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.AppLanguageController
import app.conduit.android.ui.BiometricAuth
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.tabularNumbers
import app.conduit.android.ui.theme.*
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Intent extras, validation, target labels, and result extras for Send to Hermes. */
object SendToHermesAction {
    const val ACTION_SEND_TO_HERMES = "app.conduit.android.action.SEND_TO_HERMES"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_RECIPIENT = "recipient"
    const val EXTRA_CHAT_NAME = "extra_chat_name"
    const val EXTRA_PROFILE = "extra_profile"
    const val EXTRA_WAIT_FOR_ANSWER = "extra_wait_for_answer"
    const val EXTRA_NEW_CHAT_TITLE = "extra_new_chat_title"
    const val EXTRA_DASHBOARD_ID = "extra_dashboard_id"
    const val EXTRA_CHAT_SESSION_ID = "extra_chat_session_id"
    const val EXTRA_CHAT_SCOPE_PROFILE = "extra_chat_scope_profile"
    const val EXTRA_CHAT_KIND = "extra_chat_kind"
    const val EXTRA_CHAT_BOT = "extra_chat_bot"
    const val EXTRA_CHAT_TITLE = "extra_chat_title"
    const val EXTRA_REPLY_TEXT = "extra_reply_text"
    const val EXTRA_SPOKEN_TEXT = "extra_spoken_text"
    const val EXTRA_OUTCOME = "extra_outcome"
    const val EXTRA_ERROR = "extra_error"
    const val RUN_TIME_MS = ShortcutSendRuntime.RUN_TIME_MS
    private const val MAX_ID_LENGTH = 512

    /** Reads and sanitizes the intent's extras into a request without touching the network. */
    fun readRequest(intent: Intent?): ShortcutSendRequest {
        fun extra(key: String, max: Int) = runCatching { intent?.getStringExtra(key) }.getOrNull().cleanOrNull(max)
        val text = runCatching {
            intent?.let { it.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: it.getCharSequenceExtra(EXTRA_MESSAGE) }?.toString()
        }.getOrNull().orEmpty()
        val profile = extra(EXTRA_PROFILE, 128)
        val dashboardId = extra(EXTRA_DASHBOARD_ID, 64)?.let { runCatching { UUID.fromString(it).toString() }.getOrNull() }
        val picked = extra(EXTRA_CHAT_SESSION_ID, MAX_ID_LENGTH)?.let { session ->
            val kind = WidgetConversationKind.fromRaw(extra(EXTRA_CHAT_KIND, 32)?.lowercase() ?: "dashboard") ?: return@let null
            val scope = extra(EXTRA_CHAT_SCOPE_PROFILE, MAX_ID_LENGTH) ?: profile ?: return@let null
            val bot = if (kind == WidgetConversationKind.Bot) extra(EXTRA_CHAT_BOT, MAX_ID_LENGTH) ?: scope else null
            ShortcutPickedChat(
                dashboardId = dashboardId.orEmpty(),
                reference = WidgetConversationReference(kind, scope, bot, session, isUnverified = false),
                title = extra(EXTRA_CHAT_TITLE, MAX_ID_LENGTH),
            )
        }
        return ShortcutSendRequest(
            text = text,
            chatName = extra(EXTRA_CHAT_NAME, 80) ?: extra(EXTRA_RECIPIENT, 80),
            profile = profile,
            waitsForAnswer = runCatching { intent?.getBooleanExtra(EXTRA_WAIT_FOR_ANSWER, true) }.getOrNull() ?: true,
            chat = picked,
            newChatTitle = extra(EXTRA_NEW_CHAT_TITLE, 80),
            onlyOnDashboard = dashboardId,
        )
    }

    fun destinationLabel(request: ShortcutSendRequest, resolvedTitle: String? = null): String =
        request.chat?.let { picked ->
            resolvedTitle.cleanOrNull()
                ?: if (picked.reference.kind == WidgetConversationKind.Bot) {
                    picked.reference.botName.cleanOrNull() ?: tr("Picked chat")
                } else {
                    picked.title.cleanOrNull()?.let { trf("Unverified: %s", it) } ?: tr("Unverified chat")
                }
        }
            ?: request.chatName.cleanOrNull()
            ?: request.newChatTitle.cleanOrNull()
            ?: tr("New chat")

    fun isDestinationUnverified(request: ShortcutSendRequest, resolvedTitle: String? = null): Boolean =
        request.chat != null &&
            request.chat.reference.kind == WidgetConversationKind.Dashboard &&
            resolvedTitle.cleanOrNull() == null

    fun profileLabel(request: ShortcutSendRequest, activeProfile: String?): String =
        request.chat?.reference?.let { it.botName.cleanOrNull() ?: it.scopeProfile.cleanOrNull() }
            ?: request.profile.cleanOrNull()
            ?: activeProfile.cleanOrNull()
            ?: "default"

    /** Exact text [ShortcutSender] will submit (trimmed, capped at [ShortcutSender.MAXIMUM_TEXT_LENGTH]). */
    fun messagePreview(text: String, maxChars: Int = ShortcutSender.MAXIMUM_TEXT_LENGTH): String =
        ShareDraftLimits.truncated(text.trim(), maxChars)

    fun successResult(outcome: ShortcutSendOutcome): Intent = successResult(outcome.text, outcome.key)

    fun successResult(text: String, outcomeKey: String): Intent = Intent()
        .putExtra(EXTRA_REPLY_TEXT, text)
        .putExtra(EXTRA_SPOKEN_TEXT, ShortcutSender.spoken(text))
        .putExtra(EXTRA_OUTCOME, outcomeKey)

    fun errorResult(message: String): Intent = Intent().putExtra(EXTRA_ERROR, message)
}

/** Test seam for the action activity; production leaves everything null. */
internal object SendToHermesActionTestHooks {
    @Volatile var backend: ShortcutSendBackend? = null
    @Volatile var signedIn: Boolean? = null
    @Volatile var locked: Boolean? = null
    @Volatile var chatTitleLookup: ((ShortcutPickedChat) -> String?)? = null
    fun reset() { backend = null; signedIn = null; locked = null; chatTitleLookup = null }
}

internal sealed interface ActionUiState {
    data class Unlock(val available: Boolean) : ActionUiState
    data class Confirm(
        val request: ShortcutSendRequest,
        val destination: String,
        val profile: String,
        val destinationUnverified: Boolean = false,
    ) : ActionUiState
    data object Sending : ActionUiState
    data class Result(val text: String, val outcomeKey: String) : ActionUiState
    data class Error(val message: String) : ActionUiState
}

/** Keeps an in-flight Send to Hermes run alive across configuration changes so rotation cannot double-send. */
internal class ConduitActionViewModel : ViewModel() {
    private val _uiState = MutableStateFlow<ActionUiState>(ActionUiState.Error(""))
    val uiState: StateFlow<ActionUiState> = _uiState.asStateFlow()

    var request: ShortcutSendRequest = ShortcutSendRequest(text = "", waitsForAnswer = true)
        private set

    var initialized: Boolean = false
        private set

    fun setState(newRequest: ShortcutSendRequest, state: ActionUiState) {
        request = newRequest
        _uiState.value = state
        initialized = true
    }

    fun startSend(backend: ShortcutSendBackend, chats: ShortcutChatStore) {
        if (_uiState.value !is ActionUiState.Confirm) return
        val current = request
        _uiState.value = ActionUiState.Sending
        viewModelScope.launch {
            _uiState.value = catchNonCancel({ e ->
                ActionUiState.Error(when (e) {
                    is ShortcutSendError -> e.message
                    is ShortcutTimeoutException -> ShortcutSendError.notConnected.message
                    else -> dashboardErrorMessage(e)
                })
            }) {
                val outcome = ShortcutSender(backend, chats).send(current, backend.now() + SendToHermesAction.RUN_TIME_MS)
                ActionUiState.Result(outcome.text, outcome.key)
            }
        }
    }
}

/**
 * Send to Hermes entry point for App Actions (`CREATE_MESSAGE`) and external
 * `SEND_TO_HERMES` intents. Always requires explicit confirmation and respects
 * App Lock before anything is sent.
 */
class ConduitActionActivity : FragmentActivity() {
    private val viewModel by lazy { ViewModelProvider(this)[ConduitActionViewModel::class.java] }
    private lateinit var chats: ShortcutChatStore
    internal val uiState: ActionUiState get() = viewModel.uiState.value
    private var unlocking by mutableStateOf(false)

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguageController.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        chats = ShortcutChatStore(applicationContext)
        if (!viewModel.initialized) {
            val savedText = savedInstanceState?.getString(STATE_RESULT_TEXT)
            val savedOutcome = savedInstanceState?.getString(STATE_RESULT_OUTCOME)
            when {
                savedText != null && savedOutcome != null -> viewModel.setState(
                    SendToHermesAction.readRequest(intent),
                    ActionUiState.Result(savedText, savedOutcome),
                )
                savedInstanceState?.getBoolean(STATE_IN_FLIGHT) == true -> viewModel.setState(
                    SendToHermesAction.readRequest(intent),
                    ActionUiState.Error(tr("Conduit was interrupted while sending. Check the chat in Conduit before trying again.")),
                )
                else -> loadIntent(intent)
            }
        }
        syncResult(viewModel.uiState.value)
        lifecycleScope.launch { viewModel.uiState.collect(::syncResult) }

        setContent {
            ConduitTheme {
                ConduitBackdrop {
                    val state by viewModel.uiState.collectAsState()
                    BackHandler(enabled = state is ActionUiState.Sending) {}
                    ActionScreen(state)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (uiState is ActionUiState.Sending) return
        setIntent(intent)
        loadIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        when (val state = uiState) {
            is ActionUiState.Result -> {
                outState.putString(STATE_RESULT_TEXT, state.text)
                outState.putString(STATE_RESULT_OUTCOME, state.outcomeKey)
            }
            ActionUiState.Sending -> outState.putBoolean(STATE_IN_FLIGHT, true)
            else -> Unit
        }
    }

    private fun syncResult(state: ActionUiState) = when (state) {
        is ActionUiState.Result -> setResult(RESULT_OK, SendToHermesAction.successResult(state.text, state.outcomeKey))
        is ActionUiState.Error -> setResult(RESULT_CANCELED, SendToHermesAction.errorResult(state.message))
        is ActionUiState.Unlock, is ActionUiState.Confirm, ActionUiState.Sending -> setResult(RESULT_CANCELED)
    }

    private fun applyState(state: ActionUiState, newRequest: ShortcutSendRequest = viewModel.request) {
        viewModel.setState(newRequest, state)
        syncResult(state)
    }

    private fun loadIntent(incoming: Intent?) {
        val parsed = SendToHermesAction.readRequest(incoming)
        val app = application as? ConduitApp
        val saved = savedCredentials(app)
        val signedIn = SendToHermesActionTestHooks.signedIn ?: (saved != null)
        val next = if (isLocked(app, saved)) {
            ActionUiState.Unlock(BiometricAuth.isAvailable(this))
        } else {
            confirmOrError(parsed, app, saved, signedIn)
        }
        applyState(next, parsed)
    }

    private fun savedCredentials(app: ConduitApp?) = app?.credentialStore?.load() ?: app?.connection?.savedCredentials()

    private fun isLocked(app: ConduitApp?, saved: Credentials?): Boolean =
        SendToHermesActionTestHooks.locked ?: (app?.appLock?.locked?.value == true || app?.appLock?.needsUnlock(saved) == true)

    private fun lookupPickedChatTitle(app: ConduitApp?, saved: Credentials?, picked: ShortcutPickedChat): String? {
        if (picked.reference.kind != WidgetConversationKind.Dashboard) return null
        SendToHermesActionTestHooks.chatTitleLookup?.let { return it(picked).cleanOrNull() }
        val baseUrl = saved?.baseUrl.cleanOrNull() ?: return null
        val activeDashboard = app?.dashboardRegistry?.activeId().cleanOrNull()
        if (picked.dashboardId.isNotEmpty() && activeDashboard != null && !activeDashboard.equals(picked.dashboardId, ignoreCase = true)) {
            return null
        }
        val list = app?.chatCache?.loadList(baseUrl, picked.reference.scopeProfile) ?: return null
        return list.sessions.firstOrNull { it.id == picked.reference.sessionId }?.title.cleanOrNull()
    }

    private fun unlock() {
        val app = application as? ConduitApp
        if (unlocking || app == null || !BiometricAuth.isAvailable(this)) return
        unlocking = true
        lifecycleScope.launch {
            val ok = try { BiometricAuth.authenticate(this@ConduitActionActivity, tr("Unlock Conduit")) } finally { unlocking = false }
            if (!ok) return@launch
            app.appLock.unlocked()
            val saved = savedCredentials(app)?.also(app.connection::resumeSaved)
            applyState(confirmOrError(viewModel.request, app, saved, saved != null))
        }
    }

    private fun confirmOrError(
        parsed: ShortcutSendRequest,
        app: ConduitApp?,
        saved: Credentials?,
        signedIn: Boolean,
    ): ActionUiState = when {
        !signedIn -> ActionUiState.Error(tr("Conduit isn't signed in. Sign in to Conduit first, then try again."))
        parsed.text.trim().isEmpty() -> ActionUiState.Error(ShortcutSendError.empty.message)
        else -> {
            val resolvedTitle = parsed.chat?.let { lookupPickedChatTitle(app, saved, it) }
            ActionUiState.Confirm(
                request = parsed,
                destination = SendToHermesAction.destinationLabel(parsed, resolvedTitle),
                profile = SendToHermesAction.profileLabel(parsed, saved?.profile),
                destinationUnverified = SendToHermesAction.isDestinationUnverified(parsed, resolvedTitle),
            )
        }
    }

    /** Called only from the explicit Send tap in the confirmation UI (or its test). */
    internal fun confirmSend() {
        if (uiState !is ActionUiState.Confirm) return
        val app = application as? ConduitApp
        if (isLocked(app, savedCredentials(app))) {
            applyState(ActionUiState.Unlock(BiometricAuth.isAvailable(this)))
            return
        }
        val backend = SendToHermesActionTestHooks.backend
            ?: app?.let { ShortcutSendRuntime.backend(it, viewModel.request.onlyOnDashboard) }
            ?: run { applyState(ActionUiState.Error(ShortcutSendError.notConnected.message)); return }
        viewModel.startSend(backend, chats)
    }

    @Composable
    private fun ActionScreen(state: ActionUiState) {
        val body = MaterialTheme.typography.bodyMedium
        val fill = Modifier.fillMaxWidth()
        val cancel = { setResult(RESULT_CANCELED); finish() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.XL),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = ConduitReadableWidth.BANNER_MAX).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD)) {
                Text(tr("Send to Hermes"), style = MaterialTheme.typography.titleLarge, color = ConduitColors.TextPrimary, modifier = Modifier.semantics { heading() })
                when (state) {
                    is ActionUiState.Unlock -> {
                        Text(
                            text = if (state.available) tr("Unlock with biometrics to open your saved sign-in")
                            else tr("This dashboard is saved, but no screen lock is set up to guard it."),
                            style = body, color = ConduitColors.TextSecondary, textAlign = TextAlign.Center,
                            modifier = fill.padding(vertical = ConduitSpacing.SM),
                        )
                        if (state.available) ConduitAccentButton(tr("Unlock Conduit"), ::unlock, fill, enabled = !unlocking)
                        ConduitAccentButton(tr("Cancel"), cancel, fill, style = AccentButtonStyle.TONAL)
                    }
                    is ActionUiState.Confirm -> {
                        val trimmedLength = remember(state.request.text) { state.request.text.trim().length }
                        val messageText = remember(state.request.text) { SendToHermesAction.messagePreview(state.request.text) }
                        Text(tr("Confirm you want to send this message."), style = body, color = ConduitColors.TextSecondary)
                        ConduitSettingsCard(modifier = fill) {
                            Column(fill) {
                                SettingsInfoRow(tr("Destination"), state.destination)
                                ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                SettingsInfoRow(tr("Profile"), state.profile)
                                ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                Column(fill.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS)) {
                                    Row(fill, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text(tr("Message"), style = body, color = ConduitColors.TextSecondary)
                                        Text(
                                            trf("%s characters", messageText.length),
                                            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                            color = ConduitColors.TextSecondary,
                                        )
                                    }
                                    if (messageText.length < trimmedLength) {
                                        Text(
                                            trf("The text was cut to its first %s characters.", ShortcutSender.MAXIMUM_TEXT_LENGTH.toString()),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = ConduitColors.Attention,
                                        )
                                    }
                                    Text(
                                        messageText, style = body, color = ConduitColors.TextPrimary,
                                        modifier = fill.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                                    )
                                }
                            }
                        }
                        if (state.destinationUnverified) {
                            SettingsNoticeBanner(message = tr("Conduit couldn't verify this chat name on this device."))
                        }
                        Row(fill, horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                            ConduitAccentButton(tr("Cancel"), cancel, Modifier.weight(1f), style = AccentButtonStyle.TONAL)
                            ConduitAccentButton(tr("Send"), ::confirmSend, Modifier.weight(1f))
                        }
                    }
                    ActionUiState.Sending -> Row(
                        fill.padding(vertical = ConduitSpacing.LG),
                        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ConduitLiveDot(color = ConduitColors.Accent)
                        Text(tr("Sending…"), style = body, color = ConduitColors.TextSecondary)
                    }
                    is ActionUiState.Result -> {
                        ConduitSettingsCard(modifier = fill) {
                            Column(fill.heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(ConduitSpacing.LG)) {
                                Text(state.text, style = body, color = ConduitColors.TextPrimary)
                            }
                        }
                        ConduitAccentButton(tr("Done"), ::finish, fill)
                    }
                    is ActionUiState.Error -> {
                        SettingsNoticeBanner(message = state.message, isError = true)
                        ConduitAccentButton(tr("Done"), ::finish, fill, style = AccentButtonStyle.TONAL)
                    }
                }
            }
        }
    }

    private companion object {
        const val STATE_RESULT_TEXT = "result_text"
        const val STATE_RESULT_OUTCOME = "result_outcome"
        const val STATE_IN_FLIGHT = "send_in_flight"
    }
}
