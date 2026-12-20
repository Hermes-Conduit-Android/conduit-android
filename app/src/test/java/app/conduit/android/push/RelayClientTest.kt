package app.conduit.android.push

import app.conduit.android.data.AppStrings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The relay's HTTP API as the app calls it (`relay/src/server.mjs`). */
class RelayClientTest {

    private lateinit var server: MockWebServer
    private val httpClient = OkHttpClient()
    private val client = RelayClient(httpClient)

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        AppStrings.resolver = null
        runCatching { server.shutdown() }
        runCatching {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    private fun relayUrl(): String = server.url("/").toString().trimEnd('/')

    @Test
    fun `relay calls time out and refuse to follow redirects off https`() {
        val shared = OkHttpClient.Builder().readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val derived = RelayClient(shared).client

        assertEquals(RelayClient.CALL_TIMEOUT_SECONDS * 1000, derived.readTimeoutMillis.toLong())
        assertEquals(RelayClient.CALL_TIMEOUT_SECONDS * 1000, derived.callTimeoutMillis.toLong())
        assertFalse(derived.followSslRedirects)
        assertEquals(0, shared.readTimeoutMillis)
    }

    @Test
    fun `registration posts the app id, token and preferences`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"installation":{"id":"inst-1"},"credential":"inst-1.secret","relay_url":"https://relay.test"}""",
            ),
        )

        val registration = client.register(relayUrl(), "abc123:APA91bTOKEN", NotificationPreferences())

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/installations", recorded.path)
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(RelayClient.BUNDLE_ID, body["bundle_id"]!!.jsonPrimitive.content)
        assertEquals("abc123:APA91bTOKEN", body["device_token"]!!.jsonPrimitive.content)
        assertEquals("production", body["environment"]!!.jsonPrimitive.content)
        assertTrue(body["preferences"]!!.jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("inst-1", registration.installationId)
        assertEquals("inst-1.secret", registration.credential)
        assertEquals("https://relay.test", registration.relayUrl)
    }

    @Test
    fun `an update carries the bearer credential`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"voip":false}}"""))

        val accepted = client.update(relayUrl(), "inst-1", "inst-1.secret", "new-token", NotificationPreferences())

        assertTrue(accepted)
        val recorded = server.takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        assertEquals("Bearer inst-1.secret", recorded.getHeader("Authorization"))
        assertEquals(
            "new-token",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `an update the relay no longer knows says so instead of throwing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))

        assertFalse(client.update(relayUrl(), "inst-1", "inst-1.secret", "new-token", NotificationPreferences()))
    }

    @Test
    fun `disable deletes the installation`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        client.delete(relayUrl(), "inst-1", "inst-1.secret")

        val recorded = server.takeRequest()
        assertEquals("DELETE", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        assertEquals("Bearer inst-1.secret", recorded.getHeader("Authorization"))
    }

    @Test
    fun `a pairing code is bound to the saved dashboard`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"pairing_code":"ABCDE-FGHJK","expires_at":"2026-12-08T10:00:00Z"}"""),
        )

        val pairing = client.createPairing(
            relayUrl = relayUrl(),
            installationId = "inst-1",
            credential = "inst-1.secret",
            dashboardId = "11111111-2222-3333-4444-555555555555",
        )

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/installations/inst-1/pairings", recorded.path)
        assertEquals("Bearer inst-1.secret", recorded.getHeader("Authorization"))
        assertEquals(
            "11111111-2222-3333-4444-555555555555",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["dashboard_id"]!!.jsonPrimitive.content,
        )
        assertEquals("ABCDE-FGHJK", pairing.code)
        assertEquals("2026-12-08T10:00:00Z", pairing.expiresAt)
    }

    @Test
    fun `a credential is never sent over a plain transport`() = runBlocking {
        try {
            client.register("http://example.com", "token", NotificationPreferences())
            fail("registration should have been refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("HTTPS"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `loopback http is allowed, as iOS allows it for development`() {
        assertTrue(RelayClient.allowsCredentialTransport("http://127.0.0.1:9120".toHttpUrl()))
        assertFalse(RelayClient.allowsCredentialTransport("http://192.168.1.10:9120".toHttpUrl()))
        assertTrue(RelayClient.allowsCredentialTransport("https://relay.test".toHttpUrl()))
    }

    // 43 base64url chars, the relay's nonce shape (see TokenProofTest).
    private val proofNonce = "AbC123_-".repeat(5) + "AbC"

    private fun bodyOf(recorded: RecordedRequest) =
        Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject

    /**
     * Plays the relay+FCM side of token proof: a challenge request gets the
     * nonce delivered to [RelayClient.onTokenChallenge] (as
     * ConduitMessagingService routes it) and a 202; every other request takes
     * the next enqueued response. Deterministic, because the client opens its
     * waiter slot before sending the challenge request.
     */
    private fun deliveringChallenges() {
        server.dispatcher = object : QueueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/v1/token-challenges") {
                    client.onTokenChallenge(proofNonce)
                    MockResponse().setResponseCode(202).setBody("""{"challenge_sent":true,"expires_in":600}""")
                } else {
                    super.dispatch(request)
                }
        }
    }

    @Test
    fun `registration answers token_proof_required with a pushed challenge`() = runBlocking {
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"installation":{"id":"inst-1"},"credential":"inst-1.secret","relay_url":"https://relay.test"}""",
            ),
        )

        val registration = client.register(relayUrl(), "abc123:APA91bTOKEN", NotificationPreferences())
        assertEquals("inst-1", registration.installationId)

        val first = server.takeRequest()
        assertEquals("/v1/installations", first.path)
        assertFalse(bodyOf(first).containsKey("token_proof"))

        val challenge = server.takeRequest()
        assertEquals("POST", challenge.method)
        assertEquals("/v1/token-challenges", challenge.path)
        val asked = bodyOf(challenge)
        assertEquals(RelayClient.BUNDLE_ID, asked["bundle_id"]!!.jsonPrimitive.content)
        assertEquals("production", asked["environment"]!!.jsonPrimitive.content)
        assertEquals("abc123:APA91bTOKEN", asked["device_token"]!!.jsonPrimitive.content)
        assertFalse(asked.containsKey("token_proof"))

        val proved = server.takeRequest()
        assertEquals("/v1/installations", proved.path)
        val resent = bodyOf(proved)
        // The proof is the pushed nonce itself, verbatim (relay `token_proof`).
        assertEquals(proofNonce, resent["token_proof"]!!.jsonPrimitive.content)
        assertEquals("abc123:APA91bTOKEN", resent["device_token"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a token change answers token_proof_required the same way`() = runBlocking {
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"voip":false}}"""))

        assertTrue(client.update(relayUrl(), "inst-1", "inst-1.secret", "new-token", NotificationPreferences()))

        val first = server.takeRequest()
        assertEquals("PUT", first.method)
        assertFalse(bodyOf(first).containsKey("token_proof"))

        val challenge = server.takeRequest()
        assertEquals("/v1/token-challenges", challenge.path)
        assertEquals("new-token", bodyOf(challenge)["device_token"]!!.jsonPrimitive.content)

        val proved = server.takeRequest()
        assertEquals("PUT", proved.method)
        assertEquals("Bearer inst-1.secret", proved.getHeader("Authorization"))
        assertEquals(proofNonce, bodyOf(proved)["token_proof"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a proof that never arrives fails kindly instead of waiting forever`() = runBlocking {
        val impatient = RelayClient(OkHttpClient(), tokenProofTimeoutMs = 200)
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"challenge_sent":true,"expires_in":600}"""))

        try {
            impatient.register(relayUrl(), "token", NotificationPreferences())
            fail("registration should have been refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("proof"))
            assertFalse(e.message!!.contains("RELAY_TOKEN_PROOF"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a refused proof keeps words a person can act on`() = runBlocking {
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_invalid"}"""))

        try {
            client.register(relayUrl(), "token", NotificationPreferences())
            fail("registration should have been refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("registration proof"))
            assertFalse(e.message!!.contains("RELAY_TOKEN_PROOF"))
        }
    }

    @Test
    fun `relay errors localize through AppStrings`() = runBlocking {
        val translations = mapOf(
            "The push relay's address isn't a URL Conduit can use." to "L10N_BAD_URL",
            "The push relay must use HTTPS (or this phone's own loopback address)." to "L10N_HTTPS",
            "The push relay no longer knows this phone. Turn notifications off and on again." to "L10N_401",
            "This relay sends to another app, not Conduit. Check the relay's app id." to "L10N_INVALID_TOPIC",
            "The push relay refused this phone's notification token. Turn notifications off and on again." to "L10N_INVALID_TOKEN",
            "The push relay wants registration proof Conduit couldn't complete. Turn notifications off and on again, then try again." to "L10N_PROOF_REQUIRED",
            "The push relay refused this phone's registration proof. Turn notifications off and on again, then try again." to "L10N_PROOF_INVALID",
            "The push relay is full. Try again later, or raise the relay's limit." to "L10N_LIMIT",
            "The push relay is busy right now. Wait a moment, then try again." to "L10N_429",
            "The push relay refused this request (%s)." to "L10N_400_CODE:%s",
            "The push relay refused this request." to "L10N_400",
            "The push relay had a problem. Check the relay's logs, then try again." to "L10N_5XX",
            "The push relay didn't accept this request (%s)." to "L10N_OTHER_CODE:%s",
            "The push relay didn't accept this request." to "L10N_OTHER",
            "The push relay's answer wasn't one Conduit understands." to "L10N_MALFORMED",
            "The push relay sent a registration proof to this phone, but it didn't arrive. Check this device's network connection, then try again." to "L10N_PROOF_TIMEOUT",
            "Conduit couldn't reach the push relay. Check this device's network connection, then try again." to "L10N_UNREACHABLE",
        )
        AppStrings.resolver = { key -> translations[key] }

        suspend fun captureError(block: suspend () -> Unit): String {
            return try {
                block()
                fail("expected PushException")
                ""
            } catch (e: PushException) {
                e.message!!
            }
        }

        assertEquals("L10N_BAD_URL", captureError { client.register("not a url", "tok", NotificationPreferences()) })
        assertEquals("L10N_HTTPS", captureError { client.register("http://example.com", "tok", NotificationPreferences()) })

        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"not_installation":true}"""))
        assertEquals("L10N_MALFORMED", captureError { client.register(relayUrl(), "tok", NotificationPreferences()) })

        val statusCases = listOf(
            401 to "{}" to "L10N_401",
            400 to """{"error":"invalid_topic"}""" to "L10N_INVALID_TOPIC",
            400 to """{"error":"invalid_device_token"}""" to "L10N_INVALID_TOKEN",
            403 to """{"error":"token_proof_invalid"}""" to "L10N_PROOF_INVALID",
            403 to """{"error":"installation_limit_reached"}""" to "L10N_LIMIT",
            429 to "{}" to "L10N_429",
            400 to """{"error":"bad_field"}""" to "L10N_400_CODE:bad_field",
            400 to "{}" to "L10N_400",
            503 to "{}" to "L10N_5XX",
            418 to """{"error":"teapot"}""" to "L10N_OTHER_CODE:teapot",
            418 to "{}" to "L10N_OTHER",
        )
        for ((responseSpec, expected) in statusCases) {
            val (code, body) = responseSpec
            server.enqueue(MockResponse().setResponseCode(code).setBody(body))
            assertEquals(expected, captureError { client.register(relayUrl(), "tok", NotificationPreferences()) })
        }

        // token_proof_required on a follow-up (e.g. createPairing) hits messageFor directly
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        assertEquals("L10N_PROOF_REQUIRED", captureError {
            client.createPairing(relayUrl(), "inst-1", "secret", "dash-1")
        })

        // token proof timeout
        val impatient = RelayClient(OkHttpClient(), tokenProofTimeoutMs = 100)
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"challenge_sent":true}"""))
        assertEquals("L10N_PROOF_TIMEOUT", captureError {
            impatient.register(relayUrl(), "tok", NotificationPreferences())
        })

        // IOException unreachable
        val closedUrl = relayUrl()
        server.shutdown()
        assertEquals("L10N_UNREACHABLE", captureError {
            client.register(closedUrl, "tok", NotificationPreferences())
        })
    }

    @Test
    fun `UnifiedPush registerEndpoint, updateEndpoint, and token-challenges send webpush_keys`() = runBlocking {
        val keys = WebPushCrypto.generateKeyPair().publicKeys()
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"installation":{"id":"inst-up-1"},"credential":"inst-up-1.secret","relay_url":"https://relay.test"}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"id":"inst-up-1"}}"""))

        val created = client.registerEndpoint(
            relayUrl = relayUrl(),
            endpoint = "https://updates.push.services.mozilla.com/wpush/v1/abc",
            preferences = NotificationPreferences(),
            webPushKeys = keys,
        )
        assertEquals("inst-up-1", created.installationId)

        val firstReg = bodyOf(server.takeRequest())
        assertEquals(keys.p256dh, firstReg["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content)
        assertEquals(keys.auth, firstReg["webpush_keys"]!!.jsonObject["auth"]!!.jsonPrimitive.content)

        val challengeReq = bodyOf(server.takeRequest())
        assertEquals("unifiedpush", challengeReq["platform"]!!.jsonPrimitive.content)
        assertEquals(keys.p256dh, challengeReq["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content)
        assertEquals(keys.auth, challengeReq["webpush_keys"]!!.jsonObject["auth"]!!.jsonPrimitive.content)

        val provenReg = bodyOf(server.takeRequest())
        assertEquals(proofNonce, provenReg["token_proof"]!!.jsonPrimitive.content)
        assertEquals(keys.p256dh, provenReg["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content)

        assertTrue(
            client.updateEndpoint(
                relayUrl = relayUrl(),
                installationId = "inst-up-1",
                credential = "inst-up-1.secret",
                endpoint = "https://updates.push.services.mozilla.com/wpush/v1/def",
                preferences = NotificationPreferences(),
                webPushKeys = keys,
            ),
        )
        val updateReq = bodyOf(server.takeRequest())
        assertEquals(keys.p256dh, updateReq["webpush_keys"]!!.jsonObject["p256dh"]!!.jsonPrimitive.content)
        assertEquals(keys.auth, updateReq["webpush_keys"]!!.jsonObject["auth"]!!.jsonPrimitive.content)
    }

}
