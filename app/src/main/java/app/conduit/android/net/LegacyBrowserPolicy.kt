package app.conduit.android.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Sign-in path detection for the embedded legacy browser sign-in, ported from
 * iOS `DashboardSignInRedirect` (`DashboardSignInRedirect.swift`).
 */
object DashboardSignInRedirect {

    private val SIGN_IN_SEGMENTS = setOf("login", "signin", "sign_in", "sign-in")

    /**
     * True when any whole path segment (lowercased) is a sign-in segment, or
     * the path has adjacent `oauth2` + `start` segments. Query and fragment
     * are ignored; a missing leading slash is tolerated.
     */
    fun isSignInPath(path: String): Boolean {
        val pathOnly = path.substringBefore('?').substringBefore('#')
        val segments = pathOnly.split('/').map { it.lowercase() }
        if (segments.any { it in SIGN_IN_SEGMENTS }) return true
        return segments.zipWithNext().any { (first, second) -> first == "oauth2" && second == "start" }
    }
}

/**
 * Navigation boundary policy for the embedded legacy sign-in WebView, ported
 * from iOS `AuthWebViewNavigationPolicy` (`LoginView.swift`). Pure Kotlin.
 */
object AuthWebViewNavigationPolicy {

    enum class NavigationDecision { Allow, Cancel }

    /**
     * Subframes may load HTTP(S) or the `about:blank` / `about:srcdoc` frames
     * Cloudflare Turnstile needs. Main frames must be HTTP(S); cross-origin
     * IdP redirects are allowed until the dashboard origin is pinned, then
     * only the dashboard's exact origin (scheme, host, effective port).
     */
    fun decide(
        url: String?,
        isMainFrame: Boolean,
        hasPinnedDashboardOrigin: Boolean,
        expectedDashboardUrl: String,
    ): NavigationDecision {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return NavigationDecision.Cancel
        if (!isMainFrame) {
            if (isAboutBlankOrSrcdoc(raw) || raw.toHttpUrlOrNull() != null) {
                return NavigationDecision.Allow
            }
            return NavigationDecision.Cancel
        }
        if (raw.toHttpUrlOrNull() == null) return NavigationDecision.Cancel
        if (!hasPinnedDashboardOrigin) return NavigationDecision.Allow
        val expected = dashboardUrl(expectedDashboardUrl) ?: return NavigationDecision.Cancel
        return if (originOf(raw) == originOf(expected)) {
            NavigationDecision.Allow
        } else {
            NavigationDecision.Cancel
        }
    }

    /**
     * True when [url] is on the dashboard's exact origin and is not a
     * sign-in path (so a dashboard page has loaded while signed in).
     */
    fun isSignedInDashboardPage(url: String?, expectedDashboardUrl: String): Boolean {
        val target = url?.trim()?.toHttpUrlOrNull() ?: return false
        val dashboard = dashboardUrl(expectedDashboardUrl) ?: return false
        if (target.scheme != dashboard.scheme || target.host != dashboard.host ||
            target.port != dashboard.port
        ) {
            return false
        }
        return !DashboardSignInRedirect.isSignInPath(target.encodedPath)
    }

    /** `scheme://host:port` for an HTTP(S) URL, or null when it isn't one. */
    fun originOf(url: String?): String? {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return null
        return originOf(parsed)
    }

    private fun originOf(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"

    private fun dashboardUrl(baseUrl: String): HttpUrl? = runCatching {
        DashboardUrl.normalize(baseUrl).toHttpUrlOrNull()
    }.getOrNull()

    private fun isAboutBlankOrSrcdoc(raw: String): Boolean =
        raw.equals("about:blank", ignoreCase = true) || raw.equals("about:srcdoc", ignoreCase = true)
}

/**
 * Sanitizes the session cookie header harvested from the embedded browser
 * sign-in. Reuses [CloudflareAccessCookies.parse] validation rules: malformed
 * entries and names/values carrying whitespace or control characters are
 * dropped, valid pairs are kept joined by `"; "`. Never logs values.
 */
object LegacySessionCookies {

    fun sanitize(rawCookieHeader: String?): String =
        CloudflareAccessCookies.headerValue(CloudflareAccessCookies.parse(rawCookieHeader))
}

/**
 * Document-start script that reports a non-conditional passkey request in the
 * embedded sign-in WebView, ported from iOS `AuthWebPasskeyDetector`
 * (`AuthWebPasskeyNotice.swift`). It never reads or forwards credential
 * options; the listener only posts the fixed string `"passkey"`.
 */
object PasskeyDetectorScript {

    val PAGE_SCRIPT: String = """
        (function () {
            if (typeof navigator === 'undefined' || !navigator.credentials) return;
            var proto = Object.getPrototypeOf(navigator.credentials);
            if (!proto || typeof proto.get !== 'function') return;
            var originalGet = proto.get;
            var originalToString = Function.prototype.toString;
            var disguised = new WeakMap();
            var wrapper = function get() {
                try {
                    var options = arguments[0];
                    if (options && typeof options === 'object' && options.publicKey && options.mediation !== 'conditional') {
                        window.dispatchEvent(new Event('conduit-passkey-request'));
                    }
                } catch (e) {}
                return originalGet.apply(this, arguments);
            };
            try {
                Object.defineProperty(wrapper, 'length', {
                    value: originalGet.length,
                    configurable: true
                });
            } catch (e) {}
            disguised.set(wrapper, 'function get() { [native code] }');
            Function.prototype.toString = function toString() {
                if (disguised.has(this)) return disguised.get(this);
                return originalToString.apply(this, arguments);
            };
            window.addEventListener('conduit-passkey-request', function () {
                try {
                    if (window.conduitPasskeyBridge && typeof window.conduitPasskeyBridge.postMessage === 'function') {
                        window.conduitPasskeyBridge.postMessage('passkey');
                    }
                } catch (e) {}
            });
            Object.defineProperty(proto, 'get', {
                value: wrapper,
                writable: true,
                configurable: true
            });
        })();
    """.trimIndent()
}
