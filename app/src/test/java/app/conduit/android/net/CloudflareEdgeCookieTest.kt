package app.conduit.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The interactive Access cookie harvest (#124): pure parsing, merging, completion. */
class CloudflareEdgeCookieTest {

    // --- sanitize / harvest ---

    @Test
    fun `a plain authorization cookie is kept`() {
        assertEquals(
            "CF_Authorization=jwt.token.value",
            CloudflareAccessCookies.sanitize("CF_Authorization=jwt.token.value"),
        )
    }

    @Test
    fun `chunked authorization cookies are kept in order`() {
        assertEquals(
            "CF_Authorization=part1; CF_Authorization_001=part2; CF_Authorization_002=part3",
            CloudflareAccessCookies.sanitize(
                "CF_Authorization=part1; CF_Authorization_001=part2; CF_Authorization_002=part3",
            ),
        )
    }

    @Test
    fun `everything that is not an authorization cookie is ignored`() {
        assertEquals(
            "CF_Authorization=jwt",
            CloudflareAccessCookies.sanitize(
                "session=hermes-session; CF_Authorization=jwt; _ga=analytics; theme=dark",
            ),
        )
        assertEquals("", CloudflareAccessCookies.sanitize("session=hermes-session; theme=dark"))
    }

    @Test
    fun `near-miss names are junk, not authorization cookies`() {
        assertEquals(
            "",
            CloudflareAccessCookies.sanitize(
                "CF_Authorization2=x; XCF_Authorization=y; CF_Authorization_=z; CF_Authorization_1=w",
            ),
        )
    }

    @Test
    fun `malformed segments are dropped defensively`() {
        assertEquals(
            "CF_Authorization=good",
            CloudflareAccessCookies.sanitize("=novalue; CF_Authorization=good; bareword; CF_Authorization_001="),
        )
        assertEquals("", CloudflareAccessCookies.sanitize("CF_Authorization="))
        assertEquals("", CloudflareAccessCookies.sanitize(null))
        assertEquals("", CloudflareAccessCookies.sanitize(""))
        assertEquals("", CloudflareAccessCookies.sanitize("   "))
    }

    @Test
    fun `values keep their equals signs and lose surrounding quotes`() {
        assertEquals(
            "CF_Authorization=ab==cd",
            CloudflareAccessCookies.sanitize("CF_Authorization=ab==cd"),
        )
        assertEquals(
            "CF_Authorization=quoted",
            CloudflareAccessCookies.sanitize("CF_Authorization=\"quoted\""),
        )
    }

    @Test
    fun `a repeated authorization name keeps the last value once`() {
        assertEquals(
            "CF_Authorization=new",
            CloudflareAccessCookies.sanitize("CF_Authorization=old; CF_Authorization=new"),
        )
    }

    @Test
    fun `whitespace and control characters in a value reject the pair`() {
        assertEquals("", CloudflareAccessCookies.sanitize("CF_Authorization=has space"))
        assertEquals("", CloudflareAccessCookies.sanitize("CF_Authorization=a\tb"))
    }

    // --- merge ---

    @Test
    fun `merge preserves the caller's own cookies`() {
        assertEquals(
            "session=abc; theme=dark; CF_Authorization=jwt",
            CloudflareAccessCookies.merge("session=abc; theme=dark", "CF_Authorization=jwt"),
        )
    }

    @Test
    fun `merge replaces a stale authorization cookie instead of duplicating it`() {
        assertEquals(
            "session=abc; CF_Authorization=fresh",
            CloudflareAccessCookies.merge(
                "session=abc; CF_Authorization=stale",
                "CF_Authorization=fresh",
            ),
        )
        assertEquals(
            "CF_Authorization=fresh; CF_Authorization_001=chunk",
            CloudflareAccessCookies.merge(
                "CF_Authorization=fresh; CF_Authorization_001=chunk",
                "CF_Authorization=fresh; CF_Authorization_001=chunk",
            ),
        )
    }

    @Test
    fun `merge into no existing cookie is the stored header`() {
        assertEquals(
            "CF_Authorization=jwt",
            CloudflareAccessCookies.merge("", "CF_Authorization=jwt"),
        )
        assertEquals(
            "CF_Authorization=jwt",
            CloudflareAccessCookies.merge(null, "CF_Authorization=jwt"),
        )
    }

    @Test
    fun `merge with no stored cookie leaves the caller's cookies alone`() {
        assertEquals(
            "session=abc",
            CloudflareAccessCookies.merge("session=abc", ""),
        )
    }

    // --- the harvest URL is the normalized dashboard base URL ---

    @Test
    fun `the cookie url keeps a subpath prefix with a trailing slash`() {
        assertEquals(
            "https://dash.example.com/hermes/",
            CloudflareAccessCookies.cookieUrlFor("https://Dash.Example.com/hermes"),
        )
        assertEquals(
            "https://dash.example.com:8443/hermes/",
            CloudflareAccessCookies.cookieUrlFor("https://dash.example.com:8443/hermes"),
        )
        assertEquals(
            "https://dash.example.com/",
            CloudflareAccessCookies.cookieUrlFor("https://dash.example.com"),
        )
        assertNull(CloudflareAccessCookies.cookieUrlFor(""))
        assertNull(CloudflareAccessCookies.cookieUrlFor("ftp://dash.example.com"))
    }

    // --- completion detection ---

    @Test
    fun `landing back on the dashboard host completes the login`() {
        assertTrue(
            CloudflareAccessCookies.isCompleteLoginReturn(
                "https://dash.example.com/",
                "https://dash.example.com",
            ),
        )
        assertTrue(
            CloudflareAccessCookies.isCompleteLoginReturn(
                "https://dash.example.com/hermes/?ticket=x",
                "https://dash.example.com/hermes",
            ),
        )
    }

    @Test
    fun `the access login pages do not complete it`() {
        assertFalse(
            CloudflareAccessCookies.isCompleteLoginReturn(
                "https://dash.example.com/cdn-cgi/access/login/app?redirect_url=%2F",
                "https://dash.example.com",
            ),
        )
        assertFalse(
            CloudflareAccessCookies.isCompleteLoginReturn(
                "https://dash.example.com/cdn-cgi/access/logout",
                "https://dash.example.com",
            ),
        )
    }

    @Test
    fun `another host subdomain scheme or port does not complete it`() {
        val base = "https://dash.example.com"
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("https://other.example.com/", base))
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("https://sub.dash.example.com/", base))
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("http://dash.example.com/", base))
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("https://dash.example.com:8443/", base))
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("https://accounts.google.com/", base))
    }

    @Test
    fun `a malformed url completes nothing`() {
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("not a url", "https://dash.example.com"))
        assertFalse(CloudflareAccessCookies.isCompleteLoginReturn("https://dash.example.com/", ""))
    }
}
