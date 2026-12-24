package app.conduit.android.ui

import android.app.Application
import android.app.Dialog
import android.os.Parcel
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import app.conduit.android.data.AppStrings
import app.conduit.android.data.CredentialVault
import app.conduit.android.data.KeptVaults
import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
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
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAutofillManager
import org.robolectric.shadows.ShadowDialog

/** Settings > Passwords & logins on a made-up Hermes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h1600dp", shadows = [CredentialVaultScreenUiTest.RecordingAutofill::class])
class CredentialVaultScreenUiTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before @After fun resetStrings() { AppStrings.resolver = null }

    /** What the phone's autofill is told: `commit` offers to save what was typed, unless `cancel` came first. */
    @Implements(AutofillManager::class)
    class RecordingAutofill : ShadowAutofillManager() {
        @Implementation fun commit() { told += "commit" }
        @Implementation fun cancel() { told += "cancel" }

        companion object { val told = mutableListOf<String>() }
    }

    private fun assertNeverOffered(leaving: String) {
        compose.waitForIdle()
        assertEquals(leaving, "cancel", RecordingAutofill.told.firstOrNull())
        RecordingAutofill.told.clear()
    }

    private var items = """{"id":"a1","kind":"login","label":"Example shop","identifier":"sam@example.com","revision":3,"backend":"local"},
        {"id":"p1","kind":"passkey","label":"Odd one","backend":"local"},
        {"id":"kw1","kind":"login","label":"Library card","backend":"keywarden"},
        {"id":"x1","kind":"login","label":"From a plugin","backend":"plugin-x"}"""
    private var unlocked = true
    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private var refuse: Pair<String, Exception>? = null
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

    private val reconnected = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val kept by lazy { KeptVaults(folder.root) }

    private fun show() = compose.setContent { MaterialTheme(typography = ConduitTypography) { Page("default") } }

    @Composable
    private fun Page(profile: String) = CredentialVaultScreen(
        remember(profile) { CredentialVault("https://hermes.example", profile, kept, { true }) { method, params, _ -> answer(method, params) } },
        reconnected, "Atlas", onBack = {},
    )

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))
    private fun type(label: String, text: String) = field(label).performScrollTo().performTextInput(text)
    private fun openAdd() = compose.onNodeWithText("Add a login, card or address").performClick()
    private fun save() = compose.onNodeWithText("Save").performScrollTo().performClick()
    /** Compose tells autofill a field with this property is a password, whatever else opts it out. */
    private fun SemanticsNodeInteraction.assertNotAPassword() = assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentType) or SemanticsMatcher.expectValue(SemanticsProperties.ContentType, NotForAutofill))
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
        ).also { if (type != null) it.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentType, type)) else it.assertNotAPassword() }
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
        field("Master password").assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None)).assertNotAPassword()
        type("Master password", "open sesame")
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("•".repeat(11)))).assertExists()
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
    }

    @Test
    fun `the phone never offers to save what was typed`() {
        show()
        fillLogin()
        RecordingAutofill.told.clear()
        compose.onNodeWithText("Payment card").performScrollTo().performClick()
        assertNeverOffered("Changing the kind")
        compose.onNodeWithText("Login").performClick()
        type("Password", "hunter2")
        RecordingAutofill.told.clear()
        compose.onNodeWithContentDescription("Close Add to vault").performClick()
        assertNeverOffered("Closing the form")
        fillLogin()
        RecordingAutofill.told.clear()
        save()
        assertNeverOffered("Saving")
        fillLogin()
        RecordingAutofill.told.clear()
        compose.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
        assertEquals("Turning the phone", "cancel", RecordingAutofill.told.firstOrNull())
    }

    @Test
    fun `an add whose answer got lost warns that it may be saved`() {
        refuse = "vault.add" to RpcSocketClosedException("socket closed")
        show()
        fillLogin()
        items += """,{"id":"n1","kind":"login","label":"example.com","backend":"local"}"""
        save()
        compose.onNodeWithText("Hermes may have saved this. Check the list before you try again.").assertExists()
        compose.onNodeWithContentDescription("Remove example.com").assertExists()
    }

    @Test
    fun `a change is not called refused because the read after it failed`() {
        show()
        refuse = "vault.sources" to RpcError(5095, "The vault is busy.", null)
        compose.onNodeWithText("Lock").performClick()
        compose.onNodeWithText("The vault is busy.").assertExists()
        compose.onNodeWithText("It may be signed in with a token", substring = true).assertDoesNotExist()
        fillLogin()
        save()
        compose.onNodeWithText("Add to vault").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove example.com").assertExists()
    }

    @Test
    fun `a refused unlock keeps the form and reads the list again`() {
        unlocked = false
        show()
        compose.onNodeWithText("Unlock").performClick()
        refuse = "vault.unlock" to RpcError(5095, "Wrong master password.", null, "vault.unlock")
        type("Master password", "made up")
        items = items.replace("sam@example.com", "alex@example.com")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Wrong master password.").assertExists()
        compose.onNodeWithText("Login · alex@example.com").assertExists()
    }

    @Test
    fun `a manager only shows as locked once the list says so`() {
        show()
        refuse = "vault.list" to RpcError(5095, "The vault is busy.", null)
        compose.onNodeWithText("Lock").performClick()
        val unchecked = "Conduit couldn't check that Keywarden is locked. Pull down to check again."
        compose.onNodeWithText(unchecked).assertExists()
        compose.onNodeWithText("Unlocked").assertExists()
        compose.onNodeWithText("Library card").assertExists()
        refuse = null
        unlocked = false
        reconnected.tryEmit(Unit)
        compose.onNodeWithText("Locked").assertExists()
        compose.onNodeWithText(unchecked).assertDoesNotExist()
    }

    @Test
    fun `an edited item waits for the list before another edit, so the next one says what it was over`() {
        show()
        compose.onNodeWithContentDescription("Edit Example shop").performClick()
        type("Site, like github.com", "example.com")
        refuse = "vault.list" to RpcError(5095, "The vault is busy.", null)
        save()
        compose.onNodeWithContentDescription("Edit Example shop").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove Example shop").assertIsEnabled()
        refuse = null
        items = items.replace("\"revision\":3", "\"revision\":4")
        reconnected.tryEmit(Unit)
        compose.onNodeWithContentDescription("Edit Example shop").performClick()
        type("Site, like github.com", "example.com")
        save()
        assertEquals(listOf("3", "4"), sent.map { it.second["expected_revision"].toString() })
    }

    @Test
    fun `a change that worked clears what went wrong before it, and one that failed doesn't`() {
        show()
        refuse = "vault.remove" to RpcError(5095, "That item is protected.", null, "vault.remove")
        compose.onNodeWithContentDescription("Remove Example shop").performClick()
        compose.onNodeWithText("Remove").performClick()
        refuse = "vault.update" to RpcError(5095, "Not now.", null, "vault.update")
        compose.onNodeWithContentDescription("Edit Example shop").performClick()
        type("Site, like github.com", "example.com")
        save()
        compose.onNodeWithText("Not now.").assertExists()
        compose.onNodeWithText("That item is protected.").assertExists()
        refuse = null
        save()
        compose.onNodeWithText("Edit Example shop").assertDoesNotExist()
        compose.onNodeWithText("That item is protected.").assertDoesNotExist()

        unlocked = false
        reconnected.tryEmit(Unit)
        refuse = "vault.source.set" to RpcError(5095, "Keywarden is busy.", null, "vault.source.set")
        compose.onNode(isToggleable()).performClick()
        compose.onNodeWithText("Keywarden is busy.").assertExists()
        refuse = null
        compose.onNodeWithText("Unlock").performClick()
        type("Master password", "open sesame")
        compose.onNode(hasText("Unlock") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Keywarden is busy.").assertDoesNotExist()
    }

    @Test
    fun `another profile's page opens with no form from the last one`() {
        var profile by mutableStateOf("default")
        compose.setContent { MaterialTheme(typography = ConduitTypography) { Page(profile) } }
        fillLogin()
        RecordingAutofill.told.clear()
        profile = "work"
        compose.onNodeWithText("Add to vault").assertDoesNotExist()
        assertNeverOffered("Changing the profile")
        openAdd()
        compose.onAllNodesWithText("example.com").assertCountEquals(0)
        assertTrue(sent.isEmpty())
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
