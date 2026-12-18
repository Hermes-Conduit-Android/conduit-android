package app.conduit.android.data

import app.conduit.android.net.AuthMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.security.GeneralSecurityException

class CredentialStoreTest {

    @Test
    fun `in memory store saves loads and clears`() {
        val store: CredentialStore = InMemoryCredentialStore()
        assertNull(store.load())

        val token = Credentials(baseUrl = "http://127.0.0.1:9119", mode = AuthMode.Token("abc"), profile = "default")
        store.save(token)
        assertEquals(token, store.load())

        val loopback = Credentials(baseUrl = "http://127.0.0.1:9119", mode = null, profile = "work")
        store.save(loopback)
        assertEquals(loopback, store.load())

        val password = Credentials(
            baseUrl = "https://e.com/hermes",
            mode = AuthMode.Password("u", "p"),
            profile = "default",
        )
        store.save(password)
        assertEquals(password, store.load())

        val bearer = Credentials(
            baseUrl = "https://e.com/hermes",
            mode = AuthMode.Bearer("at", "rt", 4_100_000_000L, "self-hosted", "dnny44"),
            profile = "default",
        )
        store.save(bearer)
        assertEquals(bearer, store.load())

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun `clear ends the sign-in but keeps the address and username, forget removes them`() {
        val store = InMemoryCredentialStore()
        store.save(Credentials("https://e.com/hermes", AuthMode.Password("alice", "p"), profile = "work"))

        store.clear()

        assertNull(store.load())
        assertEquals(RememberedDashboard("https://e.com/hermes", "alice"), store.rememberedDashboard())

        store.forgetDashboard()
        assertNull(store.rememberedDashboard())
        assertNull(store.load())
    }

    @Test
    fun `profile defaults to default`() {
        val c = Credentials(baseUrl = "http://127.0.0.1:9119", mode = null)
        assertEquals("default", c.profile)
    }

    @Test
    fun `cloudflare access fields round-trip through the in-memory store`() {
        val store = InMemoryCredentialStore()
        val c = Credentials(
            "https://dash.example.com",
            AuthMode.Password("owner", "pw"),
            cfClientId = "cf-id",
            cfClientSecret = "cf-secret",
        )

        store.save(c)

        assertEquals(c, store.load())
        assertEquals("cf-id", store.rememberedDashboard()?.cfClientId)
    }

    @Test
    fun `the edge cookie round-trips through the in-memory store`() {
        val store = InMemoryCredentialStore()
        val c = Credentials(
            "https://dash.example.com",
            AuthMode.Password("owner", "pw"),
            cfCookieHeader = "CF_Authorization=jwt; CF_Authorization_001=chunk",
        )

        store.save(c)

        assertEquals(c, store.load())
    }

    @Test
    fun `sign out wipes the edge cookie with the sign-in`() {
        val store = InMemoryCredentialStore()
        store.save(
            Credentials(
                "https://dash.example.com",
                AuthMode.Password("owner", "pw"),
                cfClientId = "cf-id",
                cfClientSecret = "cf-secret",
                cfCookieHeader = "CF_Authorization=jwt",
            ),
        )

        store.clear()

        // The sign-in is gone in full — cookie included — while the address,
        // username and Client ID stay remembered for the next sign-in.
        assertNull(store.load())
        assertEquals("cf-id", store.rememberedDashboard()?.cfClientId)

        store.save(Credentials("https://dash.example.com", AuthMode.Password("owner", "pw")))
        assertEquals("", store.load()?.cfCookieHeader)
    }

    @Test
    fun `clear keeps the remembered client id and forget drops it`() {
        val store = InMemoryCredentialStore()
        store.save(
            Credentials(
                "https://dash.example.com",
                AuthMode.Password("owner", "pw"),
                cfClientId = "cf-id",
                cfClientSecret = "cf-secret",
            ),
        )

        store.clear()
        assertNull(store.load())
        assertEquals("cf-id", store.rememberedDashboard()?.cfClientId)

        store.forgetDashboard()
        assertNull(store.rememberedDashboard())
    }

    @Test
    fun `cookie session sign-in round-trips and is wiped on clear and forget`() {
        val store: CredentialStore = InMemoryCredentialStore()
        val cookieSession = Credentials(
            "https://dash.example.com",
            AuthMode.CookieSession("session=abc; theme=dark"),
        )

        store.save(cookieSession)
        assertEquals(cookieSession, store.load())

        store.clear()
        assertNull(store.load())
        assertEquals(
            RememberedDashboard("https://dash.example.com"),
            store.rememberedDashboard(),
        )

        store.save(cookieSession)
        assertEquals(cookieSession, store.load())
        store.forgetDashboard()
        assertNull(store.load())
        assertNull(store.rememberedDashboard())
    }
}

/** The unreadable-store retry, without Android: opening is a lambda. */
class OpenOrResetTest {

    @Test
    fun `opens on the first try without resetting`() {
        var opens = 0
        var resets = 0

        val value = openOrReset(open = { opens++; "prefs" }, reset = { resets++ })

        assertEquals("prefs", value)
        assertEquals(1, opens)
        assertEquals(0, resets)
    }

    @Test
    fun `a transient failure is retried without resetting`() {
        var opens = 0
        var resets = 0

        val value = openOrReset(
            open = {
                opens++
                if (opens == 1) throw SecurityException("not readable yet")
                "prefs"
            },
            reset = { resets++ },
        )

        assertEquals("prefs", value)
        assertEquals(2, opens)
        assertEquals(0, resets)
    }

    @Test
    fun `a persistent failure resets and opens once more`() {
        var opens = 0
        var resets = 0

        val value = openOrReset(
            open = {
                opens++
                if (opens <= 2) throw IOException("corrupt keyset")
                "empty prefs"
            },
            reset = { resets++ },
        )

        assertEquals("empty prefs", value)
        assertEquals(3, opens)
        assertEquals(1, resets)
    }

    @Test
    fun `a failure after the reset propagates`() {
        var opens = 0
        var resets = 0

        val thrown = assertThrows(GeneralSecurityException::class.java) {
            openOrReset(
                open = {
                    opens++
                    throw GeneralSecurityException("keystore unusable")
                },
                reset = { resets++ },
            )
        }

        assertEquals("keystore unusable", thrown.message)
        assertEquals(3, opens)
        assertEquals(1, resets)
    }
}
