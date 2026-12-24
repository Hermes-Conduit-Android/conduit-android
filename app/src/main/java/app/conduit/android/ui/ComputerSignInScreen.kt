package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.conduit.android.computer.ComputerHost
import app.conduit.android.computer.ComputerInbox
import app.conduit.android.computer.ComputerLink
import app.conduit.android.computer.ComputerMailbox
import app.conduit.android.computer.PairingException
import app.conduit.android.computer.PairingFailure
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.SettingsNoticeBanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ComputerSignInState(
    /** The computer's code; null while this isn't on screen. */
    val link: ComputerLink? = null,
    val starting: Boolean = false,
    val words: List<String>? = null,
    val hosts: List<ComputerHost> = emptyList(),
    /** The addresses signed in to so far. */
    val signedIn: Set<String> = emptySet(),
    /** The dashboard the sign-in screen is open for; each try gets a [attempt] of its own, so none starts with another's password. */
    val signingIn: ComputerHost? = null,
    val attempt: Int = 0,
    val failure: PairingFailure? = null,
)

/**
 * Sign In from Your Computer (iOS `ComputerSignInSheet`): asks the computer whose code was read for its sign-ins,
 * lists them, and hands each to the sign-in screen, which asks first and saves nothing until the sign-in works.
 */
class ComputerSignInViewModel(
    private val mailbox: ComputerMailbox,
    private val registry: DashboardRegistry,
    /** Outlives this screen, so leaving it still deletes the inbox. */
    private val cleanupScope: CoroutineScope,
    private val onReceived: () -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(ComputerSignInState())
    val state: StateFlow<ComputerSignInState> = _state.asStateFlow()
    private var exchange: Job? = null
    private var newName: String? = null

    fun open(link: ComputerLink) = show(ComputerSignInState(link))

    fun close() = show(ComputerSignInState())

    private fun show(next: ComputerSignInState) {
        exchange?.cancel()
        val failure = PairingFailure.CodeGone.takeIf { next.link?.hasExpired() == true }
        _state.update { next.copy(attempt = it.attempt, signedIn = it.signedIn, failure = failure) }
    }

    fun start() {
        val link = _state.value.link ?: return
        if (exchange?.isActive == true) return
        if (link.hasExpired()) return _state.update { it.copy(failure = PairingFailure.CodeGone) }
        _state.update { it.copy(starting = true, failure = null) }
        exchange = viewModelScope.launch {
            val inbox = ComputerInbox(link.mailbox)
            try {
                val words = mailbox.askForHosts(inbox, link)
                _state.update { it.copy(starting = false, words = words) }
                val hosts = mailbox.waitForHosts(inbox, link)
                onReceived()
                _state.update { it.copy(hosts = hosts) }
            } catch (e: PairingException) {
                _state.update { it.copy(starting = false, words = null, failure = e.failure) }
            } finally {
                cleanupScope.launch { mailbox.delete(inbox) }
            }
        }
    }

    /** The computer's name for [host] names a dashboard this saves, unless another one goes by it. */
    fun signIn(host: ComputerHost) {
        newName = resolveConnectLinkTarget(ConnectLink.of(host), registry.dashboards()).codeName
        _state.update { it.copy(signingIn = host, attempt = it.attempt + 1) }
    }

    fun cancelSignIn() = _state.update { it.copy(signingIn = null) }

    fun signedIn() {
        val host = _state.value.signingIn ?: return
        newName?.let { name -> registry.find(host.url)?.let { registry.rename(it.id, name) } }
        _state.update { it.copy(signingIn = null, signedIn = it.signedIn + host.url) }
    }
}

@Composable
internal fun ComputerSignInScreen(
    state: ComputerSignInState,
    onStart: () -> Unit,
    onSignIn: (ComputerHost) -> Unit,
    onClose: () -> Unit,
) {
    val view = LocalView.current
    LaunchedEffect(state.words) {
        if (state.words != null) Haptics.success(view)
    }
    val hasHosts = state.hosts.isNotEmpty()
    LaunchedEffect(hasHosts) {
        if (hasHosts) Haptics.success(view)
    }
    BackHandler(enabled = state.starting) {}
    InfoPage(title = tr("Sign In from Your Computer"), onBack = { if (!state.starting) onClose() }) {
        when {
            state.hosts.isNotEmpty() -> InfoSection(tr("Dashboards from your computer")) {
                state.hosts.forEach { host -> HostRow(host, signedIn = host.url in state.signedIn) { onSignIn(host) } }
                Footnote(tr("Each one asks before it signs in. Nothing is saved until the sign-in works."))
                ConduitAccentButton(tr("Done"), onClose, Modifier.fillMaxWidth())
            }

            state.words != null -> CheckTheWords(
                state.words,
                tr("Your computer should show these same four words. If it does, pick the dashboards there and click They match, send."),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Footnote(tr("Waiting for your computer…"))
                }
            }

            else -> InfoSection(tr("Sign In from Your Computer")) {
                Footnote(tr("Conduit on your computer can send this phone its Hermes sign-ins, sealed to this phone so nobody in between can read them."))
                BusyButton(tr("Get Sign-ins"), busy = state.starting, enabled = state.failure != PairingFailure.CodeGone, onClick = onStart)
            }
        }
        state.failure?.let { SettingsNoticeBanner(pairingFailureText(it)) }
    }
}

@Composable
private fun HostRow(host: ComputerHost, signedIn: Boolean, onSignIn: () -> Unit) {
    val address = SavedDashboardEntry.hostOf(host.url)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(host.displayName ?: address, style = MaterialTheme.typography.bodyLarge, color = ConduitColors.TextPrimary)
            if (host.displayName != null) Footnote(address)
            if (host.isLoopback) Footnote(tr("This address only works on the computer running Hermes."))
        }
        when {
            signedIn -> Icon(Icons.Rounded.CheckCircle, contentDescription = tr("Signed in"), tint = ConduitColors.Success)
            !host.isLoopback -> ConduitAccentButton(tr("Sign in"), onSignIn, style = AccentButtonStyle.TONAL)
        }
    }
}
