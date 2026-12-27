package app.conduit.android.ui

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.RegistryCredentialStore
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.net.AuthError
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardSignInDecision
import app.conduit.android.net.SocketSignInRefusedException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Sign-in code confirmation sheet (iOS `ConnectLinkSheet`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class ConnectLinkSheetTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    private fun waitUntil(condition: () -> Boolean) = composeRule.waitUntil(5_000) {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun auth(
        authRequired: Boolean = true,
        decision: DashboardSignInDecision = DashboardSignInDecision.Password,
    ) = SignInViewModelTest.FakeAuthSource(authRequired = authRequired, decision = decision)

    @Test
    fun `target resolution matches exact endpoint, keeps saved name, shows http scheme, and blocks duplicate code names`() {
        val home = SavedDashboardEntry("1", "https://home.example", name = "Home")
        val cafe = SavedDashboardEntry("2", "https://cafe.example", name = "Café")

        val matched = resolveConnectLinkTarget(
            ConnectLink("https://home.example", "eric", "pw", null, name = "Fake"),
            listOf(home, cafe),
        )
        assertEquals(home, matched.savedDashboard)
        assertEquals("Home", matched.displayName)
        assertEquals("home.example", matched.displayHost)
        assertNull(matched.codeName)

        // Matches DashboardRegistry.key case-insensitively on path as well.
        val pathEntry = SavedDashboardEntry("3", "https://home.example/Dash", name = "Path")
        val pathMatched = resolveConnectLinkTarget(
            ConnectLink("https://home.example/dash", "eric", "pw", null, name = "Other"),
            listOf(pathEntry),
        )
        assertEquals(pathEntry, pathMatched.savedDashboard)
        assertEquals("Path", pathMatched.displayName)
        assertNull(pathMatched.codeName)

        // Different scheme is a distinct registry endpoint: must not inherit Saved badge or hide http://.
        val differentScheme = resolveConnectLinkTarget(
            ConnectLink("http://home.example", "eric", "pw", null, name = "Home"),
            listOf(home, cafe),
        )
        assertNull(differentScheme.savedDashboard)
        assertNull(differentScheme.codeName)
        assertEquals("http://home.example", differentScheme.displayHost)

        val duplicate = resolveConnectLinkTarget(
            ConnectLink("https://evil.example", "eric", "pw", null, name = "cafe"),
            listOf(home, cafe),
        )
        assertNull(duplicate.savedDashboard)
        assertNull(duplicate.codeName)
        assertEquals("evil.example", duplicate.displayName)

        val fresh = resolveConnectLinkTarget(
            ConnectLink("https://192.168.1.20:9119", "eric", "pw", null, name = "Kitchen Mac"),
            listOf(home, cafe),
        )
        assertNull(fresh.savedDashboard)
        assertEquals("Kitchen Mac", fresh.codeName)
        assertEquals("Kitchen Mac", fresh.displayName)
        assertEquals("192.168.1.20:9119", fresh.displayHost)
    }

    @Test
    fun `renameIfUnique re-checks the live registry for diacritic collisions and creation ownership`() {
        val registry = DashboardRegistry(InMemoryRegistryStorage())
        val beforeOne = registry.creationSequence()
        registry.upsert(Credentials("https://one.example", AuthMode.Token("a")))
        // A second save within the same attempt (e.g. token/cookie rotation) must keep creation ownership.
        registry.upsert(Credentials("https://one.example", AuthMode.Token("a2")))
        registry.renameIfUnique("https://one.example", "Café", createdAfter = beforeOne)
        assertEquals("Café", registry.find("https://one.example")?.name)

        val beforeTwo = registry.creationSequence()
        registry.upsert(Credentials("https://two.example", AuthMode.Token("b")))
        registry.renameIfUnique("https://two.example", "cafe", createdAfter = beforeTwo)
        assertEquals("", registry.find("https://two.example")?.name)

        // Updating an already-existing unnamed entry after a new attempt's baseline must not adopt a code's name.
        val beforeRetryTwo = registry.creationSequence()
        registry.upsert(Credentials("https://two.example", AuthMode.Token("b2")))
        registry.renameIfUnique("https://two.example", "Fresh Name", createdAfter = beforeRetryTwo)
        assertEquals("", registry.find("https://two.example")?.name)
    }

    @Test
    fun `connect link sheet asks by name, waits for Sign in, and names the newly saved dashboard`() {
        val registry = DashboardRegistry(InMemoryRegistryStorage())
        val conn = FakeConnection()
        val vm = SignInViewModel(conn, auth(), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://192.168.1.20:9119", "eric", "pw", null, name = "Kitchen Mac")
        var signedInCount = 0

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = registry.dashboards(),
                    onApplyCodeName = { baseUrl, name, _ ->
                        registry.upsert(Credentials(baseUrl, AuthMode.Password("eric", "pw")))
                        registry.find(baseUrl)?.let { registry.rename(it.id, name) }
                    },
                    onSignedIn = { signedInCount++ },
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Sign in to Kitchen Mac?").assertExists()
        composeRule.onNodeWithText("New dashboard").assertExists()
        composeRule.onNodeWithText("The code includes the password.").assertExists()
        composeRule.onNodeWithText("Nothing is saved until the sign-in works.").assertExists()
        assertEquals(0, conn.signInCalls)

        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { signedInCount == 1 }
        assertEquals(1, conn.signInCalls)
        assertEquals("Kitchen Mac", registry.active()?.name)
    }

    @Test
    fun `passwordless code opens password form on Sign in without sending empty login`() {
        val conn = FakeConnection()
        val vm = SignInViewModel(conn, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", "eric", null, null)

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = emptyList(),
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("You type the password next.").assertExists()
        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { vm.state.value.step == SignInStep.Password }
        assertEquals(0, conn.signInCalls)
        composeRule.onNodeWithText("Password sign-in").assertExists()
    }

    @Test
    fun `rejected password from PasswordOrBrowser code moves to password form preserving browser option`() {
        val conn = FakeConnection(signInError = AuthError.BadCredentials)
        val vm = SignInViewModel(conn, auth(decision = DashboardSignInDecision.PasswordOrBrowser(provider = "oidc")), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", "eric", "wrong", null)

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = emptyList(),
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { vm.state.value.step == SignInStep.Password }
        assertEquals(1, conn.signInCalls)
        assertTrue(vm.state.value.browserOffer)
        assertEquals("oidc", vm.state.value.browserProvider)
        composeRule.onNodeWithText("Password sign-in").assertExists()
        composeRule.onNodeWithText("Sign in with browser").assertExists()
    }

    @Test
    fun `refused WebSocket session token opens token form with refusal message`() {
        val conn = FakeConnection(signInError = SocketSignInRefusedException(RuntimeException("HTTP 401")))
        val vm = SignInViewModel(conn, auth(decision = DashboardSignInDecision.SessionTokenOnly), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", null, null, "bad-token")

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = emptyList(),
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { vm.state.value.step == SignInStep.Token }
        assertEquals(1, conn.signInCalls)
        assertTrue(vm.state.value.error?.isNotBlank() == true)
        composeRule.onNodeWithText("Use token").assertExists()
    }

    @Test
    fun `localhost code explains it only works on Hermes computer and hides Sign in`() {
        val conn = FakeConnection()
        val vm = SignInViewModel(conn, auth(), startEmptyForNewDashboard = true)
        val link = ConnectLink("http://127.0.0.1:9119", "eric", "pw", null)

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = emptyList(),
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText(
            "This address only works on the computer running Hermes. Ask Hermes for its Tailscale or network address instead.",
        ).assertExists()
        composeRule.onNodeWithText("Sign in").assertDoesNotExist()
        assertEquals(0, conn.signInCalls)
    }

    @Test
    fun `token code shows session token detail row and connects with token`() {
        val conn = FakeConnection()
        val vm = SignInViewModel(conn, auth(decision = DashboardSignInDecision.SessionTokenOnly), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", null, null, "tok-123")
        var signedIn = 0

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = listOf(SavedDashboardEntry("1", "https://dash.example", name = "Lab")),
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = { signedIn++ },
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Sign in to Lab?").assertExists()
        composeRule.onNodeWithText("Saved dashboard").assertExists()
        composeRule.onNodeWithText("The code includes the session token.").assertExists()
        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { signedIn == 1 }
        assertEquals(AuthMode.Token("tok-123"), conn.lastCredentials?.mode)
    }

    @Test
    fun `replacing an in-flight sheet abandons the old attempt and seeds an identical redelivered link`() {
        val gate = CompletableDeferred<Unit>()
        val conn1 = FakeConnection().apply { signInGate = gate }
        val conn2 = FakeConnection()
        val vm1 = SignInViewModel(conn1, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vm2 = SignInViewModel(conn2, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", "eric", "pw", null)
        val active = mutableStateOf(1L to vm1)
        var signedIn = 0

        composeRule.setContent {
            ConduitTheme {
                val (attempt, vm) = active.value
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = emptyList(),
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = { signedIn++ },
                    onCancel = {},
                    attempt = attempt,
                )
            }
        }

        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { conn1.signInCalls == 1 }

        active.value = 2L to vm2
        waitUntil { vm2.state.value.url == link.url }
        gate.complete(Unit)
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(vm1.state.value.signedIn)
        assertNull(conn1.lastCredentials)
        assertEquals(0, signedIn)
        assertEquals("eric", vm2.state.value.username)
    }

    @Test
    fun `overlay defers a newer arrival while a sign-in is in flight and completes A before showing B`() {
        val gate = CompletableDeferred<Unit>()
        val registry = DashboardRegistry(InMemoryRegistryStorage())
        val conn1 = FakeConnection().apply { signInGate = gate }
        val conn2 = FakeConnection()
        val vm1 = SignInViewModel(conn1, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vm2 = SignInViewModel(conn2, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vms = mapOf(1L to vm1, 2L to vm2)
        val linkA = ConnectLink("https://a.example", "eric", "pw-a", null, name = "Kitchen Mac")
        val linkB = ConnectLink("https://b.example", "alex", "pw-b", null, name = "Office")
        val pending = mutableStateOf<ConnectLinkBus.Arrival?>(ConnectLinkBus.Arrival(1L, linkA))
        val completedIds = mutableListOf<Long>()
        val named = mutableListOf<Pair<String, String>>()

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkOverlay(
                    pendingArrival = pending.value,
                    suppressed = false,
                    savedDashboards = registry.dashboards(),
                    viewModelFor = { id -> vms.getValue(id) },
                    onApplyCodeName = { baseUrl, name, _ ->
                        named += baseUrl to name
                        registry.upsert(Credentials(baseUrl, AuthMode.Password("eric", "pw-a")))
                        registry.renameIfUnique(baseUrl, name)
                    },
                    onSignedIn = { id ->
                        completedIds += id
                        if (pending.value?.id == id) pending.value = null
                    },
                    onCancel = { id -> if (pending.value?.id == id) pending.value = null },
                )
            }
        }

        composeRule.onNodeWithText("Sign in to Kitchen Mac?").assertExists()
        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { conn1.signInCalls == 1 }

        // Code B arrives while A's connection is still in flight: A must stay owned until completion finishes.
        composeRule.runOnIdle { pending.value = ConnectLinkBus.Arrival(2L, linkB) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sign in to Kitchen Mac?").assertExists()
        assertEquals(0, conn2.signInCalls)

        gate.complete(Unit)
        waitUntil { completedIds == listOf(1L) && vm2.state.value.url == linkB.url }

        assertEquals(listOf("https://a.example" to "Kitchen Mac"), named)
        assertEquals("Kitchen Mac", registry.find("https://a.example")?.name)
        assertEquals(listOf("", "", "", ""), with(vm1.state.value) { listOf(url, username, password, token) })
        composeRule.onNodeWithText("Sign in to Office?").assertExists()
        assertEquals(0, conn2.signInCalls)
    }

    @Test
    fun `overlay finishes completion even when a newer arrival lands right after Connection commits`() {
        val conn1 = FakeConnection()
        val conn2 = FakeConnection()
        val vm1 = SignInViewModel(conn1, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vm2 = SignInViewModel(conn2, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vms = mapOf(1L to vm1, 2L to vm2)
        val linkA = ConnectLink("https://a.example", "eric", "pw-a", null, name = "Home")
        val linkB = ConnectLink("https://b.example", "alex", "pw-b", null, name = "Work")
        val pending = mutableStateOf<ConnectLinkBus.Arrival?>(ConnectLinkBus.Arrival(1L, linkA))
        val completedIds = mutableListOf<Long>()
        val named = mutableListOf<Pair<String, String>>()

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkOverlay(
                    pendingArrival = pending.value,
                    suppressed = false,
                    savedDashboards = emptyList(),
                    viewModelFor = { id -> vms.getValue(id) },
                    onApplyCodeName = { baseUrl, name, _ -> named += baseUrl to name },
                    onSignedIn = { id ->
                        completedIds += id
                        if (pending.value?.id == id) pending.value = null
                    },
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Sign in to Home?").assertExists()

        // Start A's synchronous commit and immediately queue B before Compose drains A's LaunchedEffect(state.signedIn).
        composeRule.runOnIdle {
            vm1.connectConfirmed()
            pending.value = ConnectLinkBus.Arrival(2L, linkB)
        }
        waitUntil { completedIds == listOf(1L) && vm2.state.value.url == linkB.url }

        assertEquals(1, conn1.signInCalls)
        assertEquals(listOf("https://a.example" to "Home"), named)
        composeRule.onNodeWithText("Sign in to Work?").assertExists()
        assertEquals(0, conn2.signInCalls)
    }

    @Test
    fun `overlay explicitly abandons an idle or failed attempt before swapping to a newer arrival`() {
        val gate = CompletableDeferred<Unit>()
        val conn1 = FakeConnection(signInError = AuthError.BadCredentials).apply { signInGate = gate }
        val conn2 = FakeConnection()
        val conn3 = FakeConnection()
        val vm1 = SignInViewModel(conn1, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vm2 = SignInViewModel(conn2, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vm3 = SignInViewModel(conn3, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vms = mapOf(1L to vm1, 2L to vm2, 3L to vm3)
        val linkA = ConnectLink("https://a.example", "eric", "pw-a", null, name = "Alpha")
        val linkB = ConnectLink("https://b.example", "alex", "pw-b", null, name = "Beta")
        val linkC = ConnectLink("https://c.example", "sam", "pw-c", null, name = "Gamma")
        val pending = mutableStateOf<ConnectLinkBus.Arrival?>(ConnectLinkBus.Arrival(1L, linkA))

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkOverlay(
                    pendingArrival = pending.value,
                    suppressed = false,
                    savedDashboards = emptyList(),
                    viewModelFor = { id -> vms.getValue(id) },
                    onApplyCodeName = { _, _, _ -> },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        // Start A (which will fail), queue B while A is busy: once A fails, A is abandoned and B opens.
        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { conn1.signInCalls == 1 }
        composeRule.runOnIdle { pending.value = ConnectLinkBus.Arrival(2L, linkB) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sign in to Alpha?").assertExists()

        gate.complete(Unit)
        waitUntil { vm2.state.value.url == linkB.url }
        assertEquals("", vm1.state.value.password)
        composeRule.onNodeWithText("Sign in to Beta?").assertExists()

        // While B is idle, C arrives: B is explicitly abandoned and C replaces it immediately.
        composeRule.runOnIdle { pending.value = ConnectLinkBus.Arrival(3L, linkC) }
        composeRule.waitForIdle()
        waitUntil { vm3.state.value.url == linkC.url }
        assertEquals("", vm2.state.value.password)
        composeRule.onNodeWithText("Sign in to Gamma?").assertExists()
    }

    @Test
    fun `overlay survives recreation while A is completing with B queued, and defers B during edge WebView sign-in`() {
        val gate = CompletableDeferred<Unit>()
        val conn1 = FakeConnection().apply { signInGate = gate }
        val conn2 = FakeConnection()
        val vm1 = SignInViewModel(conn1, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vm2 = SignInViewModel(conn2, auth(decision = DashboardSignInDecision.InteractiveRequired), startEmptyForNewDashboard = true)
        val vm3 = SignInViewModel(FakeConnection(), auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val vms = mapOf(1L to vm1, 2L to vm2, 3L to vm3)
        val linkA = ConnectLink("https://a.example", "eric", "pw-a", null, name = "Home")
        val linkB = ConnectLink("https://b.example", null, null, null, name = "Edge")
        val linkC = ConnectLink("https://c.example", "sam", "pw-c", null, name = "Next")

        // Exact post-configuration-change state: ViewModelStore preserved hostState (active = A)
        // and vm1 (sign-in already in flight), while ConnectLinkBus already holds newer arrival B.
        val hostState = ConnectLinkHostState().apply { activeArrival = ConnectLinkBus.Arrival(1L, linkA) }
        vm1.applyConnectLink(linkA)
        vm1.connectConfirmed()
        val pending = mutableStateOf<ConnectLinkBus.Arrival?>(ConnectLinkBus.Arrival(2L, linkB))
        val completedIds = mutableListOf<Long>()
        val named = mutableListOf<Pair<String, String>>()

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkOverlay(
                    pendingArrival = pending.value,
                    suppressed = false,
                    savedDashboards = emptyList(),
                    viewModelFor = { id -> vms.getValue(id) },
                    onApplyCodeName = { baseUrl, name, _ -> named += baseUrl to name },
                    onSignedIn = { id ->
                        completedIds += id
                        if (pending.value?.id == id) pending.value = null
                    },
                    onCancel = {},
                    hostState = hostState,
                )
            }
        }

        waitUntil { conn1.signInCalls == 1 }
        assertTrue(completedIds.isEmpty())
        composeRule.onNodeWithText("Sign in to Home?").assertExists()

        gate.complete(Unit)
        waitUntil { completedIds == listOf(1L) && vm2.state.value.url == linkB.url }
        assertEquals(listOf("https://a.example" to "Home"), named)
        composeRule.onNodeWithText("Sign in to Edge?").assertExists()

        // While B is in an interactive Cloudflare-edge WebView (busy == false, edgeBrowserUrl != null), C must wait.
        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { vm2.state.value.browserEdge }
        composeRule.runOnIdle { vm2.signInWithEdgeBrowser() }
        waitUntil { vm2.state.value.edgeBrowserUrl != null }
        composeRule.runOnIdle { pending.value = ConnectLinkBus.Arrival(3L, linkC) }
        composeRule.waitForIdle()
        assertEquals("https://b.example", vm2.state.value.edgeBrowserUrl)

        // Once the edge sheet is cancelled (not busy, no browser URL), C replaces B cleanly.
        composeRule.runOnIdle { vm2.cancelEdgeBrowserSignIn() }
        waitUntil { vm3.state.value.url == linkC.url }
        composeRule.onNodeWithText("Sign in to Next?").assertExists()
    }

    @Test
    fun `sheet switches from New dashboard to Saved dashboard when another sign-in saves the endpoint first`() {
        val registry = DashboardRegistry(InMemoryRegistryStorage())
        val vm = SignInViewModel(FakeConnection(), auth(), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", "eric", "pw", null, name = "Kitchen Mac")

        composeRule.setContent {
            ConduitTheme {
                val dashboards by registry.dashboardsFlow.collectAsStateWithLifecycle()
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = dashboards,
                    onApplyCodeName = { baseUrl, name, createdAfter ->
                        registry.renameIfUnique(baseUrl, name, createdAfter = createdAfter)
                    },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("New dashboard").assertExists()
        composeRule.onNodeWithText("Sign in to Kitchen Mac?").assertExists()

        // Another sign-in saves https://dash.example before the user approves the code.
        registry.upsert(Credentials("https://dash.example", AuthMode.Token("manual")))
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Saved dashboard").assertExists()
        composeRule.onNodeWithText("Sign in to dash.example?").assertExists()
    }

    @Test
    fun `sheet retains pending code name across recreation while busy even after registry saves twice`() {
        val gate = CompletableDeferred<Unit>()
        val registry = DashboardRegistry(InMemoryRegistryStorage())
        val store = RegistryCredentialStore(InMemoryCredentialStore(), registry)
        val innerConn = FakeConnection().apply { signInGate = gate }
        val conn = object : ConduitConnection by innerConn {
            override suspend fun signIn(c: Credentials) {
                innerConn.signIn(c)
                // Simulate a native bearer refresh save followed by Connection.signIn's final save.
                store.save(c)
                store.save(c)
            }
        }
        val vm = SignInViewModel(conn, auth(decision = DashboardSignInDecision.Password), store, startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", "eric", "pw", null, name = "Kitchen Mac")
        val generation = mutableStateOf(0)
        var signedInCount = 0
        val recreatingActivity = object : android.app.Activity() {
            override fun isChangingConfigurations(): Boolean = true
        }

        composeRule.setContent {
            ConduitTheme {
                val dashboards by registry.dashboardsFlow.collectAsStateWithLifecycle()
                // Changing key under a recreating Activity forces full composition teardown/recreation
                // while keeping the retained ViewModel alive, matching an Android configuration change.
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.activity.compose.LocalActivity provides recreatingActivity,
                ) {
                    androidx.compose.runtime.key(generation.value) {
                        ConnectLinkSheet(
                            link = link,
                            viewModel = vm,
                            savedDashboards = dashboards,
                            onApplyCodeName = { baseUrl, name, createdAfter ->
                                registry.renameIfUnique(baseUrl, name, createdAfter = createdAfter)
                            },
                            onSignedIn = { signedInCount++ },
                            onCancel = {},
                            attempt = 1L,
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithText("Sign in to Kitchen Mac?").assertExists()
        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { innerConn.signInCalls == 1 && vm.state.value.busy }

        // Recreate the sheet mid-attempt, then let sign-in commit and emit the live registry entry.
        composeRule.runOnIdle { generation.value = 1 }
        composeRule.waitForIdle()
        gate.complete(Unit)

        waitUntil { signedInCount == 1 }
        assertEquals("Kitchen Mac", registry.find("https://dash.example")?.name)
    }
}
