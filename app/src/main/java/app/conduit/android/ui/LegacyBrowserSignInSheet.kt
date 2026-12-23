package app.conduit.android.ui

import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.conduit.android.data.tr
import app.conduit.android.net.AuthWebViewNavigationPolicy
import app.conduit.android.net.CloudflareAccessCookies
import app.conduit.android.net.CloudflareAccessHolder
import app.conduit.android.net.DashboardUrl
import app.conduit.android.net.LegacySessionCookies
import app.conduit.android.net.PasskeyDetectorScript
import app.conduit.android.net.originOf
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Best-effort clearing of the single process-wide WebView cookie store. Never crashes without a WebView. */
internal object LegacyWebViewCookies {
    fun clearAll() {
        runCatching {
            val manager = CookieManager.getInstance()
            manager.removeAllCookies(null)
            manager.flush()
        }
    }

    /** Runs [onCleared] after the asynchronous clear completes (or immediately if it cannot start). */
    fun clearAll(onCleared: () -> Unit) {
        val started = runCatching {
            val manager = CookieManager.getInstance()
            manager.removeAllCookies {
                runCatching { manager.flush() }
                onCleared()
            }
        }.isSuccess
        if (!started) onCleared()
    }
}

private const val PASSKEY_BRIDGE_NAME = "conduitPasskeyBridge"
private val SHEET_WEBVIEW_CAP = 560.dp
private val PASSKEY_NOTICE_MAX_HEIGHT = (SHEET_WEBVIEW_CAP * 0.35f).coerceAtLeast(80.dp)

private class WebViewCleanup {
    var action: (() -> Unit)? = null
}

private fun heldCloudflareCookieFor(baseUrl: String): String {
    val access = CloudflareAccessHolder.current ?: return ""
    if (access.origin != originOf(baseUrl)) return ""
    return CloudflareAccessCookies.sanitize(access.cfCookieHeader)
}

private fun seedCloudflareCookies(baseUrl: String, cookieHeader: String) {
    if (cookieHeader.isEmpty()) return
    val originUrl = runCatching {
        DashboardUrl.normalize(baseUrl).toHttpUrl().newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }.getOrNull() ?: return
    val manager = CookieManager.getInstance()
    for ((name, value) in CloudflareAccessCookies.parse(cookieHeader)) {
        manager.setCookie(originUrl, "$name=$value; Path=/")
    }
    manager.flush()
}

/**
 * Embedded sign-in for dashboards whose interactive providers predate
 * `native_pkce` (or auth proxies that set dashboard session cookies): the
 * dashboard's own `/login` page in a WebView. Once a signed-in dashboard page
 * loads, the cookies for the dashboard origin are harvested, sanitized and
 * handed to [onSignedIn]; only that cookie header leaves the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LegacyBrowserSignInSheet(
    baseUrl: String,
    onSignedIn: (String) -> Unit,
    onCancel: () -> Unit,
    onUnavailable: () -> Unit,
) {
    val context = LocalContext.current
    val latestOnSignedIn by rememberUpdatedState(onSignedIn)
    var progress by remember(baseUrl) { mutableIntStateOf(0) }
    var loadFailed by remember(baseUrl) { mutableStateOf(false) }
    var finished by remember(baseUrl) { mutableStateOf(false) }
    var hasPinnedOrigin by remember(baseUrl) { mutableStateOf(false) }
    var showPasskeyNotice by rememberSaveable(baseUrl) { mutableStateOf(false) }
    var manualHarvestError by rememberSaveable(baseUrl) { mutableStateOf<String?>(null) }
    val webViewCleanup = remember(baseUrl) { WebViewCleanup() }

    val loginUrl = remember(baseUrl) {
        val normalized = runCatching { DashboardUrl.normalize(baseUrl) }.getOrDefault(baseUrl)
        "${normalized.trimEnd('/')}/login"
    }

    // A device may have no usable WebView provider at all.
    val webViewAvailable = remember(baseUrl) {
        runCatching {
            WebView(context).also { it.destroy() }
            true
        }.getOrDefault(false)
    }
    LaunchedEffect(webViewAvailable) {
        if (!webViewAvailable) onUnavailable()
    }

    fun harvestAndFinish(manual: Boolean): Boolean {
        if (finished) return false
        val cookieUrl = CloudflareAccessCookies.cookieUrlFor(baseUrl)
        val raw = runCatching {
            val manager = CookieManager.getInstance()
            manager.flush()
            cookieUrl?.let { manager.getCookie(it) }
        }.getOrNull()
        val sanitized = LegacySessionCookies.sanitize(raw)
        if (sanitized.isEmpty()) {
            if (manual) {
                manualHarvestError = tr("Sign-in did not complete. Try again.")
            }
            return false
        }
        hasPinnedOrigin = true
        finished = true
        manualHarvestError = null
        latestOnSignedIn(sanitized)
        return true
    }

    fun checkSignedInPage(url: String?) {
        if (finished) return
        if (!AuthWebViewNavigationPolicy.isSignedInDashboardPage(url, baseUrl)) return
        harvestAndFinish(manual = false)
    }

    val passkeyTitle = tr("Passkeys don't work here")
    val passkeyBody = tr("Android doesn't let apps use passkeys on an embedded sign-in page like this one. Choose another way to sign in on this page, such as with another device or a code. You can approve that sign-in in your browser on this phone, where your passkeys work.")
    val passkeyVisible = showPasskeyNotice && !WindowInsets.isImeVisible

    ModalBottomSheet(
        onDismissRequest = onCancel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
            ConduitSheetHeader(
                title = tr("Sign in"),
                onDismiss = onCancel,
            )
            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                )
            }
            if (webViewAvailable) {
                key(baseUrl) {
                    AndroidView(
                        factory = { ctx ->
                            var released = false
                            val webView = WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                settings.setSupportMultipleWindows(false)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            }
                            var scriptHandler: ScriptHandler? = null
                            var listenerAttached = false
                            var fallbackPasskeyScript = true
                            runCatching {
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                                    WebViewCompat.addWebMessageListener(
                                        webView,
                                        PASSKEY_BRIDGE_NAME,
                                        setOf("*"),
                                    ) { _, message, sourceOrigin, _, _ ->
                                        val scheme = sourceOrigin.scheme?.lowercase()
                                        if ((scheme == "http" || scheme == "https") &&
                                            message.data == "passkey"
                                        ) {
                                            showPasskeyNotice = true
                                        }
                                    }
                                    listenerAttached = true
                                }
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                    scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                                        webView,
                                        PasskeyDetectorScript.PAGE_SCRIPT,
                                        setOf("*"),
                                    )
                                    fallbackPasskeyScript = false
                                }
                            }
                            webView.webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            webView.webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): Boolean = AuthWebViewNavigationPolicy.decide(
                                    url = request.url?.toString(),
                                    isMainFrame = request.isForMainFrame,
                                    hasPinnedDashboardOrigin = hasPinnedOrigin,
                                    expectedDashboardUrl = baseUrl,
                                ) == AuthWebViewNavigationPolicy.NavigationDecision.Cancel ||
                                    view.reloadedWithoutHeaders(request, baseUrl)

                                override fun onPageStarted(
                                    view: WebView?,
                                    url: String?,
                                    favicon: android.graphics.Bitmap?,
                                ) {
                                    super.onPageStarted(view, url, favicon)
                                    loadFailed = false
                                    if (fallbackPasskeyScript && listenerAttached) {
                                        runCatching {
                                            view?.evaluateJavascript(PasskeyDetectorScript.PAGE_SCRIPT, null)
                                        }
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    progress = 100
                                    // A failed load still calls onPageFinished right
                                    // after onReceivedError; keep loadFailed as set.
                                    checkSignedInPage(url)
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean,
                                ) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    checkSignedInPage(url)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?,
                                ) {
                                    if (request?.isForMainFrame == true) loadFailed = true
                                }
                            }
                            webViewCleanup.action = {
                                released = true
                                runCatching { scriptHandler?.remove() }
                                if (listenerAttached &&
                                    WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                                ) {
                                    runCatching {
                                        WebViewCompat.removeWebMessageListener(webView, PASSKEY_BRIDGE_NAME)
                                    }
                                }
                            }
                            // Isolate this dashboard's sign-in from any cookies a
                            // previous dashboard's WebView session left behind,
                            // keeping a held Cloudflare Access cookie for this origin.
                            val heldCf = heldCloudflareCookieFor(baseUrl)
                            LegacyWebViewCookies.clearAll {
                                if (!released) {
                                    runCatching {
                                        if (heldCf.isNotEmpty()) seedCloudflareCookies(baseUrl, heldCf)
                                    }
                                    webView.loadSignInPage(loginUrl, baseUrl)
                                }
                            }
                            webView
                        },
                        onRelease = { webView ->
                            webViewCleanup.action?.invoke()
                            webViewCleanup.action = null
                            webView.stopLoading()
                            webView.destroy()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .heightIn(min = 420.dp, max = SHEET_WEBVIEW_CAP),
                    )
                }
            }
            if (passkeyVisible) {
                AuthWebPasskeyNoticeCard(
                    title = passkeyTitle,
                    body = passkeyBody,
                    maxHeight = PASSKEY_NOTICE_MAX_HEIGHT,
                    onDismiss = { showPasskeyNotice = false },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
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
            manualHarvestError?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.Destructive,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ConduitAccentButton(
                    label = tr("I've finished signing in"),
                    onClick = { harvestAndFinish(manual = true) },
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

@Composable
private fun AuthWebPasskeyNoticeCard(
    title: String,
    body: String,
    maxHeight: Dp,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ConduitSettingsCard(
        modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        cornerRadius = ConduitRadius.SettingsCard,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Key,
                contentDescription = null,
                tint = ConduitColors.Accent,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(max = maxHeight)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = ConduitColors.TextPrimary,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = tr("Dismiss"),
                    tint = ConduitColors.TextSecondary,
                )
            }
        }
    }
}
