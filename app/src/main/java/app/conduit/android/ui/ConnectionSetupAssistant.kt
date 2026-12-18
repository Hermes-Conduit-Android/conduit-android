package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import app.conduit.android.data.AccessMethod
import app.conduit.android.data.ConnectionSetupAddressBuilder
import app.conduit.android.data.ConnectionSetupDraft
import app.conduit.android.data.ConnectionSetupScheme
import app.conduit.android.data.SetupAnswer
import app.conduit.android.data.SetupFlow
import app.conduit.android.data.SetupPrompt
import app.conduit.android.data.SetupStep
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.theme.ConduitColors

/**
 * The step-by-step Connection Setup assistant, after iOS `ConnectionSetupView`
 * (Views/ConnectionSetupView.swift, first-run flow; routing in
 * [SetupFlow]). Two questions (is the dashboard running, how will this phone
 * reach it), the checklist for the chosen way with a copyable "Ask Hermes"
 * prompt, the address form ([ConnectionSetupDraft] /
 * [ConnectionSetupAddressBuilder]), then the hand-off of the built address to
 * the sign-in screen. Strictly opt-in and stores nothing. Not built yet:
 * iOS's staged connection test, review, repair mode and TLS pages; a Cloudflare
 * Access service token is entered on the sign-in screen or under Settings >
 * Connection.
 */
@Composable
fun ConnectionSetupAssistant(onUseAddress: (String) -> Unit, onClose: () -> Unit, fromSignIn: Boolean = false) {
    var flow by remember { mutableStateOf(SetupFlow()) }
    var notSure by remember { mutableStateOf(false) }
    val onBack = { if (flow.canGoBack) flow = flow.back() else onClose() }
    InfoPage(tr("Connection Setup"), onBack) {
        flow.progressStep?.let { Footnote(trf("Step %s of 2", it)) }
        when (flow.step) {
            SetupStep.DASHBOARD -> {
                InfoSection(tr("Is your Hermes dashboard running?")) {
                    Footnote(tr("Hermes Conduit connects to a Hermes dashboard you (or your assistant) run yourself. The dashboard has to be up before Conduit can reach it."))
                    AnswerRow(tr("Yes"), flow.dashboardAnswer == SetupAnswer.YES) { flow = flow.answerDashboard(SetupAnswer.YES) }
                    AnswerRow(tr("No"), flow.dashboardAnswer == SetupAnswer.NO) { flow = flow.answerDashboard(SetupAnswer.NO) }
                    AnswerRow(tr("I don’t know"), flow.dashboardAnswer == SetupAnswer.UNKNOWN) { flow = flow.answerDashboard(SetupAnswer.UNKNOWN) }
                }
                flow.prompt?.let { prompt ->
                    AskHermesPrompt(prompt)
                    ActionButton(tr("Dashboard is ready"), ConduitColors.Accent) { flow = flow.confirmDashboardReady() }
                }
            }
            SetupStep.ACCESS_METHOD -> {
                InfoSection(tr("How will this phone reach Hermes?")) {
                    Footnote(tr("Pick how Conduit should reach your self-hosted Hermes dashboard. You can change this later."))
                    MethodRow(tr("I’m on the same network as Hermes"), tr("Use this when Conduit and the Hermes machine are on the same home or local network.")) {
                        flow = flow.selectMethod(AccessMethod.LAN)
                    }
                    MethodRow("Tailscale", tr("Use Tailscale when you want to reach Hermes securely while away from home."), tr("Recommended for remote access")) {
                        flow = flow.selectMethod(AccessMethod.TAILSCALE)
                    }
                    MethodRow(tr("Cloudflare Tunnel (free)"), tr("No Tailscale needed: Cloudflare gives the dashboard a public HTTPS address you enter in Conduit."), tr("Free to use")) {
                        flow = flow.selectMethod(AccessMethod.CLOUDFLARE)
                    }
                    MethodRow(tr("I already have a domain or reverse proxy"), tr("Use this if you already access Hermes through an HTTPS hostname you manage.")) {
                        flow = flow.selectMethod(AccessMethod.REVERSE_PROXY)
                    }
                    AnswerRow(tr("I’m not sure"), notSure, mark = if (notSure) "⌃" else "⌄") { notSure = !notSure }
                    if (notSure) {
                        Bullet(tr("Using Conduit at home, on the same network as the Hermes machine? Choose “I’m on the same network as Hermes”."))
                        Bullet(tr("Need access away from home without existing remote access? Choose Tailscale — the simplest secure option."))
                        Bullet(tr("Want a free public address without Tailscale's install? Choose Cloudflare Tunnel."))
                        Bullet(tr("Already operating an HTTPS domain or reverse proxy for Hermes? Choose “I already have a domain or reverse proxy”."))
                    }
                }
            }
            SetupStep.LAN -> Branch(
                tr("Same network as Hermes"),
                tr("Here is what you will need to connect Conduit over your local network:"),
                flow,
                checks = listOf(
                    tr("The Hermes dashboard is running."),
                    tr("You can sign in to the Hermes dashboard."),
                    tr("You know the Hermes machine’s local IP address."),
                    tr("You know the dashboard port."),
                    tr("This device is on the same reachable network."),
                ),
                onReady = { flow = flow.confirmDetailsReady() },
            )
            SetupStep.TAILSCALE -> Branch(
                tr("Reach Hermes with Tailscale"),
                tr("Tailscale gives you secure access from anywhere, including the recommended Tailscale Serve path:"),
                flow,
                numbered = listOf(
                    tr("Tailscale is installed on the Hermes machine."),
                    tr("Tailscale is installed on this phone."),
                    tr("Both are signed in to the same tailnet."),
                    tr("The Hermes dashboard is running."),
                    tr("Hermes configures Tailscale Serve for the dashboard."),
                    tr("Hermes tells you the address to enter into Conduit."),
                ),
                note = tr("Conduit never installs or configures Tailscale, and it doesn’t assume an address or port — Hermes tells you what to use."),
                onReady = { flow = flow.confirmDetailsReady() },
            )
            SetupStep.CLOUDFLARE -> Branch(
                tr("Reach Hermes with a Cloudflare Tunnel"),
                tr("A free Cloudflare Tunnel gives Conduit a public HTTPS address for your dashboard — no Tailscale needed:"),
                flow,
                numbered = listOf(
                    tr("cloudflared is installed on the Hermes machine."),
                    tr("The Hermes dashboard is running."),
                    tr("Hermes starts a quick tunnel for the dashboard (cloudflared tunnel --url http://localhost:9119, with your dashboard port), or a named tunnel on your own domain."),
                    tr("Hermes tells you the address to enter into Conduit."),
                ),
                note = tr("A quick tunnel's address changes when it restarts, and anyone who finds it can try to sign in — keep your dashboard password strong. A named tunnel on your own domain (optionally behind Cloudflare Access) is steadier. Conduit itself never exposes your machine; the tunnel runs on the Hermes machine.") +
                    " " +
                    tr("If the tunnel sits behind Cloudflare Access, create a service token there and paste its Client ID and secret on the sign-in screen."),
                onReady = { flow = flow.confirmDetailsReady() },
            )
            SetupStep.REVERSE_PROXY -> Branch(
                tr("Use your existing HTTPS domain"),
                tr("This branch is only for HTTPS infrastructure you already operate — Conduit does not guide you through creating one."),
                flow,
                bullets = listOf(
                    tr("Your existing HTTPS Hermes dashboard URL — for example https://hermes.example.com, https://hermes.example.com:9443, or https://example.com/hermes."),
                    tr("Any custom port."),
                    tr("Any path prefix your proxy uses."),
                    tr("A way to sign in to the dashboard."),
                ),
                bulletsHeader = tr("You will need:"),
                note = tr("Conduit will not ask you to expose a raw public port, create firewall rules, or bypass certificate checks."),
                onReady = { flow = flow.confirmDetailsReady() },
            )
            SetupStep.CONNECTION_DETAILS -> {
                val draft = flow.draft
                val method = flow.method
                InfoSection(tr(draft.methodTitle)) {
                    val usesFullURL = draft.usesExistingAddress || method == AccessMethod.REVERSE_PROXY || method == AccessMethod.CLOUDFLARE
                    when {
                        draft.usesExistingAddress -> {
                            Footnote(tr("Review or edit your current dashboard address, including its port and path."))
                            SetupField(
                                label = tr("Dashboard address"),
                                value = draft.existingServerURL,
                                enabled = true,
                            ) { flow = flow.updateDraft(draft.copy(existingServerURL = it)) }
                        }
                        method == AccessMethod.LAN -> {
                            Footnote(tr("Enter the local IP address and port Hermes gave you. You don’t need to type http://."))
                            SetupField(
                                label = tr("Private LAN IP address"),
                                value = draft.lan.host,
                                enabled = true,
                            ) { flow = flow.updateDraft(draft.copy(lan = draft.lan.copy(host = it))) }
                            SetupField(
                                label = tr("Port"),
                                value = draft.lan.port,
                                enabled = true,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                            ) { flow = flow.updateDraft(draft.copy(lan = draft.lan.copy(port = it))) }
                        }
                        method == AccessMethod.TAILSCALE -> {
                            Footnote(tr("Enter the Tailscale hostname or address Hermes gave you. Tailscale Serve hostnames use HTTPS; leave the port blank unless Hermes supplied one."))
                            SetupField(
                                label = tr("Tailscale hostname / address"),
                                value = draft.tailscale.host,
                                enabled = true,
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    capitalization = KeyboardCapitalization.None,
                                ),
                            ) { flow = flow.updateDraft(draft.copy(tailscale = draft.tailscale.copy(host = it))) }
                            SetupField(
                                label = tr("Port (optional)"),
                                value = draft.tailscale.port,
                                enabled = true,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                            ) { flow = flow.updateDraft(draft.copy(tailscale = draft.tailscale.copy(port = it))) }
                            if (!ConnectionSetupAddressBuilder.isServeHostname(draft.tailscale.host)) {
                                Text(
                                    tr("Scheme"),
                                    color = ConduitColors.TextSecondary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ConnectionSetupScheme.entries.forEach { scheme ->
                                        val label = scheme.rawValue.uppercase()
                                        AnswerRow(label, draft.tailscaleScheme == scheme) {
                                            flow = flow.updateDraft(draft.copy(tailscaleScheme = scheme))
                                        }
                                    }
                                }
                                Footnote(tr("For a direct address, choose the scheme Hermes supplied."))
                            }
                        }
                        usesFullURL -> {
                            Footnote(tr("Paste the full HTTPS dashboard address Hermes supplied, including any port or path."))
                            SetupField(
                                label = tr("Dashboard address"),
                                value = draft.reverseProxyURL,
                                enabled = true,
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    capitalization = KeyboardCapitalization.None,
                                ),
                            ) { flow = flow.updateDraft(draft.copy(reverseProxyURL = it)) }
                        }
                        else -> Footnote(tr("Choose a connection method"))
                    }
                    flow.validationError?.let { error ->
                        Text(error.message, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                    } ?: flow.builtAddress?.let { address ->
                        MetricRow(tr("Dashboard address"), address)
                    }
                    ActionButton(tr("Continue"), ConduitColors.Accent) { flow = flow.submitDetails() }
                }
            }
            SetupStep.DONE -> InfoSection(tr("You have what you need")) {
                val address = flow.builtAddress
                if (fromSignIn) {
                    // First run (iOS login screen entry): the hand-off fills the
                    // address field, not a Change Connection sign-out.
                    Footnote(tr("Next, enter the address Hermes gave you on the sign-in screen."))
                    ActionButton(tr("Enter the address"), ConduitColors.Accent) {
                        if (address != null) onUseAddress(address) else onClose()
                    }
                } else {
                    Footnote(tr("Next, enter the address Hermes gave you on the sign-in screen. Change Connection signs out of this dashboard so you can enter it."))
                    ActionButton(tr("Change Connection"), ConduitColors.Accent) {
                        if (address != null) onUseAddress(address) else onClose()
                    }
                    ActionButton(tr("Done"), ConduitColors.Aura, onClick = onClose)
                }
            }
        }
    }
}

@Composable
private fun Branch(
    title: String,
    intro: String,
    flow: SetupFlow,
    checks: List<String> = emptyList(),
    numbered: List<String> = emptyList(),
    bullets: List<String> = emptyList(),
    bulletsHeader: String? = null,
    note: String? = null,
    onReady: () -> Unit,
) {
    InfoSection(title) {
        Footnote(intro)
        bulletsHeader?.let { Text(it, color = ConduitColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        checks.forEach { Marked("✓", ConduitColors.Success, it) }
        numbered.forEachIndexed { i, line -> Marked("${i + 1}.", ConduitColors.TextSecondary, line) }
        bullets.forEach { Bullet(it) }
        note?.let { Footnote(it) }
    }
    flow.prompt?.let { AskHermesPrompt(it) }
    ActionButton(tr("I have the connection details"), ConduitColors.Accent, onClick = onReady)
}

@Composable
private fun Marked(marker: String, color: androidx.compose.ui.graphics.Color, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(marker, color = color, fontSize = 13.sp)
        Text(text, color = ConduitColors.TextPrimary, fontSize = 14.sp, lineHeight = 18.sp)
    }
}

@Composable
private fun Bullet(text: String) = Marked("•", ConduitColors.TextSecondary, text)

@Composable
private fun AnswerRow(title: String, selected: Boolean, mark: String = if (selected) "✓" else "", onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = ConduitColors.TextPrimary, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Text(mark, color = ConduitColors.Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MethodRow(title: String, detail: String, badge: String? = null, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = ConduitColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text("›", color = ConduitColors.TextSecondary, fontSize = 18.sp)
        }
        badge?.let { Text(it, color = ConduitColors.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
        Text(detail, color = ConduitColors.TextSecondary, fontSize = 13.sp, lineHeight = 17.sp)
    }
}

/** The copyable prompt for Hermes (iOS `AskHermesPromptView`): the text in a quiet well and a Copy button. */
@Composable
private fun AskHermesPrompt(prompt: SetupPrompt) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(prompt) { mutableStateOf(false) }
    InfoSection(tr(prompt.title)) {
        Text(
            tr(prompt.text),
            color = ConduitColors.TextPrimary,
            fontSize = 14.sp,
            lineHeight = 19.sp,
            modifier = Modifier
                .fillMaxWidth()
                .background(ConduitColors.overlay(0.05f), RoundedCornerShape(14.dp))
                .padding(12.dp),
        )
        ActionButton(if (copied) tr("Copied") else tr("Copy Prompt"), ConduitColors.Accent) {
            clipboard.setText(AnnotatedString(tr(prompt.text)))
            copied = true
        }
    }
}

/** One labelled text input in the address form. */
@Composable
private fun SetupField(
    label: String,
    value: String,
    enabled: Boolean,
    keyboardOptions: KeyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
    onChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = ConduitColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            enabled = enabled,
            keyboardOptions = keyboardOptions,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
