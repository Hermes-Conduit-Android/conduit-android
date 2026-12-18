package app.conduit.android.data

import app.conduit.android.net.AuthMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardRegistryTest {
    private fun registry(storage: RegistryStorage = InMemoryRegistryStorage()): DashboardRegistry {
        var n = 0
        return DashboardRegistry(storage) { "id${++n}" }
    }

    private val home = Credentials("https://home.ts.net:9443", AuthMode.Password("nick", "pw"))
    private val work = Credentials("https://work.example.com", AuthMode.Token("tok"), requireBiometric = true)

    @Test
    fun aSignInAddsTheDashboardAndMakesItActive() {
        val r = registry()
        r.upsert(home)
        assertEquals(1, r.dashboards().size)
        assertEquals("id1", r.activeId())
        assertEquals("nick", r.active()?.username)
        assertEquals(home, r.active()?.credentials())
    }

    @Test
    fun theSameAddressUpdatesInsteadOfDuplicating() {
        val r = registry()
        r.upsert(home)
        r.upsert(home.copy(baseUrl = "https://HOME.ts.net:9443/", mode = AuthMode.Password("nick", "new")))
        assertEquals(1, r.dashboards().size)
        assertEquals("new", (r.active()?.credentials()?.mode as AuthMode.Password).pass)
    }

    @Test
    fun twoDashboardsKeepTheirOwnSignInsAndSwitchingOnlyMovesActive() {
        val r = registry()
        r.upsert(home)
        r.upsert(work)
        assertEquals(2, r.dashboards().size)
        assertEquals("id2", r.activeId())
        r.setActive("id1")
        assertEquals(home, r.entry("id1")?.credentials())
        assertEquals(work, r.entry("id2")?.credentials())
        assertTrue(r.entry("id2")!!.requireBiometric)
    }

    @Test
    fun aBearerSignInSurvivesStorageAndSignOutClearsItsGrant() {
        val r = registry()
        val bearer = Credentials(
            "https://oidc.example.com",
            AuthMode.Bearer("at", "rt", 4_100_000_000L, "self-hosted", "dnny44"),
        )
        r.upsert(bearer)
        assertEquals(bearer, r.active()?.credentials())

        r.signOutActive()
        val entry = r.entry("id1")!!
        assertEquals("", entry.token)
        assertEquals("", entry.oauthRefresh)
        assertEquals(0L, entry.oauthExpiresAt)
        assertNull(entry.credentials())
    }

    @Test
    fun signOutKeepsTheEntryWithoutItsSecrets() {
        val r = registry()
        r.upsert(home)
        r.signOutActive()
        val e = r.entry("id1")!!
        assertFalse(e.signedIn)
        assertNull(e.credentials())
        assertEquals("nick", e.username)
        assertEquals("", e.password)
    }

    @Test
    fun aTokenSignInKeepsTheUsernameLastTypedHere() {
        val r = registry()
        r.upsert(home)
        r.upsert(home.copy(mode = AuthMode.Token("t")))
        assertEquals("nick", r.active()?.username)
    }

    @Test
    fun removeDropsTheEntryAndClearsActiveOnlyWhenItWasActive() {
        val r = registry()
        r.upsert(home)
        r.upsert(work)
        r.remove("id1")
        assertEquals("id2", r.activeId())
        r.removeActive()
        assertNull(r.activeId())
        assertTrue(r.dashboards().isEmpty())
    }

    @Test
    fun renameKeepsAcrossSignInsAndBlankGoesBackToTheHost() {
        val r = registry()
        r.upsert(home)
        r.rename("id1", "  Home  ")
        assertEquals("Home", r.entry("id1")?.displayName)
        r.upsert(home)
        assertEquals("Home", r.entry("id1")?.displayName)
        r.rename("id1", "")
        assertEquals("home.ts.net:9443", r.entry("id1")?.displayName)
    }

    @Test
    fun setActiveIgnoresUnknownIds() {
        val r = registry()
        r.upsert(home)
        r.setActive("nope")
        assertEquals("id1", r.activeId())
        r.setActive(null)
        assertNull(r.activeId())
    }

    @Test
    fun persistsThroughItsStorageAndSurvivesGarbage() {
        val storage = InMemoryRegistryStorage()
        registry(storage).upsert(work)
        val again = registry(storage)
        assertEquals(work, again.active()?.credentials())
        storage.write("not json")
        assertTrue(registry(storage).dashboards().isEmpty())
    }

    @Test
    fun wrapperMirrorsSaveSignOutAndRemove() {
        val r = registry()
        val store = RegistryCredentialStore(InMemoryCredentialStore(), r)
        store.save(home)
        store.save(work)
        assertEquals(2, r.dashboards().size)
        store.clear()
        assertNull(store.load())
        assertFalse(r.entry("id2")!!.signedIn)
        assertTrue(r.entry("id1")!!.signedIn)
        r.setActive("id1")
        store.forgetDashboard()
        assertEquals(listOf("id2"), r.dashboards().map { it.id })
    }

    // --- Cloudflare Access service token ---

    @Test
    fun cloudflareAccessSurvivesJsonStorageAndComesBackInItsCredentials() {
        val storage = InMemoryRegistryStorage()
        val guarded = home.copy(cfClientId = "cf-id", cfClientSecret = "cf-secret")
        registry(storage).upsert(guarded)

        val again = registry(storage)

        assertEquals("cf-id", again.active()?.cfClientId)
        assertEquals("cf-secret", again.active()?.cfClientSecret)
        assertEquals("cf-id", again.active()?.credentials()?.cfClientId)
        assertEquals("cf-secret", again.active()?.credentials()?.cfClientSecret)
    }

    @Test
    fun signOutClearsTheAccessSecretButKeepsItsClientId() {
        val r = registry()
        r.upsert(home.copy(cfClientId = "cf-id", cfClientSecret = "cf-secret"))

        r.signOutActive()

        assertEquals("cf-id", r.active()?.cfClientId)
        assertEquals("", r.active()?.cfClientSecret)
        assertNull(r.active()?.credentials())
    }

    // --- interactive edge cookie (#124) ---

    @Test
    fun edgeCookieSurvivesJsonStorageAndComesBackInItsCredentials() {
        val storage = InMemoryRegistryStorage()
        val guarded = home.copy(cfCookieHeader = "CF_Authorization=jwt; CF_Authorization_001=chunk")
        registry(storage).upsert(guarded)

        val again = registry(storage)

        assertEquals(
            "CF_Authorization=jwt; CF_Authorization_001=chunk",
            again.active()?.cfCookieHeader,
        )
        assertEquals(
            "CF_Authorization=jwt; CF_Authorization_001=chunk",
            again.active()?.credentials()?.cfCookieHeader,
        )
        assertEquals(guarded, again.active()?.credentials())
    }

    @Test
    fun signOutClearsTheEdgeCookieButKeepsItsClientId() {
        val r = registry()
        r.upsert(
            home.copy(
                cfClientId = "cf-id",
                cfClientSecret = "cf-secret",
                cfCookieHeader = "CF_Authorization=jwt",
            ),
        )

        r.signOutActive()

        assertEquals("cf-id", r.active()?.cfClientId)
        assertEquals("", r.active()?.cfClientSecret)
        assertEquals("", r.active()?.cfCookieHeader)
        assertNull(r.active()?.credentials())
    }

    @Test
    fun eachDashboardKeepsItsOwnEdgeCookie() {
        val r = registry()
        r.upsert(home.copy(cfCookieHeader = "CF_Authorization=home-jwt"))
        r.upsert(work.copy(cfCookieHeader = "CF_Authorization=work-jwt"))

        assertEquals("CF_Authorization=work-jwt", r.entry("id2")?.credentials()?.cfCookieHeader)
        r.setActive("id1")
        assertEquals("CF_Authorization=home-jwt", r.entry("id1")?.credentials()?.cfCookieHeader)
    }

    // --- abandoned Add Dashboard rescue (issue #149) ---

    @Test
    fun anAbandonedAddRestoresTheOneSignedInDashboardAndReactivatesIt() {
        val r = registry()
        r.upsert(home)
        // The old Add Dashboard: active pointer cleared, sign-in kept here.
        r.setActive(null)

        assertEquals(home, r.restoreAbandonedAdd())
        assertEquals("id1", r.activeId())
        assertEquals(home, r.active()?.credentials())
    }

    @Test
    fun nothingIsRestoredWhileADashboardIsStillActive() {
        val r = registry()
        r.upsert(home)

        assertNull(r.restoreAbandonedAdd())
        assertEquals("id1", r.activeId())
    }

    @Test
    fun aSignedOutDashboardIsNeverRestored() {
        val r = registry()
        r.upsert(home)
        r.signOutActive()
        r.setActive(null)

        assertNull(r.restoreAbandonedAdd())
        assertNull(r.activeId())
    }

    @Test
    fun severalSignedInDashboardsWithNoneActiveRestoreNothing() {
        val r = registry()
        r.upsert(home)
        r.upsert(work)
        r.setActive(null)

        // Ambiguous which dashboard the attempt was abandoning: restore none
        // rather than silently reopening one of them.
        assertNull(r.restoreAbandonedAdd())
        assertNull(r.activeId())
    }

    @Test
    fun storageFromBeforeTheEdgeCookieLoadsWithAnEmptyField() {
        val storage = InMemoryRegistryStorage()
        storage.write(
            """{"schemaVersion":1,"activeId":"id1","dashboards":[{"id":"id1","baseUrl":"https://old.example.com","username":"own"}]}""",
        )

        assertEquals("", registry(storage).active()?.cfCookieHeader)
    }

    @Test
    fun storageFromBeforeTheTokenLoadsWithEmptyFields() {
        val storage = InMemoryRegistryStorage()
        storage.write(
            """{"schemaVersion":1,"activeId":"id1","dashboards":[{"id":"id1","baseUrl":"https://old.example.com","username":"own"}]}""",
        )

        val entry = registry(storage).active()

        assertEquals("", entry?.cfClientId)
        assertEquals("", entry?.cfClientSecret)
        assertEquals("", entry?.sessionCookieHeader)
        assertEquals("own", entry?.username)
    }

    // --- legacy embedded browser cookie session ---

    @Test
    fun cookieSessionSurvivesJsonStorageAndComesBackInItsCredentials() {
        val storage = InMemoryRegistryStorage()
        val session = Credentials(
            "https://legacy.example.com",
            AuthMode.CookieSession("session=abc; theme=dark"),
        )
        registry(storage).upsert(session)

        val again = registry(storage)

        assertEquals("cookie_session", again.active()?.modeType)
        assertEquals("session=abc; theme=dark", again.active()?.sessionCookieHeader)
        assertEquals(session, again.active()?.credentials())
    }

    @Test
    fun signOutClearsTheSessionCookieAndSignInMode() {
        val r = registry()
        r.upsert(
            Credentials(
                "https://legacy.example.com",
                AuthMode.CookieSession("session=abc"),
            ),
        )

        r.signOutActive()

        val entry = r.entry("id1")!!
        assertEquals("", entry.sessionCookieHeader)
        assertEquals("", entry.modeType)
        assertFalse(entry.signedIn)
        assertNull(entry.credentials())
    }

    @Test
    fun upsertSanitizesTheSessionCookieHeader() {
        val r = registry()
        r.upsert(
            Credentials(
                "https://legacy.example.com",
                AuthMode.CookieSession("session=abc; bad name=1; broken; theme=dark"),
            ),
        )

        assertEquals("session=abc; theme=dark", r.active()?.sessionCookieHeader)
        assertEquals(
            AuthMode.CookieSession("session=abc; theme=dark"),
            r.active()?.credentials()?.mode,
        )
    }

    @Test
    fun blankCookieSessionCredentialsAreNull() {
        val r = registry()
        r.upsert(
            Credentials(
                "https://legacy.example.com",
                AuthMode.CookieSession("CF_Authorization=jwt"),
            ),
        )

        assertEquals("", r.active()?.sessionCookieHeader)
        assertEquals("cookie_session", r.active()?.modeType)
        assertNull(r.active()?.credentials())
    }
}
