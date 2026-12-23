package app.conduit.android.ui

import app.conduit.android.computer.ComputerHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectLinkTest {
    @Test
    fun `full link parses all fields`() {
        val link = ConnectLink.parse("conduit://connect?url=https://dash.example&username=nick&password=secret")
        assertEquals("https://dash.example", link?.url)
        assertEquals("nick", link?.username)
        assertEquals("secret", link?.password)
        assertEquals(null, link?.token)
    }

    @Test
    fun `url only link`() {
        val link = ConnectLink.parse("conduit://connect?url=https://dash.example")
        assertEquals("https://dash.example", link?.url)
        assertEquals(null, link?.username)
        assertEquals(null, link?.password)
        assertEquals(null, link?.token)
    }

    @Test
    fun `token link`() {
        val link = ConnectLink.parse("conduit://connect?url=https://dash.example&token=abc123")
        assertEquals("abc123", link?.token)
    }

    @Test
    fun `wrong host returns null`() {
        assertNull(ConnectLink.parse("conduit://other?url=https://dash.example"))
    }

    @Test
    fun `missing url returns null`() {
        assertNull(ConnectLink.parse("conduit://connect?username=nick"))
    }

    @Test
    fun `percent encoded password with ampersand and equals`() {
        val link = ConnectLink.parse("conduit://connect?url=https://dash.example&password=pa%26ss%3Dword")
        assertEquals("pa&ss=word", link?.password)
    }

    @Test
    fun `wrong scheme returns null`() {
        assertNull(ConnectLink.parse("https://connect?url=https://dash.example"))
    }

    @Test
    fun `a computer's sign-in fills the same link, its Cloudflare token included`() {
        val headers = mapOf("cf-access-client-id" to "id.access", "CF-Access-Client-Secret" to "shh", "X-Other" to "x")
        val link = ConnectLink.of(ComputerHost("https://dash.example/", "password", "eric", "pw", headers = headers))
        assertEquals(ConnectLink("https://dash.example", "eric", "pw", null, "id.access", "shh"), link)
        assertEquals("ConnectLink(https://dash.example)", link.toString())
        // Over plain http the token would travel in the clear.
        val plain = ConnectLink.of(ComputerHost("http://192.168.1.20:9119", "password", "eric", "pw", headers = headers))
        assertEquals(ConnectLink("http://192.168.1.20:9119", "eric", "pw", null), plain)
        assertEquals("tk", ConnectLink.of(ComputerHost("https://dash.example", "token", token = "tk")).token)
    }
}
