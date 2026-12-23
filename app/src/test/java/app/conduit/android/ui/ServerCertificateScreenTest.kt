package app.conduit.android.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.conduit.android.data.TestCertificates
import app.conduit.android.data.TestCertificates.homeCa
import app.conduit.android.data.TestCertificates.leaf
import app.conduit.android.data.sha256Fingerprint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.security.cert.X509Certificate

/** The HTTPS & certificates page against a real https server on localhost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ServerCertificateScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Opens the page for an address typed without https://, as the sign-in screen takes it. */
    private fun check(vararg chain: X509Certificate, answer: String) {
        TestCertificates.server(*chain).use { server ->
            compose.setContent { MaterialTheme { ServerCertificateScreen("localhost:${server.port}") {} } }
            compose.onNodeWithText("Check this server’s certificate").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(answer, substring = true).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test
    fun `the root a server sends is shown with its fingerprint and saved as a certificate file`() {
        check(leaf, homeCa, answer = "Home Test CA")
        compose.onNodeWithText(homeCa.sha256Fingerprint).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ask Hermes for the certificate’s fingerprint").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save Certificate").performScrollTo().performClick()

        val picker = shadowOf(compose.activity).nextStartedActivityForResult.intent
        assertEquals("application/x-x509-ca-cert", picker.type)
        assertEquals("localhost.crt", picker.getStringExtra(Intent.EXTRA_TITLE))
        val saved = ByteArrayOutputStream()
        val file = Uri.parse("content://docs.test/localhost.crt")
        shadowOf(compose.activity.contentResolver).registerOutputStream(file, saved)
        compose.runOnUiThread { shadowOf(compose.activity).receiveResult(picker, Activity.RESULT_OK, Intent().setData(file)) }
        compose.waitUntil(5_000) { saved.size() > 0 }
        assertArrayEquals(homeCa.encoded, saved.toByteArray())
    }

    @Test
    fun `a server that keeps its root back offers nothing to save`() {
        check(leaf, answer = "The server doesn’t send its full certificate chain")
        compose.onNodeWithText("Try Again").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save Certificate").assertDoesNotExist()
    }

    @Test
    fun `a plain http address has no certificate to check`() {
        compose.setContent { MaterialTheme { ServerCertificateScreen("http://192.168.1.28:9119") {} } }
        compose.onNodeWithText("Check this server’s certificate").assertDoesNotExist()
    }
}
