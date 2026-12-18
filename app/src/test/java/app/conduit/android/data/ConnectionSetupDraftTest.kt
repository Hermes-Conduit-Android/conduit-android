package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The guided Connection Setup address builder, after iOS `ConnectionSetupDraft` / `ConnectionSetupAddressBuilder`. */
class ConnectionSetupDraftTest {

    private fun error(draft: ConnectionSetupDraft): ConnectionSetupValidationError {
        try {
            ConnectionSetupAddressBuilder.build(draft)
        } catch (e: ConnectionSetupValidationError) {
            return e
        }
        throw AssertionError("expected a validation error for $draft")
    }

    @Test
    fun `a LAN address needs a host and a port and carries http`() {
        val lan = ConnectionSetupDraft(
            accessMethod = AccessMethod.LAN,
            lan = ConnectionSetupEndpoint(" 10.0.0.5 ", "9119"),
        )
        assertEquals("http://10.0.0.5:9119", ConnectionSetupAddressBuilder.build(lan))
        assertEquals(ConnectionSetupValidationError.INVALID_HOST, error(lan.copy(lan = ConnectionSetupEndpoint("", "9119"))))
        assertEquals(ConnectionSetupValidationError.INVALID_PORT, error(lan.copy(lan = ConnectionSetupEndpoint("10.0.0.5", ""))))
        assertEquals(ConnectionSetupValidationError.INVALID_PORT, error(lan.copy(lan = ConnectionSetupEndpoint("10.0.0.5", "70000"))))
        assertEquals(ConnectionSetupValidationError.INVALID_PORT, error(lan.copy(lan = ConnectionSetupEndpoint("10.0.0.5", "http"))))
        assertEquals(ConnectionSetupValidationError.INVALID_HOST, error(lan.copy(lan = ConnectionSetupEndpoint("999.1.1.1", "9119"))))
        assertEquals(ConnectionSetupValidationError.INVALID_HOST, error(lan.copy(lan = ConnectionSetupEndpoint("-bad.host", "9119"))))
    }

    @Test
    fun `a Tailscale Serve hostname is https without asking for a scheme`() {
        val serve = ConnectionSetupDraft(
            accessMethod = AccessMethod.TAILSCALE,
            tailscale = ConnectionSetupEndpoint("hermes.tail1234.ts.net", ""),
        )
        assertEquals("https://hermes.tail1234.ts.net", ConnectionSetupAddressBuilder.build(serve))
        assertEquals(
            "https://hermes.tail1234.ts.net:9443",
            ConnectionSetupAddressBuilder.build(serve.copy(tailscale = ConnectionSetupEndpoint("hermes.tail1234.ts.net", "9443"))),
        )
        assertTrue(ConnectionSetupAddressBuilder.isServeHostname(" Hermes.Tail1234.TS.NET "))
    }

    @Test
    fun `a direct Tailscale address asks for its scheme`() {
        val base = ConnectionSetupDraft(
            accessMethod = AccessMethod.TAILSCALE,
            tailscale = ConnectionSetupEndpoint("100.64.0.9", "9119"),
        )
        assertEquals(ConnectionSetupValidationError.SCHEME_REQUIRED, error(base))
        assertEquals(
            "https://100.64.0.9:9119",
            ConnectionSetupAddressBuilder.build(base.copy(tailscaleScheme = ConnectionSetupScheme.HTTPS)),
        )
        assertEquals(
            "http://100.64.0.9",
            ConnectionSetupAddressBuilder.build(
                base.copy(tailscale = ConnectionSetupEndpoint("100.64.0.9", ""), tailscaleScheme = ConnectionSetupScheme.HTTP),
            ),
        )
    }

    @Test
    fun `an IPv6 host keeps its brackets and its port`() {
        val lan = ConnectionSetupDraft(
            accessMethod = AccessMethod.LAN,
            lan = ConnectionSetupEndpoint("[FD00::5]", "9119"),
        )
        assertEquals("http://[fd00::5]:9119", ConnectionSetupAddressBuilder.build(lan))
        assertEquals("fd00::5", ConnectionSetupAddressBuilder.ipv6Literal("fd00::5"))
        assertNull(ConnectionSetupAddressBuilder.ipv6Literal("fd00::5%eth0"))
        assertNull(ConnectionSetupAddressBuilder.ipv6Literal("example.com"))
        // Partial literals are rejected in memory — no DNS fallback.
        assertNull(ConnectionSetupAddressBuilder.ipv6Literal("fd00:"))
        assertNull(ConnectionSetupAddressBuilder.ipv6Literal("fe80:1"))
        assertNull(ConnectionSetupAddressBuilder.ipv6Literal("10.0.0.5:9119"))
        assertEquals("fd00::5", ConnectionSetupAddressBuilder.ipv6Literal("FD00:0:0::5"))
    }

    @Test
    fun `reverse proxy and Cloudflare need a full https address and keep path and port`() {
        for (method in listOf(AccessMethod.REVERSE_PROXY, AccessMethod.CLOUDFLARE)) {
            val draft = ConnectionSetupDraft(accessMethod = method, reverseProxyURL = " https://example.com:9443/hermes ")
            assertEquals("https://example.com:9443/hermes", ConnectionSetupAddressBuilder.build(draft))
            assertEquals(ConnectionSetupValidationError.HTTPS_REQUIRED, error(draft.copy(reverseProxyURL = "http://example.com")))
            assertEquals(ConnectionSetupValidationError.HTTPS_REQUIRED, error(draft.copy(reverseProxyURL = "example.com")))
            assertEquals(ConnectionSetupValidationError.HTTPS_REQUIRED, error(draft.copy(reverseProxyURL = "")))
            assertEquals(
                ConnectionSetupValidationError.INVALID_PORT,
                error(draft.copy(reverseProxyURL = "https://example.com:99999")),
            )
            assertEquals(ConnectionSetupValidationError.HTTPS_REQUIRED, error(draft.copy(reverseProxyURL = "https://bad host/x")))
            // Scheme is checked before the port: http://:abc is an HTTPS problem.
            assertEquals(ConnectionSetupValidationError.HTTPS_REQUIRED, error(draft.copy(reverseProxyURL = "http://example.com:abc")))
            assertEquals(ConnectionSetupValidationError.INVALID_PORT, error(draft.copy(reverseProxyURL = "https://example.com:+80")))
            // A colon in the query is not a port (and the query is stripped by DashboardUrl).
            assertEquals(
                "https://example.com/hermes",
                ConnectionSetupAddressBuilder.build(draft.copy(reverseProxyURL = "https://example.com/hermes?next=https://foo:abc")),
            )
            // Userinfo would end up inside the dashboard base URL: rejected.
            assertEquals(ConnectionSetupValidationError.INVALID_URL, error(draft.copy(reverseProxyURL = "https://user:pass@example.com")))
            assertEquals(ConnectionSetupValidationError.INVALID_URL, error(draft.copy(reverseProxyURL = "https://user:pass@example.com:9443")))
        }
    }

    @Test
    fun `an existing address is preserved without needing a method`() {
        val existing = ConnectionSetupDraft(existingServerURL = "https://example.com/hermes", usesExistingAddress = true)
        assertEquals("https://example.com/hermes", ConnectionSetupAddressBuilder.build(existing))
        assertTrue(existing.usesExistingAddress)
        assertEquals("Current dashboard address", existing.methodTitle)
        assertFalse(ConnectionSetupDraft(usesExistingAddress = false).usesExistingAddress)
        assertEquals(ConnectionSetupValidationError.METHOD_REQUIRED, error(ConnectionSetupDraft()))
    }

    @Test
    fun `the route card title names the chosen method`() {
        assertEquals("Same network", ConnectionSetupDraft(accessMethod = AccessMethod.LAN).methodTitle)
        assertEquals("Tailscale", ConnectionSetupDraft(accessMethod = AccessMethod.TAILSCALE).methodTitle)
        assertEquals("Existing HTTPS domain", ConnectionSetupDraft(accessMethod = AccessMethod.REVERSE_PROXY).methodTitle)
        assertEquals("Cloudflare Tunnel (free)", ConnectionSetupDraft(accessMethod = AccessMethod.CLOUDFLARE).methodTitle)
        assertEquals("Choose a connection method", ConnectionSetupDraft().methodTitle)
    }

    @Test
    fun `the handoff carries address and credentials once and redacts the password`() {
        val result = ConnectionSetupResult("http://10.0.0.5:9119", "ana", "s3cret")
        assertEquals(false, result.toString().contains("s3cret"))
        ConnectionSetupHandoff.pending = result
        assertEquals(result, ConnectionSetupHandoff.take())
        assertNull(ConnectionSetupHandoff.take())
        assertEquals(false, ConnectionSetupDraft(password = "s3cret").toString().contains("s3cret"))
    }
}
