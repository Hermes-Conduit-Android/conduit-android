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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import app.conduit.android.ConduitApp
import app.conduit.android.data.AccessMethod
import app.conduit.android.data.ConnectionSetupAddressBuilder
import app.conduit.android.data.ConnectionSetupDraft
import app.conduit.android.data.ConnectionSetupResult
import app.conduit.android.data.ConnectionSetupScheme
import app.conduit.android.data.ConnectionSetupStageState
import app.conduit.android.data.ConnectionSetupTestEvent
import app.conduit.android.data.ConnectionSetupTestFailure
import app.conduit.android.data.ConnectionSetupTestStage
import app.conduit.android.data.ConnectionSetupTestState
import app.conduit.android.data.ConnectionSetupValidationError
import app.conduit.android.data.DashboardConnectionSetupProbe
import app.conduit.android.data.testConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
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
 * [ConnectionSetupAddressBuilder]), the staged connection test
 * ([ConnectionSetupTestState] / [DashboardConnectionSetupProbe]), Review, and
 * the hand-off of the validated address to the sign-in screen. Strictly
 * opt-in and stores nothing. A certificate failure opens [ServerCertificateScreen].
 * Not built yet: iOS's Repair mode and Cloudflare Access troubleshooting page;
 * a Cloudflare Access service token is entered on the sign-in screen or under
 * Settings > Connection.
 */
@Composable
fun ConnectionSetupAssistant(onUseAddress: (ConnectionSetupResult) -> Unit, onClose: () -> Unit, fromSignIn: Boolean = false) {
    var flow by remember { mutableStateOf(SetupFlow()) }
    var notSure by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val probe = remember {
        // The app's shared client has readTimeout = 0 (for WebSockets): the
        // probe needs bounded timeouts so a stalled host cannot hang the test.
        (context.applicationContext as? ConduitApp)?.httpClient?.let { base ->
            val bounded = base.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
            DashboardConnectionSetupProbe(bounded)
        }
    }
    var probeJob by remember { mutableStateOf<Job?>(null) }
    var insecureConfirmed by remember { mutableStateOf(false) }

    // Fail whichever stage is actually running (never a later stage, which
    // would leave the running row spinning and block Try Again).
    fun failRunning(generation: Int) {
        val stage = ConnectionSetupTestStage.entries.firstOrNull { stage ->
            flow.testState[stage] == ConnectionSetupStageState.Running
        } ?: ConnectionSetupTestStage.SERVER
        flow = flow.applyTestEvent(
            ConnectionSetupTestEvent.Failed(stage, ConnectionSetupTestFailure.UNEXPECTED), generation,
        )
    }

    // One staged test run: snapshot the current draft's address/credentials and
    // tag every event with this run's generation so a late result from an
    // abandoned run can never overwrite newer state.
    fun startTest() {
        val started = flow.beginTest()
        if (started === flow) return
        probeJob?.cancel()
        probeJob = null
        val generation = started.testGeneration
        // Build the configuration BEFORE marking a stage running: a validation
        // failure must not leave the server row spinning forever.
        val configuration = try {
            started.draft.testConfiguration()
        } catch (e: ConnectionSetupValidationError) {
            flow = started.copy(validationError = e)
            return
        }
        flow = started.applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.SERVER), generation)
        val current = probe
        if (current == null) {
            failRunning(generation)
            return
        }
        probeJob = scope.launch {
            try {
                current.run(configuration) { event -> flow = flow.applyTestEvent(event, generation) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Anything the probe did not classify still has to end the run.
                failRunning(generation)
            }
        }
    }

    // Public http:// is withheld behind the #104 unencrypted-connection confirmation.
    val testingAddress = flow.builtAddress ?: flow.draft.existingServerURL
    val needsInsecureConfirm = flow.step == SetupStep.CONNECTION_TEST &&
        !insecureConfirmed && SignInViewModel.insecureWarning(testingAddress)

    LaunchedEffect(flow.step, insecureConfirmed) {
        if (flow.step == SetupStep.CONNECTION_TEST && flow.testState == ConnectionSetupTestState() &&
            !needsInsecureConfirm
        ) {
            startTest()
        }
        if (flow.step != SetupStep.CONNECTION_TEST) {
            probeJob?.cancel()
            probeJob = null
            insecureConfirmed = false
        }
    }
    LaunchedEffect(flow.draft) { insecureConfirmed = false }
    DisposableEffect(Unit) { onDispose { probeJob?.cancel() } }

    var certificateAddress by rememberSaveable { mutableStateOf<String?>(null) }
    certificateAddress?.let {
        ServerCertificateScreen(it, onBack = { certificateAddress = null })
        return
    }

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
                InfoSection(draft.methodTitle) {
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
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
            SetupStep.LOGIN_CREDENTIALS -> {
                InfoSection(tr("Dashboard credentials")) {
                    Footnote(tr("Use your Hermes dashboard username and password. These are not your Tailscale, Cloudflare, or device credentials."))
                    SetupField(
                        label = tr("Dashboard username"),
                        value = flow.draft.username,
                        enabled = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
                    ) { flow = flow.updateCredentials(it, flow.draft.password) }
                    SetupField(
                        label = tr("Dashboard password"),
                        value = flow.draft.password,
                        enabled = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                            capitalization = KeyboardCapitalization.None,
                        ),
                        visualTransformation = PasswordVisualTransformation(),
                    ) { flow = flow.updateCredentials(flow.draft.username, it) }
                    flow.validationError?.let { error ->
                        Text(error.message, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                    }
                    ActionButton(tr("Continue"), ConduitColors.Accent) { flow = flow.submitCredentials() }
                }
            }
            SetupStep.CONNECTION_TEST -> {
                if (needsInsecureConfirm) {
                    InfoSection(tr("Unencrypted connection")) {
                        Footnote(tr("This http:// address isn't on a private or Tailscale network. Testing will send your dashboard credentials unencrypted."))
                        ActionButton(tr("Continue"), ConduitColors.Accent) { insecureConfirmed = true }
                    }
                } else InfoSection(tr("Test connection")) {
                    Footnote(tr("Conduit will check the dashboard address and how it signs in, and try a username and password only if you entered them. Nothing is saved, and Conduit won’t connect yet — you’ll confirm everything on the Review screen."))
                    MetricRow(tr("Dashboard address"), flow.draft.let { d -> flow.builtAddress ?: d.existingServerURL })
                    ConnectionSetupTestStage.entries.forEach { stage ->
                        val state = flow.testState[stage]
                        val mark = when (state) {
                            ConnectionSetupStageState.Succeeded -> "✓"
                            ConnectionSetupStageState.Running -> "…"
                            is ConnectionSetupStageState.Failed -> "✗"
                            else -> "•"
                        }
                        val color = when (state) {
                            ConnectionSetupStageState.Succeeded -> ConduitColors.Success
                            is ConnectionSetupStageState.Failed -> ConduitColors.Error
                            else -> ConduitColors.TextSecondary
                        }
                        Marked(mark, color, flow.testState.rowLabel(stage))
                    }
                    flow.validationError?.let { error ->
                        Text(error.message, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                    }
                    flow.testState.failedFailure?.let { failure ->
                        Text(failure.message, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                    } ?: flow.testState.terminalMessage?.takeIf { flow.testState.requiresCredentials }?.let { message ->
                        Text(message, color = ConduitColors.TextSecondary, fontSize = 13.sp, lineHeight = 17.sp)
                    }
                    when {
                        flow.testState.requiresCredentials -> ActionButton(tr("Enter Credentials"), ConduitColors.Accent) {
                            flow = flow.editAfterFailedTest(SetupStep.LOGIN_CREDENTIALS)
                        }
                        flow.testState.failedStage != null -> {
                            val failure = flow.testState.failedFailure
                            if (failure?.offersRetry != false) {
                                ActionButton(tr("Try Again"), ConduitColors.Accent) { startTest() }
                            }
                            val editCredentials = flow.testState.failedStage == ConnectionSetupTestStage.AUTHENTICATION
                            ActionButton(
                                if (editCredentials) tr("Edit Credentials") else tr("Edit Connection Details"),
                                ConduitColors.Aura,
                            ) {
                                flow = flow.editAfterFailedTest(
                                    if (editCredentials) SetupStep.LOGIN_CREDENTIALS else SetupStep.CONNECTION_DETAILS,
                                )
                            }
                            if (failure?.offersCertificateHelp == true) {
                                ActionButton(tr("HTTPS & certificates"), ConduitColors.Aura) { certificateAddress = testingAddress }
                            }
                        }
                        flow.testState.isRunning -> Footnote(tr("Testing…"))
                        flow.canUseSettings -> ActionButton(tr("Continue"), ConduitColors.Accent) {
                            flow = flow.continueToReview()
                        }
                        else -> {
                            // Still pending (e.g. no probe available): allow a manual retry.
                            ActionButton(tr("Try Again"), ConduitColors.Accent) { startTest() }
                        }
                    }
                }
            }
            SetupStep.REVIEW -> {
                val accepted = flow.complete()
                InfoSection(tr("Review")) {
                    flow.testState.terminalMessage?.let { Footnote(it) }
                    if (accepted != null) {
                        MetricRow(tr("Connection method"), flow.draft.methodTitle)
                        MetricRow(tr("Dashboard address"), accepted.serverURL)
                        if (accepted.username.isNotBlank()) MetricRow(tr("Username"), accepted.username)
                        if (flow.draft.hasUsableCredentials) {
                            MetricRow(tr("Password"), tr("Entered"))
                        } else if (flow.testState.interactiveSignIn != null) {
                            MetricRow(tr("Password"), tr("None — browser sign-in"))
                        }
                        if (fromSignIn) {
                            ActionButton(tr("Use these settings"), ConduitColors.Accent) {
                                onUseAddress(accepted)
                            }
                        } else {
                            Footnote(tr("Change Connection signs out of this dashboard so you can enter the new address."))
                            ActionButton(tr("Change Connection"), ConduitColors.Accent) {
                                onUseAddress(accepted)
                            }
                            ActionButton(tr("Done"), ConduitColors.Aura, onClick = onClose)
                        }
                    } else {
                        val error = flow.acceptedResult().exceptionOrNull() as? ConnectionSetupValidationError
                        Text(error?.message ?: tr("Enter a valid dashboard URL."), color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                    }
                    ActionButton(tr("Edit connection details"), ConduitColors.Aura) {
                        flow = flow.editAfterReview(SetupStep.CONNECTION_DETAILS)
                    }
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
internal fun AskHermesPrompt(prompt: SetupPrompt) {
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
    visualTransformation: VisualTransformation = VisualTransformation.None,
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
            visualTransformation = visualTransformation,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
