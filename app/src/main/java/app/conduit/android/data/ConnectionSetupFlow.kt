package app.conduit.android.data

/** The answer offered on a readiness question (iOS `ConnectionSetupAnswer`). */
enum class SetupAnswer { YES, NO, UNKNOWN }

/** The supported ways to reach a self-hosted Hermes dashboard (iOS `ConnectionAccessMethod` plus the free Cloudflare Tunnel): a closed set, no public-port path. */
enum class AccessMethod { LAN, TAILSCALE, CLOUDFLARE, REVERSE_PROXY }

/** One screen of the guided Connection Setup (iOS `ConnectionSetupStep`, the first-run part). */
enum class SetupStep {
    DASHBOARD, ACCESS_METHOD, LAN, TAILSCALE, CLOUDFLARE, REVERSE_PROXY, CONNECTION_DETAILS,
    LOGIN_CREDENTIALS, CONNECTION_TEST, REVIEW,
}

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
    CERTIFICATE_FINGERPRINT(
        "Ask Hermes for the certificate’s fingerprint",
        "Please tell me the SHA-256 fingerprint of the TLS certificate my Hermes dashboard serves, and of the root certificate that issued it if there is one, so I can check it before I trust it on my phone. Only read the certificates; don't change them. Keep dashboard authentication enabled.",
    ),
    SIGN_IN_CODE(
        "Ask Hermes for a sign-in code",
        "Please make me a sign-in code for Hermes Conduit. It is this link, with each value percent-encoded: conduit://connect?url=ADDRESS&username=USERNAME&password=PASSWORD. For ADDRESS, use the full dashboard address my phone reaches, with http:// or https://, such as its Tailscale or local network address, never localhost. Leave out the password if you don't know it. If we are talking in a terminal, show the link there as a QR code so the password stays out of chat history; otherwise send me the link. Keep dashboard authentication enabled.",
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
    val testState: ConnectionSetupTestState = ConnectionSetupTestState(),
    val testGeneration: Int = 0,
    val testValidated: Boolean = false,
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
        if (!canGoBack) this
        else if (step == SetupStep.REVIEW) {
            // Skip the auto-running test screen: arriving there with a reset
            // state would immediately re-run and bounce straight back to Review.
            copy(path = path.dropLast(2), validationError = null).resetTest()
        } else if (step == SetupStep.CONNECTION_TEST) {
            copy(path = path.dropLast(1), validationError = null).resetTest()
        } else {
            copy(path = path.dropLast(1), validationError = null)
        }

    /** Leaves Review for the step owning the inputs (truncates the path there). */
    fun editAfterReview(target: SetupStep): SetupFlow {
        if (step != SetupStep.REVIEW) return this
        if (target != SetupStep.CONNECTION_DETAILS && target != SetupStep.LOGIN_CREDENTIALS) return this
        return if (target in path) {
            copy(path = path.subList(0, path.indexOf(target) + 1).toList(), validationError = null).resetTest()
        } else {
            copy(path = path.dropLast(2) + target, validationError = null).resetTest()
        }
    }

    private fun resetTest(): SetupFlow = copy(
        testState = ConnectionSetupTestState(),
        testValidated = false,
        testGeneration = testGeneration + 1,
    )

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
        ).resetTest().advance(to)
    }

    /** "I have the connection details" on a branch screen: opens the address form. */
    fun confirmDetailsReady(): SetupFlow =
        if (step in BRANCHES) advance(SetupStep.CONNECTION_DETAILS) else this

    /** Edits the address form; any change clears the previous error and any test result. */
    fun updateDraft(draft: ConnectionSetupDraft): SetupFlow =
        if (step == SetupStep.CONNECTION_DETAILS) {
            copy(
                draft = draft,
                validationError = null,
                testState = ConnectionSetupTestState(),
                testValidated = false,
                testGeneration = testGeneration + 1,
            )
        } else {
            this
        }

    /** Edits the credentials (credentials step, or the fields shown on the form/test). */
    fun updateCredentials(username: String, password: String): SetupFlow =
        if (step == SetupStep.CONNECTION_DETAILS || step == SetupStep.LOGIN_CREDENTIALS || step == SetupStep.CONNECTION_TEST) {
            copy(
                draft = draft.copy(username = username, password = password),
                validationError = null,
                testState = ConnectionSetupTestState(),
                testValidated = false,
                testGeneration = testGeneration + 1,
            )
        } else {
            this
        }

    /** The dashboard address the form currently builds, or null while it is incomplete. */
    val builtAddress: String?
        get() = try {
            ConnectionSetupAddressBuilder.build(draft)
        } catch (_: ConnectionSetupValidationError) {
            null
        }

    /**
     * "Continue" on the address form: validates and builds the address with
     * [ConnectionSetupAddressBuilder]; credentials typed here open the
     * credentials step, otherwise the staged connection test starts.
     */
    fun submitDetails(): SetupFlow {
        if (step != SetupStep.CONNECTION_DETAILS) return this
        return try {
            ConnectionSetupAddressBuilder.build(draft)
            if (draft.hasCredentialInput) {
                copy(validationError = null).advance(SetupStep.LOGIN_CREDENTIALS)
            } else {
                enterConnectionTest()
            }
        } catch (e: ConnectionSetupValidationError) {
            copy(validationError = e)
        }
    }

    /** "Continue" on the credentials step: needs both fields before testing. */
    fun submitCredentials(): SetupFlow {
        if (step != SetupStep.LOGIN_CREDENTIALS) return this
        return try {
            // Clearing both fields is a deliberate credential-less test (the
            // dashboard may be a browser/token one); half-filled still errors.
            if (draft.hasCredentialInput) draft.result()
            enterConnectionTest()
        } catch (e: ConnectionSetupValidationError) {
            copy(validationError = e)
        }
    }

    private fun enterConnectionTest(): SetupFlow = copy(
        path = if (step == SetupStep.CONNECTION_TEST) path else path + SetupStep.CONNECTION_TEST,
        validationError = null,
        testState = ConnectionSetupTestState(),
        testValidated = false,
    ).resetTest()

    /** Starts a fresh test run on the test step; a running probe or another step is a no-op. */
    fun beginTest(): SetupFlow =
        if (step != SetupStep.CONNECTION_TEST || testState.isRunning) this
        else copy(testState = ConnectionSetupTestState(), testValidated = false, testGeneration = testGeneration + 1)

    /**
     * Applies one probe event from the run tagged [generation]; stale runs
     * are ignored. A terminal good outcome seals the current draft and moves
     * to Review; `requiresCredentials` and failures stay on the test screen.
     */
    fun applyTestEvent(event: ConnectionSetupTestEvent, generation: Int): SetupFlow {
        if (generation != testGeneration || step != SetupStep.CONNECTION_TEST) return this
        val next = testState.apply(event)
        // Judge terminality by the resulting state, not the event's shape: a
        // terminal outcome only counts once the earlier stages passed, and a
        // late/duplicate event that did not change the state never advances.
        val terminal = next.allSucceeded || next.requiresInteractiveOrToken
        return if (terminal) {
            copy(testState = next, testValidated = true).advance(SetupStep.REVIEW)
        } else {
            copy(testState = next)
        }
    }

    /** Leaves the test screen for the step owning the failed inputs; resets the test. */
    fun editAfterFailedTest(target: SetupStep): SetupFlow {
        if (step != SetupStep.CONNECTION_TEST) return this
        if (target != SetupStep.CONNECTION_DETAILS && target != SetupStep.LOGIN_CREDENTIALS) return this
        val base = if (target in path) {
            path.subList(0, path.indexOf(target) + 1).toList()
        } else {
            path.dropLast(1) + target
        }
        return copy(
            path = base,
            validationError = null,
            testState = ConnectionSetupTestState(),
            testValidated = false,
            testGeneration = testGeneration + 1,
        )
    }

    /** Whether the current draft passed the test (fully, or its interactive/token terminal outcome). */
    val canUseSettings: Boolean
        get() = testValidated && (testState.allSucceeded || testState.requiresInteractiveOrToken)

    /**
     * The result Review can hand off. Interactive, sign-in-choice and
     * session-token outcomes need only a valid address (discovery proved the
     * auth mode); every other missing credential stays a validation failure.
     */
    fun acceptedResult(): Result<ConnectionSetupResult> {
        try {
            return Result.success(draft.result())
        } catch (e: ConnectionSetupValidationError) {
            if (e == ConnectionSetupValidationError.CREDENTIALS_REQUIRED && testValidated && testState.requiresInteractiveOrToken) {
                return try {
                    Result.success(draft.testConfiguration())
                } catch (inner: ConnectionSetupValidationError) {
                    Result.failure(inner)
                }
            }
            return Result.failure(e)
        }
    }

    /** The one-shot hand-off at Review; null until the test validated this draft. */
    fun complete(): ConnectionSetupResult? =
        if (step == SetupStep.REVIEW && canUseSettings) acceptedResult().getOrNull() else null

    /** Continue from the test screen to Review when a current qualifying test exists. */
    fun continueToReview(): SetupFlow =
        if (step == SetupStep.CONNECTION_TEST && canUseSettings) advance(SetupStep.REVIEW) else this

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
