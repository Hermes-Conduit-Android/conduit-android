package app.conduit.android.ui

import android.app.Application
import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.conduit.android.computer.ComputerLink
import app.conduit.android.computer.ComputerMailbox
import app.conduit.android.computer.ComputerPairing
import app.conduit.android.computer.PairingFailure
import app.conduit.android.computer.computerCode
import app.conduit.android.data.AppStrings
import app.conduit.android.data.SavedDashboardEntry
import com.google.mlkit.common.MlKit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Pair a Computer: what goes by default, who has to confirm, and what the page says after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class PairComputerTest {
    @get:Rule val composeRule = createComposeRule()
    private val server = MockWebServer()
    private var paired = 0
    private var ownerConfirms = true
    private var handedOn: ComputerLink? = null
    private var left = 0
    private var back: OnBackPressedDispatcher? = null

    private val home = SavedDashboardEntry("home", "https://home.example", name = "Home", username = "eric", modeType = "password", password = "pw")
    private val work = SavedDashboardEntry("work", "https://work.example", name = "Work", modeType = "token", token = "t")
    private val office = SavedDashboardEntry("office", "https://office.example", name = "Office", modeType = "native_oauth", token = "a")

    @Before fun setUp() {
        AppStrings.resolver = null
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun code(expires: Long = 4_102_444_800) =
        ComputerLink.parse(computerCode(mailbox = server.url("/").toString(), expires = expires))!!

    private fun open(vararg saved: SavedDashboardEntry, link: ComputerLink? = code()): PairComputerViewModel {
        val viewModel = PairComputerViewModel(ComputerMailbox(OkHttpClient()), ComputerPairing.choices(saved.toList(), "home")) { paired++ }
        link?.let(viewModel::open)
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            ConduitTheme { PairComputerScreen(viewModel, { ownerConfirms }, { handedOn = it }, onBack = { left++ }) }
        }
        return viewModel
    }

    private fun send() = composeRule.onNodeWithText("Send Sign-ins").performScrollTo()

    /** The mailbox answers on its own thread, and the view model takes it up on the main one. */
    private fun waitUntil(condition: () -> Boolean) = composeRule.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test
    fun `the dashboard in use goes once its owner confirms, and the words show`() {
        val viewModel = open(work, home, office)
        assertEquals(setOf("home"), viewModel.state.value.chosen)
        composeRule.onNodeWithText("Saved password").assertExists()
        composeRule.onNodeWithText("Session token").assertExists()
        composeRule.onNodeWithText("Sign in on the computer").assertExists()

        ownerConfirms = false
        send().performClick()
        composeRule.runOnIdle { assertFalse(viewModel.state.value.sending) }
        assertEquals(0, server.requestCount)

        ownerConfirms = true
        send().performClick()
        composeRule.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
        send().assertIsNotEnabled()
        server.enqueue(MockResponse().setResponseCode(201))
        waitUntil { viewModel.state.value.words != null }
        composeRule.onNodeWithText(viewModel.state.value.words!!.joinToString(" · ")).assertExists()
        assertEquals(1, paired)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `nothing is sent without a dashboard chosen`() {
        val viewModel = open(home, work)
        send().assertIsEnabled()
        composeRule.onNodeWithText("Home").performClick()
        send().assertIsNotEnabled()
        composeRule.onNodeWithText("Work").performClick()
        send().assertIsEnabled()
        assertEquals(setOf("work"), viewModel.state.value.chosen)
    }

    @Test
    fun `a code the computer replaced leads back to the scanner`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val viewModel = open(home)
        send().performClick()
        waitUntil { viewModel.state.value.failure != null }
        assertEquals(PairingFailure.CodeGone, viewModel.state.value.failure)
        composeRule.onNodeWithText("This code was replaced or ran out. Make a new one on the computer and scan it again.").assertExists()
        composeRule.onNodeWithText("Scan Code").assertExists()
        assertEquals(0, paired)

        // A new code starts over with the same dashboards chosen.
        viewModel.open(code())
        assertNull(viewModel.state.value.failure)
        send().assertIsEnabled()
    }

    @Test
    fun `Back from the scanner returns to the page`() {
        runCatching { MlKit.initialize(RuntimeEnvironment.getApplication()) }
        open(home, link = null)
        composeRule.onNodeWithText("Scan Code").performClick()
        composeRule.onNodeWithText("Point the camera at the code Conduit shows on your computer.").assertExists()
        composeRule.runOnUiThread { back!!.onBackPressed() }
        composeRule.onNodeWithText("Scan Code").assertExists()
        assertEquals(0, left)
    }

    @Test
    fun `sign-ins go only to the computer that was confirmed`() {
        val confirmed = code()
        val viewModel = open(home, link = confirmed)
        viewModel.open(code())
        viewModel.send(confirmed)
        assertFalse(viewModel.state.value.sending)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an expired code and a dashboard that can't be sent say so`() {
        val viewModel = open(office, link = code(expires = 1_000))
        composeRule.onNodeWithText("This code was replaced or ran out. Make a new one on the computer and scan it again.").assertExists()
        composeRule.onNodeWithText("Scan Code").assertExists()
        viewModel.open(code())
        composeRule.onNodeWithText("Nothing here can be sent: sign in on the computer instead.").assertExists()
        send().assertIsNotEnabled()
        assertTrue(server.requestCount == 0 && handedOn == null)
    }
}
