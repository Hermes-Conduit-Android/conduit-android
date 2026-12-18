package app.conduit.android.data

/** The answer offered on a readiness question (iOS `ConnectionSetupAnswer`). */
enum class SetupAnswer { YES, NO, UNKNOWN }

/** The supported ways to reach a self-hosted Hermes dashboard (iOS `ConnectionAccessMethod` plus the free Cloudflare Tunnel): a closed set, no public-port path. */
enum class AccessMethod { LAN, TAILSCALE, CLOUDFLARE, REVERSE_PROXY }

/** One screen of the guided Connection Setup (iOS `ConnectionSetupStep`, the first-run part). */
enum class SetupStep { DASHBOARD, ACCESS_METHOD, LAN, TAILSCALE, CLOUDFLARE, REVERSE_PROXY, CONNECTION_DETAILS, DONE }

/**
 * The copyable "Ask Hermes" prompts (iOS `ConnectionSetupPrompt`, copied word
 * for word). Each keeps dashboard authentication on and never asks to expose a port.
 */
enum class SetupPrompt(val title: String, val text: String) {
    DASHBOARD_NOT_RUNNING(
        "Ask Hermes to set up the dashboard",
        "Please get Hermes' web app ready for Conduit. If Hermes' gateway already serves its web app (webapp.enabled in config.yaml), use that. If a standalone `hermes dashboard` already runs, keep using it. Otherwise turn the web app on in the gateway rather than starting a separate `hermes dashboard`. Make sure it requires authentication, and tell me which port it is using when it is ready. Do not disable authentication.",
    ),
    DASHBOARD_UNKNOWN(
        "Ask Hermes to check the dashboard",
        "Please check whether Hermes' web app is currently running: the gateway's web app (webapp.enabled in config.yaml) or a standalone `hermes dashboard`. If one is, keep using it and tell me which port it uses. If neither is, turn the web app on in the gateway rather than starting a separate `hermes dashboard`. Make sure dashboard authentication remains enabled.",
    ),
    LAN_DETAILS(
        "Ask Hermes for your connection details",
        "Please make sure the Hermes dashboard is reachable from other devices on my local network, then tell me the machine's local IP address and the dashboard port I should use with Hermes Conduit. Keep dashboard authentication enabled.",
    ),
    TAILSCALE_SERVE(
        "Ask Hermes to configure Tailscale Serve",
        "Please check whether the Hermes dashboard is running. Make sure Tailscale is available on this machine, then configure Tailscale Serve so I can securely access the dashboard from my phone. Keep dashboard authentication enabled. When it is ready, tell me the hostname/address and port I should use with Hermes Conduit.",
    ),
    REVERSE_PROXY_DETAILS(
        "Ask Hermes to confirm your HTTPS address",
        "Please confirm the HTTPS URL I should use to access the Hermes dashboard through my existing reverse proxy, including any custom port or path prefix. Also confirm that dashboard authentication remains enabled.",
    ),
    CLOUDFLARE_TUNNEL(
        "Ask Hermes to set up a Cloudflare Tunnel",
        "Please put my Hermes dashboard behind a free Cloudflare Tunnel so I can reach Conduit from anywhere without Tailscale: a quick tunnel is fine to start (cloudflared tunnel --url http://localhost:<dashboard port>), or a named tunnel on a domain I own if I have one. Keep dashboard authentication enabled, and tell me the exact HTTPS address to enter in Conduit.",
    ),
}

/**
 * The assistant's state: a path of steps and the answers given (iOS
 * `ConnectionSetupFlow`, first-run routing). Immutable, so each transition
 * returns the next state; the view only renders [step].
 *
 * Yes on "Is your Hermes dashboard running?" moves on; No / I don't know keep
 * the question with its Ask Hermes guidance until the user confirms it is ready.
 */
data class SetupFlow(
    val path: List<SetupStep> = listOf(SetupStep.DASHBOARD),
    val dashboardAnswer: SetupAnswer? = null,
    val method: AccessMethod? = null,
    val draft: ConnectionSetupDraft = ConnectionSetupDraft(),
    val validationError: ConnectionSetupValidationError? = null,
) {
    val step: SetupStep get() = path.last()
    val canGoBack: Boolean get() = path.size > 1

    /** 1-based position of the numbered first-run questions, else null (iOS `progressStep`). */
    val progressStep: Int?
        get() = when (step) {
            SetupStep.DASHBOARD -> 1
            SetupStep.ACCESS_METHOD -> 2
            else -> null
        }

    private fun advance(to: SetupStep) = copy(path = path + to)

    fun back(): SetupFlow =
        if (canGoBack) copy(path = path.dropLast(1), validationError = null) else this

    fun answerDashboard(answer: SetupAnswer): SetupFlow {
        val next = copy(dashboardAnswer = answer)
        return if (answer == SetupAnswer.YES && step == SetupStep.DASHBOARD) next.advance(SetupStep.ACCESS_METHOD) else next
    }

    /** "Dashboard is ready", after the No / I don't know guidance; a no-op anywhere else. */
    fun confirmDashboardReady(): SetupFlow =
        if (step == SetupStep.DASHBOARD) advance(SetupStep.ACCESS_METHOD) else this

    fun selectMethod(method: AccessMethod): SetupFlow {
        if (step != SetupStep.ACCESS_METHOD) return this
        val to = when (method) {
            AccessMethod.LAN -> SetupStep.LAN
            AccessMethod.TAILSCALE -> SetupStep.TAILSCALE
            AccessMethod.CLOUDFLARE -> SetupStep.CLOUDFLARE
            AccessMethod.REVERSE_PROXY -> SetupStep.REVERSE_PROXY
        }
        return copy(
            method = method,
            draft = draft.copy(accessMethod = method, usesExistingAddress = false),
        ).advance(to)
    }

    /** "I have the connection details" on a branch screen: opens the address form. */
    fun confirmDetailsReady(): SetupFlow =
        if (step in BRANCHES) advance(SetupStep.CONNECTION_DETAILS) else this

    /** Edits the address form; any change clears the previous validation error. */
    fun updateDraft(draft: ConnectionSetupDraft): SetupFlow =
        if (step == SetupStep.CONNECTION_DETAILS) copy(draft = draft, validationError = null) else this

    /** The dashboard address the form currently builds, or null while it is incomplete. */
    val builtAddress: String?
        get() = try {
            ConnectionSetupAddressBuilder.build(draft)
        } catch (_: ConnectionSetupValidationError) {
            null
        }

    /**
     * "Continue" on the address form: validates and builds the address with
     * [ConnectionSetupAddressBuilder], moving to the hand-off only when it is
     * valid; a failure stays on the form with its message.
     */
    fun submitDetails(): SetupFlow {
        if (step != SetupStep.CONNECTION_DETAILS) return this
        return try {
            ConnectionSetupAddressBuilder.build(draft)
            copy(validationError = null).advance(SetupStep.DONE)
        } catch (e: ConnectionSetupValidationError) {
            copy(validationError = e)
        }
    }

    /** The Ask Hermes prompt shown on the current screen, if any. */
    val prompt: SetupPrompt?
        get() = when (step) {
            SetupStep.DASHBOARD -> when (dashboardAnswer) {
                SetupAnswer.NO -> SetupPrompt.DASHBOARD_NOT_RUNNING
                SetupAnswer.UNKNOWN -> SetupPrompt.DASHBOARD_UNKNOWN
                else -> null
            }
            SetupStep.LAN -> SetupPrompt.LAN_DETAILS
            SetupStep.TAILSCALE -> SetupPrompt.TAILSCALE_SERVE
            SetupStep.CLOUDFLARE -> SetupPrompt.CLOUDFLARE_TUNNEL
            SetupStep.REVERSE_PROXY -> SetupPrompt.REVERSE_PROXY_DETAILS
            else -> null
        }

    private companion object {
        val BRANCHES = setOf(SetupStep.LAN, SetupStep.TAILSCALE, SetupStep.CLOUDFLARE, SetupStep.REVERSE_PROXY)
    }
}
