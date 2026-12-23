package app.conduit.android.ui

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.conduit.android.computer.ComputerHost
import app.conduit.android.computer.ComputerLink
import app.conduit.android.computer.ComputerMailbox
import app.conduit.android.computer.ComputerPairing
import app.conduit.android.computer.PairingFailure
import app.conduit.android.computer.computerCode
import app.conduit.android.computer.openedByComputer
import app.conduit.android.computer.pageFromComputer
import app.conduit.android.data.AppStrings
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.net.AuthMode
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Sign In from Your Computer: the exchange's steps, its inbox, and one sign-in per dashboard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp")
class ComputerSignInTest {
    @get:Rule val composeRule = createComposeRule()
    private val server = MockWebServer()
    private val registry = DashboardRegistry(InMemoryRegistryStorage())
    private val computer = X25519.generatePrivateKey()
    private var received = 0
    private val viewModel = ComputerSignInViewModel(
        ComputerMailbox(OkHttpClient()), registry, CoroutineScope(Dispatchers.Default), onReceived = { received++ },
    )
    private val kitchen = ComputerHost("https://192.168.1.20:9119", "password", "eric", "pw", name = "Kitchen Mac")

    @Before fun setUp() {
        AppStrings.resolver = null
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun code(expires: Long = 4_102_444_800) = ComputerLink.parse(
        computerCode("signin", X25519.publicFromPrivate(computer), server.url("/").toString(), expires = expires),
    )!!

    private fun show() = composeRule.setContent {
        val state by viewModel.state.collectAsState()
        ConduitTheme { ComputerSignInScreen(state, viewModel::start, viewModel::signIn, viewModel::close) }
    }

    private fun answer(code: Int) = server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))

    private fun requests(count: Int) = List(count) { server.takeRequest(5, TimeUnit.SECONDS)!!.requestLine.substringBefore(" HTTP") }

    private fun saved(url: String) = Credentials(baseUrl = url, mode = AuthMode.Token("t"), profile = "default")

    /** The mailbox answers on its own thread, and the view model takes it up on the main one. */
    private fun waitUntil(condition: () -> Boolean) = composeRule.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test
    fun `nothing is sent before Get Sign-ins, then the words show, and leaving deletes the inbox`() {
        viewModel.open(code())
        show()
        assertEquals(0, server.requestCount)
        composeRule.onNodeWithText("Get Sign-ins").performClick()
        composeRule.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
        repeat(3) { answer(201) }
        waitUntil { viewModel.state.value.words != null }
        composeRule.onNodeWithText(viewModel.state.value.words!!.joinToString(" · ")).assertExists()
        composeRule.onNodeWithText("Waiting for your computer…").assertExists()
        assertEquals("GET", requests(4).last().substringBefore(' '))

        viewModel.close()
        assertEquals("DELETE", requests(1).single().substringBefore(' '))
        assertNull(viewModel.state.value.link)
    }

    @Test
    fun `the computer's dashboards are listed, and the desktop isn't offered any more`() {
        viewModel.open(code())
        show()
        repeat(3) { answer(201) }
        composeRule.onNodeWithText("Get Sign-ins").performClick()
        waitUntil { viewModel.state.value.words != null }
        val request = List(3) { server.takeRequest(5, TimeUnit.SECONDS)!! }.last().body.readByteArray()
        val reply = Json.parseToJsonElement(openedByComputer(request, computer).decodeToString()).jsonObject.getValue("reply").jsonObject
        fun field(name: String) = reply.getValue(name).jsonPrimitive.content
        assertEquals(0, received)

        val hosts = ComputerPairing.payload(listOf(kitchen)).decodeToString()
        server.enqueue(MockResponse().setBody(pageFromComputer(hosts, computer, NotificationE2E.base64UrlDecoded(field("key"))!!, field("inbox"))))
        waitUntil { viewModel.state.value.hosts.isNotEmpty() }
        composeRule.onNodeWithText("Dashboards from your computer").assertExists()
        composeRule.onNodeWithText("Kitchen Mac").assertExists()
        assertEquals(1, received)
    }

    @Test
    fun `a code that ran out or was replaced says so`() {
        viewModel.open(code(expires = 1_000))
        show()
        composeRule.onNodeWithText("This code was replaced or ran out. Make a new one on the computer and scan it again.").assertExists()
        composeRule.onNodeWithText("Get Sign-ins").assertIsNotEnabled()

        viewModel.open(code())
        answer(201); answer(201); answer(410); answer(200)
        composeRule.onNodeWithText("Get Sign-ins").performClick()
        waitUntil { viewModel.state.value.failure != null }
        assertEquals(PairingFailure.CodeGone, viewModel.state.value.failure)
        assertEquals("DELETE", requests(4).last().substringBefore(' '))
    }

    @Test
    fun `each dashboard signs in by itself and takes the computer's name`() {
        registry.upsert(saved("https://home.example"))
        registry.rename(registry.activeId()!!, "Home")

        viewModel.open(code())
        viewModel.signIn(kitchen)
        assertEquals(1, viewModel.state.value.attempt)
        viewModel.cancelSignIn()
        assertNull(viewModel.state.value.signingIn)
        assertEquals(emptySet<String>(), viewModel.state.value.signedIn)

        viewModel.signIn(kitchen)
        assertEquals(2, viewModel.state.value.attempt)
        registry.upsert(saved(kitchen.url))
        viewModel.signedIn()
        assertEquals("Kitchen Mac", registry.active()?.name)
        assertEquals(setOf(kitchen.url), viewModel.state.value.signedIn)
    }

    @Test
    fun `a computer's name never renames a saved dashboard or repeats another one's`() {
        registry.upsert(saved("https://home.example"))
        val named = { url: String, name: String ->
            viewModel.signIn(ComputerHost(url, "open", name = name))
            registry.upsert(saved(url))
            viewModel.signedIn()
            registry.active()?.name
        }
        assertEquals("", named("https://home.example", "Den"))
        assertEquals("", named("https://den.example", "HOME.example"))
    }

    @Test
    fun `the list shows what is signed in`() {
        val den = ComputerHost("https://den.example", "open")
        val itself = ComputerHost("http://127.0.0.1:9119", "token", token = "t")
        val picked = mutableListOf<ComputerHost>()
        composeRule.setContent {
            ConduitTheme {
                ComputerSignInScreen(ComputerSignInState(hosts = listOf(kitchen, den, itself), signedIn = setOf(den.url)), {}, picked::add, {})
            }
        }
        composeRule.onNodeWithText("Kitchen Mac").assertExists()
        composeRule.onNodeWithText("192.168.1.20:9119").assertExists()
        composeRule.onNodeWithContentDescription("Signed in").assertExists()
        composeRule.onNodeWithText("This address only works on the computer running Hermes.").assertExists()
        composeRule.onNodeWithText("Sign in").performClick()
        assertEquals(listOf(kitchen), picked)
    }
}
