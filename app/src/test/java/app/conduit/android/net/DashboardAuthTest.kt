package app.conduit.android.net

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class DashboardAuthTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    private val httpClient = OkHttpClient()

    @After
    fun tearDown() {
        server.shutdown()
        runCatching {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    private fun auth(): DashboardAuth =
        DashboardAuth(server.url("/").toString().trimEnd('/'), httpClient)

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/$name")!!.readText()

    // --- token cases ---

    @Test
    fun `status parses status json fixture`() = runTest {
        server.enqueue(MockResponse().setBody(fixture("status.json")))

        val status = auth().status()

        assertEquals("0.23.5", status["version"]?.jsonPrimitive?.content)
        assertEquals(false, status["auth_required"]?.jsonPrimitive?.content?.toBooleanStrict())
    }

    @Test
    fun `status throws NotHermes on html 200`() = runTest {
        server.enqueue(MockResponse().setBody("<html><body>hello</body></html>"))

        try {
            auth().status()
            fail("expected AuthError.NotHermes")
        } catch (e: AuthError.NotHermes) {
            // expected
        }
    }

    @Test
    fun `status surfaces a cross-origin access redirect as Server 302`() = runTest {
        // The shape behind issue #151: an unauthenticated probe behind
        // Cloudflare Access is redirected to the Access team domain. The
        // same-origin interceptor must not follow it off-origin; the sign-in
        // flow keys its discovery fallback off this Server(302) (#151).
        server.enqueue(
            MockResponse().setResponseCode(302)
                .setHeader(
                    "Location",
                    "https://your-team.cloudflareaccess.com/cdn-cgi/access/login/app-uuid?redirect_url=%2Fapi%2Fstatus",
                )
                .setHeader("WWW-Authenticate", "Cloudflare-Access"),
        )

        try {
            auth().status()
            fail("expected AuthError.Server")
        } catch (e: AuthError.Server) {
            assertEquals(302, e.status)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `status follows a same-origin login redirect instead of treating it as interactive`() = runTest {
        // A same-host redirect never surfaces as Server(3xx) from status():
        // the interceptor follows it, so the HTML login answer keeps its old
        // NotHermes handling and is never routed to the edge sheet (#151).
        server.enqueue(
            MockResponse().setResponseCode(302)
                .setHeader("Location", "/login"),
        )
        server.enqueue(MockResponse().setBody("<html><body>login</body></html>"))

        try {
            auth().status()
            fail("expected AuthError.NotHermes")
        } catch (e: AuthError.NotHermes) {
            // expected
        }
        assertEquals(2, server.requestCount)
        assertEquals("/api/status", server.takeRequest().path)
        assertEquals("/login", server.takeRequest().path)
    }

    @Test
    fun `loopbackToken extracts token from html`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "<html><script>window.__HERMES_SESSION_TOKEN__=\"abc\";</script></html>",
            ),
        )

        assertEquals("abc", auth().loopbackToken())
    }

    @Test
    fun `loopbackToken returns null when token absent`() = runTest {
        server.enqueue(MockResponse().setBody("<html><body>no token here</body></html>"))

        assertEquals(null, auth().loopbackToken())
    }

    @Test
    fun `socketUrl token mode uses token query param with no http call`() = runTest {
        val a = DashboardAuth(server.url("/").toString().trimEnd('/'), OkHttpClient())

        val url = a.socketUrl(AuthMode.Token("abc"))

        assertEquals(
            server.url("/").toString().trimEnd('/')
                .replaceFirst("http://", "ws://") + "/api/ws?token=abc",
            url,
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `socketUrl password mode does login then ticket`() = runTest {
        server.enqueue(MockResponse().setBody("""{"providers":[{"name":"basic","supports_password":true}]}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "hermes_session=abc")
                .setBody("{}"),
        )
        server.enqueue(MockResponse().setBody("""{"ticket":"T"}"""))

        val url = auth().socketUrl(AuthMode.Password(user = "u", pass = "p"))

        assertEquals(
            server.url("/").toString().trimEnd('/')
                .replaceFirst("http://", "ws://") + "/api/ws?ticket=T",
            url,
        )
        assertEquals(3, server.requestCount)
        assertEquals("/api/auth/providers", server.takeRequest().path)
        assertEquals("/auth/password-login", server.takeRequest().path)
        val ticketReq = server.takeRequest()
        assertEquals("/api/auth/ws-ticket", ticketReq.path)
        assertEquals("POST", ticketReq.method)
        assertTrue((ticketReq.getHeader("Cookie") ?: "").contains("hermes_session=abc"))
    }

    // --- needsPassword ---

    @Test
    fun `needsPassword true when any provider supports password`() = runTest {
        server.enqueue(MockResponse().setBody("""{"providers":[{"name":"basic","supports_password":true}]}"""))

        assertTrue(auth().needsPassword())
    }

    @Test
    fun `needsPassword false when provider does not support password`() = runTest {
        server.enqueue(MockResponse().setBody("""{"providers":[{"name":"google","supports_password":false}]}"""))

        assertFalse(auth().needsPassword())
    }

    @Test
    fun `needsPassword false when no providers`() = runTest {
        server.enqueue(MockResponse().setBody("""{"providers":[]}"""))

        assertFalse(auth().needsPassword())
    }

    @Test
    fun `needsPassword false on 503 no auth providers registered`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("no auth providers registered"))

        assertFalse(auth().needsPassword())
    }

    @Test
    fun `needsPassword reads GET api auth providers`() = runTest {
        server.enqueue(MockResponse().setBody("""{"providers":[]}"""))

        auth().needsPassword()

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/auth/providers", req.path)
    }

    @Test
    fun `needsPassword throws NotHermes on html 200`() = runTest {
        server.enqueue(MockResponse().setBody("<html>not hermes</html>"))

        try {
            auth().needsPassword()
            fail("expected AuthError.NotHermes")
        } catch (e: AuthError.NotHermes) {
            // expected
        }
    }

    // --- login ---

    @Test
    fun `login 401 is BadCredentials`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            auth().login("u", "p")
            fail("expected AuthError.BadCredentials")
        } catch (e: AuthError.BadCredentials) {
            // expected
        }
    }

    @Test
    fun `login 403 is BadCredentials`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403))

        try {
            auth().login("u", "p")
            fail("expected AuthError.BadCredentials")
        } catch (e: AuthError.BadCredentials) {
            // expected
        }
    }

    @Test
    fun `login 429 is RateLimited`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429))

        try {
            auth().login("u", "p")
            fail("expected AuthError.RateLimited")
        } catch (e: AuthError.RateLimited) {
            // expected
        }
    }

    @Test
    fun `login 500 is Server 500`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))

        try {
            auth().login("u", "p")
            fail("expected AuthError.Server")
        } catch (e: AuthError.Server) {
            assertEquals(500, e.status)
        }
    }

    @Test
    fun `login collects session cookie from redirect hop`() = runTest {
        // login POST answers 303 -> /done with Set-Cookie; /done answers 200 {}
        // with no cookie. The session cookie from the hop must not be lost.
        server.enqueue(
            MockResponse()
                .setResponseCode(303)
                .addHeader("Location", "/done")
                .addHeader("Set-Cookie", "hermes_session=abc"),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val cookies = auth().login("u", "p")

        val cookie = cookies.firstOrNull { it.name == "hermes_session" }
        assertNotNull(cookie)
        assertEquals("abc", cookie!!.value)
    }

    @Test
    fun `passwordProvider returns first supporting provider name`() = runTest {
        server.enqueue(MockResponse().setBody("""{"providers":[{"name":"corp-ldap","supports_password":true},{"name":"basic","supports_password":true}]}"""))

        assertEquals("corp-ldap", auth().passwordProvider())
    }

    @Test
    fun `passwordProvider null on 503`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("no auth providers registered"))

        assertEquals(null, auth().passwordProvider())
    }

    @Test
    fun `login sends provider in body`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        auth().login("u", "p", "corp-ldap")

        val req = server.takeRequest()
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"provider\":\"corp-ldap\""))
    }

    @Test
    fun `login 200 returns cookie and sends it to ws-ticket`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "hermes_session=abc")
                .setBody("{}"),
        )

        val cookies = auth().login("u", "p")

        val cookie = cookies.firstOrNull { it.name == "hermes_session" }
        assertNotNull(cookie)
        assertEquals("abc", cookie!!.value)

        // login request shape
        val loginReq = server.takeRequest()
        assertEquals("POST", loginReq.method)
        assertEquals("/auth/password-login", loginReq.path)
        val loginBody = loginReq.body.readUtf8()
        assertTrue(loginBody.contains("\"username\":\"u\""))
        assertTrue(loginBody.contains("\"password\":\"p\""))
    }

    @Test
    fun `mintTicket sends cookies and returns ticket plus merged cookies`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "rotated=xyz")
                .setBody("""{"ticket":"T"}"""),
        )

        val loginCookie = Cookie.Builder()
            .name("hermes_session").value("abc")
            .domain(server.hostName).path("/")
            .build()

        val (ticket, merged) = auth().mintTicket(listOf(loginCookie))

        assertEquals("T", ticket)
        assertTrue(merged.any { it.name == "hermes_session" && it.value == "abc" })
        assertTrue(merged.any { it.name == "rotated" && it.value == "xyz" })

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/auth/ws-ticket", req.path)
        val cookieHeader = req.getHeader("Cookie") ?: ""
        assertTrue(cookieHeader.contains("hermes_session=abc"))
    }

    @Test
    fun `mintTicket 200 body without ticket is Server 200`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        try {
            auth().mintTicket(emptyList())
            fail("expected AuthError.Server")
        } catch (e: AuthError.Server) {
            assertEquals(200, e.status)
        }
    }

    // --- cookie session ---

    @Test
    fun `cookie session toString redacts the cookie header`() {
        val mode = AuthMode.CookieSession("session=secret")
        assertEquals("CookieSession(cookieHeader=<redacted>)", mode.toString())
        assertFalse(mode.toString().contains("secret"))
    }

    @Test
    fun `socketUrl cookie session sends cookie header and reports rotated cookies`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "session=rotated; Path=/")
                .setBody("""{"ticket":"T"}"""),
        )
        val a = auth()
        var rotated: AuthMode.CookieSession? = null
        a.onCookiesRotated = { rotated = it }

        val url = a.socketUrl(AuthMode.CookieSession("session=old; theme=dark"))

        assertEquals(
            server.url("/").toString().trimEnd('/')
                .replaceFirst("http://", "ws://") + "/api/ws?ticket=T",
            url,
        )
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/auth/ws-ticket", req.path)
        val cookieHeader = req.getHeader("Cookie") ?: ""
        assertTrue(cookieHeader.contains("session=old"))
        assertTrue(cookieHeader.contains("theme=dark"))
        val updated = rotated?.cookieHeader.orEmpty()
        assertTrue(updated.contains("session=rotated"))
        assertTrue(updated.contains("theme=dark"))
    }

    @Test
    fun `socketUrl cookie session drops a max-age zero deleted cookie`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "session=gone; Max-Age=0; Path=/")
                .setBody("""{"ticket":"T"}"""),
        )
        val a = auth()
        var rotated: AuthMode.CookieSession? = null
        a.onCookiesRotated = { rotated = it }

        a.socketUrl(AuthMode.CookieSession("session=old; theme=dark"))

        assertEquals("theme=dark", rotated?.cookieHeader)
    }

    @Test
    fun `socketUrl cookie session ignores a path-scoped set-cookie`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "session=rotated; Path=/api/auth")
                .setBody("""{"ticket":"T"}"""),
        )
        val a = auth()
        var rotated: AuthMode.CookieSession? = null
        a.onCookiesRotated = { rotated = it }

        a.socketUrl(AuthMode.CookieSession("session=old"))

        assertEquals(null, rotated)
    }

    @Test
    fun `mergeRotatedSessionCookies folds a parent-domain cookie by name`() {
        val merged = mergeRotatedSessionCookies(
            "session=old; theme=dark",
            listOf("session=new; Domain=.example.com; Path=/"),
            "https://dash.example.com/api/status".toHttpUrl(),
            "https://dash.example.com",
        )
        assertEquals("session=new; theme=dark", merged)
    }

    @Test
    fun `mergeRotatedSessionCookies deletes a max-age zero cookie by name`() {
        val merged = mergeRotatedSessionCookies(
            "session=old; theme=dark",
            listOf("session=gone; Max-Age=0; Path=/"),
            "https://dash.example.com/api/status".toHttpUrl(),
            "https://dash.example.com",
        )
        assertEquals("theme=dark", merged)
    }

    @Test
    fun `mergeRotatedSessionCookies rejects a path outside the dashboard base path`() {
        val merged = mergeRotatedSessionCookies(
            "session=old",
            listOf(
                "scoped=1; Path=/api/auth",
                "session=new; Path=/hermes",
                "other=2; Path=/hermes/sub",
            ),
            "https://dash.example.com/hermes/api/status".toHttpUrl(),
            "https://dash.example.com/hermes",
        )
        assertEquals("session=new", merged)
    }

    @Test
    fun `mergeRotatedSessionCookies excludes cloudflare authorization cookies`() {
        val merged = mergeRotatedSessionCookies(
            "session=old; CF_Authorization=stale",
            listOf("CF_Authorization=fresh; Path=/", "session=new; Path=/"),
            "https://dash.example.com/api/status".toHttpUrl(),
            "https://dash.example.com",
        )
        assertEquals("session=new", merged)
    }

    @Test
    fun `socketUrlFor cookie session mints a ticket for the stream route`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ticket":"T2"}"""))

        val url = auth().socketUrlFor(
            AuthMode.CookieSession("session=abc"),
            "/api/audio/transcribe-stream",
            listOf("profile" to "work"),
        )

        assertTrue(url.startsWith(server.url("/").toString().trimEnd('/').replaceFirst("http://", "ws://")))
        assertTrue(url.contains("/api/audio/transcribe-stream"))
        assertTrue(url.contains("ticket=T2"))
        assertTrue(url.contains("profile=work"))
        val req = server.takeRequest()
        assertEquals("/api/auth/ws-ticket", req.path)
        assertTrue((req.getHeader("Cookie") ?: "").contains("session=abc"))
    }

    @Test
    fun `socketUrlFor refuses cleartext ws to non-loopback host when requireSecure is true`() = runTest {
        val remote = DashboardAuth("http://hermes.example.com:9119", OkHttpClient())
        try {
            remote.socketUrlFor(
                AuthMode.Token("secret-token"),
                "/api/audio/speak-stream",
                listOf("profile" to "work"),
                requireSecure = true,
            )
            fail("expected cleartext ws refusal")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("cleartext ws://"))
        }
        try {
            remote.socketUrlFor(
                AuthMode.CookieSession("session=abc"),
                "/api/audio/speak-stream",
                emptyList(),
                requireSecure = true,
            )
            fail("expected cleartext ws refusal")
        } catch (_: java.io.IOException) {
        }
        assertEquals(0, server.requestCount)
        assertTrue(DashboardUrl.isLoopbackHost("localhost"))
        assertTrue(DashboardUrl.isLoopbackHost("127.0.0.1"))
        assertTrue(DashboardUrl.isLoopbackHost("127.0.1.1"))
        assertTrue(DashboardUrl.isLoopbackHost("::1"))
        assertFalse(DashboardUrl.isLoopbackHost("127.example.com"))
        assertFalse(DashboardUrl.isLoopbackHost("192.168.1.10"))
    }

    @Test
    fun `socketUrlFor preserves private-network http sockets when requireSecure is false`() = runTest {
        val lan = DashboardAuth("http://192.168.1.10:9119", OkHttpClient())
        val displayUrl = lan.socketUrlFor(
            AuthMode.Token("t1"),
            "/api/display/ws",
            listOf("display_ticket" to "dt1"),
        )
        assertEquals("ws://192.168.1.10:9119/api/display/ws?token=t1&display_ticket=dt1", displayUrl)

        val liveUrl = lan.socketUrlFor(
            AuthMode.Token("t1"),
            "/api/plugins/conduit_push/local-live/socket",
            listOf("profile" to "default"),
        )
        assertEquals("ws://192.168.1.10:9119/api/plugins/conduit_push/local-live/socket?token=t1&profile=default", liveUrl)
    }

    @Test
    fun `socketUrlFor uses wss for remote https host`() = runTest {
        val remote = DashboardAuth("https://hermes.example.com", OkHttpClient())
        val url = remote.socketUrlFor(
            AuthMode.Token("t1"),
            "/api/audio/speak-stream",
            listOf("profile" to "default"),
            requireSecure = true,
        )
        assertEquals("wss://hermes.example.com/api/audio/speak-stream?token=t1&profile=default", url)
    }

    @Test
    fun `cookie session 401 is SessionExpired without retrying password login`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            auth().socketUrl(AuthMode.CookieSession("session=expired"))
            fail("expected AuthError.SessionExpired")
        } catch (e: AuthError.SessionExpired) {
            // expected
        }
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/auth/ws-ticket", req.path)
    }

    @Test
    fun `supportsNativeOAuth reads native_pkce from status auth_flows`() = runTest {
        server.enqueue(MockResponse().setBody("""{"auth_flows":["password","native_pkce"]}"""))
        assertTrue(auth().supportsNativeOAuth())

        server.enqueue(MockResponse().setBody("""{"auth_flows":["password"]}"""))
        assertFalse(auth().supportsNativeOAuth())

        server.enqueue(MockResponse().setBody("""{}"""))
        assertFalse(auth().supportsNativeOAuth())
        val req = server.takeRequest()
        assertEquals("/api/status", req.path)
    }

    @Test
    fun `supportsNativeOAuth treats a cross-origin edge redirect as not native`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(302)
                .setHeader(
                    "Location",
                    "https://your-team.cloudflareaccess.com/cdn-cgi/access/login/app-uuid?redirect_url=%2Fapi%2Fstatus",
                ),
        )
        assertFalse(auth().supportsNativeOAuth())
        assertEquals(1, server.requestCount)
    }

    // --- cross-origin redirect ---

    @Test
    fun `cross-origin redirect is not followed`() = runTest {
        val other = MockWebServer()
        other.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", other.url("/stolen").toString()),
            )

            try {
                auth().login("u", "p")
                // a redirect response itself is not success; must not crash
            } catch (e: AuthError) {
                // acceptable: redirect surfaces as an error
            }

            assertEquals("no request must reach the other origin", 0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    // --- network ---

    @Test
    fun `network failure is AuthError Network`() = runTest {
        val a = auth()
        server.shutdown()

        try {
            a.status()
            fail("expected AuthError.Network")
        } catch (e: AuthError.Network) {
            assertNotNull(e.cause)
        }
    }
}
