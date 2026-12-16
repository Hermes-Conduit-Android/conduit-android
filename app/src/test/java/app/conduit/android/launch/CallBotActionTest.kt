package app.conduit.android.launch

import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.net.AuthMode
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.ui.ConduitConnection
import app.conduit.android.ui.FakeConnection
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for Call a Bot parsing, profile validation and launch setup. */
class CallBotActionTest {

    private fun creds(profile: String = "default") =
        Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = profile)

    private class TrackingConnection(
        val base: FakeConnection,
        private val profiles: List<String>,
    ) : ConduitConnection by base {
        val switched = mutableListOf<String>()
        var profilesCalls = 0
        var switchError: Throwable? = null

        override suspend fun profiles(): List<String> {
            profilesCalls++
            return profiles
        }

        override suspend fun switchProfile(c: Credentials) {
            switched += c.profile
            switchError?.let { throw it }
            base.signIn(c)
        }
    }

    private fun harness(
        profile: String? = "default",
        profiles: List<String> = listOf("default", "furina"),
        roster: BotRosterSnapshot? = null,
    ): Pair<TrackingConnection, InMemoryCredentialStore> {
        val fake = FakeConnection().apply {
            saved = profile?.let(::creds)
            botRosterResult = roster
        }
        val store = InMemoryCredentialStore().apply { profile?.let { save(creds(it)) } }
        return TrackingConnection(fake, profiles) to store
    }

    @Test
    fun `parses the call deep link including URL encoded profiles`() {
        assertEquals(CallBotRequest("furina"), CallBotAction.parseLink("conduit://widget/v1/call?profile=furina"))
        assertEquals(CallBotRequest("Furina"), CallBotAction.parseLink("CONDUIT://Widget/v1/call?profile=Furina"))
        assertEquals(CallBotRequest("furina bot"), CallBotAction.parseLink("conduit://widget/v1/call?profile=furina%20bot"))
        val link = CallBotAction.link("furina bot")
        assertEquals("conduit://widget/v1/call?profile=furina%20bot", link)
        assertEquals(CallBotRequest("furina bot"), CallBotAction.parseLink(link!!))
    }

    @Test
    fun `rejects missing blank and malformed call links`() {
        listOf(
            "conduit://widget/v1/call",
            "conduit://widget/v1/call?profile=",
            "conduit://widget/v1/call?profile=%20%20",
            "conduit://widget/v1/call?profile",
            "conduit://widget/v1/call?profile=furina&evil=1",
            "conduit://widget/v1/call?profile=furina&profile=nope",
            "conduit://widget/v1/call?profile=%zz",
            "conduit://widget/v1/call/extra?profile=furina",
            "conduit://widget/v2/call?profile=furina",
            "conduit://widget/v1/open?profile=furina",
            "conduit://widget/v1/call?profile=furina#frag",
            "conduit://user@widget/v1/call?profile=furina",
            "conduit://widget:8080/v1/call?profile=furina",
            "https://widget/v1/call?profile=furina",
            "conduit://widget/v1/call?profile=" + "x".repeat(513),
        ).forEach { assertNull(it, CallBotAction.parseLink(it)) }
        assertNull(CallBotAction.link("   "))
    }

    @Test
    fun `resolves canonical profile names and display labels case insensitively`() {
        val profiles = listOf("default", "Furina")
        assertEquals("Furina", CallBotAction.resolveProfile("furina", profiles))
        assertEquals("default", CallBotAction.resolveProfile("DEFAULT", profiles))
        assertEquals("furina", CallBotAction.resolveProfile("Furina Bot", listOf("furina"), mapOf("furina" to "Furina Bot")))
        assertNull(CallBotAction.resolveProfile("nobody", profiles))
        assertNull(CallBotAction.resolveProfile(" ", profiles))
        assertNull(CallBotAction.resolveProfile("default", emptyList()))
    }

    @Test
    fun `validates a profile against the live dashboard profiles`() = runTest {
        val (connection, _) = harness()
        assertEquals("furina", CallBotAction.validateProfile(connection, "FURINA"))
        assertNull(CallBotAction.validateProfile(connection, "unknown"))
        val (offline, _) = harness(profiles = emptyList())
        assertEquals("furina", CallBotAction.validateProfile(offline, "furina", listOf("furina")))
    }

    @Test
    fun `validates by bot display name from the roster`() = runTest {
        val roster = BotRosterSnapshot(
            bots = listOf(
                BotProfile(name = "furina", displayName = "Furina Bot"),
                BotProfile(name = "nahida", botTitle = "Nahida"),
            ),
        )
        val (connection, _) = harness(profiles = listOf("default"), roster = roster)
        assertEquals("furina", CallBotAction.validateProfile(connection, "furina bot"))
        assertEquals("nahida", CallBotAction.validateProfile(connection, "Nahida"))
        assertEquals("furina", CallBotAction.validateProfile(connection, "FURINA"))
        assertNull(CallBotAction.validateProfile(connection, "someone else"))
    }

    @Test
    fun `waits for a connecting socket before validating against the roster`() = runTest {
        val roster = BotRosterSnapshot(bots = listOf(BotProfile(name = "furina", displayName = "Furina Bot")))
        val (connection, _) = harness(profiles = emptyList(), roster = roster)
        connection.base.state.value = SocketState.Connecting
        val pending = async { CallBotAction.validateProfile(connection, "Furina Bot") }
        yield()
        connection.base.state.value = SocketState.Open
        assertEquals("furina", pending.await())
    }

    @Test
    fun `fails cleanly when signed out without starting a call`() = runTest {
        val (connection, store) = harness(profile = null)
        assertEquals(CallBotLaunchResult.Failed, CallBotAction.start(connection, store, CallBotRequest("furina"), activeCall = { false }))
        assertEquals(0, connection.profilesCalls)
        assertTrue(connection.switched.isEmpty())
    }

    @Test
    fun `blocks a second call while one is active`() = runTest {
        val (connection, store) = harness()
        assertEquals(CallBotLaunchResult.AlreadyInCall, CallBotAction.start(connection, store, CallBotRequest("furina"), activeCall = { true }))
        assertEquals(0, connection.profilesCalls)
        assertTrue(connection.switched.isEmpty())
        assertEquals("default", connection.savedCredentials()?.profile)
    }

    @Test
    fun `starts without switching when the active profile is already the bot`() = runTest {
        val (connection, store) = harness(profile = "furina")
        assertEquals(
            CallBotLaunchResult.Started("furina", switchedProfile = false),
            CallBotAction.start(connection, store, CallBotRequest("furina"), activeCall = { false }),
        )
        assertTrue(connection.switched.isEmpty())
        assertEquals("furina", store.load()?.profile)
    }

    @Test
    fun `switches the active dashboard profile and saves it when the bot differs`() = runTest {
        val (connection, store) = harness()
        assertEquals(
            CallBotLaunchResult.Started("furina", switchedProfile = true),
            CallBotAction.start(connection, store, CallBotRequest("Furina"), activeCall = { false }),
        )
        assertEquals(listOf("furina"), connection.switched)
        assertEquals("furina", connection.savedCredentials()?.profile)
        assertEquals("furina", store.load()?.profile)
    }

    @Test
    fun `fails cleanly when the profile is unknown or the switch fails`() = runTest {
        val (connection, store) = harness()
        assertEquals(CallBotLaunchResult.Failed, CallBotAction.start(connection, store, CallBotRequest("unknown"), activeCall = { false }))
        assertTrue(connection.switched.isEmpty())

        connection.switchError = IllegalStateException("refused")
        assertEquals(CallBotLaunchResult.Failed, CallBotAction.start(connection, store, CallBotRequest("furina"), activeCall = { false }))
        assertEquals("default", store.load()?.profile)
        assertEquals("default", connection.savedCredentials()?.profile)
    }

    @Test
    fun `call bot bus holds and consumes a pending request`() {
        assertNull(CallBotBus.pending.value)
        val request = CallBotRequest("furina")
        val newer = CallBotRequest("nahida")
        CallBotBus.set(request)
        assertEquals(request, CallBotBus.pending.value)
        CallBotBus.set(newer)
        // Consuming an older request does not drop a newer pending one.
        CallBotBus.consume(request)
        assertEquals(newer, CallBotBus.pending.value)
        CallBotBus.consume(newer)
        assertNull(CallBotBus.pending.value)
        CallBotBus.set(request)
        CallBotBus.consume()
        assertNull(CallBotBus.pending.value)
    }
}
