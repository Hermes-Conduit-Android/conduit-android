package app.conduit.android.ui

import app.conduit.android.data.ConnectionSetupHandoff
import app.conduit.android.data.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.net.SocketState
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Settings > Connection Setup, after iOS `ConnectionSetupView`
 * (Views/ConnectionSetupView.swift): what each way of reaching a self-hosted
 * Hermes dashboard needs (iOS's "Same network as Hermes", "Reach Hermes with
 * Tailscale" and "Use your existing HTTPS domain" pages, strings copied),
 * with a test of the current connection and a way to change it. iOS's
 * step-by-step assistant opens from "Start guided setup" ([ConnectionSetupAssistant]);
 * its repair mode is not built. A Cloudflare
 * Access service token is entered on the sign-in screen or under
 * Settings > Connection.
 * Change Connection signs out so the sign-in screen can take a new address.
 */
@Composable
fun ConnectionSetupScreen(
    connection: ConduitConnection,
    dashboardUrl: String,
    socketState: SocketState,
    onChangeConnection: () -> Unit,
    onBack: () -> Unit,
) {
    var guided by rememberSaveable { mutableStateOf(false) }
    if (guided) {
        ConnectionSetupAssistant(
            onUseAddress = { result ->
                // Signing out lands on the sign-in screen, which takes this
                // address and credentials once when it opens.
                ConnectionSetupHandoff.pending = result
                onChangeConnection()
            },
            onClose = { guided = false },
        )
        return
    }
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showCertificates by rememberSaveable { mutableStateOf(false) }
    if (showCertificates) {
        ServerCertificateScreen(dashboardUrl, onBack = { showCertificates = false })
        return
    }
    val statusText = connectionStatusLabel(socketState)
    val statusColor = when (socketState) {
        SocketState.Open -> ConduitColors.Success
        SocketState.Connecting, SocketState.Closed -> ConduitColors.Attention
    }
    InfoPage(tr("Connection Setup"), onBack) {
        InfoSection("Your connection") {
            MetricRow(tr("Server"), dashboardUrl.ifBlank { "—" })
            MetricRow(tr("Status"), statusText, valueColor = statusColor, dot = statusColor)
            ActionButton(
                label = if (testing) tr("Testing…") else tr("Test Connection"),
                tint = ConduitColors.Aura,
                enabled = !testing && dashboardUrl.isNotBlank(),
            ) {
                testing = true
                result = null
                scope.launch {
                    result = try {
                        if (socketState == SocketState.Closed) connection.savedCredentials()?.let { connection.resumeSaved(it) }
                        connection.profiles()
                        true to tr("Reconnected to Hermes.")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false to connectionTestFailureMessage()
                    } finally {
                        testing = false
                    }
                }
            }
            result?.let { (ok, message) ->
                Text(message, color = if (ok) ConduitColors.Success else ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                if (!ok && dashboardUrl.startsWith("https://", ignoreCase = true)) {
                    ActionButton(tr("HTTPS & certificates"), ConduitColors.Aura) { showCertificates = true }
                }
            }
        }

        InfoSection("How will this phone reach Hermes?") {
            Footnote(tr("Pick how Conduit should reach your self-hosted Hermes dashboard. You can change this later."))
            ActionButton(tr("Start guided setup"), ConduitColors.Accent) { guided = true }
        }
        InfoSection(tr("Same network as Hermes")) {
            Footnote(tr("Use this when Conduit and the Hermes machine are on the same home or local network."))
            Footnote(tr("Here is what you will need to connect Conduit over your local network:"))
            Checklist(
                tr("The Hermes dashboard is running."),
                tr("You can sign in to the Hermes dashboard."),
                tr("You know the Hermes machine’s local IP address."),
                tr("You know the dashboard port."),
                tr("This device is on the same reachable network."),
            )
        }
        InfoSection(tr("Reach Hermes with Tailscale")) {
            Footnote(tr("Use Tailscale when you want to reach Hermes securely while away from home."))
            Footnote(tr("Tailscale gives you secure access from anywhere, including the recommended Tailscale Serve path:"))
            Checklist(tailscaleChecklistLines(), numbered = true)
            Footnote(tr("Conduit never installs or configures Tailscale, and it doesn’t assume an address or port — Hermes tells you what to use."))
        }
        InfoSection(tr("Use your existing HTTPS domain")) {
            Footnote(tr("Use this if you already access Hermes through an HTTPS hostname you manage."))
            Footnote(tr("This branch is only for HTTPS infrastructure you already operate — Conduit does not guide you through creating one."))
            Footnote(tr("You will need:"))
            Checklist(
                tr("Your existing HTTPS Hermes dashboard URL — for example https://hermes.example.com, https://hermes.example.com:9443, or https://example.com/hermes."),
                tr("Any custom port."),
                tr("Any path prefix your proxy uses."),
                tr("A way to sign in to the dashboard."),
            )
            Footnote(tr("Conduit will not ask you to expose a raw public port, create firewall rules, or bypass certificate checks."))
        }
        ActionButton("Change Connection", ConduitColors.Accent, onClick = onChangeConnection)
        Footnote(tr("Change Connection signs out of this dashboard so you can enter a different address."))
    }
}

internal fun connectionStatusLabel(socketState: SocketState): String = when (socketState) {
    SocketState.Open -> tr("Connected")
    SocketState.Connecting -> tr("Connecting…")
    SocketState.Closed -> tr("Disconnected")
}

internal fun connectionTestFailureMessage(): String =
    tr("Conduit couldn't reach your Hermes dashboard. Check this device's network connection and that the dashboard is running.")

internal fun tailscaleChecklistLines(): List<String> = listOf(
    tr("Tailscale is installed on the Hermes machine."),
    tr("Tailscale is installed on this phone."),
    tr("Both are signed in to the same tailnet."),
    tr("The Hermes dashboard is running."),
    tr("Hermes configures Tailscale Serve for the dashboard."),
    tr("Hermes tells you the address to enter into Conduit."),
)

@Composable
internal fun Checklist(vararg lines: String) = Checklist(lines.toList())

@Composable
internal fun Checklist(lines: List<String>, numbered: Boolean = false) {
    lines.forEachIndexed { index, line ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (numbered) {
                Text("${index + 1}.", color = ConduitColors.TextSecondary, fontSize = 13.sp)
            } else {
                Text("✓", color = ConduitColors.Success, fontSize = 13.sp)
            }
            Text(line, color = ConduitColors.TextPrimary, fontSize = 14.sp, lineHeight = 18.sp)
        }
    }
}
