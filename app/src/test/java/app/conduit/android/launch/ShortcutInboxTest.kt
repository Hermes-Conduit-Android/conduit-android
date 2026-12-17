package app.conduit.android.launch

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.ChaCha20Poly1305
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZoneId

private const val NOW = 1_760_400_000_000L

private fun hostDerive(
    hostPrivate: ByteArray,
    devicePublic: ByteArray,
    hostPublic: ByteArray,
    deviceId: String,
    purpose: String,
): ByteArray {
    val shared = X25519.computeSharedSecret(hostPrivate, devicePublic)
    val info = purpose.toByteArray() + "\n$deviceId\n".toByteArray() + devicePublic + hostPublic
    return Hkdf.computeHkdf("HmacSha256", shared, ShortcutInboxCrypto.SALT.toByteArray(), info, 32)
}

private fun sealAnswer(plain: String, key: ByteArray, kid: String, deviceId: String, requestId: String): JsonObject {
    val sealed = ChaCha20Poly1305(key).encrypt(
        plain.toByteArray(),
        ShortcutInboxCrypto.listAAD(kid, deviceId, requestId),
    )
    return JsonObject(
        mapOf(
            "nonce" to JsonPrimitive(NotificationE2E.base64Url(sealed.copyOfRange(0, 12))),
            "ct" to JsonPrimitive(NotificationE2E.base64Url(sealed.copyOfRange(12, sealed.size))),
        ),
    )
}

private class FakeHost {
    val hostPrivate = X25519.generatePrivateKey()
    val hostPublic = X25519.publicFromPrivate(hostPrivate)
    var hostKid: String? = null
    private var deviceId: String? = null
    var ingestKey: ByteArray? = null
    var answerKey: ByteArray? = null
    var keyPosts = 0
    var nextIngestError: DashboardHttpException? = null
    val batches = ArrayList<JsonObject>()
    val paths = ArrayList<String>()

    val request: ShortcutInboxRequest = { path, _, body ->
        paths += path
        when {
            path.contains("/status") -> buildJsonObject {
                putJsonObject("device") { hostKid?.let { put("kid", it) } }
            }
            path.endsWith("/key") -> {
                keyPosts++
                val b = body!!
                val id = b.jsonPrimitive("device_id")
                val pub = NotificationE2E.base64UrlDecoded(b.jsonPrimitive("public_key"))!!
                val kid = ShortcutInboxCrypto.keyId(pub, hostPublic)
                hostKid = kid
                deviceId = id
                ingestKey = hostDerive(hostPrivate, pub, hostPublic, id, ShortcutInboxCrypto.INGEST_INFO)
                answerKey = hostDerive(hostPrivate, pub, hostPublic, id, ShortcutInboxCrypto.ANSWER_INFO)
                buildJsonObject {
                    put("host_public_key", NotificationE2E.base64Url(hostPublic))
                    put("kid", kid)
                }
            }
            path.endsWith("/ingest") -> {
                val b = body!!
                nextIngestError?.let { error ->
                    nextIngestError = null
                    if (error.status == 409 && HostKeyConflict.isKeyLoss(error.detail)) {
                        hostKid = null
                        deviceId = null
                        ingestKey = null
                        answerKey = null
                    }
                    throw error
                }
                val kid = b.jsonPrimitive("kid")
                if (kid != hostKid || ingestKey == null) throw DashboardHttpException(409, "unknown_key")
                val nonce = NotificationE2E.base64UrlDecoded(b.jsonPrimitive("nonce"))!!
                val ct = NotificationE2E.base64UrlDecoded(b.jsonPrimitive("ct"))!!
                val id = b.jsonPrimitive("device_id")
                val batchId = b.jsonPrimitive("batch_id")
                val plain = ChaCha20Poly1305(ingestKey!!).decrypt(
                    nonce + ct,
                    ShortcutInboxCrypto.ingestAAD(kid, id, batchId),
                )
                batches += Json.parseToJsonElement(plain.toString(Charsets.UTF_8)) as JsonObject
                buildJsonObject { put("ok", true) }
            }
            else -> throw DashboardHttpException(404, "not found")
        }
    }
}

private fun JsonObject.jsonPrimitive(key: String): String = this[key]!!.jsonPrimitive.content

private fun ShortcutInboxQueue.requireDeviceId(): String = ensureDeviceId()!!

class ShortcutInboxTest {

    @Test
    fun `events trim, cap by unicode code points, and format their local time`() {
        val event = ShortcutEvent(
            id = "e1",
            kind = ShortcutEvent.Kind.Transaction,
            atEpochMs = NOW,
            source = "  Café Olimpico ",
            title = "   ",
            text = null,
            amount = "4,50 \$",
        )
        assertTrue(event.carriesSomething)
        assertFalse(ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = " \n ").carriesSomething)
        assertEquals("Café Olimpico", event.source)
        assertNull(event.title)

        val json = event.json(ZoneId.of("America/Toronto"))
        assertEquals("e1", json.jsonPrimitive("id"))
        assertEquals("transaction", json.jsonPrimitive("kind"))
        assertEquals("2025-10-13T20:00:00-04:00", json.jsonPrimitive("at"))
        assertEquals("Café Olimpico", json.jsonPrimitive("source"))
        assertEquals("4,50 \$", json.jsonPrimitive("amount"))
        assertNull(json["title"])
        assertNull(json["text"])
        assertEquals("2025-10-14T00:00:00Z", event.json(ZoneId.of("UTC")).jsonPrimitive("at"))

        val long = ShortcutEvent(
            kind = ShortcutEvent.Kind.Email,
            atEpochMs = NOW,
            title = "é".repeat(300),
            text = "👍🏽".repeat(3_000),
        )
        val longTitle = long.title!!
        val longText = long.text!!
        assertEquals(ShortcutEvent.MAX_TITLE, longTitle.codePointCount(0, longTitle.length))
        assertEquals(ShortcutEvent.MAX_TEXT, longText.codePointCount(0, longText.length))
        assertEquals("Capped on whole code points, never half a surrogate pair", 8_000, longText.length)

        val emoji = ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "😀".repeat(5_000))
        val emojiText = emoji.text!!
        assertEquals(4_000, emojiText.codePointCount(0, emojiText.length))
        assertEquals(8_000, emojiText.length)
        assertTrue(emojiText.last().isLowSurrogate())
    }

    @Test
    fun `sign-in codes and magic links are filtered while ordinary amounts are not`() {
        val cases: List<Pair<String, Boolean>> = listOf(
            "Your verification code is 482913" to true,
            "Votre code de vérification est 123456" to true,
            "Code de sécurité 123456" to true,
            "CODE DE SÉCURITÉ: 482913" to true,
            "CODE DE VÉRIFICATION 123456" to true,
            "MOT DE PASSE À USAGE UNIQUE 123456" to true,
            "Your Uber code: 4821" to true,
            "Tap to sign in: https://example.com/magic?t=abc" to true,
            "Your code AB12-CD34" to true,
            "Your code 123-456" to true,
            "Your code 12345678" to true,
            "Order 123456 shipped" to false,
            "Can you pick up milk on the way home?" to false,
            "Security alert: a charge of \$45.20 on card 4821 looks unusual" to false,
            "Your code 123456789" to false,
            "Confirm with https://example.com" to true,
        )
        for ((text, code) in cases) assertEquals(text, code, ShortcutEventFilter.looksLikeCode(text))
        assertFalse(ShortcutEventFilter.looksLikeCode("\$12.50"))
        assertFalse(ShortcutEventFilter.looksLikeCode("€9.99"))
        assertFalse(ShortcutEventFilter.looksLikeCode("Café Olimpico", "4,50 \$"))

        val event = ShortcutEvent(
            kind = ShortcutEvent.Kind.Message,
            atEpochMs = NOW,
            source = "Bank",
            title = "Your code is",
            text = "991204",
        )
        assertTrue("Title and text are read together", ShortcutEventFilter.looksLikeCode(event))
        assertTrue(
            "A code in From stays on the phone",
            ShortcutEventFilter.looksLikeCode(
                ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, source = "Your verification code is 482913", text = "Hello"),
            ),
        )
        assertTrue(
            "A sign-in link in Amount stays on the phone",
            ShortcutEventFilter.looksLikeCode(
                ShortcutEvent(kind = ShortcutEvent.Kind.Transaction, atEpochMs = NOW, title = "Bank", amount = "Tap to sign in: https://example.com/magic?t=abc"),
            ),
        )
        assertFalse(
            ShortcutEventFilter.looksLikeCode(
                ShortcutEvent(kind = ShortcutEvent.Kind.Transaction, atEpochMs = NOW, source = "Café Olimpico", amount = "4,50 \$"),
            ),
        )
    }

    @Test
    fun `crypto matches the notifier vector, agrees keys, and binds aad`() {
        val raw = NotificationE2E.base64UrlDecoded("ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8")!!
        val device = ShortcutInboxCrypto.DeviceKeys(raw, X25519.publicFromPrivate(raw))
        val hostPublicKey = "j0DFrbaPJWJK5bIU6nZ6bslNgp09e14a0bpvPiE4KF8"
        val hostPublic = NotificationE2E.base64UrlDecoded(hostPublicKey)!!
        val kid = "75c510988e6efbb936358b0888484b4e"
        assertEquals(kid, ShortcutInboxCrypto.keyId(device.publicKey, hostPublic))

        val key = ShortcutInboxCrypto.agree(device, "device-vector-1", hostPublicKey, kid)
        assertEquals(
            "d888cf89cbd1b02260accf0953290c544cfb884a67467208a6748b5d9952f97b",
            key.ingest.joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            "00da256af8fb67ae658b3c495436a9f103a02ca41933f1f305c5de3e5f875257",
            key.answer.joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            "conduit-inbox/1\ningest\nkid=$kid\ndev=device-vector-1\nbatch=batch-vector-1",
            String(ShortcutInboxCrypto.ingestAAD(kid, "device-vector-1", "batch-vector-1")),
        )
        assertEquals(
            "list AAD uses req=, never batch=",
            "conduit-inbox/1\nlist\nkid=$kid\ndev=device-vector-1\nreq=request-vector-1",
            String(ShortcutInboxCrypto.listAAD(kid, "device-vector-1", "request-vector-1")),
        )

        val otherHostPrivate = X25519.generatePrivateKey()
        val otherHost = X25519.publicFromPrivate(otherHostPrivate)
        val otherKey = ShortcutInboxCrypto.newDeviceKeys()
        val otherKid = ShortcutInboxCrypto.keyId(otherKey.publicKey, otherHost)
        val agreed = ShortcutInboxCrypto.agree(otherKey, "device-1", NotificationE2E.base64Url(otherHost), otherKid)
        assertEquals(otherKid, agreed.kid)
        assertTrue(
            hostDerive(otherHostPrivate, otherKey.publicKey, otherHost, "device-1", ShortcutInboxCrypto.INGEST_INFO)
                .contentEquals(agreed.ingest),
        )
        assertTrue(
            hostDerive(otherHostPrivate, otherKey.publicKey, otherHost, "device-1", ShortcutInboxCrypto.ANSWER_INFO)
                .contentEquals(agreed.answer),
        )

        val opened = ShortcutInboxCrypto.openAnswer(
            testAnswerBody(
                """{"request_id":"request-vector-1","events":[],"next":null}""",
                key.answer,
                kid,
                "device-vector-1",
                "request-vector-1",
            ),
            key,
            "device-vector-1",
            "request-vector-1",
        )
        assertTrue(String(opened).contains("request-vector-1"))
        assertFailure("wrong request") {
            ShortcutInboxCrypto.openAnswer(
                testAnswerBody("{}", key.answer, kid, "device-vector-1", "request-vector-1"),
                key,
                "device-vector-1",
                "request-other",
            )
        }
        assertFailure("wrong answer key") {
            val wrong = ShortcutInboxCrypto.SessionKey(kid, key.ingest, ByteArray(32) { 7 })
            ShortcutInboxCrypto.openAnswer(
                testAnswerBody("{}", key.answer, kid, "device-vector-1", "request-vector-1"),
                wrong,
                "device-vector-1",
                "request-vector-1",
            )
        }
        assertFailure("malformed host key") {
            ShortcutInboxCrypto.agree(device, "device-vector-1", "not-base64!!", kid)
        }
        assertFailure("short host key") {
            ShortcutInboxCrypto.agree(device, "device-vector-1", NotificationE2E.base64Url(ByteArray(31)), kid)
        }
        assertFailure("kid mismatch") {
            ShortcutInboxCrypto.agree(device, "device-vector-1", hostPublicKey, (if (kid.startsWith("0")) "1" else "0") + kid.drop(1))
        }
    }

    @Test
    fun `envelope round trip and aad binding`() {
        val host = ShortcutInboxCrypto.newDeviceKeys()
        val device = ShortcutInboxCrypto.newDeviceKeys()
        val kid = ShortcutInboxCrypto.keyId(device.publicKey, host.publicKey)
        val key = ShortcutInboxCrypto.agree(device, "device-1", NotificationE2E.base64Url(host.publicKey), kid)
        val plain = """{"batch_id":"batch-1"}""".toByteArray()
        val envelope = ShortcutInboxCrypto.envelope(plain, key, "device-1", "batch-1")
        assertEquals(1, envelope["v"]!!.jsonPrimitive.content.toInt())
        assertEquals("device-1", envelope.jsonPrimitive("device_id"))
        assertEquals(kid, envelope.jsonPrimitive("kid"))
        assertEquals("batch-1", envelope.jsonPrimitive("batch_id"))
        val nonce = NotificationE2E.base64UrlDecoded(envelope.jsonPrimitive("nonce"))!!
        val ct = NotificationE2E.base64UrlDecoded(envelope.jsonPrimitive("ct"))!!
        assertEquals(12, nonce.size)
        val opened = ChaCha20Poly1305(key.ingest).decrypt(
            nonce + ct,
            ShortcutInboxCrypto.ingestAAD(kid, "device-1", "batch-1"),
        )
        assertTrue(plain.contentEquals(opened))

        val alteredKid = (if (kid.startsWith("0")) "1" else "0") + kid.drop(1)
        assertFailure("tampered kid") {
            ChaCha20Poly1305(key.ingest).decrypt(nonce + ct, ShortcutInboxCrypto.ingestAAD(alteredKid, "device-1", "batch-1"))
        }
        assertFailure("tampered device") {
            ChaCha20Poly1305(key.ingest).decrypt(nonce + ct, ShortcutInboxCrypto.ingestAAD(kid, "device-2", "batch-1"))
        }
        assertFailure("tampered batch") {
            ChaCha20Poly1305(key.ingest).decrypt(nonce + ct, ShortcutInboxCrypto.ingestAAD(kid, "device-1", "batch-2"))
        }
    }

    @Test
    fun `queue keeps each scope apart, evicts oldest, prunes old events, and forgets a dashboard`() {
        val storage = InMemoryShortcutInboxStorage()
        val localState = ShortcutInboxLocalState()
        val dash = "dash-1"
        val home = ShortcutInboxQueue(storage, ShortcutInboxScope(dash, "default"), localState) { NOW }
        val work = ShortcutInboxQueue(storage, ShortcutInboxScope(dash, "work"), localState) { NOW }
        val other = ShortcutInboxQueue(storage, ShortcutInboxScope("dash-2", "default"), localState) { NOW }
        assertEquals(
            MessageDigest.getInstance("SHA-256").digest("$dash\ndefault".toByteArray()).joinToString("") { "%02x".format(it) }.take(32),
            home.scope.storageId,
        )
        assertEquals(home.scope.storageId, ShortcutInboxScope(dash.uppercase(), "default").storageId)
        assertTrue(home.scope.storageId != work.scope.storageId)

        assertNull(home.knownDeviceId)
        val deviceID = home.requireDeviceId()
        assertTrue(deviceID.startsWith("inbox-"))
        assertEquals(deviceID, home.ensureDeviceId())
        assertEquals("The device id stays across runs", deviceID, home.ensureDeviceId())

        val stale = ShortcutEvent(id = "stale", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW - 31 * 86_400_000L, text = "old")
        assertTrue(home.add(stale, now = NOW))
        assertTrue("Older than the host keeps: never kept", home.pending(now = NOW).isEmpty())

        home.add(ShortcutEvent(id = "h1", kind = ShortcutEvent.Kind.Message, atEpochMs = NOW, text = "home"), now = NOW)
        work.add(ShortcutEvent(id = "w1", kind = ShortcutEvent.Kind.Email, atEpochMs = NOW, text = "work"), now = NOW)
        assertEquals(listOf("h1"), home.pending(now = NOW).map { it.id })
        assertEquals(listOf("w1"), work.pending(now = NOW).map { it.id })
        assertTrue(other.pending(now = NOW).isEmpty())
        assertTrue(home.ensureDeviceId() != work.ensureDeviceId())

        for (index in 0..54) {
            home.add(ShortcutEvent(id = "e$index", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "$index"), now = NOW)
        }
        val pending = home.pending(now = NOW)
        assertEquals(ShortcutInboxQueue.CAPACITY, pending.size)
        assertEquals("The oldest go first when the queue is full", "e5", pending.first().id)

        home.remove(pending.take(10))
        assertEquals(ShortcutInboxQueue.CAPACITY - 10, home.pending(now = NOW).size)
        work.clear()
        assertTrue(work.pending(now = NOW).isEmpty())
        assertEquals("Clearing one inbox leaves the others and device id", deviceID, home.knownDeviceId)
        assertTrue(home.pending(now = NOW + 31 * 86_400_000L).isEmpty())
        home.add(ShortcutEvent(id = "fresh", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW + 31 * 86_400_000L, text = "fresh"), now = NOW + 31 * 86_400_000L)
        assertEquals(listOf("fresh"), home.pending(now = NOW + 31 * 86_400_000L).map { it.id })

        val keyHome = ShortcutInboxKeyStore(storage, home.scope, localState)
        val keyWork = ShortcutInboxKeyStore(storage, work.scope, localState)
        val keyOther = ShortcutInboxKeyStore(storage, other.scope, localState)
        val sessionKey = ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, ByteArray(32) { 2 })
        assertTrue(keyHome.save(sessionKey))
        assertTrue(keyWork.save(sessionKey))
        assertTrue(keyOther.save(sessionKey))
        other.add(ShortcutEvent(id = "o1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "other"), now = NOW)
        other.requireDeviceId()
        ShortcutInboxQueue.forgetDashboard(dash, storage, localState)
        assertTrue("A removed dashboard's waiting events go", home.pending(now = NOW).isEmpty())
        assertTrue(work.pending(now = NOW).isEmpty())
        assertNull(home.knownDeviceId)
        assertNull(work.knownDeviceId)
        assertNull(keyHome.load())
        assertNull("Its profiles' keys go too", keyWork.load())
        assertEquals("Another dashboard's stay", listOf("o1"), other.pending(now = NOW).map { it.id })
        assertNotNull(keyOther.load())
        assertEquals(false, localState.hasLocalData(home.scope))
        assertEquals(false, localState.hasLocalData(work.scope))
    }

    @Test
    fun `local state answers from memory and reads once`() {
        val storage = InMemoryShortcutInboxStorage()
        val state = ShortcutInboxLocalState()
        val scope = ShortcutInboxScope("dash-1", "default")
        assertNull("Unknown until read once, off the drawing path", state.hasLocalData(scope))
        state.noteKey(scope.storageId, false)
        state.noteQueue(scope.storageId, 0)
        assertEquals(false, state.hasLocalData(scope))
        val queue = ShortcutInboxQueue(storage, scope, state) { NOW }
        val keys = ShortcutInboxKeyStore(storage, scope, state)
        queue.add(ShortcutEvent(id = "e1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "x"), now = NOW)
        assertEquals(1, state.waitingCount(scope))
        assertEquals(true, state.hasLocalData(scope))
        val fresh = ShortcutInboxScope("dash-2", "default")
        queue.add(ShortcutEvent(id = "e2", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "y"), now = NOW)
        keys.save(ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, ByteArray(32) { 2 }))
        state.load(fresh, ShortcutInboxQueue(storage, fresh, state) { NOW }, ShortcutInboxKeyStore(storage, fresh, state), NOW)
        assertEquals(0, state.waitingCount(fresh))
        assertEquals(false, state.hasLocalData(fresh))
        state.noteKey(scope.storageId, true)
        assertEquals(true, state.hasLocalData(scope))
    }

    @Test
    fun `sender reuses a matching key, re-agrees on mismatch, retries key loss once, and keeps non-key-loss`() = runBlocking {
        // Matching key: status says the stored key's kid, so only /ingest is sent.
        val host = FakeHost()
        val storage = InMemoryShortcutInboxStorage()
        val queue = ShortcutInboxQueue(storage, ShortcutInboxScope("dash-1", "default")) { NOW }
        val keys = ShortcutInboxKeyStore(storage, queue.scope)
        queue.add(ShortcutEvent(id = "e1", kind = ShortcutEvent.Kind.Transaction, atEpochMs = NOW, source = "Café", title = "Coffee", amount = "4,50 \$"), now = NOW)
        val device = ShortcutInboxCrypto.newDeviceKeys()
        val kid = ShortcutInboxCrypto.keyId(device.publicKey, host.hostPublic)
        keys.save(ShortcutInboxCrypto.agree(device, queue.requireDeviceId(), NotificationE2E.base64Url(host.hostPublic), kid))
        host.hostKid = kid
        host.ingestKey = hostDerive(host.hostPrivate, device.publicKey, host.hostPublic, queue.knownDeviceId!!, ShortcutInboxCrypto.INGEST_INFO)
        val sender = ShortcutInboxSender(queue, keys, "Pixel", ZoneId.of("America/Toronto"))
        assertEquals(1, sender.send(host.request))
        assertEquals("A status kid matching the stored key agrees no new key", 0, host.keyPosts)
        assertTrue(queue.pending(now = NOW).isEmpty())
        val batch = host.batches.single()
        assertTrue(batch.jsonPrimitive("batch_id").startsWith("batch-"))
        assertEquals(24, batch.jsonPrimitive("batch_id").removePrefix("batch-").length)
        assertEquals("Pixel", batch["device"]!!.jsonObject.jsonPrimitive("name"))
        assertEquals("America/Toronto", batch["device"]!!.jsonObject.jsonPrimitive("time_zone"))
        assertEquals("30", batch.jsonPrimitive("keep_days"))
        val sentEvent = (batch["events"] as JsonArray).single().jsonObject
        assertEquals("e1", sentEvent.jsonPrimitive("id"))
        assertEquals("transaction", sentEvent.jsonPrimitive("kind"))
        assertEquals("2025-10-13T20:00:00-04:00", sentEvent.jsonPrimitive("at"))
        assertEquals("4,50 \$", sentEvent.jsonPrimitive("amount"))

        // Kid mismatch: agrees a new key once.
        val mismatchHost = FakeHost()
        val mismatchStorage = InMemoryShortcutInboxStorage()
        val mismatchQueue = ShortcutInboxQueue(mismatchStorage, ShortcutInboxScope("dash-1", "default")) { NOW }
        val mismatchKeys = ShortcutInboxKeyStore(mismatchStorage, mismatchQueue.scope)
        mismatchQueue.add(ShortcutEvent(id = "e1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "x"), now = NOW)
        mismatchQueue.requireDeviceId()
        mismatchKeys.save(ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, ByteArray(32) { 2 }))
        mismatchHost.hostKid = "b".repeat(32)
        val mismatchSender = ShortcutInboxSender(mismatchQueue, mismatchKeys)
        assertEquals(1, mismatchSender.send(mismatchHost.request))
        assertEquals(1, mismatchHost.keyPosts)
        assertEquals(mismatchHost.hostKid, mismatchKeys.load()!!.kid)
        assertEquals(1, mismatchHost.batches.size)

        // 409 key loss: clears, agrees a new key once, and retries.
        val lossHost = FakeHost()
        val lossStorage = InMemoryShortcutInboxStorage()
        val lossQueue = ShortcutInboxQueue(lossStorage, ShortcutInboxScope("dash-1", "default")) { NOW }
        val lossKeys = ShortcutInboxKeyStore(lossStorage, lossQueue.scope)
        lossQueue.add(ShortcutEvent(id = "e1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "x"), now = NOW)
        lossQueue.requireDeviceId()
        lossHost.nextIngestError = DashboardHttpException(409, "unknown_key")
        val lossSender = ShortcutInboxSender(lossQueue, lossKeys)
        assertEquals(1, lossSender.send(lossHost.request))
        assertEquals("First agreement, then one re-agreement after key loss", 2, lossHost.keyPosts)
        assertEquals(1, lossHost.batches.size)
        assertTrue(lossQueue.pending(now = NOW).isEmpty())
        assertNotNull(lossKeys.load())

        // Non-key-loss 409: key stays and event stays queued.
        val conflictHost = FakeHost()
        val conflictStorage = InMemoryShortcutInboxStorage()
        val conflictQueue = ShortcutInboxQueue(conflictStorage, ShortcutInboxScope("dash-1", "default")) { NOW }
        val conflictKeys = ShortcutInboxKeyStore(conflictStorage, conflictQueue.scope)
        conflictQueue.add(ShortcutEvent(id = "e1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "x"), now = NOW)
        conflictQueue.requireDeviceId()
        val sameKeyDevice = ShortcutInboxCrypto.newDeviceKeys()
        val sameKid = ShortcutInboxCrypto.keyId(sameKeyDevice.publicKey, conflictHost.hostPublic)
        conflictKeys.save(ShortcutInboxCrypto.agree(sameKeyDevice, conflictQueue.knownDeviceId!!, NotificationE2E.base64Url(conflictHost.hostPublic), sameKid))
        conflictHost.hostKid = sameKid
        conflictHost.ingestKey = hostDerive(conflictHost.hostPrivate, sameKeyDevice.publicKey, conflictHost.hostPublic, conflictQueue.knownDeviceId!!, ShortcutInboxCrypto.INGEST_INFO)
        conflictHost.nextIngestError = DashboardHttpException(409, "written by a newer plugin schema")
        val conflictSender = ShortcutInboxSender(conflictQueue, conflictKeys)
        try {
            conflictSender.send(conflictHost.request)
            fail("A non-key-loss 409 should propagate")
        } catch (e: DashboardHttpException) {
            assertEquals(409, e.status)
        }
        assertEquals(sameKid, conflictKeys.load()?.kid)
        assertEquals(1, conflictQueue.pending(now = NOW).size)
        assertEquals(0, conflictHost.keyPosts)
    }

    @Test
    fun `browser pages with before and next cursors, rejects mismatched requests, and forgets lost keys`() = runBlocking {
        val storage = InMemoryShortcutInboxStorage()
        val scope = ShortcutInboxScope("dash-1", "default")
        val queue = ShortcutInboxQueue(storage, scope) { NOW }
        val deviceId = queue.requireDeviceId()
        val answer = ByteArray(32) { 2 }
        val keys = ShortcutInboxKeyStore(storage, scope)
        keys.save(ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, answer))
        val browser = ShortcutInboxBrowser(queue, keys)
        val requests = ArrayList<JsonObject>()

        val first = browser.page { path, _, body ->
            assertEquals("/api/plugins/conduit_push/inbox/list", path)
            val b = body!!
            requests += b
            val requestId = b.jsonPrimitive("request_id")
            assertEquals(deviceId, b.jsonPrimitive("device_id"))
            assertEquals("a".repeat(32), b.jsonPrimitive("kid"))
            assertEquals("50", b.jsonPrimitive("limit"))
            assertNull(b["before"])
            sealAnswer(
                """{"request_id":"$requestId","events":[{"id":"e2","kind":"transaction","at":"2026-10-14T09:15:00-04:00","source":"Desjardins","amount":"45,20 CAD"},{"id":"e1","kind":"bogus"}],"next":[1792000000,"e1"]}""",
                answer,
                "a".repeat(32),
                deviceId,
                requestId,
            )
        }
        assertEquals(listOf("e2", "e1"), first.entries.map { it.id })
        assertEquals(ShortcutEvent.Kind.Transaction, first.entries.first().kind)
        assertEquals("Desjardins", first.entries.first().source)
        assertEquals("45,20 CAD", first.entries.first().amount)
        assertEquals(OffsetDateTime.parse("2026-10-14T09:15:00-04:00").toInstant().toEpochMilli(), first.entries.first().atEpochMs)
        assertEquals(ShortcutEvent.Kind.Other, first.entries.last().kind)
        assertEquals(ShortcutInboxBrowser.Cursor(1_792_000_000L, "e1"), first.next)

        val second = browser.page(before = first.next) { _, _, body ->
            val b = body!!
            requests += b
            val before = b["before"] as JsonArray
            assertEquals("1792000000", before[0].jsonPrimitive.content)
            assertEquals("e1", before[1].jsonPrimitive.content)
            val requestId = b.jsonPrimitive("request_id")
            sealAnswer(
                """{"request_id":"$requestId","events":[{"id":"e0","kind":"email","title":"Done"}],"next":null}""",
                answer,
                "a".repeat(32),
                deviceId,
                requestId,
            )
        }
        assertEquals(listOf("e0"), second.entries.map { it.id })
        assertNull(second.next)
        assertEquals(2, requests.size)
        assertTrue(requests[0].jsonPrimitive("request_id") != requests[1].jsonPrimitive("request_id"))

        // A sealed page answering a different request is rejected.
        try {
            browser.page { _, _, body ->
                val requestId = body!!.jsonPrimitive("request_id")
                sealAnswer(
                    """{"request_id":"request-other","events":[],"next":null}""",
                    answer,
                    "a".repeat(32),
                    deviceId,
                    requestId,
                )
            }
            fail("request_id mismatch must be rejected")
        } catch (e: ShortcutInboxCrypto.Failure) {
            // expected
        }

        // 409 key-loss clears the key and returns an empty page.
        val lost = browser.page { _, _, _ ->
            throw DashboardHttpException(409, "This device's inbox key isn't on this profile; set it up again")
        }
        assertTrue(lost.entries.isEmpty())
        assertNull(lost.next)
        assertNull(keys.load())
    }

    @Test
    fun `browser deletes local and host copies and clears local on delete all`() = runBlocking {
        val storage = InMemoryShortcutInboxStorage()
        val localState = ShortcutInboxLocalState()
        val scope = ShortcutInboxScope("dash-1", "default")
        val queue = ShortcutInboxQueue(storage, scope, localState) { NOW }
        val deviceId = queue.requireDeviceId()
        val keys = ShortcutInboxKeyStore(storage, scope, localState)
        val key = ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, ByteArray(32) { 2 })
        assertTrue(keys.save(key))
        queue.add(ShortcutEvent(id = "e1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "one"), now = NOW)
        queue.add(ShortcutEvent(id = "e2", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "two"), now = NOW)
        val browser = ShortcutInboxBrowser(queue, keys)

        val deleted = browser.delete(listOf("e1")) { path, _, body ->
            assertEquals("/api/plugins/conduit_push/inbox/delete", path)
            assertEquals(deviceId, body!!.jsonPrimitive("device_id"))
            assertEquals("a".repeat(32), body.jsonPrimitive("kid"))
            assertEquals(listOf("e1"), (body["ids"] as JsonArray).map { it.jsonPrimitive.content })
            buildJsonObject { put("deleted", 1) }
        }
        assertEquals(1, deleted)
        assertEquals("A deleted event's waiting copy never goes later", listOf("e2"), queue.pending(now = NOW).map { it.id })

        // Offline deleteAll clears local events but keeps the key and reports NotConnected.
        try {
            browser.deleteAll(null)
            fail("A delete that can't reach Hermes says so")
        } catch (e: ShortcutInboxUnavailable.NotConnected) {
            // expected
        }
        assertTrue(queue.pending(now = NOW).isEmpty())
        assertNotNull(keys.load())
        assertEquals(0, localState.waitingCount(scope))

        // Online deleteAll wipes the host copy and clears the key.
        var wiped = false
        browser.deleteAll { path, _, body ->
            assertEquals("/api/plugins/conduit_push/inbox/wipe", path)
            assertEquals(deviceId, body!!.jsonPrimitive("device_id"))
            wiped = true
            JsonObject(emptyMap())
        }
        assertTrue(wiped)
        assertNull(keys.load())
        assertEquals(false, localState.hasLocalData(scope))
    }

    @Test
    fun `gate serializes concurrent operations`() = runBlocking {
        val gate = ShortcutInboxGate()
        var active = 0
        var maxActive = 0
        var runs = 0
        val jobs = (1..4).map {
            launch {
                gate.run {
                    active++
                    maxActive = maxOf(maxActive, active)
                    delay(10)
                    runs++
                    active--
                }
            }
        }
        jobs.forEach { it.join() }
        assertEquals(1, maxActive)
        assertEquals(4, runs)
    }

    @Test
    fun `queue serializes concurrent adds without losing events`() = runBlocking {
        val storage = InMemoryShortcutInboxStorage()
        val queue = ShortcutInboxQueue(storage, ShortcutInboxScope("dash-1", "default")) { NOW }
        val jobs = (0 until 40).map { i ->
            launch(Dispatchers.Default) {
                queue.add(ShortcutEvent(id = "c$i", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "msg $i"), now = NOW)
            }
        }
        jobs.forEach { it.join() }
        assertEquals(40, queue.pending(now = NOW).map { it.id }.toSet().size)
    }

    @Test
    fun `dashboard removal triggers inbox cleanup for its profiles`() {
        var n = 0
        val registry = DashboardRegistry(InMemoryRegistryStorage()) { "dash-${++n}" }
        val storage = InMemoryShortcutInboxStorage()
        val localState = ShortcutInboxLocalState()
        registry.onDashboardRemoved = { id -> ShortcutInboxQueue.forgetDashboard(id, storage, localState) }
        registry.upsert(Credentials("https://home.example", AuthMode.Token("t1")))
        registry.upsert(Credentials("https://work.example", AuthMode.Token("t2")))
        val homeId = registry.dashboards().first { it.baseUrl.contains("home") }.id
        val workId = registry.dashboards().first { it.baseUrl.contains("work") }.id
        val homeQueue = ShortcutInboxQueue(storage, ShortcutInboxScope(homeId, "default"), localState) { NOW }
        val homeWorkQueue = ShortcutInboxQueue(storage, ShortcutInboxScope(homeId, "work"), localState) { NOW }
        val workQueue = ShortcutInboxQueue(storage, ShortcutInboxScope(workId, "default"), localState) { NOW }
        homeQueue.add(ShortcutEvent(id = "h1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "h"), now = NOW)
        homeWorkQueue.add(ShortcutEvent(id = "hw1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "hw"), now = NOW)
        workQueue.add(ShortcutEvent(id = "w1", kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "w"), now = NOW)
        val homeKey = ShortcutInboxKeyStore(storage, homeQueue.scope, localState)
        val homeWorkKey = ShortcutInboxKeyStore(storage, homeWorkQueue.scope, localState)
        val workKey = ShortcutInboxKeyStore(storage, workQueue.scope, localState)
        val sessionKey = ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, ByteArray(32) { 2 })
        homeKey.save(sessionKey)
        homeWorkKey.save(sessionKey)
        workKey.save(sessionKey)

        registry.remove(homeId)
        assertTrue(homeQueue.pending(now = NOW).isEmpty())
        assertTrue(homeWorkQueue.pending(now = NOW).isEmpty())
        assertNull(homeKey.load())
        assertNull(homeWorkKey.load())
        assertEquals(listOf("w1"), workQueue.pending(now = NOW).map { it.id })
        assertNotNull(workKey.load())

        registry.removeActive()
        assertTrue(workQueue.pending(now = NOW).isEmpty())
        assertNull(workKey.load())
    }

    @Test
    fun `controller maps capability gates, offline queueing, and OTP skips`() = runBlocking {
        val storage = InMemoryShortcutInboxStorage()
        val scope = ShortcutInboxScope("dash-1", "default")
        var caps = NotifierPluginCapabilities(state = NotifierPluginCapabilities.State.Unknown)
        var refreshCaps: NotifierPluginCapabilities? = null
        var requestAvailable = false
        val host = FakeHost()
        val controller = ShortcutInboxController(
            storage = storage,
            scope = { scope },
            capabilities = { caps },
            refreshCapabilities = {
                refreshCaps?.let { caps = it }
                caps
            },
            requestForScope = { _, _ -> if (requestAvailable) host.request else null },
            deviceName = { "Pixel" },
            now = { NOW },
        )
        try {
            controller.logShortcutEvent(ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = " "), NOW + 1_000)
            fail("Empty event should not log")
        } catch (e: ShortcutLogError) {
            // expected
        }
        try {
            controller.logShortcutEvent(ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW - 31 * 86_400_000L, text = "old"), NOW + 1_000)
            fail("Old event should not log")
        } catch (e: ShortcutLogError) {
            // expected
        }
        assertEquals(
            ShortcutLogOutcome.SkippedCode,
            controller.logShortcutEvent(ShortcutEvent(kind = ShortcutEvent.Kind.Message, atEpochMs = NOW, text = "Your code is 123456"), NOW + 1_000),
        )
        assertTrue(controller.queue(scope).pending(now = NOW).isEmpty())

        caps = NotifierPluginCapabilities.reported(emptySet())
        try {
            controller.logShortcutEvent(ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "x"), NOW + 1_000)
            fail("Plugin missing should not log")
        } catch (e: ShortcutLogError) {
            assertTrue(e.message!!.contains("wasn't kept"))
        }
        assertTrue(controller.queue(scope).pending(now = NOW).isEmpty())

        caps = NotifierPluginCapabilities(state = NotifierPluginCapabilities.State.Unknown)
        try {
            controller.logShortcutEvent(ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "x"), NOW + 1_000)
            fail("Unknown without a key should not log")
        } catch (e: ShortcutLogError) {
            assertTrue(e.message!!.contains("wasn't kept"))
        }
        assertTrue(controller.queue(scope).pending(now = NOW).isEmpty())

        // Unknown with a local key is allowed to queue offline.
        caps = NotifierPluginCapabilities(state = NotifierPluginCapabilities.State.Unknown)
        val key = ShortcutInboxCrypto.SessionKey("a".repeat(32), ByteArray(32) { 1 }, ByteArray(32) { 2 })
        controller.keys(scope).save(key)
        requestAvailable = false
        try {
            controller.logShortcutEvent(ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "queued"), NOW + 1_000)
            fail("Offline send keeps the event and reports notConnected")
        } catch (e: ShortcutLogError) {
            assertTrue(e.message!!.contains("kept on the phone"))
        }
        assertEquals(listOf("queued"), controller.queue(scope).pending(now = NOW).map { it.text })

        // Capability yes sends the waiting event and this run's event in one sealed batch.
        caps = NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_SHORTCUT_INBOX))
        requestAvailable = true
        val outcome = controller.logShortcutEvent(
            ShortcutEvent(kind = ShortcutEvent.Kind.Other, atEpochMs = NOW, text = "sent"),
            NOW + 1_000,
        )
        assertEquals(ShortcutLogOutcome.Logged(2), outcome)
        assertTrue(controller.queue(scope).pending(now = NOW).isEmpty())
        assertEquals(2, host.batches.single().let { (it["events"] as JsonArray).size })
    }

    @Test
    fun `broadcast auth gates on by default, uses constant-time compare, rotates, and fails closed`() {
        val storage = InMemoryShortcutInboxStorage()
        val auth = ShortcutBroadcastAuth(storage)

        assertTrue("Token gate defaults to ON", auth.isTokenRequired())
        assertNull(auth.existingToken())
        assertFalse("Rejects before a token exists", auth.isAuthorized(null))
        assertFalse("Rejects arbitrary token before generation", auth.isAuthorized("anything"))

        val first = auth.token()!!
        assertTrue(first.length >= 32)
        assertEquals(first, auth.token())
        assertTrue(auth.isAuthorized(first))
        assertTrue(auth.isAuthorized("  $first\n"))
        assertFalse(auth.isAuthorized(null))
        assertFalse(auth.isAuthorized(""))
        assertFalse(auth.isAuthorized(first.dropLast(1) + if (first.last() == 'a') 'b' else 'a'))
        assertFalse(auth.isAuthorized(first + "x"))

        // Constant-time equality helper checks exact UTF-8 byte equality via MessageDigest.isEqual.
        assertTrue(ShortcutBroadcastAuth.constantTimeEquals("abc-123", "abc-123"))
        assertFalse(ShortcutBroadcastAuth.constantTimeEquals("abc-123", "abc-124"))
        assertFalse(ShortcutBroadcastAuth.constantTimeEquals("abc-123", "abc-12"))
        val inboxSource = listOf(
            java.io.File("src/main/java/app/conduit/android/launch/ShortcutInbox.kt"),
            java.io.File("app/src/main/java/app/conduit/android/launch/ShortcutInbox.kt"),
        ).first { it.isFile }.readText()
        assertTrue("Must compare broadcast tokens with MessageDigest.isEqual", inboxSource.contains("MessageDigest.isEqual"))

        // Rotation invalidates the old token and accepts the new one.
        val second = auth.regenerateToken()!!
        assertTrue(first != second)
        assertFalse(auth.isAuthorized(first))
        assertTrue(auth.isAuthorized(second))

        // User can disable the gate so legacy Tasker tasks keep working, then re-enable it.
        assertTrue(auth.setTokenRequired(false))
        assertFalse(auth.isTokenRequired())
        assertTrue(auth.isAuthorized(null))
        assertTrue(auth.isAuthorized("wrong"))
        assertTrue(auth.setTokenRequired(true))
        assertFalse(auth.isAuthorized(null))
        assertTrue(auth.isAuthorized(second))

        // Removing a dashboard does not clear the per-install broadcast token.
        ShortcutInboxQueue.forgetDashboard("dash-1", storage)
        assertEquals(second, auth.existingToken())
        assertTrue(auth.isTokenRequired())

        // Broken storage fails closed.
        val failingStorage = object : ShortcutInboxStorage {
            override fun get(key: String): String? = throw IllegalStateException("keystore gone")
            override fun put(key: String, value: String) = throw IllegalStateException("keystore gone")
            override fun remove(key: String) = throw IllegalStateException("keystore gone")
        }
        val failingAuth = ShortcutBroadcastAuth(failingStorage)
        assertTrue(failingAuth.isTokenRequired())
        assertFalse(failingAuth.isAuthorized(second))
    }

    @Test
    fun `enqueue persists immediately without network wait and drain delivers asynchronously`() = runBlocking {
        val storage = InMemoryShortcutInboxStorage()
        val scope = ShortcutInboxScope("dash-1", "default")
        var caps = NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_SHORTCUT_INBOX))
        var requestCalls = 0
        val host = FakeHost()
        val controller = ShortcutInboxController(
            storage = storage,
            scope = { scope },
            capabilities = { caps },
            refreshCapabilities = {
                caps = NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_SHORTCUT_INBOX))
                caps
            },
            requestForScope = { _, _ ->
                requestCalls++
                host.request
            },
            deviceName = { "Pixel" },
            now = { NOW },
        )
        assertTrue("Receiver timeout stays inside goAsync foreground budget", ShortcutInboxController.RECEIVER_TIMEOUT_MS <= 10_000L)

        val outcome = controller.enqueueShortcutEvent(
            ShortcutEvent(id = "q1", kind = ShortcutEvent.Kind.Message, atEpochMs = NOW, text = "hello"),
            NOW + ShortcutInboxController.RECEIVER_TIMEOUT_MS,
        )
        assertEquals(ShortcutLogOutcome.Queued, outcome)
        assertEquals("Enqueue must not wait on network delivery", 0, requestCalls)
        assertEquals(listOf("q1"), controller.queue(scope).pending(now = NOW).map { it.id })

        // Even if capabilities start Unknown after cold start, drain refreshes and delivers.
        caps = NotifierPluginCapabilities(state = NotifierPluginCapabilities.State.Unknown)
        controller.drainShortcutInbox()
        assertEquals(1, requestCalls)
        assertTrue(controller.queue(scope).pending(now = NOW).isEmpty())
        assertEquals(1, host.batches.size)
    }
}

private fun testAnswerBody(plain: String, answer: ByteArray, kid: String, deviceId: String, requestId: String): JsonObject =
    sealAnswer(plain, answer, kid, deviceId, requestId)

private fun assertFailure(message: String, block: () -> Unit) {
    try {
        block()
        fail(message)
    } catch (e: Exception) {
        // expected
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LogToHermesReceiverTest {
    private val app: Application
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun `manifest declares the exported log to hermes receiver`() {
        val matches = app.packageManager.queryBroadcastReceivers(
            Intent(LogToHermesReceiver.ACTION).setPackage(app.packageName),
            PackageManager.ResolveInfoFlags.of(0L),
        )
        val receiver = matches.firstOrNull { it.activityInfo?.name == LogToHermesReceiver::class.java.name }
        assertNotNull("LogToHermesReceiver must match ${LogToHermesReceiver.ACTION}", receiver)
        assertTrue("LogToHermesReceiver must be exported", receiver!!.activityInfo.exported)
        val manifestFile = listOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }
        assertTrue(manifestFile.readText().contains(LogToHermesReceiver.ACTION))
    }

    @Test
    fun `receiver parses all known extras, marks caller source unverified, and uses verified sender package`() {
        val full = Intent(LogToHermesReceiver.ACTION).apply {
            putExtra("extra_kind", "transaction")
            putExtra("extra_details", "Coffee")
            putExtra("extra_source", "Café Olimpico")
            putExtra("extra_subject", "Receipt")
            putExtra("extra_amount", "4,50 \$")
            putExtra("extra_at", NOW)
        }
        val event = LogToHermesReceiver.parseEvent(full, now = 123L)
        assertEquals(ShortcutEvent.Kind.Transaction, event.kind)
        assertEquals("Coffee", event.text)
        assertEquals("unverified: Café Olimpico", event.source)
        assertEquals("Receipt", event.title)
        assertEquals("4,50 \$", event.amount)
        assertEquals(NOW, event.atEpochMs)

        // When Android 14+ provides sentFromPackage, pair it with the caller-declared source.
        val withSender = LogToHermesReceiver.parseEvent(full, now = 123L, sentFromPackage = "net.dinglisch.android.taskerm")
        assertEquals("net.dinglisch.android.taskerm (unverified: Café Olimpico)", withSender.source)

        // With sentFromPackage and no caller-declared source, use the verified sender package directly.
        val verifiedOnly = LogToHermesReceiver.parseEvent(
            Intent(LogToHermesReceiver.ACTION).putExtra("extra_details", "Arrived home"),
            now = 123L,
            sentFromPackage = "net.dinglisch.android.taskerm",
        )
        assertEquals("net.dinglisch.android.taskerm", verifiedOnly.source)

        // Truncation at MAX_SOURCE cannot strip the unverified prefix.
        val oversized = LogToHermesReceiver.parseEvent(
            Intent(LogToHermesReceiver.ACTION).putExtra("extra_source", "Bank " + "x".repeat(200)),
            now = 123L,
        )
        val oversizedSource = oversized.source!!
        assertTrue(oversizedSource.startsWith("unverified: "))
        assertEquals(ShortcutEvent.MAX_SOURCE, oversizedSource.codePointCount(0, oversizedSource.length))

        val fallback = Intent(LogToHermesReceiver.ACTION).apply {
            putExtra("kind", "message")
            putExtra(Intent.EXTRA_TEXT, "Hello")
            putExtra("source", "Messages")
            putExtra(Intent.EXTRA_TITLE, "Chat")
            putExtra("amount", "12.50")
            putExtra("at", "2025-10-13T20:00:00-04:00")
        }
        val fallbackEvent = LogToHermesReceiver.parseEvent(fallback, now = 123L)
        assertEquals(ShortcutEvent.Kind.Message, fallbackEvent.kind)
        assertEquals("Hello", fallbackEvent.text)
        assertEquals("unverified: Messages", fallbackEvent.source)
        assertEquals("Chat", fallbackEvent.title)
        assertEquals("12.50", fallbackEvent.amount)
        assertEquals(NOW, fallbackEvent.atEpochMs)

        // Empty broadcast stays empty even when sentFromPackage is known.
        val defaults = LogToHermesReceiver.parseEvent(
            Intent(LogToHermesReceiver.ACTION),
            now = 456L,
            sentFromPackage = "com.example.empty",
        )
        assertEquals(ShortcutEvent.Kind.Other, defaults.kind)
        assertEquals(456L, defaults.atEpochMs)
        assertNull(defaults.source)
        assertFalse(defaults.carriesSomething)
    }

    @Test
    fun `receiver enforces token gate and returns fixed enum without counts or exception text`() = runBlocking {
        val storage = InMemoryShortcutInboxStorage()
        val scope = ShortcutInboxScope("dash-1", "default")
        var throwHostError = false
        val controller = ShortcutInboxController(
            storage = storage,
            scope = {
                if (throwHostError) throw IllegalStateException("https://private-hermes.tailnet.ts.net:8443 failed")
                scope
            },
            capabilities = { NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_SHORTCUT_INBOX)) },
            refreshCapabilities = { NotifierPluginCapabilities.reported(setOf(NotifierPluginCapabilities.CAPABILITY_SHORTCUT_INBOX)) },
            requestForScope = { _, _ -> throw AssertionError("Receiver should enqueue without waiting on network") },
            now = { NOW },
        )
        val token = controller.broadcastAuth.token()!!

        // Fixed enum values carry no counts or exception detail.
        assertEquals(LogToHermesReceiver.BroadcastResult.LOGGED, LogToHermesReceiver.outcomeToResult(ShortcutLogOutcome.Logged(7)))
        assertEquals("logged", LogToHermesReceiver.BroadcastResult.LOGGED.wire)
        assertEquals("queued", LogToHermesReceiver.BroadcastResult.QUEUED.wire)
        assertEquals("skipped_code", LogToHermesReceiver.BroadcastResult.SKIPPED_CODE.wire)
        assertEquals("error", LogToHermesReceiver.BroadcastResult.ERROR.wire)

        // Gate ON by default: missing or wrong token returns error (and never probes code filter or queue).
        val noToken = Intent(LogToHermesReceiver.ACTION).putExtra("extra_details", "Your code is 123456")
        assertEquals(
            LogToHermesReceiver.BroadcastResult.ERROR,
            LogToHermesReceiver.processIntent(controller, noToken, now = NOW),
        )
        val wrongToken = Intent(LogToHermesReceiver.ACTION)
            .putExtra(LogToHermesReceiver.EXTRA_TOKEN, "wrong-token")
            .putExtra("extra_details", "Coffee")
        assertEquals(
            LogToHermesReceiver.BroadcastResult.ERROR,
            LogToHermesReceiver.processIntent(controller, wrongToken, now = NOW),
        )
        assertTrue(controller.queue(scope).pending(now = NOW).isEmpty())

        // Valid token queues immediately and returns fixed "queued" enum.
        val valid = Intent(LogToHermesReceiver.ACTION)
            .putExtra(LogToHermesReceiver.EXTRA_TOKEN, token)
            .putExtra("extra_details", "Coffee")
            .putExtra("extra_source", "Bank")
        val queued = LogToHermesReceiver.processIntent(controller, valid, sentFromPackage = "net.dinglisch.android.taskerm", now = NOW)
        assertEquals(LogToHermesReceiver.BroadcastResult.QUEUED, queued)
        assertEquals(LogToHermesReceiver.RESULT_QUEUED, queued.code)
        assertEquals("queued", queued.wire)
        val stored = controller.queue(scope).pending(now = NOW).single()
        assertEquals("net.dinglisch.android.taskerm (unverified: Bank)", stored.source)

        // OTP with valid token returns "skipped_code" without enqueueing.
        val otp = Intent(LogToHermesReceiver.ACTION)
            .putExtra("token", token)
            .putExtra("extra_details", "Your verification code is 482913")
        val skipped = LogToHermesReceiver.processIntent(controller, otp, now = NOW)
        assertEquals(LogToHermesReceiver.BroadcastResult.SKIPPED_CODE, skipped)
        assertEquals("skipped_code", skipped.wire)
        assertEquals(1, controller.queue(scope).pending(now = NOW).size)

        // Exceptions containing hostnames never leak into BroadcastResult.
        throwHostError = true
        val failed = LogToHermesReceiver.processIntent(controller, valid, now = NOW)
        assertEquals(LogToHermesReceiver.BroadcastResult.ERROR, failed)
        assertEquals("error", failed.wire)
        assertFalse(failed.wire.contains("tailnet"))
        throwHostError = false

        // Gate disabled allows legacy unauthenticated broadcasts.
        controller.broadcastAuth.setTokenRequired(false)
        val legacy = Intent(LogToHermesReceiver.ACTION).putExtra("extra_details", "Legacy Tasker event")
        assertEquals(
            LogToHermesReceiver.BroadcastResult.QUEUED,
            LogToHermesReceiver.processIntent(controller, legacy, now = NOW),
        )
        assertEquals(2, controller.queue(scope).pending(now = NOW).size)
    }

    @Test
    fun `receiver ignores unrelated actions and fails closed without ConduitApp`() {
        val receiver = LogToHermesReceiver()
        // Unrelated action returns immediately without crashing.
        receiver.onReceive(app, Intent("com.example.UNRELATED"))
        // Plain Application (not ConduitApp) fails closed cleanly even when goAsync() is null.
        receiver.onReceive(app, Intent(LogToHermesReceiver.ACTION).putExtra("extra_details", "hello"))
    }
}
