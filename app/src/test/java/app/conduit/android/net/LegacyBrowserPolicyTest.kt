package app.conduit.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyBrowserPolicyTest {

    // --- DashboardSignInRedirect.isSignInPath ---

    @Test
    fun `sign-in paths match whole segments and oauth2 start`() {
        assertTrue(DashboardSignInRedirect.isSignInPath("/login"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/sub/login"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/signin"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/sign_in"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/sign-in"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/oauth2/start"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/oauth2/sign_in"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/oauth2//start"))
    }

    @Test
    fun `ordinary and callback paths are not sign-in paths`() {
        assertFalse(DashboardSignInRedirect.isSignInPath("/"))
        assertFalse(DashboardSignInRedirect.isSignInPath("/chats"))
        assertFalse(DashboardSignInRedirect.isSignInPath("/docs/login-guide"))
        assertFalse(DashboardSignInRedirect.isSignInPath("/oauth2/callback"))
    }

    @Test
    fun `sign-in path matching is case-insensitive and ignores query and fragment`() {
        assertTrue(DashboardSignInRedirect.isSignInPath("/LOGIN"))
        assertTrue(DashboardSignInRedirect.isSignInPath("login"))
        assertTrue(DashboardSignInRedirect.isSignInPath("/login?next=/chats"))
        assertTrue(DashboardSignInRedirect.isSignInPath("oauth2/start?x=1"))
        assertFalse(DashboardSignInRedirect.isSignInPath("/docs?next=/login"))
        assertFalse(DashboardSignInRedirect.isSignInPath("/chats#login"))
    }

    // --- AuthWebViewNavigationPolicy.decide ---

    private val dashboard = "https://dash.example.com"

    @Test
    fun `cross-origin IdP redirect is allowed before the dashboard origin is pinned`() {
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Allow,
            AuthWebViewNavigationPolicy.decide(
                "https://idp.example.com/authorize",
                isMainFrame = true,
                hasPinnedDashboardOrigin = false,
                expectedDashboardUrl = dashboard,
            ),
        )
    }

    @Test
    fun `cross-origin navigation is cancelled after the dashboard origin is pinned`() {
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Cancel,
            AuthWebViewNavigationPolicy.decide(
                "https://idp.example.com/authorize",
                isMainFrame = true,
                hasPinnedDashboardOrigin = true,
                expectedDashboardUrl = dashboard,
            ),
        )
    }

    @Test
    fun `same-origin navigation is allowed after pin with effective port matching`() {
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Allow,
            AuthWebViewNavigationPolicy.decide(
                "https://dash.example.com:443/chats",
                isMainFrame = true,
                hasPinnedDashboardOrigin = true,
                expectedDashboardUrl = dashboard,
            ),
        )
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Cancel,
            AuthWebViewNavigationPolicy.decide(
                "http://dash.example.com/chats",
                isMainFrame = true,
                hasPinnedDashboardOrigin = true,
                expectedDashboardUrl = dashboard,
            ),
        )
    }

    @Test
    fun `about blank and srcdoc subframes are allowed`() {
        for (url in listOf("about:blank", "about:srcdoc")) {
            assertEquals(
                AuthWebViewNavigationPolicy.NavigationDecision.Allow,
                AuthWebViewNavigationPolicy.decide(
                    url,
                    isMainFrame = false,
                    hasPinnedDashboardOrigin = false,
                    expectedDashboardUrl = dashboard,
                ),
            )
            assertEquals(
                AuthWebViewNavigationPolicy.NavigationDecision.Allow,
                AuthWebViewNavigationPolicy.decide(
                    url,
                    isMainFrame = false,
                    hasPinnedDashboardOrigin = true,
                    expectedDashboardUrl = dashboard,
                ),
            )
        }
    }

    @Test
    fun `http and https subframes are allowed, other schemes are cancelled`() {
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Allow,
            AuthWebViewNavigationPolicy.decide(
                "https://challenges.cloudflare.com/turnstile",
                isMainFrame = false,
                hasPinnedDashboardOrigin = false,
                expectedDashboardUrl = dashboard,
            ),
        )
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Cancel,
            AuthWebViewNavigationPolicy.decide(
                "javascript:alert(1)",
                isMainFrame = false,
                hasPinnedDashboardOrigin = false,
                expectedDashboardUrl = dashboard,
            ),
        )
    }

    @Test
    fun `non-web schemes are cancelled on main frames`() {
        for (url in listOf("javascript:alert(1)", "file:///etc/passwd", "intent://scan/#Intent;end")) {
            assertEquals(
                url,
                AuthWebViewNavigationPolicy.NavigationDecision.Cancel,
                AuthWebViewNavigationPolicy.decide(
                    url,
                    isMainFrame = true,
                    hasPinnedDashboardOrigin = false,
                    expectedDashboardUrl = dashboard,
                ),
            )
        }
        assertEquals(
            AuthWebViewNavigationPolicy.NavigationDecision.Cancel,
            AuthWebViewNavigationPolicy.decide(
                null,
                isMainFrame = true,
                hasPinnedDashboardOrigin = false,
                expectedDashboardUrl = dashboard,
            ),
        )
    }

    // --- AuthWebViewNavigationPolicy.isSignedInDashboardPage ---

    @Test
    fun `isSignedInDashboardPage requires exact origin and a non-sign-in path`() {
        assertTrue(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://dash.example.com/chats",
                dashboard,
            ),
        )
        assertTrue(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://dash.example.com:443/docs/login-guide",
                dashboard,
            ),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://dash.example.com/login",
                dashboard,
            ),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://dash.example.com/oauth2/start",
                dashboard,
            ),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://dash.example.com/oauth2/callback",
                dashboard,
            ),
        )
    }

    @Test
    fun `isSignedInDashboardPage rejects other scheme host or port and malformed urls`() {
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "http://dash.example.com/chats",
                dashboard,
            ),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://other.example.com/chats",
                dashboard,
            ),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(
                "https://dash.example.com:8443/chats",
                dashboard,
            ),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage(null, dashboard),
        )
        assertFalse(
            AuthWebViewNavigationPolicy.isSignedInDashboardPage("not a url", dashboard),
        )
    }

    @Test
    fun `originOf reports scheme host and effective port for http urls only`() {
        assertEquals(
            "https://dash.example.com:443",
            AuthWebViewNavigationPolicy.originOf("https://dash.example.com/chats"),
        )
        assertEquals(
            "http://dash.example.com:8080",
            AuthWebViewNavigationPolicy.originOf("http://dash.example.com:8080/chats"),
        )
        assertNull(AuthWebViewNavigationPolicy.originOf("javascript:alert(1)"))
        assertNull(AuthWebViewNavigationPolicy.originOf("file:///etc/passwd"))
        assertNull(AuthWebViewNavigationPolicy.originOf(null))
    }

    // --- LegacySessionCookies.sanitize ---

    @Test
    fun `sanitize drops malformed and control-character pairs and keeps valid cookies`() {
        assertEquals(
            "session=abc; theme=dark",
            LegacySessionCookies.sanitize(
                "session=abc; broken; =nope; bad name=1; ctrl=va\u0001lue; theme=dark",
            ),
        )
    }

    @Test
    fun `sanitize returns empty for blank or malformed input`() {
        assertEquals("", LegacySessionCookies.sanitize(null))
        assertEquals("", LegacySessionCookies.sanitize("   "))
        assertEquals("", LegacySessionCookies.sanitize("no-equals; =empty; lone"))
    }

    @Test
    fun `sanitize preserves valid quoted values and replaces duplicates`() {
        assertEquals(
            "session=quoted; other=1",
            LegacySessionCookies.sanitize("session=\"quoted\"; other=1; session=quoted"),
        )
    }

    @Test
    fun `sanitize excludes cloudflare authorization cookies`() {
        assertEquals(
            "session=abc; theme=dark",
            LegacySessionCookies.sanitize(
                "session=abc; CF_Authorization=jwt; CF_Authorization_001=chunk; theme=dark",
            ),
        )
    }

    // --- PasskeyDetectorScript.PAGE_SCRIPT ---

    @Test
    fun `passkey detector script uses the prototype hook and redacted bridge contract`() {
        val script = PasskeyDetectorScript.PAGE_SCRIPT
        assertTrue(script.contains("Object.getPrototypeOf(navigator.credentials)"))
        assertTrue(script.contains("options.publicKey"))
        assertTrue(script.contains("options.mediation !== 'conditional'"))
        assertTrue(script.contains("window.__conduitPasskeyInstalled"))
        assertFalse(script.contains("conduit-passkey-request"))
        assertTrue(script.contains("window.conduitPasskeyBridge.postMessage('passkey')"))
        assertTrue(script.contains("new WeakMap()"))
        assertTrue(script.contains("[native code]"))
    }
}
