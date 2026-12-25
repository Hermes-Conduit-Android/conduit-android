package app.conduit.android.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardUrl
import app.conduit.android.ui.theme.*

internal data class ConnectLinkTarget(
    val savedDashboard: SavedDashboardEntry?,
    val address: String,
    val codeName: String?,
    val displayName: String,
    val displayHost: String,
    val isOnlyOnHermesComputer: Boolean,
)

/** Resolves a sign-in code's display name and saved status against [savedDashboards] (iOS `ConnectLinkSheet`). */
internal fun resolveConnectLinkTarget(link: ConnectLink, savedDashboards: List<SavedDashboardEntry>): ConnectLinkTarget {
    val key = DashboardRegistry.key(link.url)
    val saved = savedDashboards.firstOrNull { DashboardRegistry.key(it.baseUrl) == key }
    val codeName = link.name?.takeIf {
        saved == null && savedDashboards.none { d -> DashboardRegistry.foldLabel(d.displayName) == DashboardRegistry.foldLabel(it) }
    }
    val hostText = if (link.url.startsWith("http://", ignoreCase = true)) link.url else DashboardUrl.displayHost(link.url)
    return ConnectLinkTarget(
        savedDashboard = saved, address = link.url, codeName = codeName,
        displayName = saved?.displayName ?: codeName ?: SavedDashboardEntry.hostOf(link.url),
        displayHost = hostText,
        isOnlyOnHermesComputer = DashboardUrl.isOnlyOnHermesComputer(link.url),
    )
}

/**
 * In-memory owner for the active direct-link arrival across configuration changes
 * (stays out of `SavedInstanceState` so link credentials never hit disk).
 */
internal class ConnectLinkHostState : ViewModel() {
    var activeArrival by mutableStateOf<ConnectLinkBus.Arrival?>(null)
    var dismissedId: Long? = null

    companion object {
        val Factory = viewModelFactory { initializer { ConnectLinkHostState() } }
    }
}

/**
 * Hosts direct-link [ConnectLinkSheet] arrivals above the app: defers newer arrivals while an
 * attempt is in flight, inside an embedded browser step, or awaiting its signed-in completion,
 * and explicitly abandons any superseded idle or failed attempt before swapping to the next arrival.
 */
@Composable
internal fun ConnectLinkOverlay(
    pendingArrival: ConnectLinkBus.Arrival?,
    suppressed: Boolean,
    savedDashboards: List<SavedDashboardEntry>,
    viewModelFor: @Composable (Long) -> SignInViewModel,
    onApplyCodeName: (baseUrl: String, name: String, createdAfter: Long?) -> Unit,
    onSignedIn: (arrivalId: Long) -> Unit,
    onCancel: (arrivalId: Long) -> Unit,
    hostState: ConnectLinkHostState = remember { ConnectLinkHostState() },
) {
    val current = hostState.activeArrival
    val activeVm = current?.let { viewModelFor(it.id) }
    val activeState = activeVm?.state?.collectAsStateWithLifecycle()?.value

    LaunchedEffect(pendingArrival, suppressed, current, activeState?.hasActiveAttempt) {
        if (activeVm?.state?.value?.hasActiveAttempt == true) return@LaunchedEffect

        val next = pendingArrival?.takeIf { !suppressed && it.id != hostState.dismissedId }
        if (current == null) {
            if (next != null) hostState.activeArrival = next
        } else if (next == null || next.id != current.id) {
            activeVm?.abandon()
            hostState.activeArrival = next
        }
    }

    if (current != null && activeVm != null) {
        ConnectLinkSheet(
            link = current.link,
            viewModel = activeVm,
            savedDashboards = savedDashboards,
            onApplyCodeName = onApplyCodeName,
            onSignedIn = {
                hostState.dismissedId = current.id
                hostState.activeArrival = null
                activeVm.clearSecrets()
                onSignedIn(current.id)
            },
            onCancel = {
                hostState.dismissedId = current.id
                hostState.activeArrival = null
                onCancel(current.id)
            },
            attempt = current.id,
        )
    }
}

/** Dedicated "Sign in to <name>?" confirmation sheet for `conduit://connect` and desktop sign-in codes (iOS `ConnectLinkSheet`). */
@Composable
fun ConnectLinkSheet(
    link: ConnectLink,
    viewModel: SignInViewModel,
    savedDashboards: List<SavedDashboardEntry>,
    onApplyCodeName: (baseUrl: String, name: String, createdAfter: Long?) -> Unit,
    onSignedIn: () -> Unit,
    onCancel: () -> Unit,
    attempt: Long = 0L,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val view = LocalView.current
    val hostActivity = LocalActivity.current
    // Track live registry changes until the user commits an attempt, then keep the
    // resolved target on the retained ViewModel so activity recreation while sign-in
    // is busy doesn't lose the pending code name once this attempt saves its entry.
    val liveTarget = remember(attempt, link, savedDashboards) { resolveConnectLinkTarget(link, savedDashboards) }
    val retainedTarget = viewModel.connectLinkTarget?.takeIf { it.address == link.url }
    val target = when {
        !state.hasActiveAttempt -> liveTarget.also { viewModel.connectLinkTarget = it }
        retainedTarget != null -> retainedTarget
        !state.signedIn -> liveTarget.also { viewModel.connectLinkTarget = it }
        else -> liveTarget
    }
    var seeded by rememberSaveable(attempt, link.url) { mutableStateOf(false) }
    var certificateAddress by rememberSaveable(attempt) { mutableStateOf<String?>(null) }

    DisposableEffect(viewModel) {
        onDispose {
            if (hostActivity?.isChangingConfigurations != true) {
                if (viewModel.state.value.signedIn) viewModel.clearSecrets() else viewModel.abandon()
            }
        }
    }

    LaunchedEffect(attempt, link) {
        if (!seeded) {
            seeded = true
            val s = viewModel.state.value
            if (!s.hasActiveAttempt && s.pendingInsecureHost == null && s.step == SignInStep.Url) {
                viewModel.applyConnectLink(link)
            }
        }
    }
    LaunchedEffect(attempt, state.signedIn) {
        if (!state.signedIn) return@LaunchedEffect
        target.codeName?.let { onApplyCodeName(state.url.ifBlank { target.address }, it, viewModel.signInCreationBaseline) }
        Haptics.success(view)
        onSignedIn()
    }
    SignInAuthEffectsAndOverlays(viewModel, state)
    certificateAddress?.let { ServerCertificateScreen(it, onBack = { certificateAddress = null }); return }

    val handleBack = {
        when {
            state.busy || state.signedIn -> Unit
            state.step != SignInStep.Url -> viewModel.backToUrl()
            else -> { viewModel.abandon(); onCancel() }
        }
    }

    Box(Modifier.fillMaxSize().pointerInput(Unit) {}) {
        InfoPage(title = tr("Sign-in code"), onBack = handleBack) {
            if (state.step == SignInStep.Url) {
                AuthHeroHeader(
                    icon = Icons.Rounded.QrCode2,
                    title = trf("Sign in to %s?", target.displayName),
                    subtitle = tr("Check the address before you sign in. Conduit connects only when you tap Sign in."),
                )
                ConnectLinkDetailsCard(link, target)
                if (target.isOnlyOnHermesComputer) {
                    SettingsNoticeBanner(
                        tr("This address only works on the computer running Hermes.") + " " +
                            tr("Ask Hermes for its Tailscale or network address instead."),
                        isError = false,
                    )
                } else {
                    if (((link.username != null && link.password != null) || link.token != null) && viewModel.canUseBiometrics) {
                        ConduitSettingsCard(Modifier.fillMaxWidth()) { BiometricRow(state.useBiometrics, viewModel::onUseBiometricsChange) }
                    }
                    ConnectLinkError(state) { certificateAddress = state.url }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        BusyButton(if (state.busy) tr("Connecting…") else tr("Sign in"), state.busy, !state.busy, viewModel::connectConfirmed)
                        Text(tr("Nothing is saved until the sign-in works."), style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, textAlign = TextAlign.Center)
                    }
                }
            } else {
                ConnectLinkError(state) { certificateAddress = state.url }
                SignInCredentialsStep(viewModel, state, onBack = viewModel::backToUrl)
            }
        }
    }
}

@Composable
private fun ConnectLinkError(state: SignInUiState, onTroubleshoot: () -> Unit) {
    state.error?.let {
        SettingsNoticeBanner(it, isError = true)
        if (state.offersCertificateHelp) ActionButton(tr("Troubleshoot Connection"), ConduitColors.Accent, onClick = onTroubleshoot)
    }
}

@Composable
private fun ConnectLinkDetailsCard(link: ConnectLink, target: ConnectLinkTarget) {
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column {
            ConnectLinkRow(Icons.Rounded.Dns, target.displayName, target.displayHost) {
                SettingsStatusPill(
                    label = if (target.savedDashboard == null) tr("New dashboard") else tr("Saved dashboard"),
                    color = if (target.savedDashboard == null) ConduitColors.Accent else ConduitColors.TextSecondary,
                )
            }
            link.username?.let {
                ConduitHairlineDivider(insetStart = 58.dp)
                ConnectLinkRow(Icons.Rounded.Person, it, if (link.password == null) tr("You type the password next.") else tr("The code includes the password."))
            }
            if (link.token != null) {
                ConduitHairlineDivider(insetStart = 58.dp)
                ConnectLinkRow(Icons.Rounded.Key, tr("Session token"), tr("The code includes the session token."))
            }
        }
    }
}

@Composable
private fun ConnectLinkRow(icon: ImageVector, title: String, detail: String, trailing: (@Composable () -> Unit)? = null) {
    val shape = RoundedCornerShape(9.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(32.dp).clip(shape).background(ConduitColors.Accent.copy(alpha = 0.14f)).border(0.5.dp, ConduitColors.Accent.copy(alpha = 0.25f), shape), Alignment.Center) {
            Icon(icon, contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = ConduitColors.TextPrimary)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
        }
        trailing?.invoke()
    }
}
