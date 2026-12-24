package app.conduit.android.ui

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.data.AppStrings
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.net.AuthError
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardSignInDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun auth(
        authRequired: Boolean = true,
        decision: DashboardSignInDecision = DashboardSignInDecision.Password,
    ) = SignInViewModelTest.FakeAuthSource(authRequired = authRequired, decision = decision)

    @Test
    fun `target resolution keeps saved dashboard name and blocks duplicate code names`() {
        val home = SavedDashboardEntry("1", "https://home.example", name = "Home")
        val cafe = SavedDashboardEntry("2", "https://cafe.example", name = "Café")

        val matched = resolveConnectLinkTarget(
            ConnectLink("http://home.example", "eric", "pw", null, name = "Fake"),
            listOf(home, cafe),
        )
        assertEquals(home, matched.savedDashboard)
        assertEquals("Home", matched.displayName)
        assertNull(matched.codeName)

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
                    onApplyCodeName = { baseUrl, name ->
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
                    onApplyCodeName = { _, _ -> },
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
    fun `rejected password from code moves to password form with error`() {
        val conn = FakeConnection(signInError = AuthError.BadCredentials)
        val vm = SignInViewModel(conn, auth(decision = DashboardSignInDecision.Password), startEmptyForNewDashboard = true)
        val link = ConnectLink("https://dash.example", "eric", "wrong", null)

        composeRule.setContent {
            ConduitTheme {
                ConnectLinkSheet(
                    link = link,
                    viewModel = vm,
                    savedDashboards = emptyList(),
                    onApplyCodeName = { _, _ -> },
                    onSignedIn = {},
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Sign in").performClick()
        waitUntil { vm.state.value.step == SignInStep.Password }
        assertEquals(1, conn.signInCalls)
        composeRule.onNodeWithText("Password sign-in").assertExists()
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
                    onApplyCodeName = { _, _ -> },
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
                    onApplyCodeName = { _, _ -> },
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
}
