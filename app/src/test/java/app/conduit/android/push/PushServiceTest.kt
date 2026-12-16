package app.conduit.android.push

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * The pairing flow iOS `PushNotificationService` runs: a relay code, the
 * plugin claim over the dashboard connection, then the encryption key.
 */
class PushServiceTest {

    private lateinit var server: MockWebServer
    private val now = 1_800_000_000_000L
    private val installation = "inst-1"
    private val credential = "inst-1.secret"

    private val e2ePath = "/api/plugins/conduit_push/e2e"
    private val pairPath = "/api/plugins/conduit_push/pair"

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun relayUrl(): String = server.url("/").toString().trimEnd('/')

    private fun fakeFirebaseConfig() = FirebaseRuntimeConfig(
        apiKey = "fake-api-key-for-tests",
        projectId = "fake-project-12345",
        gcmSenderId = "123456789012",
        applicationId = "1:123456789012:android:fakeapp0123456789",
        storageBucket = "fake-project-12345.appspot.com",
    )

    private class DashboardCall(
        val method: String,
        val path: String,
        val profile: String,
        val query: List<Pair<String, String>>,
        val body: JsonObject?,
    )

    private class FakeDashboard : DashboardRequest {
        val calls = mutableListOf<DashboardCall>()
        var status: JsonObject = JsonObject(emptyMap())
        var statusHandler: (String) -> JsonObject = { status }
        var pair: JsonObject = JsonObject(emptyMap())
        var pairHandler: (String) -> JsonObject = { pair }
        var profilesHandler: () -> JsonObject = { JsonObject(emptyMap()) }
        var kanbanProfilesHandler: () -> JsonObject = { JsonObject(emptyMap()) }
        var rotateHandler: (JsonObject) -> JsonObject = { body ->
            buildJsonObject {
                put("ok", true)
                put("kid", (body["kid"] as? JsonPrimitive)?.content ?: "")
            }
        }
        var pairMainHandler: (JsonObject) -> JsonObject = { buildJsonObject { put("ok", true) } }
        var pairRemoveHandler: (JsonObject) -> JsonObject = { buildJsonObject { put("ok", true) } }
        var waitingHandler: () -> JsonObject = { JsonObject(emptyMap()) }
        var provision: (JsonObject) -> JsonObject = { body ->
            buildJsonObject {
                put("ok", true)
                put("kid", (body["kid"] as? JsonPrimitive)?.content ?: "")
            }
        }

        override suspend fun request(
            method: String,
            path: String,
            profile: String,
            query: List<Pair<String, String>>,
            body: JsonObject?,
        ): JsonObject {
            calls += DashboardCall(method, path, profile, query, body)
            return when (path) {
                "/api/plugins/conduit_push/e2e" -> if (method == "GET") statusHandler(profile) else provision(requireNotNull(body))
                "/api/plugins/conduit_push/e2e/rotate" -> rotateHandler(requireNotNull(body))
                "/api/plugins/conduit_push/pair" -> pairHandler(profile)
                "/api/profiles" -> profilesHandler()
                "/api/plugins/kanban/profiles" -> kanbanProfilesHandler()
                "/api/plugins/conduit_push/pair/main" -> pairMainHandler(requireNotNull(body))
                "/api/plugins/conduit_push/pair/remove" -> pairRemoveHandler(requireNotNull(body))
                "/api/plugins/conduit_push/waiting" -> waitingHandler()
                else -> JsonObject(emptyMap())
            }
        }
    }

    private class FakeToken(
        var value: String = "fcm:token-1",
        var available: Boolean = true,
        var bakedConfig: Boolean = false,
    ) : MessagingToken {
        var deleted = false
        var deleteCalls = 0
        var onDelete: (() -> Unit)? = null
        var availableProvider: (() -> Boolean)? = null
        override fun isAvailable(): Boolean = availableProvider?.invoke() ?: available
        override fun hasBakedConfig(): Boolean = bakedConfig
        override suspend fun token(): String = value
        override suspend fun delete() {
            deleteCalls += 1
            onDelete?.invoke()
            deleted = true
        }
    }

    private class FakeUnifiedPush : UnifiedPushController {
        var distributors: List<UnifiedPushDistributor> = listOf(
            UnifiedPushDistributor("io.heckel.ntfy", "ntfy"),
        )
        val registered = mutableListOf<String>()
        var unregisteredCount = 0

        override fun availableDistributors(): List<UnifiedPushDistributor> = distributors
        override fun register(distributorPackage: String): Boolean {
            registered += distributorPackage
            return true
        }
        override fun unregister() {
            unregisteredCount += 1
        }
    }

    private fun store(): InMemoryPushStore = InMemoryPushStore().apply {
        relayUrl = relayUrl()
        registration = RelayRegistration(relayUrl(), installation, credential, "fcm:token-1", NotificationPreferences())
    }

    private fun service(
        store: PushStore,
        dashboard: DashboardRequest,
        tokens: MessagingToken = FakeToken(),
        onPaired: suspend () -> Unit = {},
        unifiedPush: UnifiedPushController = NoOpUnifiedPushController,
        onDirectStateChanged: (Boolean) -> Unit = {},
        onSendLocalTestNotification: () -> Boolean = { true },
        listProfiles: (suspend () -> List<String>)? = null,
        defaultRelayUrl: String = "",
    ) = PushService(
        store = store,
        relay = RelayClient(OkHttpClient()),
        tokens = tokens,
        dashboard = dashboard,
        deviceName = "Pixel Test",
        baseUrl = { "https://dash.test" },
        now = { now },
        onPaired = onPaired,
        unifiedPush = unifiedPush,
        onDirectStateChanged = onDirectStateChanged,
        onSendLocalTestNotification = onSendLocalTestNotification,
        listProfiles = listProfiles,
        defaultRelayUrl = defaultRelayUrl,
    )

    private fun str(value: String): JsonPrimitive = JsonPrimitive(value)
    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(pairs.toMap())

    private fun statusFor(
        installationId: String = installation,
        gatewayId: String = "gw-1",
        kid: String? = null,
        rotate: Boolean = false,
        devices: List<JsonObject> = emptyList(),
    ): JsonObject = obj(
        "ok" to JsonPrimitive(true),
        "paired" to JsonPrimitive(true),
        "crypto" to JsonPrimitive(true),
        "installation_id" to str(installationId),
        "gateway_id" to str(gatewayId),
        "e2e" to (kid?.let { obj("kid" to str(it)) } ?: JsonObject(emptyMap())),
        "rotate" to JsonPrimitive(rotate),
        "devices" to JsonArray(devices),
    )

    private fun device(installationId: String, name: String, main: Boolean): JsonObject = obj(
        "installation_id" to str(installationId),
        "gateway_id" to str("gw-$installationId"),
        "device_name" to str(name),
        "main" to JsonPrimitive(main),
        "relay_rejected" to JsonPrimitive(false),
    )

    private fun gatewayDevice(gatewayId: String, main: Boolean): JsonObject = obj(
        "installation_id" to str(installation),
        "gateway_id" to str(gatewayId),
        "device_name" to str("Pixel Test"),
        "main" to JsonPrimitive(main),
        "relay_rejected" to JsonPrimitive(false),
    )

    private fun pairResponse(gatewayId: String, main: Boolean): JsonObject = obj(
        "ok" to JsonPrimitive(true),
        "paired" to JsonPrimitive(true),
        "installation_id" to str(installation),
        "gateway_id" to str(gatewayId),
        "main" to JsonPrimitive(main),
    )

    private fun pairedDashboard(): FakeDashboard = FakeDashboard().apply {
        pair = obj(
            "ok" to JsonPrimitive(true),
            "paired" to JsonPrimitive(true),
            "installation_id" to str(installation),
            "gateway_id" to str("gw-1"),
        )
        status = statusFor()
    }

    private fun enqueuePairings(count: Int) {
        repeat(count) {
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"pairing_code":"ABCDE-FGHJK"}"""))
        }
    }

    @Test
    fun `pair claims a relay code then hands over an encryption key`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"pairing_code":"ABCDE-FGHJK","expires_at":"2026-12-08T10:00:00Z"}"""),
        )
        val dashboard = FakeDashboard().apply {
            pair = obj(
                "ok" to JsonPrimitive(true),
                "paired" to JsonPrimitive(true),
                "installation_id" to str(installation),
                "gateway_id" to str("gw-1"),
            )
            status = statusFor(devices = listOf(device(installation, "Pixel Test", true)))
        }
        val store = store()
        var pairedCalls = 0

        service(store, dashboard, onPaired = { pairedCalls++ }).pair("work")

        // The relay minted the code for this phone, bound to the saved dashboard.
        val relayRequest = server.takeRequest()
        assertEquals("POST", relayRequest.method)
        assertEquals("/v1/installations/inst-1/pairings", relayRequest.path)
        assertEquals("Bearer inst-1.secret", relayRequest.getHeader("Authorization"))
        val dashboardId =
            Json.parseToJsonElement(relayRequest.body.readUtf8()).jsonObject["dashboard_id"]!!.jsonPrimitive.content
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(dashboardId))

        // The plugin claimed it over the signed-in connection, the way iOS asks.
        val claim = dashboard.calls.first { it.path == pairPath }
        assertEquals("POST", claim.method)
        assertEquals("work", claim.profile)
        val claimBody = claim.body!!
        assertEquals("ABCDE-FGHJK", claimBody["pairing_code"]!!.jsonPrimitive.content)
        assertEquals(relayUrl(), claimBody["relay_url"]!!.jsonPrimitive.content)
        assertTrue(claimBody["also"]!!.jsonPrimitive.boolean)
        assertFalse(claimBody["auto"]!!.jsonPrimitive.boolean)
        assertEquals(installation, claimBody["installation_id"]!!.jsonPrimitive.content)
        assertEquals("Pixel Test", claimBody["device_name"]!!.jsonPrimitive.content)

        // The key the pairing seals with, for this phone's own pairing.
        val status = dashboard.calls.first { it.path == e2ePath && it.method == "GET" }
        assertEquals(listOf("installation_id" to installation), status.query)
        val handover = dashboard.calls.first { it.path == e2ePath && it.method == "POST" }.body!!
        assertEquals(installation, handover["installation_id"]!!.jsonPrimitive.content)
        assertEquals("gw-1", handover["gateway_id"]!!.jsonPrimitive.content)
        val kid = handover["kid"]!!.jsonPrimitive.content
        assertTrue(Regex("^[0-9a-f]{32}$").matches(kid))
        val secret = NotificationE2E.base64UrlDecoded(handover["secret"]!!.jsonPrimitive.content)!!
        assertEquals(32, secret.size)

        // Saved only once the host confirmed that key, and relied on after.
        assertTrue(store.keysProvisioned)
        val records = store.keyRecords()
        assertEquals(1, records.size)
        assertEquals(kid, records[0].kid)
        assertEquals("gw-1", records[0].gatewayId)
        assertEquals("work", records[0].profile)
        assertEquals(installation, records[0].installationId)
        assertEquals(dashboardId, records[0].dashboardId)
        assertEquals(1, pairedCalls)
    }

    @Test
    fun `pair all bots reads the dashboard roster of string and object names`() = runBlocking {
        enqueuePairings(3)
        val dashboard = pairedDashboard().apply {
            // A bare-array answer, read as DashboardHttp wraps it, mixing plain
            // strings with {"name": …} rows (and a duplicate of the viewed bot).
            profilesHandler = {
                obj(
                    "_array" to JsonArray(
                        listOf(str("work"), obj("name" to str("home")), str("lab"), obj("name" to str("home"))),
                    ),
                )
            }
        }
        val store = store()

        service(store, dashboard).pair("work")

        val reads = dashboard.calls.filter { it.method == "GET" && it.path.endsWith("profiles") }
        assertEquals(listOf("/api/profiles"), reads.map { it.path })
        assertEquals("work", reads.single().profile)
        assertEquals(listOf("work", "home", "lab"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
        // Every pairing got its own key handed over.
        assertEquals(3, dashboard.calls.count { it.path == e2ePath && it.method == "POST" })
        assertEquals(setOf("work", "home", "lab"), store.keyRecords().map { it.profile }.toSet())
        assertEquals(1, store.keyRecords().count { it.retiredAt == null })
    }

    @Test
    fun `pair all bots falls back to the kanban roster when the dashboard route is missing`() = runBlocking {
        enqueuePairings(2)
        val dashboard = pairedDashboard().apply {
            profilesHandler = { throw DashboardHttpException(404, "Not found") }
            kanbanProfilesHandler = {
                obj("profiles" to JsonArray(listOf(obj("name" to str("work")), obj("name" to str("home")))))
            }
        }

        service(store(), dashboard).pair("work")

        assertEquals(
            listOf("/api/profiles", "/api/plugins/kanban/profiles"),
            dashboard.calls.filter { it.path == "/api/profiles" || it.path == "/api/plugins/kanban/profiles" }.map { it.path },
        )
        assertEquals(listOf("work", "home"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
    }

    @Test
    fun `pair all bots uses the connected roster before the dashboard routes`() = runBlocking {
        enqueuePairings(2)
        val dashboard = pairedDashboard()
        var providerCalls = 0

        service(store(), dashboard, listProfiles = {
            providerCalls++
            listOf("work", "", "home", "home")
        }).pair("work")

        assertEquals(1, providerCalls)
        assertTrue(dashboard.calls.none { it.path == "/api/profiles" || it.path == "/api/plugins/kanban/profiles" })
        assertEquals(listOf("work", "home"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
    }

    @Test
    fun `pair all bots falls through to the dashboard roster when the connected roster fails`() = runBlocking {
        enqueuePairings(2)
        val dashboard = pairedDashboard().apply {
            profilesHandler = {
                obj("profiles" to JsonArray(listOf(obj("name" to str("work")), str("home"))))
            }
        }

        service(store(), dashboard, listProfiles = { throw RuntimeException("socket down") }).pair("work")

        assertEquals(listOf("work", "home"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
    }

    @Test
    fun `pair all bots trusts a single-profile connected roster`() = runBlocking {
        enqueuePairings(1)
        val dashboard = pairedDashboard()

        // The provider naming only the viewed bot is a successful read on a
        // single-profile host, not an empty one: no dashboard roster read.
        service(store(), dashboard, listProfiles = { listOf("work") }).pair("work")

        assertTrue(dashboard.calls.none { it.path == "/api/profiles" || it.path == "/api/plugins/kanban/profiles" })
        assertEquals(listOf("work"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
    }

    @Test
    fun `pair all bots surfaces a failed kanban roster read`() = runBlocking {
        enqueuePairings(1)
        val dashboard = pairedDashboard().apply {
            profilesHandler = { throw DashboardHttpException(404, "Not found") }
            kanbanProfilesHandler = { throw DashboardHttpException(500, "boom") }
        }

        try {
            service(store(), dashboard).pair("work")
            fail("a failed kanban roster read should surface")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("Paired work, but couldn't load the other bots"))
        }
    }

    @Test
    fun `pair all bots surfaces a failed roster read instead of pairing only the viewed bot`() = runBlocking {
        enqueuePairings(1)
        val dashboard = pairedDashboard().apply {
            profilesHandler = { throw DashboardHttpException(500, "boom") }
        }

        try {
            service(store(), dashboard).pair("work")
            fail("a failed roster read should surface")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("Paired work, but couldn't load the other bots"))
        }
        // The viewed bot paired before the roster read failed; no silent fallback ran.
        assertEquals(listOf("work"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
        assertTrue(dashboard.calls.none { it.path == "/api/plugins/kanban/profiles" })
    }

    @Test
    fun `pair all bots degrades to the viewed bot when no roster route answers`() = runBlocking {
        enqueuePairings(1)
        val dashboard = pairedDashboard().apply {
            profilesHandler = { throw DashboardHttpException(404, "Not found") }
            kanbanProfilesHandler = { throw DashboardHttpException(404, "Not found") }
        }
        val store = store()

        service(store, dashboard).pair("work")

        assertEquals(listOf("work"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
        assertTrue(store.keysProvisioned)
    }

    @Test
    fun `pair all bots reports the bots it couldn't pair`() = runBlocking {
        enqueuePairings(3)
        val dashboard = pairedDashboard().apply {
            profilesHandler = {
                obj("profiles" to JsonArray(listOf(str("work"), str("home"), str("lab"))))
            }
            pairHandler = { profile ->
                if (profile == "lab") {
                    obj(
                        "ok" to JsonPrimitive(false),
                        "installation_id" to str(installation),
                        "gateway_id" to str("gw-1"),
                    )
                } else {
                    pair
                }
            }
        }
        val store = store()

        try {
            service(store, dashboard).pair("work")
            fail("a bot that refuses pairing should be reported")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("Paired 2 of 3 bots. Failed: lab"))
        }
        assertEquals(setOf("work", "home"), store.keyRecords().map { it.profile }.toSet())
    }

    @Test
    fun `pair all bots keeps the viewed profile gateway snapshot`() = runBlocking {
        enqueuePairings(3)
        val dashboard = FakeDashboard().apply {
            profilesHandler = {
                obj("profiles" to JsonArray(listOf(str("work"), str("home"), str("lab"))))
            }
            pairHandler = { profile ->
                when (profile) {
                    "work" -> pairResponse("gw-work", main = true)
                    "home" -> pairResponse("gw-home", main = false)
                    else -> pairResponse("gw-lab", main = false)
                }
            }
            statusHandler = { profile ->
                when (profile) {
                    "work" -> statusFor(gatewayId = "gw-work", devices = listOf(gatewayDevice("gw-work", main = true)))
                    "home" -> statusFor(gatewayId = "gw-home", devices = listOf(gatewayDevice("gw-home", main = false)))
                    else -> statusFor(gatewayId = "gw-lab", devices = listOf(gatewayDevice("gw-lab", main = false)))
                }
            }
        }
        val store = store()
        val push = service(store, dashboard)

        push.pair("work")

        assertEquals(listOf("work", "home", "lab"), dashboard.calls.filter { it.path == pairPath }.map { it.profile })
        assertEquals(setOf("work", "home", "lab"), store.keyRecords().map { it.profile }.toSet())
        assertEquals(listOf("gw-work"), push.pairedGatewaysSnapshot().map { it.gatewayId })
        assertTrue(store.isMainGateway)
    }

    @Test
    fun `pair all bots partial failure keeps the viewed profile gateway snapshot`() = runBlocking {
        enqueuePairings(3)
        val dashboard = FakeDashboard().apply {
            profilesHandler = {
                obj("profiles" to JsonArray(listOf(str("work"), str("home"), str("lab"))))
            }
            pairHandler = { profile ->
                when (profile) {
                    "work" -> pairResponse("gw-work", main = true)
                    "home" -> throw DashboardHttpException(500, "boom")
                    else -> pairResponse("gw-lab", main = false)
                }
            }
            statusHandler = { profile ->
                when (profile) {
                    "work" -> statusFor(gatewayId = "gw-work", devices = listOf(gatewayDevice("gw-work", main = true)))
                    "home" -> statusFor(gatewayId = "gw-home", devices = listOf(gatewayDevice("gw-home", main = false)))
                    else -> statusFor(gatewayId = "gw-lab", devices = listOf(gatewayDevice("gw-lab", main = false)))
                }
            }
        }
        val store = store()
        val push = service(store, dashboard)

        try {
            push.pair("work")
            fail("a bot that refuses pairing should be reported")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("Paired 2 of 3 bots. Failed: home"))
        }

        assertEquals(setOf("work", "lab"), store.keyRecords().map { it.profile }.toSet())
        assertEquals(listOf("gw-work"), push.pairedGatewaysSnapshot().map { it.gatewayId })
        assertTrue(store.isMainGateway)
    }

    @Test
    fun `pair needs this phone registered`() = runBlocking {
        val store = InMemoryPushStore().apply { relayUrl = relayUrl() }
        try {
            service(store, FakeDashboard()).pair("work")
            fail("pairing without a registration should be refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("Turn on notifications"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a pairing the plugin doesn't confirm fails`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"pairing_code":"ABCDE-FGHJK"}"""))
        val dashboard = FakeDashboard().apply {
            pair = obj("ok" to JsonPrimitive(true), "installation_id" to str("another-device"))
        }
        try {
            service(store(), dashboard).pair("work")
            fail("a pairing for another device should be refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("didn't confirm"))
        }
        // No key is handed over for a pairing that isn't this phone's.
        assertTrue(dashboard.calls.none { it.path == e2ePath })
    }

    @Test
    fun `status says which device the profile notifies`() = runBlocking {
        val dashboard = FakeDashboard().apply {
            status = statusFor(devices = listOf(device(installation, "Pixel Test", true), device("other", "iPhone", false)))
        }
        val store = store()
        val status = service(store, dashboard).status("work")

        assertEquals(ProfilePairing.ThisDevice, status.pairing)
        assertEquals(2, status.devices.size)
        assertEquals("Pixel Test", status.devices[0].name)
        assertTrue(status.devices[0].isMain)
        assertEquals("iPhone", status.devices[1].name)
        assertFalse(status.devices[1].isMain)
        // The host already holds this phone's pairing but no key: one is made.
        assertTrue(dashboard.calls.any { it.path == e2ePath && it.method == "POST" })
    }

    @Test
    fun `status for another device routes nothing and hands over no key`() = runBlocking {
        val dashboard = FakeDashboard().apply { status = statusFor(installationId = "other") }

        val status = service(store(), dashboard).status("work")

        assertEquals(ProfilePairing.OtherDevice, status.pairing)
        assertTrue(dashboard.calls.none { it.path == e2ePath && it.method == "POST" })
    }

    @Test
    fun `status reports an unpaired profile`() = runBlocking {
        val dashboard = FakeDashboard().apply {
            status = obj("ok" to JsonPrimitive(true), "paired" to JsonPrimitive(false), "crypto" to JsonPrimitive(true))
        }

        val status = service(store(), dashboard).status("work")

        assertEquals(ProfilePairing.Unpaired, status.pairing)
        assertTrue(status.devices.isEmpty())
    }

    @Test
    fun `a key this phone already holds is left alone`() = runBlocking {
        val store = store()
        val held = NotificationE2E.KeyRecord(
            kid = "a".repeat(32),
            secret = ByteArray(32),
            installationId = installation,
            gatewayId = "gw-1",
            dashboardId = null,
            profile = "work",
            createdAt = now - 1000,
        )
        store.saveKey(held)
        val dashboard = FakeDashboard().apply { status = statusFor(kid = held.kid) }

        service(store, dashboard).status("work")

        assertTrue(dashboard.calls.none { it.path == e2ePath && it.method == "POST" })
        assertEquals(1, store.keyRecords().size)
    }

    @Test
    fun `status rotates the key when the host asks and keeps the old one`() = runBlocking {
        val store = store()
        val held = NotificationE2E.KeyRecord(
            kid = "b".repeat(32),
            secret = ByteArray(32),
            installationId = installation,
            gatewayId = "gw-1",
            dashboardId = null,
            profile = "work",
            createdAt = now - 1000,
        )
        store.saveKey(held)
        val dashboard = FakeDashboard().apply { status = statusFor(kid = held.kid, rotate = true) }

        service(store, dashboard).status("work")

        val handover = dashboard.calls.first { it.path == e2ePath && it.method == "POST" }
        assertNotNull(handover.body)
        val records = store.keyRecords()
        assertEquals(2, records.size)
        val replaced = records.first { it.kid == held.kid }
        assertEquals(now, replaced.retiredAt)
        val fresh = records.first { it.kid != held.kid }
        assertNull(fresh.retiredAt)
    }

    @Test
    fun `enable registers this phone at the relay`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-9"},"credential":"inst-9.secret"}"""),
        )
        val store = InMemoryPushStore().apply { relayUrl = relayUrl() }
        val token = FakeToken("fcm:token-9")
        val push = service(store, FakeDashboard(), tokens = token)

        push.enable()

        val recorded = server.takeRequest()
        assertEquals("/v1/installations", recorded.path)
        assertEquals("fcm:token-9", Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content)
        assertTrue(push.isRegistered.value)
        assertEquals("inst-9", store.registration?.installationId)
        assertEquals("inst-9.secret", store.registration?.credential)
    }

    @Test
    fun `enable needs a relay to register with when FCM is explicitly selected`() = runBlocking {
        val store = InMemoryPushStore().apply {
            transportPreference = PushTransportPreference.FCM
        }
        val push = service(store, FakeDashboard())
        try {
            push.enable()
            fail("enabling FCM without a relay should be refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("relay's address"))
        }
    }

    @Test
    fun `enable arms Direct Connection under AUTO with no relay URL and no Firebase`() = runBlocking {
        val store = InMemoryPushStore()
        val directStates = mutableListOf<Boolean>()
        val dashboard = FakeDashboard()
        val push = service(
            store = store,
            dashboard = dashboard,
            tokens = FakeToken(available = false),
            onDirectStateChanged = { directStates += it },
        )

        assertFalse(push.isFirebaseAvailable())
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())

        push.enableNotifications()
        assertTrue(push.isRegistered.value)
        assertTrue(push.directEnabled.value)
        assertTrue(store.directEnabled)
        assertEquals(listOf(true), directStates)
        assertEquals(0, server.requestCount)

        // Lock-screen detail updates persist even without a relay registration.
        push.setDetail(NotificationDetail.Generic)
        assertEquals(NotificationDetail.Generic, push.detail.value)
        assertEquals(NotificationDetail.Generic, store.notificationDetail)

        // Pairing under Direct only arms app-local polling: it sends nothing
        // to a relay and writes no host pairing (no /pair call) — the host's
        // paired flag stays false, which Calls settings combines with the
        // Direct-armed state instead of demanding a relay.
        push.pair("conduit-chan")
        assertTrue(push.directEnabled.value)
        assertEquals(0, server.requestCount)
        assertTrue(dashboard.calls.none { it.path == pairPath })

        // Disabling turns Direct off cleanly.
        push.disable()
        assertFalse(push.isRegistered.value)
        assertFalse(push.directEnabled.value)
        assertEquals(false, directStates.last())
    }

    @Test
    fun `reconcile after a runtime config save registers FCM and disarms Direct`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-1"},"credential":"inst-1.secret"}"""),
        )
        enqueuePairings(1)
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            directEnabled = true
        }
        val token = FakeToken("fcm:token-9").apply {
            availableProvider = { store.firebaseRuntimeConfig != null }
        }
        val directStates = mutableListOf<Boolean>()
        val push = service(
            store = store,
            dashboard = pairedDashboard(),
            tokens = token,
            onDirectStateChanged = { directStates += it },
        )
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())
        assertTrue(push.isRegistered.value)

        assertTrue(push.setFirebaseRuntimeConfig(fakeFirebaseConfig()))
        assertEquals(ActivePushTransport.FCM, push.activeTransport())

        push.reconcileActiveTransport()

        val recorded = server.takeRequest()
        assertEquals("/v1/installations", recorded.path)
        assertEquals(
            "fcm:token-9",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content,
        )
        assertEquals("inst-1", store.registration?.installationId)
        assertFalse(store.directEnabled)
        assertEquals(listOf(false), directStates)
        assertTrue(push.isRegistered.value)

        // Pairing now goes through the relay registration reconcile made.
        push.pair("work")
        assertEquals("POST", server.takeRequest().method)
    }

    @Test
    fun `reconcile after switching the preference to FCM registers and disarms Direct`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-1"},"credential":"inst-1.secret"}"""),
        )
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.DIRECT
            directEnabled = true
        }
        val directStates = mutableListOf<Boolean>()
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = FakeToken("fcm:token-7"),
            onDirectStateChanged = { directStates += it },
        )
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())

        push.setTransportPreference(PushTransportPreference.FCM)
        // The synchronous setter alone leaves Direct armed behind FCM.
        assertTrue(store.directEnabled)

        push.reconcileActiveTransport()

        val recorded = server.takeRequest()
        assertEquals("/v1/installations", recorded.path)
        assertEquals(
            "fcm:token-7",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content,
        )
        assertEquals("inst-1", store.registration?.installationId)
        assertFalse(store.directEnabled)
        assertEquals(listOf(false), directStates)
        assertTrue(push.isRegistered.value)
    }

    @Test
    fun `reconcile after saving a relay URL registers FCM and disarms Direct`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-1"},"credential":"inst-1.secret"}"""),
        )
        val store = InMemoryPushStore().apply { directEnabled = true }
        val push = service(store, FakeDashboard())
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())

        push.setRelayUrl(relayUrl())
        assertEquals(ActivePushTransport.FCM, push.activeTransport())

        push.reconcileActiveTransport()

        assertEquals("/v1/installations", server.takeRequest().path)
        assertEquals("inst-1", store.registration?.installationId)
        assertFalse(store.directEnabled)
        assertTrue(push.isRegistered.value)
    }

    @Test
    fun `reconcile does nothing while notifications are off`() = runBlocking {
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.FCM
            notificationPreferences = NotificationPreferences(enabled = false)
        }
        val push = service(store, FakeDashboard())

        assertFalse(push.isRegistered.value)
        push.reconcileActiveTransport()

        assertEquals(0, server.requestCount)
        assertNull(store.registration)
        assertFalse(store.directEnabled)
    }

    @Test
    fun `reconcile does not arm a never-enabled phone`() = runBlocking {
        // NotificationPreferences.enabled defaults to true, so the guard
        // cannot key on it: nothing armed means nothing to reconcile.
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.FCM
        }
        val push = service(store, FakeDashboard())

        push.reconcileActiveTransport()

        assertEquals(0, server.requestCount)
        assertNull(store.registration)
        assertFalse(store.directEnabled)
    }

    @Test
    fun `reconcile to an unusable FCM disarms Direct`() = runBlocking {
        val store = InMemoryPushStore().apply {
            directEnabled = true
            transportPreference = PushTransportPreference.FCM
        }
        val push = service(store, FakeDashboard(), tokens = FakeToken(available = false))

        push.reconcileActiveTransport()

        assertFalse(store.directEnabled)
        assertNull(store.registration)
        assertFalse(push.isRegistered.value)
    }

    @Test
    fun `clearing the runtime config retires FCM first and re-arms Direct under AUTO`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            firebaseRuntimeConfig = fakeFirebaseConfig()
            registration = RelayRegistration(relayUrl(), installation, credential, "fcm:token-1", NotificationPreferences())
        }
        var configPresentAtDelete: Boolean? = null
        val token = FakeToken().apply {
            availableProvider = { store.firebaseRuntimeConfig != null }
            onDelete = { configPresentAtDelete = store.firebaseRuntimeConfig != null }
        }
        val directStates = mutableListOf<Boolean>()
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            onDirectStateChanged = { directStates += it },
        )
        assertEquals(ActivePushTransport.FCM, push.activeTransport())
        assertTrue(push.isRegistered.value)

        assertTrue(push.clearFirebaseRuntimeConfig())

        val recorded = server.takeRequest()
        assertEquals("DELETE", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        // The token was forgotten while its Firebase app still existed.
        assertEquals(true, configPresentAtDelete)
        assertEquals(1, token.deleteCalls)
        assertNull(store.firebaseRuntimeConfig)
        assertNull(store.registration)
        assertTrue(store.directEnabled)
        assertEquals(listOf(true), directStates)
        assertTrue(push.isRegistered.value)
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())
    }

    @Test
    fun `clearing the runtime config under explicit FCM retires without arming Direct`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.FCM
            firebaseRuntimeConfig = fakeFirebaseConfig()
            registration = RelayRegistration(relayUrl(), installation, credential, "fcm:token-1", NotificationPreferences())
        }
        val token = FakeToken().apply {
            availableProvider = { store.firebaseRuntimeConfig != null }
        }
        val push = service(store, FakeDashboard(), tokens = token)
        assertTrue(push.isRegistered.value)

        assertTrue(push.clearFirebaseRuntimeConfig())

        assertEquals("DELETE", server.takeRequest().method)
        assertEquals(1, token.deleteCalls)
        assertNull(store.firebaseRuntimeConfig)
        assertNull(store.registration)
        assertFalse(store.directEnabled)
        assertFalse(push.isRegistered.value)
        assertEquals(ActivePushTransport.FCM, push.activeTransport())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `clearing the relay URL re-arms Direct and retires the FCM registration`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            registration = RelayRegistration(relayUrl(), installation, credential, "fcm:token-1", NotificationPreferences())
        }
        val token = FakeToken()
        val directStates = mutableListOf<Boolean>()
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            onDirectStateChanged = { directStates += it },
        )
        assertEquals(ActivePushTransport.FCM, push.activeTransport())

        push.setRelayUrl("")
        push.reconcileActiveTransport()

        val recorded = server.takeRequest()
        assertEquals("DELETE", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        assertNull(store.registration)
        assertEquals(1, token.deleteCalls)
        assertTrue(store.directEnabled)
        assertEquals(listOf(true), directStates)
        assertTrue(push.isRegistered.value)
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())
    }

    @Test
    fun `reconcile replaces a UnifiedPush registration at the same relay with FCM`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-1"},"credential":"inst-1.secret"}"""),
        )
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.FCM
            directEnabled = true
            registration = RelayRegistration(
                relayUrl(), installation, credential, "https://ntfy.sh/up-topic-1", NotificationPreferences(),
            )
        }
        val push = service(store, FakeDashboard(), tokens = FakeToken("fcm:token-1"))

        push.reconcileActiveTransport()

        assertEquals("DELETE", server.takeRequest().method)
        val recorded = server.takeRequest()
        assertEquals("/v1/installations", recorded.path)
        assertEquals(
            "fcm:token-1",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content,
        )
        assertEquals("fcm:token-1", store.registration?.deviceToken)
        assertFalse(store.directEnabled)
    }

    @Test
    fun `tokenRefreshed updates a retained relay registration while DIRECT is preferred`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val store = store().apply {
            transportPreference = PushTransportPreference.DIRECT
            directEnabled = true
        }
        val push = service(store, FakeDashboard())

        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())
        assertEquals("fcm:token-1", store.registration?.deviceToken)

        // Switching the preferred transport to Direct arms polling but keeps
        // the relay registration (and its FCM listener): a token rotation
        // must still reach the relay or relay calls go to a stale token.
        push.tokenRefreshed("fcm:token-2")

        assertEquals("fcm:token-2", store.registration?.deviceToken)
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/v1/installations/inst-1", req.path)
    }

    @Test
    fun `reconcileFcmToken sends a drifted token to the relay`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        // The registration still holds the old token; this phone's current
        // token moved on (its relay update failed when it rotated).
        val store = store()
        val push = service(store, FakeDashboard(), tokens = FakeToken("fcm:token-2"))

        push.reconcileFcmToken()

        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/v1/installations/inst-1", req.path)
        assertEquals("fcm:token-2", Json.parseToJsonElement(req.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content)
        assertEquals("fcm:token-2", store.registration?.deviceToken)
    }

    @Test
    fun `reconcileFcmToken does nothing when there is nothing drifted to send`() = runBlocking {
        // The current token already matches the registration.
        val matching = store()
        service(matching, FakeDashboard(), tokens = FakeToken("fcm:token-1")).reconcileFcmToken()
        assertEquals(0, server.requestCount)
        assertEquals("fcm:token-1", matching.registration?.deviceToken)

        // There is no registration to drift.
        val unregistered = InMemoryPushStore().apply { relayUrl = relayUrl() }
        service(unregistered, FakeDashboard(), tokens = FakeToken("fcm:token-2")).reconcileFcmToken()
        assertEquals(0, server.requestCount)
        assertNull(unregistered.registration)

        // FCM is unavailable in this build, so no token can be read at all.
        val unavailable = store()
        service(unavailable, FakeDashboard(), tokens = FakeToken("fcm:token-2", available = false)).reconcileFcmToken()
        assertEquals(0, server.requestCount)
        assertEquals("fcm:token-1", unavailable.registration?.deviceToken)

        // The registration holds a UnifiedPush endpoint, not an FCM token.
        val unifiedPush = store().apply {
            registration = RelayRegistration(relayUrl(), installation, credential, "https://ntfy.sh/up-topic-1", NotificationPreferences())
        }
        service(unifiedPush, FakeDashboard(), tokens = FakeToken("fcm:token-2")).reconcileFcmToken()
        assertEquals(0, server.requestCount)
        assertEquals("https://ntfy.sh/up-topic-1", unifiedPush.registration?.deviceToken)
    }

    @Test
    fun `reconcileFcmToken clears the registration when the relay forgot it`() = runBlocking {
        // RelayClient.update answers false on a 401, and tokenRefreshed then
        // drops the registration instead of keeping a stale one.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        val store = store()
        val push = service(store, FakeDashboard(), tokens = FakeToken("fcm:token-2"))

        push.reconcileFcmToken()

        assertEquals("PUT", server.takeRequest().method)
        assertNull(store.registration)
        assertFalse(push.isRegistered.value)
    }

    @Test
    fun `rotateE2EKey posts to e2e rotate, retires previous key, and records timestamp`() = runBlocking {
        val store = store()
        val oldKey = NotificationE2E.KeyRecord(
            kid = "c".repeat(32),
            secret = ByteArray(32) { 1 },
            installationId = installation,
            gatewayId = "gw-1",
            dashboardId = null,
            profile = "work",
            createdAt = now - 5_000,
        )
        store.saveKey(oldKey)
        val dashboard = FakeDashboard()
        val push = service(store, dashboard)

        assertTrue(push.rotateE2EKeys("work"))

        val rotateCall = dashboard.calls.first { it.path == "/api/plugins/conduit_push/e2e/rotate" }
        assertEquals("POST", rotateCall.method)
        assertEquals(oldKey.kid, rotateCall.body!!["previous_kid"]!!.jsonPrimitive.content)
        assertEquals(now, store.e2eRotatedAtMs)
        val records = store.keyRecords()
        assertEquals(2, records.size)
        assertEquals(now, records.first { it.kid == oldKey.kid }.retiredAt)
        val snapshot = push.e2eStatus()
        assertTrue(snapshot.hasKeys)
        assertEquals(1, snapshot.activeKeyCount)
        assertEquals(now, snapshot.lastRotatedAtMs)
    }

    @Test
    fun `rotateE2EKey degrades gracefully when older plugin returns 404`() = runBlocking {
        val store = store()
        store.saveKey(
            NotificationE2E.KeyRecord(
                kid = "d".repeat(32),
                secret = ByteArray(32) { 2 },
                installationId = installation,
                gatewayId = "gw-1",
                dashboardId = null,
                profile = "work",
                createdAt = now - 5_000,
            ),
        )
        val dashboard = FakeDashboard().apply {
            rotateHandler = { throw DashboardHttpException(404, "Not found") }
            provision = { throw DashboardHttpException(404, "Not found") }
        }
        val push = service(store, dashboard)

        assertFalse(push.rotateE2EKey("work"))
        assertNull(store.e2eRotatedAtMs)
    }

    @Test
    fun `setMainGateway, removePairing, and fetchWaiting call plugin routes and degrade on 404`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = store()
        store.saveKey(
            NotificationE2E.KeyRecord(
                kid = "e".repeat(32),
                secret = ByteArray(32) { 3 },
                installationId = installation,
                gatewayId = "gw-1",
                dashboardId = null,
                profile = "work",
                createdAt = now - 1_000,
            ),
        )
        val dashboard = FakeDashboard().apply {
            status = statusFor(devices = listOf(device(installation, "Pixel Test", false), device("other", "iPhone", true)))
            waitingHandler = {
                obj(
                    "waiting" to JsonArray(listOf(obj("id" to str("w1"), "kind" to str("approval")))),
                    "questions" to JsonArray(listOf(obj("id" to str("q1"), "status" to str("open")))),
                )
            }
        }
        val push = service(store, dashboard)
        push.status("work")

        assertEquals(2, push.pairedGatewaysSnapshot().size)
        assertTrue(push.setMainGateway("work", "gw-$installation", installation))
        assertTrue(store.isMainGateway)
        assertTrue(push.pairedGatewaysSnapshot().first { it.gatewayId == "gw-$installation" }.isMain)

        val waiting = push.fetchWaiting("work")
        assertTrue(waiting.supported)
        assertEquals(1, waiting.waitingCount)
        assertEquals(1, waiting.questionsCount)

        assertTrue(push.removeGatewayPairing("work", "gw-1", installation))
        assertTrue(store.keyRecords().none { it.gatewayId == "gw-1" })
        val deleteGwReq = server.takeRequest()
        assertEquals("DELETE", deleteGwReq.method)
        assertEquals("/v1/installations/inst-1/gateways/gw-1", deleteGwReq.path)

        // Older host 404 degrades gracefully without throwing.
        dashboard.pairMainHandler = { throw DashboardHttpException(404, "Not found") }
        dashboard.pairRemoveHandler = { throw DashboardHttpException(404, "Not found") }
        dashboard.waitingHandler = { throw DashboardHttpException(404, "Not found") }
        assertFalse(push.setMainGateway("work", "gw-other"))
        assertFalse(push.removePairing("work", "gw-other"))
        val unsupportedWaiting = push.fetchWaiting("work")
        assertFalse(unsupportedWaiting.supported)
        assertEquals(0, unsupportedWaiting.waitingCount)
    }

    @Test
    fun `UnifiedPush distributor selection and endpoint callback register with relay`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-up"},"credential":"inst-up.secret"}"""),
        )
        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.UNIFIED_PUSH
        }
        val up = FakeUnifiedPush()
        var testNotifCalled = false
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = FakeToken(available = false),
            unifiedPush = up,
            onSendLocalTestNotification = {
                testNotifCalled = true
                true
            },
        )

        assertEquals(1, push.availableUnifiedPushDistributors().size)
        assertTrue(push.selectUnifiedPushDistributor("io.heckel.ntfy"))
        assertEquals(listOf("io.heckel.ntfy"), up.registered)
        assertEquals(ActivePushTransport.UNIFIED_PUSH, push.activeTransport())

        push.onUnifiedPushEndpoint("https://ntfy.sh/up-topic-1")
        val req = server.takeRequest()
        assertEquals("/v1/installations", req.path)
        val reqBody = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("unifiedpush", reqBody["platform"]!!.jsonPrimitive.content)
        assertEquals("https://ntfy.sh/up-topic-1", reqBody["endpoint"]!!.jsonPrimitive.content)
        assertEquals("inst-up", store.registration?.installationId)

        assertTrue(push.sendLocalTestNotification())
        assertTrue(testNotifCalled)

        // Background FCM token refresh must NOT overwrite an active UnifiedPush registration.
        push.tokenRefreshed("fcm:stray-token")
        assertEquals(1, server.requestCount)
        assertEquals("https://ntfy.sh/up-topic-1", store.registration?.deviceToken)

        // Clearing distributor also clears unifiedPushToken so exported receiver fails closed.
        store.unifiedPushToken = "tok-123"
        assertTrue(push.selectUnifiedPushDistributor(null))
        assertNull(store.unifiedPushToken)
        assertNull(store.unifiedPushDistributor)
    }

    @Test
    fun `AUTO with UnifiedPush endpoint keeps Direct active until relay is configured, then disarms Direct cleanly`() = runBlocking {
        val store = InMemoryPushStore().apply {
            transportPreference = PushTransportPreference.AUTO
            unifiedPushDistributor = "io.heckel.ntfy"
            unifiedPushEndpoint = "https://ntfy.sh/up-auto"
            directEnabled = true
        }
        val directEvents = mutableListOf<Boolean>()
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = FakeToken(available = false),
            unifiedPush = FakeUnifiedPush(),
            onDirectStateChanged = { directEvents += it },
        )

        assertEquals(ActivePushTransport.UNIFIED_PUSH, push.activeTransport())
        assertTrue(push.isRegistered.value)

        // Without a relay URL, enabling UnifiedPush keeps Direct Connection active as fallback.
        push.enable()
        assertTrue(store.directEnabled)
        assertTrue(push.isRegistered.value)

        // Once a relay URL is configured, enabling registers the endpoint and disarms Direct cleanly.
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"installation":{"id":"inst-up-auto"},"credential":"inst-up-auto.secret"}"""))
        push.setRelayUrl(server.url("").toString().trimEnd('/'))
        push.enable()
        assertFalse(store.directEnabled)
        assertEquals(listOf(false), directEvents)
        assertTrue(push.isRegistered.value)
    }

    @Test
    fun `an update the relay forgot remakes the registration`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"installation":{"id":"inst-2"},"credential":"inst-2.secret"}"""))
        val store = store()
        val push = service(store, FakeDashboard())

        push.enable()

        assertEquals("PUT", server.takeRequest().method)
        assertEquals("POST", server.takeRequest().method)
        assertEquals("inst-2", store.registration?.installationId)
    }

    @Test
    fun `disable removes the registration and forgets the token`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = store()
        val token = FakeToken()
        val push = service(store, FakeDashboard(), tokens = token)

        push.disable()

        val recorded = server.takeRequest()
        assertEquals("DELETE", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        assertNull(store.registration)
        assertFalse(push.isRegistered.value)
        assertTrue(token.deleted)
    }

    @Test
    fun `disarming Direct clears persisted reply cursors across every disable path`() = runBlocking {
        val store = store().apply {
            transportPreference = PushTransportPreference.DIRECT
            directEnabled = true
            directReplyCursors = mapOf("https://host|default" to 1234.5)
        }
        val push = service(store, FakeDashboard(), tokens = FakeToken(available = true))

        // Switching transport away from Direct while registered clears persisted cursors.
        push.setTransportPreference(PushTransportPreference.FCM)
        assertFalse(store.directEnabled)
        assertTrue(store.directReplyCursors.isEmpty())

        // Turning Direct off directly clears persisted cursors.
        store.directEnabled = true
        store.directReplyCursors = mapOf("https://host|default" to 2345.5)
        push.setDirectEnabled(false)
        assertTrue(store.directReplyCursors.isEmpty())

        // Full disable() clears persisted cursors.
        server.enqueue(MockResponse().setResponseCode(204))
        store.directEnabled = true
        store.directReplyCursors = mapOf("https://host|default" to 3456.5)
        push.disable()
        assertTrue(store.directReplyCursors.isEmpty())
    }

    @Test
    fun `disable sets enabled=false, clears unifiedPushToken, stores endpoint without re-registering, and pair or enable re-enables preferences`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = store().apply {
            transportPreference = PushTransportPreference.UNIFIED_PUSH
            unifiedPushDistributor = "io.heckel.ntfy"
            unifiedPushEndpoint = "https://ntfy.sh/up-old"
            unifiedPushToken = "tok-secret"
        }
        val push = service(store, FakeDashboard(), tokens = FakeToken(available = false), unifiedPush = FakeUnifiedPush())

        push.disable()
        assertEquals("DELETE", server.takeRequest().method)
        assertFalse(store.notificationPreferences.enabled)
        assertNull(store.unifiedPushToken)
        assertNull(store.unifiedPushEndpoint)
        assertFalse(push.isRegistered.value)

        // Picking a distributor while disabled records the endpoint for UI visibility,
        // but must NOT register on the relay or flip notifications back ON.
        val countBefore = server.requestCount
        push.onUnifiedPushEndpoint("https://ntfy.sh/up-ready")
        assertEquals(countBefore, server.requestCount)
        assertNull(store.registration)
        assertEquals("https://ntfy.sh/up-ready", store.unifiedPushEndpoint)
        assertFalse(push.isRegistered.value)

        // Re-enabling Direct via pair() after disable() must restore notificationPreferences.enabled = true.
        store.transportPreference = PushTransportPreference.DIRECT
        push.pair("default")
        assertTrue(store.directEnabled)
        assertTrue(store.notificationPreferences.enabled)

        // Updating an existing relay registration on enable() must sync updated local preferences.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"id":"inst-1"}}"""))
        store.transportPreference = PushTransportPreference.FCM
        store.registration = RelayRegistration(
            relayUrl = relayUrl(),
            installationId = "inst-1",
            credential = "inst-1.sec",
            deviceToken = "fcm:token-1",
            preferences = NotificationPreferences(pulse = true, calls = true),
        )
        store.notificationPreferences = NotificationPreferences(pulse = false, calls = false)
        val fcmPush = service(store, FakeDashboard(), tokens = FakeToken(available = true))
        fcmPush.enable()
        val syncReq = server.takeRequest()
        assertEquals("PUT", syncReq.method)
        val syncedPrefs = Json.parseToJsonElement(syncReq.body.readUtf8()).jsonObject["preferences"]!!.jsonObject
        assertEquals(false, syncedPrefs["pulse"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, syncedPrefs["call_requested"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `UnifiedPush registration supports token-proof challenge and keeps endpoint type on preference updates`() = runBlocking {
        val nonce = "A".repeat(43)
        // 1. Initial POST /v1/installations -> 403 token_proof_required
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        // 2. POST /v1/token-challenges -> 202
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"challenge_sent":true}"""))
        // 3. Retry POST /v1/installations with token_proof -> 201
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"installation":{"id":"inst-up-proof"},"credential":"inst-up-proof.sec"}"""))
        // 4. Preference update while transport preference is switched to DIRECT -> still sends platform=unifiedpush + endpoint!
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"id":"inst-up-proof"}}"""))

        val store = InMemoryPushStore().apply {
            relayUrl = relayUrl()
            transportPreference = PushTransportPreference.UNIFIED_PUSH
            unifiedPushDistributor = "io.heckel.ntfy"
            // Pre-configured per-type preference must be preserved on registration.
            notificationPreferences = NotificationPreferences(pulse = false, calls = false)
        }
        val push = service(store, FakeDashboard(), tokens = FakeToken(available = false), unifiedPush = FakeUnifiedPush())

        coroutineScope {
            val regJob = launch(Dispatchers.IO) {
                push.onUnifiedPushEndpoint("https://ntfy.sh/up-proven")
            }
            // Wait for /v1/token-challenges to arrive, then deliver the challenge nonce.
            val req1 = server.takeRequest()
            assertEquals("/v1/installations", req1.path)
            val req2 = server.takeRequest()
            assertEquals("/v1/token-challenges", req2.path)
            val chBody = Json.parseToJsonElement(req2.body.readUtf8()).jsonObject
            assertEquals("unifiedpush", chBody["platform"]!!.jsonPrimitive.content)
            assertEquals("https://ntfy.sh/up-proven", chBody["endpoint"]!!.jsonPrimitive.content)
            assertNotNull(store.unifiedPushWebPushKeys)
            assertEquals(
                store.unifiedPushWebPushKeys!!.p256dh,
                chBody["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content,
            )
            assertEquals(
                store.unifiedPushWebPushKeys!!.auth,
                chBody["webpush_keys"]!!.jsonObject["auth"]!!.jsonPrimitive.content,
            )
            assertTrue(push.onTokenChallenge(nonce))
            regJob.join()
        }

        val req3 = server.takeRequest()
        val regBody = Json.parseToJsonElement(req3.body.readUtf8()).jsonObject
        assertEquals(nonce, regBody["token_proof"]!!.jsonPrimitive.content)
        assertEquals(
            store.unifiedPushWebPushKeys!!.p256dh,
            regBody["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content,
        )
        val sentPrefs = regBody["preferences"]!!.jsonObject
        assertEquals(false, sentPrefs["pulse"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, sentPrefs["call_requested"]!!.jsonPrimitive.content.toBoolean())

        // Even after switching preference to DIRECT or clearing unifiedPushEndpoint, preference updates
        // and FCM tokenRefreshed recognize the HTTPS UnifiedPush endpoint properly.
        store.transportPreference = PushTransportPreference.DIRECT
        store.unifiedPushEndpoint = null
        push.setNotificationPreferences(NotificationPreferences(pulse = true))
        val req4 = server.takeRequest()
        val updBody = Json.parseToJsonElement(req4.body.readUtf8()).jsonObject
        assertEquals("unifiedpush", updBody["platform"]!!.jsonPrimitive.content)
        assertEquals("https://ntfy.sh/up-proven", updBody["endpoint"]!!.jsonPrimitive.content)
        assertEquals(
            store.unifiedPushWebPushKeys!!.p256dh,
            updBody["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content,
        )

        // Stray FCM token refresh must NOT overwrite the UnifiedPush registration even when unifiedPushEndpoint is null.
        val countBeforeRefresh = server.requestCount
        push.tokenRefreshed("fcm:stray-after-unreg")
        assertEquals(countBeforeRefresh, server.requestCount)
    }

    @Test
    fun `onUnifiedPushRegistrationFailed clears token only when no endpoint is stored yet`() {
        val store = InMemoryPushStore().apply {
            unifiedPushDistributor = "org.unifiedpush.distributor.sunup"
            unifiedPushToken = "tok-pending"
            unifiedPushEndpoint = null
        }
        val push = service(store, FakeDashboard(), tokens = FakeToken(available = false), unifiedPush = FakeUnifiedPush())

        push.onUnifiedPushRegistrationFailed("NETWORK")
        assertNull(store.unifiedPushToken)

        // Once an endpoint is stored, REGISTRATION_FAILED must be ignored and keep the active token.
        store.unifiedPushToken = "tok-active"
        store.unifiedPushEndpoint = "https://updates.push.services.mozilla.com/wpush/v1/live"
        push.onUnifiedPushRegistrationFailed("INTERNAL_ERROR")
        assertEquals("tok-active", store.unifiedPushToken)

        // UNREGISTERED clears both unifiedPushEndpoint and unifiedPushToken so stale broadcasts fail closed.
        push.onUnifiedPushUnregistered()
        assertNull(store.unifiedPushEndpoint)
        assertNull(store.unifiedPushToken)
        assertNull(push.unifiedPushEndpoint.value)
    }

    @Test
    fun `a failed token task wraps the cause and never reads the result`() {
        val cause = RuntimeException("play services unavailable")
        var readResult = false
        val failed = FirebaseMessagingToken.resolveTokenTask(false, cause) {
            readResult = true
            error("reading a failed task throws")
        }
        assertFalse(readResult)
        assertTrue(failed.isFailure)
        val failure = failed.exceptionOrNull()
        assertTrue(failure is PushException)
        assertTrue(failure!!.cause === cause)
        assertTrue(failure.message!!.contains("couldn't get this phone's notification token"))

        // A cancelled task (not successful, no exception) never reads either.
        val cancelled = FirebaseMessagingToken.resolveTokenTask(false, null) {
            readResult = true
            "fcm:token-1"
        }
        assertFalse(readResult)
        assertTrue(cancelled.exceptionOrNull() is PushException)
        assertNull(cancelled.exceptionOrNull()!!.cause)

        // An exception on an otherwise successful task is a failure too,
        // and its result is likewise never read.
        val withException = FirebaseMessagingToken.resolveTokenTask(true, cause) {
            readResult = true
            "fcm:token-1"
        }
        assertFalse(readResult)
        assertTrue(withException.exceptionOrNull() is PushException)
        assertTrue(withException.exceptionOrNull()!!.cause === cause)
    }

    @Test
    fun `a successful token task returns its token`() {
        val result = FirebaseMessagingToken.resolveTokenTask(true, null) { "fcm:token-1" }

        assertTrue(result.isSuccess)
        assertEquals("fcm:token-1", result.getOrNull())
    }

    @Test
    fun `a blank or missing token is a failure`() {
        for (token in listOf<String?>(null, "", "   ")) {
            val result = FirebaseMessagingToken.resolveTokenTask(true, null) { token }

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is PushException)
        }
    }

    @Test
    fun `a result that throws on a successful task is wrapped, not crashed`() {
        val cause = RuntimeException("result unavailable")
        val result = FirebaseMessagingToken.resolveTokenTask(true, null) { throw cause }

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(failure is PushException)
        assertTrue(failure!!.cause === cause)
    }

    // --- Built-in FCM relay & custom override ---

    @Test
    fun `built-in FCM relay resolves AUTO to FCM and registers automatically without stored relayUrl`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"installation":{"id":"inst-builtin"},"credential":"inst-builtin.secret"}"""),
        )
        val store = InMemoryPushStore()
        val token = FakeToken("fcm:baked-token", available = true, bakedConfig = true)
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            defaultRelayUrl = "${relayUrl()}/",
        )

        assertTrue(push.hasBuiltInFirebase())
        assertTrue(push.hasBuiltInFcmRelay())
        assertEquals(ActivePushTransport.FCM, push.activeTransport())
        assertEquals("", store.relayUrl)

        push.enable()

        val recorded = server.takeRequest()
        assertEquals("/v1/installations", recorded.path)
        assertEquals(relayUrl(), store.registration?.relayUrl)
        assertEquals("inst-builtin", store.registration?.installationId)
        assertEquals("", store.relayUrl)
        assertFalse(store.directEnabled)
        assertTrue(push.isRegistered.value)
    }

    @Test
    fun `built-in relay is FCM-only and never backs UnifiedPush without a custom relayUrl`() = runBlocking {
        val store = InMemoryPushStore().apply {
            transportPreference = PushTransportPreference.UNIFIED_PUSH
            unifiedPushDistributor = "io.heckel.ntfy"
            unifiedPushEndpoint = "https://ntfy.sh/up-topic-123"
        }
        val token = FakeToken("fcm:baked-token", available = true, bakedConfig = true)
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            unifiedPush = FakeUnifiedPush(),
            defaultRelayUrl = relayUrl(),
        )

        push.enable()

        assertEquals(0, server.requestCount)
        assertNull(store.registration)
        assertTrue(store.directEnabled)

        push.onUnifiedPushEndpoint("https://ntfy.sh/up-topic-456")
        assertEquals(0, server.requestCount)
        assertNull(store.registration)
    }

    @Test
    fun `saving custom firebase config without custom relay retires built-in FCM and falls back to Direct`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val store = InMemoryPushStore().apply {
            registration = RelayRegistration(relayUrl(), installation, credential, "fcm:baked-token", NotificationPreferences())
        }
        var tokenAtDelete: String? = null
        val token = FakeToken("fcm:baked-token", available = true, bakedConfig = true).apply {
            onDelete = {
                // Old token must be deleted before the custom Firebase config replaces the baked one.
                if (store.firebaseRuntimeConfig == null) tokenAtDelete = "baked"
            }
        }
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            defaultRelayUrl = relayUrl(),
        )
        assertEquals(ActivePushTransport.FCM, push.activeTransport())

        assertTrue(push.saveFirebaseRuntimeConfig(fakeFirebaseConfig()))
        assertEquals("DELETE", server.takeRequest().method)
        assertEquals("baked", tokenAtDelete)
        assertEquals(1, token.deleteCalls)
        assertNull(store.registration)
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())
        assertTrue(store.directEnabled)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `clearing when already on built-in FCM leaves healthy registration untouched`() = runBlocking {
        val store = InMemoryPushStore().apply {
            registration = RelayRegistration(relayUrl(), installation, credential, "fcm:baked-token", NotificationPreferences())
        }
        val token = FakeToken("fcm:baked-token", available = true, bakedConfig = true)
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            defaultRelayUrl = relayUrl(),
        )

        assertTrue(push.clearFirebaseRuntimeConfig())
        assertEquals(0, server.requestCount)
        assertEquals(0, token.deleteCalls)
        assertEquals(installation, store.registration?.installationId)
        assertEquals(ActivePushTransport.FCM, push.activeTransport())
    }

    @Test
    fun `custom relay and custom firebase override built-in FCM and clearing reverts cleanly`() = runBlocking {
        val customServer = MockWebServer()
        customServer.start()
        try {
            val customRelay = customServer.url("/").toString().trimEnd('/')
            customServer.enqueue(
                MockResponse().setResponseCode(201)
                    .setBody("""{"installation":{"id":"inst-custom"},"credential":"inst-custom.secret"}"""),
            )
            customServer.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(
                MockResponse().setResponseCode(201)
                    .setBody("""{"installation":{"id":"inst-reverted"},"credential":"inst-reverted.secret"}"""),
            )

            val store = InMemoryPushStore().apply {
                directEnabled = true
            }
            val token = FakeToken("fcm:custom-token", available = true, bakedConfig = true)
            val push = service(
                store = store,
                dashboard = FakeDashboard(),
                tokens = token,
                defaultRelayUrl = relayUrl(),
            )

            assertTrue(push.saveFirebaseRuntimeConfig(fakeFirebaseConfig()))
            push.setRelayUrl(customRelay)
            assertEquals(ActivePushTransport.FCM, push.activeTransport())
            push.reconcileActiveTransport()

            assertEquals(1, customServer.requestCount)
            assertEquals("/v1/installations", customServer.takeRequest().path)
            assertEquals(customRelay, store.registration?.relayUrl)
            assertEquals("inst-custom", store.registration?.installationId)

            // Clear custom relay and custom Firebase -> reverts to built-in FCM relay.
            push.setRelayUrl("")
            token.value = "fcm:baked-token"
            assertTrue(push.clearFirebaseRuntimeConfig())

            assertEquals("DELETE", customServer.takeRequest().method)
            assertEquals("/v1/installations", server.takeRequest().path)
            assertEquals(relayUrl(), store.registration?.relayUrl)
            assertEquals("inst-reverted", store.registration?.installationId)
            assertEquals(ActivePushTransport.FCM, push.activeTransport())
        } finally {
            runCatching { customServer.shutdown() }
        }
    }

    @Test
    fun `defaultRelayUrl is ignored when build has no baked Firebase config`() = runBlocking {
        val store = InMemoryPushStore()
        val token = FakeToken("fcm:none", available = false, bakedConfig = false)
        val push = service(
            store = store,
            dashboard = FakeDashboard(),
            tokens = token,
            defaultRelayUrl = relayUrl(),
        )

        assertFalse(push.hasBuiltInFirebase())
        assertFalse(push.hasBuiltInFcmRelay())
        assertEquals(ActivePushTransport.DIRECT, push.activeTransport())

        push.enable()
        assertEquals(0, server.requestCount)
        assertTrue(store.directEnabled)
    }
}
