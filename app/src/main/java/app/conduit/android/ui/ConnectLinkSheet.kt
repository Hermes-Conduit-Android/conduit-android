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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

/** Dedicated "Sign in to <name>?" confirmation sheet for `conduit://connect` and desktop sign-in codes (iOS `ConnectLinkSheet`). */
@Composable
fun ConnectLinkSheet(
    link: ConnectLink,
    viewModel: SignInViewModel,
    savedDashboards: List<SavedDashboardEntry>,
    onApplyCodeName: (baseUrl: String, name: String) -> Unit,
    onSignedIn: () -> Unit,
    onCancel: () -> Unit,
    attempt: Long = 0L,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val view = LocalView.current
    val hostActivity = LocalActivity.current
    val target = remember(attempt, link, savedDashboards) { resolveConnectLinkTarget(link, savedDashboards) }
    var seeded by rememberSaveable(attempt, link.url, link.username, link.password, link.token, link.name) { mutableStateOf(false) }
    var certificateAddress by rememberSaveable(attempt) { mutableStateOf<String?>(null) }

    DisposableEffect(viewModel) {
        onDispose {
            if (hostActivity?.isChangingConfigurations != true && !viewModel.state.value.signedIn) {
                viewModel.abandon()
            }
        }
    }

    LaunchedEffect(attempt, link) {
        if (!seeded) {
            seeded = true
            viewModel.applyConnectLink(link)
        }
    }
    LaunchedEffect(state.signedIn) {
        if (!state.signedIn) return@LaunchedEffect
        target.codeName?.let { onApplyCodeName(state.url, it) }
        Haptics.success(view)
        onSignedIn()
    }
    SignInAuthEffectsAndOverlays(viewModel, state)
    certificateAddress?.let { ServerCertificateScreen(it, onBack = { certificateAddress = null }); return }

    val handleBack = {
        when {
            state.busy -> Unit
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
