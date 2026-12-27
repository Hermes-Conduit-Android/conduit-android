package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.conduit.android.computer.ComputerLink
import app.conduit.android.computer.ComputerMailbox
import app.conduit.android.computer.ComputerPairingChoice
import app.conduit.android.computer.PairingException
import app.conduit.android.computer.PairingFailure
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PairComputerState(
    val choices: List<ComputerPairingChoice>,
    /** The dashboard in use goes by default; the others wait for a tap. */
    val chosen: Set<String> = choices.filter { it.isActive && it.host != null }.map { it.id }.toSet(),
    val link: ComputerLink? = null,
    val sending: Boolean = false,
    val words: List<String>? = null,
    val failure: PairingFailure? = null,
)

/** Pair a Computer: sends the chosen sign-ins to the computer whose code was scanned (iOS `PairComputerSheet`). */
class PairComputerViewModel(
    private val mailbox: ComputerMailbox,
    choices: List<ComputerPairingChoice>,
    private val onPaired: () -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(PairComputerState(choices))
    val state: StateFlow<PairComputerState> = _state.asStateFlow()
    private var exchange: Job? = null

    fun open(link: ComputerLink) {
        exchange?.cancel()
        _state.update { it.copy(link = link, sending = false, words = null, failure = null) }
        if (link.hasExpired()) fail(PairingFailure.CodeGone)
    }

    fun choose(id: String, on: Boolean) = _state.update { it.copy(chosen = if (on) it.chosen + id else it.chosen - id) }

    /** Sends to the computer the person confirmed; a code that arrived since needs a confirmation of its own. */
    fun send(link: ComputerLink) {
        val current = _state.value
        val hosts = current.choices.filter { it.id in current.chosen }.mapNotNull { it.host }
        if (current.link !== link || current.sending || hosts.isEmpty()) return
        if (link.hasExpired()) return fail(PairingFailure.CodeGone)
        _state.update { it.copy(sending = true, failure = null) }
        exchange = viewModelScope.launch {
            try {
                val words = mailbox.sendHosts(hosts, link)
                onPaired()
                _state.update { it.copy(sending = false, words = words) }
            } catch (e: PairingException) {
                fail(e.failure)
            }
        }
    }

    /** A code that is gone leads back to the scanner. */
    private fun fail(failure: PairingFailure) = _state.update {
        it.copy(sending = false, failure = failure, link = it.link.takeIf { failure != PairingFailure.CodeGone })
    }
}

@Composable
fun PairComputerScreen(
    viewModel: PairComputerViewModel,
    /** Sign-ins leave the phone only for its owner: true once the person unlocked, or when there is no lock to ask. */
    confirmOwner: suspend () -> Boolean,
    /** The scanner read the desktop's other code, the one that signs this phone in. */
    onSignInCode: (ComputerLink) -> Unit,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var scanning by rememberSaveable { mutableStateOf(false) }
    // The camera app may read the code while this scanner is up.
    LaunchedEffect(state.link) { if (state.link != null) scanning = false }
    if (scanning) {
        CodeScannerSheet(
            onCode = { text ->
                val code = ComputerLink.parse(text)
                if (code != null) scanning = false
                when (code?.kind) {
                    ComputerLink.Kind.Pair -> viewModel.open(code)
                    ComputerLink.Kind.SignIn -> onSignInCode(code)
                    null -> Unit
                }
                code != null
            },
            onClose = { scanning = false },
            title = tr("Pair a Computer"),
            hint = tr("Point the camera at the code Conduit shows on your computer."),
            unreadableText = tr("That code isn't a Conduit pairing code."),
            unsupportedText = tr("This device can't scan codes."),
        )
        return
    }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val link = state.link
    val words = state.words
    LaunchedEffect(words) {
        if (words != null) Haptics.success(view)
    }
    BackHandler(enabled = state.sending) {}
    // Once the sign-ins are on their way, the computer shows words this phone has to show too.
    InfoPage(title = tr("Pair a Computer"), onBack = { if (!state.sending) onBack() }) {
        when {
            words != null -> CheckTheWords(
                words,
                tr("Your computer should show these same four words. If it does, click They match there. If it doesn't, click They don't match."),
            ) {
                ConduitAccentButton(tr("Done"), onBack, Modifier.fillMaxWidth())
            }

            link != null -> {
                InfoSection(tr("Sign-ins to send")) {
                    if (state.choices.none { it.host != null }) Footnote(tr("Nothing here can be sent: sign in on the computer instead."))
                    state.choices.forEach { choice ->
                        val host = choice.host
                        if (host == null) {
                            SettingsInfoRow(choice.label, tr("Sign in on the computer"))
                        } else {
                            SettingsToggleRow(
                                title = choice.label,
                                subtitle = if (host.method == "token") tr("Session token") else tr("Saved password"),
                                checked = choice.id in state.chosen,
                                onCheckedChange = { viewModel.choose(choice.id, it) },
                                enabled = !state.sending,
                            )
                        }
                    }
                    Footnote(tr("Your phone seals these to that computer before they leave, so nobody in between can read them."))
                }
                BusyButton(tr("Send Sign-ins"), busy = state.sending, enabled = state.choices.any { it.id in state.chosen }) {
                    scope.launch { if (confirmOwner()) viewModel.send(link) }
                }
            }

            else -> InfoSection(tr("Pair a Computer")) {
                Footnote(pairComputerIntro())
                ConduitAccentButton(tr("Scan Code"), { scanning = true }, Modifier.fillMaxWidth())
            }
        }
        state.failure?.let { SettingsNoticeBanner(pairingFailureText(it)) }
    }
}

internal fun pairComputerIntro(): String =
    tr("Sign in to Conduit on your Windows PC or Mac without typing anything. Open Conduit there, choose Pair with your iPhone, and scan the code it shows.")

internal fun pairingFailureText(failure: PairingFailure): String = when (failure) {
    PairingFailure.CodeGone -> tr("This code was replaced or ran out. Make a new one on the computer and scan it again.")
    PairingFailure.RateLimited -> tr("Too many tries. Wait a minute and try again.")
    PairingFailure.Unreachable -> tr("Couldn't reach the pairing service. Check your connection and try again.")
}

/** A button whose work can take a while, with a spinner beside it while [busy]. */
@Composable
internal fun BusyButton(label: String, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        ConduitAccentButton(label, onClick, Modifier.weight(1f), enabled = enabled && !busy)
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
    }
}

/** The four words both screens show, for the person to compare. */
@Composable
internal fun CheckTheWords(words: List<String>, hint: String, below: @Composable () -> Unit) {
    InfoSection(tr("Check the words")) {
        SelectionContainer {
            Text(
                text = words.joinToString(" · "),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = ConduitColors.TextPrimary,
            )
        }
        Footnote(hint)
        below()
    }
}
