package app.conduit.android.ui

import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import app.conduit.android.data.tr
import app.conduit.android.net.CloudflareAccessCookies
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSheetHeader
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.MaterialTheme

/**
 * The interactive Cloudflare Access (edge) sign-in sheet (#124): the
 * dashboard's own sign-in page in an embedded WebView. Unlike the preview
 * WebViews (`WebRender`, `HTMLPreviewBlock`), which block every network load
 * so agent HTML can never phone home, this WebView intentionally allows the
 * network — the whole point is a real login at the dashboard's identity
 * provider, redirects included, and navigation is therefore not restricted
 * to the dashboard origin while signing in. What leaves the sheet is only
 * the `CF_Authorization` cookie(s) the finished login set for the exact
 * dashboard host (harvested via [CloudflareAccessCookies.cookieUrlFor]);
 * cookie values are never logged or shown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudflareEdgeSignInSheet(
    baseUrl: String,
    onFinished: (String?) -> Unit,
    onCancel: () -> Unit,
    onUnavailable: () -> Unit,
) {
    val context = LocalContext.current
    val latestOnFinished by rememberUpdatedState(onFinished)
    var progress by remember(baseUrl) { mutableIntStateOf(0) }
    var loadFailed by remember(baseUrl) { mutableStateOf(false) }
    var finished by remember(baseUrl) { mutableStateOf(false) }

    // A device may have no usable WebView provider at all; creating one is
    // how that is found out, and the view model keeps its old explanation
    // for exactly this case.
    val webViewAvailable = remember(baseUrl) {
        runCatching {
            WebView(context).also { it.destroy() }
            true
        }.getOrDefault(false)
    }
    LaunchedEffect(webViewAvailable) {
        if (!webViewAvailable) onUnavailable()
    }

    fun harvestAndFinish() {
        if (finished) return
        finished = true
        val manager = CookieManager.getInstance()
        manager.flush()
        val cookieUrl = CloudflareAccessCookies.cookieUrlFor(baseUrl)
        latestOnFinished(cookieUrl?.let { manager.getCookie(it) })
    }

    ModalBottomSheet(
        onDismissRequest = onCancel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            ConduitSheetHeader(
                title = tr("Cloudflare Access sign-in"),
                subtitle = tr("Sign in with the account your Cloudflare Access policy allows."),
                onDismiss = onCancel,
            )
            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                )
            }
            if (webViewAvailable) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            // Deliberately NOT blockNetworkLoads (see the
                            // sheet doc): the Access login — dashboard host,
                            // then the identity provider and back — is remote
                            // content the person must interact with. File and
                            // content access stay off.
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.setSupportMultipleWindows(false)
                            // The identity provider's session has to survive
                            // its own redirects inside this one sheet.
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): Boolean {
                                    val url = request.url?.toString().orEmpty()
                                    if (CloudflareAccessCookies.isCompleteLoginReturn(url, baseUrl)) {
                                        Handler(Looper.getMainLooper()).post { harvestAndFinish() }
                                    }
                                    // Navigation is unrestricted during login
                                    // (IdP redirects must work); non-web schemes
                                    // still go nowhere.
                                    val scheme = request.url?.scheme?.lowercase()
                                    return (scheme != "http" && scheme != "https") ||
                                        view.reloadedWithoutHeaders(request, baseUrl)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    progress = 100
                                    if (url != null &&
                                        CloudflareAccessCookies.isCompleteLoginReturn(url, baseUrl)
                                    ) {
                                        harvestAndFinish()
                                    }
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: android.webkit.WebResourceError?,
                                ) {
                                    if (request?.isForMainFrame == true) loadFailed = true
                                }
                            }
                            loadSignInPage(baseUrl, baseUrl)
                        }
                    },
                    onRelease = { webView ->
                        webView.stopLoading()
                        webView.destroy()
                    },
                    modifier = Modifier.fillMaxWidth().height(520.dp),
                )
            }
            if (loadFailed) {
                Text(
                    text = tr("The sign-in page could not be loaded."),
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ConduitAccentButton(
                    label = tr("I've finished signing in"),
                    onClick = { harvestAndFinish() },
                    style = AccentButtonStyle.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConduitAccentButton(
                    label = tr("Cancel"),
                    onClick = onCancel,
                    style = AccentButtonStyle.TONAL,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
