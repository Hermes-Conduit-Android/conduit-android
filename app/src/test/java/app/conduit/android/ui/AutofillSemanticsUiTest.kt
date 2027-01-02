package app.conduit.android.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AppStrings
import app.conduit.android.proto.ClarifyActivity
import app.conduit.android.proto.ClarifyQuestion
import app.conduit.android.proto.InputPromptActivity
import app.conduit.android.proto.InputPromptKind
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

/** Verifies Android autofill semantics on sign-in and in-chat prompt fields. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class AutofillSemanticsUiTest {

    @get:Rule val composeRule = createComposeRule()

    @Before @After fun resetStrings() { AppStrings.resolver = null }

    private fun setCard(content: @Composable () -> Unit) =
        composeRule.setContent { MaterialTheme(typography = ConduitTypography, content = content) }

    private fun assertAutofill(label: String, type: ContentType) {
        composeRule.onNode(hasSetTextAction() and hasText(label))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentType, type))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.Text))
    }

    private fun assertNoAutofill(vararg labels: String) = labels.forEach { label ->
        composeRule.onNode(hasSetTextAction() and hasText(label))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentType))
    }

    // Compose Foundation auto-populates ContentType.Password on PasswordVisualTransformation
    // fields, so opting one of these out of autofill relies on ContentDataType.None.
    private fun assertMaskedNoAutofill(vararg labels: String) = labels.forEach { label ->
        composeRule.onNode(hasSetTextAction() and hasText(label))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
    }

    @Composable
    private fun PasswordForm(showPassword: Boolean = false) = PasswordFormCard(
        "", "", showPassword, busy = false, canUseBiometrics = false, useBiometrics = false,
        onUsernameChange = {}, onPasswordChange = {}, onToggleShowPassword = {},
        onUseBiometricsChange = {}, onSubmit = {}, onBack = {},
    )

    @Composable
    private fun PromptCard(kind: InputPromptKind) =
        InputPromptCard(InputPromptActivity("srq-$kind", "live-1", kind), onSubmit = {}, onSkip = {})

    @Test
    fun `sign-in password form tags username and password while address opts out`() {
        setCard {
            Column {
                AddressCard(SignInUiState(url = "https://hermes.example.com", step = SignInStep.Password), isHttps = true, onUrlChange = {}, onCheckUrl = {}, onScanQr = {}, onRequestForget = {})
                PasswordForm()
            }
        }
        composeRule.onNodeWithText("Dashboard address")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentType))
        assertAutofill("Username", LoginIdentifierContentType)
        assertAutofill("Password", ContentType.Password)
    }

    @Test
    fun `sign-in password field keeps password autofill hint when visible`() {
        setCard { PasswordForm(showPassword = true) }
        assertAutofill("Password", ContentType.Password)
    }

    @Test
    fun `sign-in address and cloudflare fields opt out of autofill`() {
        setCard {
            Column {
                AddressCard(SignInUiState(), isHttps = false, onUrlChange = {}, onCheckUrl = {}, onScanQr = {}, onRequestForget = {})
                CloudflareAccessSignInCard("", "", onCfClientIdChange = {}, onCfClientSecretChange = {})
            }
        }
        assertNoAutofill("Dashboard address", "Cloudflare Client ID")
        assertMaskedNoAutofill("Cloudflare Client Secret")
    }

    @Test
    fun `sign-in session token field opts out of autofill`() {
        setCard {
            SessionTokenCard(
                "", showToken = false, busy = false, canUseBiometrics = false, useBiometrics = false,
                onTokenChange = {}, onToggleShowToken = {}, onUseBiometricsChange = {}, onSubmit = {}, onBack = {},
            )
        }
        assertMaskedNoAutofill("Session token")
    }

    @Test
    fun `in-chat vault login prompt tags username and password for autofill`() {
        setCard { PromptCard(InputPromptKind.VaultSaveLogin) }
        assertAutofill("Email or username", LoginIdentifierContentType)
        assertAutofill("Password", ContentType.Password)
    }

    @Test
    fun `in-chat verification code prompt tags SMS OTP autofill`() {
        setCard { PromptCard(InputPromptKind.VaultCode) }
        assertAutofill("Verification code", ContentType.SmsOtpCode)
    }

    @Test
    fun `in-chat sudo secret and unlock prompts opt out of autofill`() {
        setCard { Column { for (k in listOf(InputPromptKind.Sudo, InputPromptKind.Secret, InputPromptKind.VaultUnlock)) PromptCard(k) } }
        listOf("sudo password", "Secret value", "Master password").forEach { label ->
            composeRule.onNode(hasSetTextAction() and hasText(label))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentType, NotForAutofill))
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        }
        assertMaskedNoAutofill("sudo password", "Secret value", "Master password")
    }

    @Test
    fun `a hidden secret takes a paste and can't be copied until it is shown`() {
        val clipboard = ApplicationProvider.getApplicationContext<Application>().getSystemService(ClipboardManager::class.java)
        fun copied() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        val offered = mutableSetOf<Any>()
        val menu = object : TextContextMenuProvider {
            override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
                snapshotFlow { dataProvider.data().components.map { it.key } }.collect { offered.addAll(it) }
            }
        }
        setCard { CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides menu) { PromptCard(InputPromptKind.VaultUnlock) } }
        val field = composeRule.onNode(hasSetTextAction())
        // As TalkBack selects, which brings the menu up too.
        fun selectAll() {
            field.performSemanticsAction(SemanticsActions.SetSelection) { it(0, 11, false) }
            composeRule.waitForIdle()
        }
        fun copyAll() {
            selectAll()
            field.performSemanticsAction(SemanticsActions.CopyText)
            composeRule.waitForIdle()
        }

        clipboard.setPrimaryClip(ClipData.newPlainText("", "open sesame"))
        field.performClick()
        field.performSemanticsAction(SemanticsActions.PasteText)
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("•".repeat(11))))
        clipboard.setPrimaryClip(ClipData.newPlainText("", "before"))
        copyAll()
        assertEquals("before", copied())
        selectAll()
        field.performSemanticsAction(SemanticsActions.CutText)
        field.performKeyInput {
            withKeyDown(Key.CtrlLeft) { pressKey(Key.X) }
            pressKey(Key.Cut)
        }
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("•".repeat(11))))
        selectAll()
        assertTrue("The menu came up", TextContextMenuKeys.PasteKey in offered)
        assertFalse(TextContextMenuKeys.CopyKey in offered || TextContextMenuKeys.CutKey in offered)

        composeRule.onNodeWithContentDescription("Show password").performClick()
        copyAll()
        assertEquals("open sesame", copied())
        selectAll()
        assertTrue(TextContextMenuKeys.CopyKey in offered)
        field.performKeyInput { pressKey(Key.Cut) }
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test
    fun `in-chat clarify text field opts out of autofill`() {
        setCard {
            ClarifyCard(ClarifyActivity("clarify-1", listOf(ClarifyQuestion("q1", "Which environment?"))), { _, _ -> }, {}, {}, {})
        }
        assertNoAutofill("Type your answer…")
    }
}
