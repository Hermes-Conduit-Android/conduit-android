package app.conduit.android.ui

import android.net.http.SslCertificate
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import app.conduit.android.data.ServerCertificateCheck
import app.conduit.android.data.SetupPrompt
import app.conduit.android.data.readServerCertificate
import app.conduit.android.data.sha256Fingerprint
import app.conduit.android.data.tr
import app.conduit.android.net.DashboardUrl
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.security.cert.X509Certificate

/**
 * "HTTPS & certificates" for the dashboard at [address], after iOS (`troubleshootingStep(.tls)` in
 * ConnectionSetupView.swift and ServerCertificateSection.swift): what to check, and the root certificate the
 * server sends, saved for the user to install in Android's Settings. iOS saves a configuration profile;
 * Android installs the certificate file.
 */
@Composable
fun ServerCertificateScreen(address: String, onBack: () -> Unit) {
    val url = remember(address) { runCatching { DashboardUrl.normalize(address).toHttpUrl() }.getOrNull()?.takeIf { it.isHttps } }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val files = rememberReplyFiles(Unit, "application/x-x509-ca-cert") { _, _ -> false }
    var checking by remember(address) { mutableStateOf(false) }
    var check by remember(address) { mutableStateOf<ServerCertificateCheck?>(null) }

    InfoPage(tr("HTTPS & certificates"), onBack) {
        Footnote(tr("Checks for HTTPS and certificate problems when connecting to your dashboard."))
        InfoSection(tr("What to check")) {
            Checklist(
                tr("If you use your own certificate authority, install its root certificate on this phone, in Android’s Settings."),
                tr("Each phone keeps its own list: install it on every device you connect from, even if another one already works."),
                tr("The certificate must name the exact address you entered, as a host name or IP address in its Subject Alternative Name."),
                tr("Check the server certificate’s expiration and validity dates."),
                tr("Confirm this device’s date and time are correct."),
            )
        }
        if (url == null) return@InfoPage
        InfoSection(tr("Install this server’s certificate")) {
            Footnote(tr("If your dashboard uses its own certificate authority or a self-signed certificate, Conduit can save it as a file for you to install in Android’s Settings."))
            when (val found = check) {
                null -> Unit
                ServerCertificateCheck.AlreadyTrusted ->
                    Finding(tr("Android already trusts this server’s certificate, so certificates aren’t what’s stopping Conduit."))
                ServerCertificateCheck.ChainIncomplete ->
                    Finding(tr("The server doesn’t send its full certificate chain, so Conduit can’t save the root. Set the server to send the full chain. If you made the authority yourself, also install its root certificate from wherever you made it."))
                ServerCertificateCheck.NotAnAuthority ->
                    Finding(tr("This certificate isn’t marked as a certificate authority, and Android only installs those. Make a new one with the basic constraint CA:TRUE, or issue it from your own certificate authority."))
                is ServerCertificateCheck.Failed -> Finding(found.failure.message)
                is ServerCertificateCheck.Installable -> Fingerprint(found.root, url)
            }
            if (check !is ServerCertificateCheck.Installable) {
                ActionButton(
                    label = when {
                        checking -> tr("Checking the certificate…")
                        check == null -> tr("Check this server’s certificate")
                        else -> tr("Try Again")
                    },
                    tint = ConduitColors.Accent,
                    enabled = !checking,
                ) {
                    checking = true
                    scope.launch {
                        check = readServerCertificate(url)
                        checking = false
                    }
                }
            }
        }
        (check as? ServerCertificateCheck.Installable)?.let { found ->
            AskHermesPrompt(SetupPrompt.CERTIFICATE_FINGERPRINT)
            InfoSection(tr("When the fingerprint matches")) {
                ActionButton(tr("Save Certificate"), ConduitColors.Accent) {
                    val file = File(context.cacheDir, "${url.host}.crt")
                    // Without the file, saving says that it failed.
                    runCatching { file.writeBytes(found.root.encoded) }.onFailure { file.delete() }
                    files.save(file)
                }
                Checklist(
                    listOf(
                        tr("Save the certificate to this phone."),
                        tr("In Android’s Settings, search for “certificate”, choose to install a CA certificate and pick the saved file. Android warns about every certificate you add this way."),
                        tr("Come back here and connect again."),
                    ),
                    numbered = true,
                )
            }
        }
    }
}

@Composable
private fun Finding(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextPrimary)

@Composable
private fun Fingerprint(root: X509Certificate, url: HttpUrl) {
    Finding(remember(root) { SslCertificate(root).issuedTo.cName }.ifBlank { url.host })
    Footnote(tr("SHA-256 fingerprint"))
    SelectionContainer {
        Text(
            root.sha256Fingerprint,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = ConduitColors.TextPrimary,
        )
    }
    Finding(tr("Only install it if this fingerprint matches the one your server reports for this certificate. Anyone between you and the server could present a different one."))
}
