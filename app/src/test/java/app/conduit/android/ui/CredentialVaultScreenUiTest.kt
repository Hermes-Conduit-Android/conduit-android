package app.conduit.android.ui

import android.app.Application
import android.app.Dialog
import android.os.Parcel
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import app.conduit.android.data.AppStrings
import app.conduit.android.data.CredentialVault
import app.conduit.android.net.RpcError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Settings > Passwords & logins on a made-up Hermes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h1600dp")
class CredentialVaultScreenUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before @After fun resetStrings() { AppStrings.resolver = null }

    private var items = """{"id":"a1","kind":"login","label":"Example shop","identifier":"sam@example.com","revision":3,"backend":"local"},
        {"id":"p1","kind":"passkey","label":"Odd one","backend":"local"},
        {"id":"kw1","kind":"login","label":"Library card","backend":"keywarden"},
        {"id":"x1","kind":"login","label":"From a plugin","backend":"plugin-x"}"""
    private var unlocked = true
    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private var refuse: Pair<String, RpcError>? = null
    private var hold: CompletableDeferred<Unit>? = null

    private suspend fun answer(method: String, params: JsonObject): JsonElement {
        if (method != "vault.list" && method != "vault.sources") {
            sent += method to params
            hold?.await()
        }
        refuse?.let { (refused, error) -> if (refused == method) throw error }
        return Json.parseToJsonElement(
            when (method) {
                "vault.list" -> """{"items":[$items]}"""
                "vault.sources" -> """{"sources":[{"name":"local","display_name":"Hermes vault","enabled":true,"unlocked":true,"installed":true},
                    {"name":"keywarden","display_name":"Keywarden","enabled":true,"unlocked":$unlocked,"installed":true}]}"""
                else -> """{"id":"n1"}"""
            },
        )
    }

    private fun show() = compose.setContent {
        MaterialTheme(typography = ConduitTypography) {
            CredentialVaultScreen(CredentialVault("https://hermes.example", "default", null, { true }) { m, p, _ -> answer(m, p) }, MutableSharedFlow(), "Atlas", onBack = {})
        }
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))
    private fun type(label: String, text: String) = field(label).performScrollTo().performTextInput(text)
    private fun openAdd() = compose.onNodeWithText("Add a login, card or address").performClick()
    private fun save() = compose.onNodeWithText("Save").performScrollTo().performClick()
    private fun secretsOf(call: Int) = sent[call].second["secret"].toString()

    private fun fillLogin() {
        openAdd()
        type("Site, like github.com", "example.com")
        type("Email", "sam@example.com")
        type("Password", "hunter2")
    }

    @Test
    fun `items say where they live and what can be done with them`() {
        show()
        compose.onNodeWithText("Login · Keywarden").assertIsDisplayed()
        compose.onNodeWithText("Login · plugin-x").assertIsDisplayed()
        compose.onNodeWithText("passkey").assertIsDisplayed()
        fun can(action: String) = listOf("Example shop", "Odd one", "Library card", "From a plugin")
            .filter { compose.onAllNodesWithContentDescription("$action $it").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("Example shop"), can("Edit"))
        assertEquals("An unknown kind can still be removed", listOf("Example shop", "Odd one"), can("Remove"))
    }

    @Test
    fun `only the forms' own windows are kept out of screenshots`() {
        fun Dialog.isSecure() = window!!.attributes.flags and FLAG_SECURE != 0
        unlocked = false
        show()
        openAdd()
        compose.onNodeWithText("Add to vault").assertIsDisplayed()
        assertTrue(ShadowDialog.getLatestDialog().isSecure())
        compose.onNodeWithContentDescription("Close Add to vault").performClick()
        compose.onNodeWithContentDescription("Edit Example shop").performClick()
        compose.onNodeWithText("Edit Example shop").assertIsDisplayed()
        assertTrue(ShadowDialog.getLatestDialog().isSecure())
        compose.onNodeWithContentDescription("Close Edit Example shop").performClick()
        compose.onNodeWithText("Unlock").performClick()
        compose.onNodeWithText("Unlock Keywarden").assertIsDisplayed()
        assertTrue(ShadowDialog.getLatestDialog().isSecure())
        compose.onNodeWithContentDescription("Close Unlock Keywarden").performClick()
        compose.onNodeWithContentDescription("Remove Example shop").performClick()
        compose.onNodeWithText("Remove this item?").assertIsDisplayed()
        assertFalse("The remove question isn't a form", ShadowDialog.getLatestDialog().isSecure())
        assertEquals("Nor is the page", 0, compose.activity.window.attributes.flags and FLAG_SECURE)
    }

    @Test
    fun `autofill is offered for a new login's name and password only`() {
        show()
        openAdd()
        fun expect(label: String, type: ContentType?) = field(label).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, if (type == null) ContentDataType.None else ContentDataType.Text),
        ).also { if (type != null) it.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentType, type)) }
        expect("Email", LoginIdentifierContentType)
        expect("Password", ContentType.Password)
        listOf("Label, like GitHub work account", "Site, like github.com", "Authenticator key (optional)").forEach { expect(it, null) }
        compose.onNodeWithText("Payment card").performClick()
        listOf("Card number", "Name on card (optional)", "Month", "Year", "Security code").forEach { expect(it, null) }
    }

    @Test
    fun `the master password field has no autofill`() {
        unlocked = false
        show()
        compose.onNodeWithText("Unlock").performClick()
        field("Master password").assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
    }

    @Test
    fun `nothing typed reaches the saved state`() {
        show()
        fillLogin()
        type("Authenticator key (optional)", "JBSWY3DP")
        val state = android.os.Bundle()
        compose.runOnUiThread { compose.activity.let { androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(it, state) } }
        val parcel = Parcel.obtain().apply { writeBundle(state) }
        val saved = parcel.marshall()
        parcel.recycle()
        listOf("hunter2", "JBSWY3DP", "sam@example.com").forEach { typed ->
            listOf(Charsets.UTF_8, Charsets.UTF_16LE).forEach { charset ->
                assertFalse(typed, String(saved, Charsets.ISO_8859_1).contains(String(typed.toByteArray(charset), Charsets.ISO_8859_1)))
            }
        }
        compose.activityRule.scenario.recreate()
        compose.onAllNodesWithText("hunter2").assertCountEquals(0)
    }

    @Test
    fun `a login is sent once and the form closes when Hermes took it`() {
        hold = CompletableDeferred()
        show()
        fillLogin()
        save()
        save()
        compose.onNodeWithContentDescription("Close Add to vault").performClick()
        compose.onNodeWithText("Add to vault").assertIsDisplayed()
        assertEquals("Sent once", listOf("vault.add"), sent.map { it.first })
        assertTrue("hunter2" in secretsOf(0))
        hold!!.complete(Unit)
        compose.onNodeWithText("Add to vault").assertDoesNotExist()
    }

    @Test
    fun `an edit over a newer change says so, keeps the form and reads the list again`() {
        show()
        compose.onNodeWithContentDescription("Edit Example shop").performClick()
        refuse = "vault.update" to RpcError(5195, "This item changed. Reopen it before saving.", null, "vault.update")
        items = items.replace("sam@example.com", "alex@example.com")
        type("Site, like github.com", "example.com")
        save()
        compose.onNodeWithText("This item changed. Reopen it before saving.").performScrollTo().assertIsDisplayed()
        assertEquals("3", sent.single().second["expected_revision"].toString())
        assertFalse("A blank password isn't sent", "password" in secretsOf(0))
        compose.onNodeWithText("Login · alex@example.com").assertExists()
    }

    @Test
    fun `a refused removal shows Hermes' words and leaves the list`() {
        refuse = "vault.remove" to RpcError(5095, "That item is protected.", null, "vault.remove")
        show()
        compose.onNodeWithContentDescription("Remove Example shop").performClick()
        compose.onNodeWithText("Remove").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("That item is protected."))
        compose.onNodeWithText("That item is protected.").assertIsDisplayed()
        compose.onNodeWithText("Example shop").assertIsDisplayed()
    }

    @Test
    fun `a manager Lock can't lock says why`() {
        show()
        compose.onNodeWithText("Lock").performClick()
        assertEquals("vault.lock", sent.single().first)
        compose.onNodeWithText("Hermes still has Keywarden unlocked. It may be signed in with a token, which Lock doesn't remove.").assertExists()
    }

    @Test
    fun `an older Hermes says to update instead of showing an empty list`() {
        refuse = "vault.sources" to RpcError(-32601, "unknown method", null)
        show()
        compose.onNodeWithText("This Hermes has no credential vault yet. Update Hermes to 0.23 or later to keep logins here.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("Add a login, card or address").assertDoesNotExist()
    }
}
