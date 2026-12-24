package app.conduit.android.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.conduit.android.data.AppStrings
import app.conduit.android.proto.ClarifyActivity
import app.conduit.android.proto.ClarifyQuestion
import app.conduit.android.proto.InputPromptActivity
import app.conduit.android.proto.InputPromptKind
import org.junit.After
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
    fun `in-chat clarify text field opts out of autofill`() {
        setCard {
            ClarifyCard(ClarifyActivity("clarify-1", listOf(ClarifyQuestion("q1", "Which environment?"))), { _, _ -> }, {}, {}, {})
        }
        assertNoAutofill("Type your answer…")
    }
}
