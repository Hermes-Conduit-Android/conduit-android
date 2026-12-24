package app.conduit.android.ui

import android.webkit.WebResourceRequest
import android.webkit.WebView
import app.conduit.android.net.CustomHeaderPolicy
import app.conduit.android.net.CustomHeaderStore

/**
 * Opens a page of [serverUrl] with the server's extra headers. As on iOS
 * (`AuthWebView.dashboardRequest`), only this first request gets them.
 */
internal fun WebView.loadSignInPage(url: String, serverUrl: String) =
    loadUrl(url, CustomHeaderStore.shared.pageHeaders(serverUrl))

/**
 * For `shouldOverrideUrlLoading`: WebView takes the headers of
 * [loadSignInPage] along on a redirect to a sibling host, another port or
 * `http`, and drops them only when the registrable domain changes. A redirect
 * off the server's origin is loaded anew without them; true when it was.
 */
internal fun WebView.reloadedWithoutHeaders(request: WebResourceRequest, serverUrl: String): Boolean {
    val url = request.url.toString()
    if (!request.isRedirect || !request.isForMainFrame) return false
    if (CustomHeaderPolicy.origin(url) == CustomHeaderPolicy.origin(serverUrl)) return false
    if (CustomHeaderStore.shared.pageHeaders(serverUrl).isEmpty()) return false
    loadUrl(url)
    return true
}
