package app.conduit.android.ui

import app.conduit.android.computer.ComputerHost
import app.conduit.android.computer.computerCode
import app.conduit.android.data.SetupPrompt
import app.conduit.android.net.DashboardUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectLinkTest {
    @Test
    fun `full link parses all fields including name and preserves literal plus`() {
        val link = ConnectLink.parse(
            "conduit://connect?url=https%3A%2F%2Fmac.tailnet.ts.net&username=%20eric%20&password=p%40ss%20word%2B1&name=%20Kitchen%20Mac%20",
        )
        assertEquals("https://mac.tailnet.ts.net", link?.url)
        assertEquals("eric", link?.username)
        assertEquals("p@ss word+1", link?.password)
        assertEquals("Kitchen Mac", link?.name)
        assertEquals(null, link?.token)
        assertFalse("p@ss word+1" in link.toString())
    }

    @Test
    fun `url only link and case insensitive scheme and host`() {
        val link = ConnectLink.parse("CONDUIT://Connect/?url=https://dash.example")
        assertEquals("https://dash.example", link?.url)
        assertNull(link?.username)
        assertNull(link?.password)
        assertNull(link?.token)
        assertNull(link?.name)

        val blanks = ConnectLink.parse("conduit://connect?url=hermes.example&username=&password=&name=%20%0A%E2%80%AE")
        assertEquals("https://hermes.example", blanks?.url)
        assertNull(blanks?.username)
        assertNull(blanks?.password)
        assertNull(blanks?.name)
    }

    @Test
    fun `token link`() {
        val link = ConnectLink.parse("conduit://connect?url=https://dash.example&token=abc123")
        assertEquals("abc123", link?.token)
    }

    @Test
    fun `refuses invalid shapes, extra paths, and duplicated keys`() {
        listOf(
            "conduit://connect",
            "conduit://connect?url=%20",
            "conduit://connect?username=nick",
            "conduit://connect?url=a.example&url=b.example",
            "conduit://connect?url=a.example&password=one&password=two",
            "conduit://connect?url=a.example&name=One&name=Two",
            "conduit://connect?url=a.example&token=t1&token=t2",
            "conduit://connect/extra?url=a.example",
            "conduit://user@connect?url=a.example",
            "conduit://connect?url=https://user:pass@dash.example",
            "conduit://other?url=https://dash.example",
            "https://connect?url=https://dash.example",
        ).forEach { raw ->
            assertNull(raw, ConnectLink.parse(raw))
        }
        assertEquals("http://[::1]:9119", ConnectLink.parse("conduit://connect?url=http://[::1]:9119")?.url)
    }

    @Test
    fun `percent encoded password with ampersand and equals`() {
        val link = ConnectLink.parse("conduit://connect?url=https://dash.example&password=pa%26ss%3Dword")
        assertEquals("pa&ss=word", link?.password)
    }

    @Test
    fun `displayName cleans controls, keeps emoji joiners, and cuts on whole graphemes`() {
        assertEquals("Kitchen Mac 2", ConnectLink.displayName("Kitchen\nMac\u202E\t 2"))
        assertEquals("Den \uD83D\uDC68\u200D\uD83D\uDCBB", ConnectLink.displayName("Den \uD83D\uDC68\u200D\uD83D\uDCBB"))
        assertEquals("a b c", ConnectLink.displayName("a\u2028b\u0000c"))
        assertNull(ConnectLink.displayName(nil = null))
        assertNull(ConnectLink.displayName("\u200D"))
        assertEquals("Den", ConnectLink.displayName("\u200D Den \u200D"))

        val flag = "\uD83C\uDDE8\uD83C\uDDE6"
        val cut = ConnectLink.displayName(flag.repeat(50))
        assertEquals(flag.repeat(ConnectLink.MAX_NAME_LENGTH), cut)
        // UAX #29: ZWJ between ordinary letters (or trailing an emoji sequence) does not merge letters into a cluster.
        assertEquals("a".repeat(39) + "b", ConnectLink.displayName("a".repeat(39) + "b\u200Dc"))
        val emoji = "\uD83D\uDC68\u200D\uD83D\uDCBB"
        assertEquals("a".repeat(39) + emoji, ConnectLink.displayName("a".repeat(39) + emoji + "\u200Dc"))
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
        assertEquals(family.repeat(ConnectLink.MAX_NAME_LENGTH), ConnectLink.displayName(family.repeat(50)))
        val extendedPictographic = "\u00A9\uFE0F\u200D\uD83D\uDD25"
        assertEquals("a".repeat(39) + extendedPictographic, ConnectLink.displayName("a".repeat(39) + extendedPictographic))
    }

    @Test
    fun `ConnectLinkBus publishes a distinct arrival id when an identical link is redelivered`() {
        val link = ConnectLink("https://dash.example", "eric", "pw", null)
        ConnectLinkBus.set(link)
        val first = ConnectLinkBus.arrival.value!!
        ConnectLinkBus.set(link)
        val second = ConnectLinkBus.arrival.value!!
        assertEquals(link, first.link)
        assertEquals(link, second.link)
        assertTrue(second.id > first.id)
        // Consuming an older arrival id must not swallow a newer queued arrival.
        ConnectLinkBus.consume(first.id)
        assertEquals(second, ConnectLinkBus.arrival.value)
        ConnectLinkBus.consume(second.id)
        assertNull(ConnectLinkBus.arrival.value)
        assertNull(ConnectLinkBus.pending.value)
    }

    @Test
    fun `a computer's sign-in fills the same link with name and HTTPS-only Cloudflare token`() {
        val headers = mapOf("cf-access-client-id" to "id.access", "CF-Access-Client-Secret" to "shh", "X-Other" to "x")
        val link = ConnectLink.of(
            ComputerHost("https://dash.example/", "password", "eric", "pw", name = " Kitchen\nMac ", headers = headers),
        )
        assertEquals(
            ConnectLink("https://dash.example", "eric", "pw", null, "id.access", "shh", name = "Kitchen Mac"),
            link,
        )
        assertEquals("ConnectLink(https://dash.example)", link.toString())
        // Over plain http the Cloudflare token would travel in the clear.
        val plain = ConnectLink.of(ComputerHost("http://192.168.1.20:9119", "password", "eric", "pw", headers = headers))
        assertEquals(ConnectLink("http://192.168.1.20:9119", "eric", "pw", null), plain)
        val tokenLink = ConnectLink.of(ComputerHost("https://dash.example", "token", username = "ignored", token = "tk", name = "Lab"))
        assertEquals("tk", tokenLink.token)
        assertNull(tokenLink.username)
        assertNull(tokenLink.password)
        assertEquals("Lab", tokenLink.name)
    }

    @Test
    fun `scan distinguishes connect links, computer sign-in codes, plain addresses, and unreadable text`() {
        val linkScan = ConnectLink.scan(" conduit://connect?url=mac.tailnet.ts.net:9119&username=eric ")
        assertTrue(linkScan is ConnectLink.Scan.Link)
        assertEquals("https://mac.tailnet.ts.net:9119", (linkScan as ConnectLink.Scan.Link).link.url)

        val computerScan = ConnectLink.scan(computerCode(kind = "signin"))
        assertTrue(computerScan is ConnectLink.Scan.ComputerSignIn)

        val bareScan = ConnectLink.scan("mac.tailnet.ts.net:9119")
        assertEquals(ConnectLink.Scan.Address("mac.tailnet.ts.net:9119"), bareScan)

        val lanScan = ConnectLink.scan("http://192.168.1.28:9119")
        assertEquals(ConnectLink.Scan.Address("http://192.168.1.28:9119"), lanScan)

        assertEquals(ConnectLink.Scan.Address("http://0.0.0.0:9119"), ConnectLink.scan("http://0.0.0.0:9119"))
        assertEquals(ConnectLink.Scan.Address("http://app.localhost:9119"), ConnectLink.scan("http://app.localhost:9119"))

        val httpsScan = ConnectLink.scan("https://hermes.example/dash")
        assertEquals(ConnectLink.Scan.Address("https://hermes.example/dash"), httpsScan)

        listOf(
            "",
            "hello",
            "hello world",
            "ftp://hermes.example",
            "conduit://session/abc",
            "conduit://pair?v=1",
            "conduit://connect?username=eric",
            "http://203.0.113.10:9119",
            "https://user:pass@hermes.example",
        ).forEach { text ->
            assertEquals(text, ConnectLink.Scan.Unreadable, ConnectLink.scan(text))
        }
    }

    @Test
    fun `only loopback and local-machine hosts are flagged as Hermes own computer`() {
        listOf(
            "localhost:9119",
            "http://127.0.0.1:9119",
            "127.0.1.1:9119",
            "http://[::1]:9119",
            "http://0.0.0.0:9119",
            "http://app.localhost:9119",
        ).forEach { assertTrue(it, DashboardUrl.isOnlyOnHermesComputer(it)) }

        listOf(
            "mac.tailnet.ts.net:9119",
            "192.168.1.28:9119",
            "https://hermes.example",
        ).forEach { assertFalse(it, DashboardUrl.isOnlyOnHermesComputer(it)) }
    }

    @Test
    fun `displayHost formats host, port, IPv6 brackets, and path`() {
        assertEquals("hermes.example", DashboardUrl.displayHost("https://hermes.example"))
        assertEquals("192.168.1.20:9119", DashboardUrl.displayHost("http://192.168.1.20:9119"))
        assertEquals("hermes.example/app", DashboardUrl.displayHost("https://hermes.example/app/"))
        assertEquals("[2001:db8::5]:9119", DashboardUrl.displayHost("https://[2001:db8::5]:9119"))
    }

    @Test
    fun `sign-in code prompt describes conduit connect and avoids localhost`() {
        val text = SetupPrompt.SIGN_IN_CODE.text
        assertTrue(text, "conduit://connect?url=" in text)
        assertTrue(text, "localhost" in text)
    }

    private fun ConnectLink.Companion.displayName(nil: String?): String? = displayName(raw = nil)
}
