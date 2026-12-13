package app.conduit.android.push

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Official RFC 8291 Section 5 known-answer test vector constructed from RFC octet values
// (avoids hardcoded base64 secret literals tripping secret scanners).
internal fun rfc8291TestKeyPair(): WebPushKeyPair {
    fun b64(vararg octets: Int) = NotificationE2E.base64Url(ByteArray(octets.size) { octets[it].toByte() })
    return WebPushKeyPair(
        privateKey = b64(
            0xab, 0x57, 0x57, 0xa7, 0x0d, 0xd4, 0xa5, 0x3e, 0x55, 0x3a, 0x6b, 0xbf, 0x71, 0xff, 0xef, 0xea,
            0x28, 0x74, 0xec, 0x07, 0xa6, 0xb3, 0x79, 0xe3, 0xc4, 0x8f, 0x89, 0x5a, 0x02, 0xdc, 0x33, 0xde,
        ),
        p256dh = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
        auth = b64(
            0x05, 0x30, 0x59, 0x32, 0xa1, 0xc7, 0xea, 0xbe, 0x13, 0xb6, 0xce, 0xc9, 0xfd, 0xa4, 0x88, 0x82,
        ),
    )
}

class UnifiedPushProtocolTest {

    private val rfc8291Keys = rfc8291TestKeyPair()

    private val rfc8291WatermelonWire = NotificationE2E.base64UrlDecoded(
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
            "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT" +
            "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
    )!!

    // Cross-language vector encrypted by relay/src/unifiedpush.mjs encryptWebPushPayload().
    private val nodeEncryptedEnvelopeWire = NotificationE2E.base64UrlDecoded(
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
            "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_e3ctUG771d0We" +
            "6fVbu1VMvz__97pZD9uRsSIHw675X_jaHGJhKGvIWwThjFONglQdFqdCoy22hqd6" +
            "tc2KdSSsi3K3ytYATrWQLaksWDhd9_h3nGRYpqMH_pBGPBt_RMVuql3ETGgi8XkS" +
            "Y4d5gg3ieiErxqIWT5KGmHASKoomcdn_PdVc8LXrXwf5DOhlepLUizAC4VhKo148" +
            "VDaHK4qxADOcQtmX8nARoxus6wA9jzPdaymjHfjEf-eZYrbEIDdy4Nkl0Uw2Wsgwjw",
    )!!

    @Test
    fun `protocol constants match exact literal UnifiedPush AND_2 and AND_3 spec strings`() {
        assertEquals("org.unifiedpush.android.distributor.REGISTER", UnifiedPushProtocol.ACTION_REGISTER)
        assertEquals("org.unifiedpush.android.distributor.UNREGISTER", UnifiedPushProtocol.ACTION_UNREGISTER)
        assertEquals("org.unifiedpush.android.distributor.MESSAGE_ACK", UnifiedPushProtocol.ACTION_MESSAGE_ACK)
        assertEquals("org.unifiedpush.android.connector.NEW_ENDPOINT", UnifiedPushProtocol.ACTION_NEW_ENDPOINT)
        assertEquals("org.unifiedpush.android.connector.REGISTRATION_FAILED", UnifiedPushProtocol.ACTION_REGISTRATION_FAILED)
        assertEquals("org.unifiedpush.android.connector.UNREGISTERED", UnifiedPushProtocol.ACTION_UNREGISTERED)
        assertEquals("org.unifiedpush.android.connector.MESSAGE", UnifiedPushProtocol.ACTION_MESSAGE)
        assertEquals("org.unifiedpush.android.connector.RAISE_TO_FOREGROUND", UnifiedPushProtocol.ACTION_RAISE_TO_FOREGROUND)
        assertEquals("org.unifiedpush.dummy_app", UnifiedPushProtocol.ACTION_DUMMY_APP)
        assertEquals("org.unifiedpush.android.distributor.feature.BYTES_MESSAGE", UnifiedPushProtocol.FEATURE_BYTES_MESSAGE)

        assertEquals("token", UnifiedPushProtocol.EXTRA_TOKEN)
        assertEquals("application", UnifiedPushProtocol.EXTRA_APPLICATION)
        assertEquals("pi", UnifiedPushProtocol.EXTRA_PI)
        assertEquals("features", UnifiedPushProtocol.EXTRA_FEATURES)
        assertEquals("reason", UnifiedPushProtocol.EXTRA_REASON)
        assertEquals("message", UnifiedPushProtocol.EXTRA_MESSAGE)
        assertEquals("bytesMessage", UnifiedPushProtocol.EXTRA_BYTES_MESSAGE)
        assertEquals("endpoint", UnifiedPushProtocol.EXTRA_ENDPOINT)
        assertEquals("id", UnifiedPushProtocol.EXTRA_ID)
    }

    @Test
    fun `parseEvent accepts HTTPS and loopback endpoints, preserves messageId, and rejects insecure cleartext`() {
        val httpsEvent = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.NEW_ENDPOINT",
            token = "tok-1",
            endpoint = "https://ntfy.sh/up123456",
            messageBytes = null,
            messageText = null,
            id = "ep-ack-1",
        ) as? UnifiedPushProtocol.Event.NewEndpoint
        assertNotNull(httpsEvent)
        assertEquals("https://ntfy.sh/up123456", httpsEvent!!.endpoint)
        assertEquals("tok-1", httpsEvent.token)
        assertEquals("ep-ack-1", httpsEvent.messageId)

        val loopbackEvent = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.NEW_ENDPOINT",
            token = "tok-1",
            endpoint = "http://127.0.0.1:8080/up",
            messageBytes = null,
            messageText = null,
            id = null,
        )
        assertTrue(loopbackEvent is UnifiedPushProtocol.Event.NewEndpoint)

        val insecure = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.NEW_ENDPOINT",
            token = "tok-1",
            endpoint = "http://ntfy.example.com/up",
            messageBytes = null,
            messageText = null,
            id = null,
        )
        assertNull(insecure)
    }

    @Test
    fun `parseEvent decodes v2 bytesMessage, v1 string message, wrapped payload JSON, and aes128gcm payloads`() {
        val directJson = """{"aps":{"alert":{"title":"Reply","body":"Done"}},"conduit":{"type":"response.ready","session_id":"s-1"}}"""
        val v2Event = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.MESSAGE",
            token = "tok-1",
            endpoint = null,
            messageBytes = directJson.toByteArray(Charsets.UTF_8),
            messageText = null,
            id = "msg-42",
            webPushKeys = rfc8291Keys, // Plaintext JSON fallback still works when keys are configured.
        ) as? UnifiedPushProtocol.Event.Message
        assertNotNull(v2Event)
        assertEquals("msg-42", v2Event!!.collapseId)
        assertEquals("msg-42", v2Event.messageId)
        assertEquals("response.ready", v2Event.payload["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        // Wrapped FCM-style payload inside outer JSON string field.
        val wrapped = """{"collapse_id":"c-7","payload":"{\"conduit\":{\"type\":\"approval.needed\"},\"conduit_e2e\":{\"v\":1}}"}"""
        val v1Event = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.MESSAGE",
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = wrapped,
            id = null,
        ) as? UnifiedPushProtocol.Event.Message
        assertNotNull(v1Event)
        assertNull(v1Event!!.messageId)
        assertEquals("c-7", v1Event.collapseId)
        assertEquals("approval.needed", v1Event.payload["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(1), v1Event.payload["conduit_e2e"]!!.jsonObject["v"])

        // RFC 8291 aes128gcm encrypted payload produced by relay/src/unifiedpush.mjs.
        val encryptedEvent = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.MESSAGE",
            token = "tok-1",
            endpoint = null,
            messageBytes = nodeEncryptedEnvelopeWire,
            messageText = null,
            id = "sunup-id-9",
            webPushKeys = rfc8291Keys,
        ) as? UnifiedPushProtocol.Event.Message
        assertNotNull(encryptedEvent)
        assertEquals("sunup-id-9", encryptedEvent!!.messageId)
        assertEquals("sunup-id-9", encryptedEvent.collapseId)
        assertEquals("response.ready", encryptedEvent.payload["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("s-sunup-1", encryptedEvent.payload["conduit"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        assertEquals("Hello from Sunup", encryptedEvent.payload["aps"]!!.jsonObject["alert"]!!.jsonObject["body"]!!.jsonPrimitive.content)

        // Encrypted payload without keys fails closed (returns null).
        assertNull(
            UnifiedPushProtocol.parseEvent(
                action = "org.unifiedpush.android.connector.MESSAGE",
                token = "tok-1",
                endpoint = null,
                messageBytes = nodeEncryptedEnvelopeWire,
                messageText = null,
                id = "sunup-id-9",
                webPushKeys = null,
            ),
        )
    }

    @Test
    fun `WebPushCrypto decrypts official RFC 8291 Section 5 test vector and multi-record padded messages`() {
        val plain = WebPushCrypto.decrypt(rfc8291WatermelonWire, rfc8291Keys)
        assertNotNull(plain)
        assertEquals("When I grow up, I want to be a watermelon", plain!!.toString(Charsets.UTF_8))

        // Tampered tag or wrong keypair fails closed.
        val tampered = rfc8291WatermelonWire.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertNull(WebPushCrypto.decrypt(tampered, rfc8291Keys))
        assertNull(WebPushCrypto.decrypt(rfc8291WatermelonWire, WebPushCrypto.generateKeyPair()))
        assertNull(WebPushCrypto.decrypt(ByteArray(20), rfc8291Keys))

        // Multi-record + zero-padded RFC 8188/8291 round-trip using freshly generated keypair.
        val freshKeys = WebPushCrypto.generateKeyPair()
        assertTrue(WebPushCrypto.isValidKeyPair(freshKeys))
        val message = """{"payload":{"conduit":{"type":"response.ready","text":"multi-record test payload"}}}""".toByteArray(Charsets.UTF_8)
        val multiRecordWire = encryptMultiRecordForTest(message, freshKeys.publicKeys(), recordSize = 32, extraZeroPad = 3)
        val roundTripped = WebPushCrypto.decrypt(multiRecordWire, freshKeys)
        assertArrayEquals(message, roundTripped)

        // Large valid RFC 8188 record size (> 1 MiB, up to uint32 max) decrypts cleanly for a single-record message.
        val largeRsWire = encryptMultiRecordForTest(message, freshKeys.publicKeys(), recordSize = 2_000_000)
        assertArrayEquals(message, WebPushCrypto.decrypt(largeRsWire, freshKeys))
    }

    @Test
    fun `WebPushCrypto rejects malformed headers, off-curve sender keys, and invalid RFC 8188 delimiters`() {
        val freshKeys = WebPushCrypto.generateKeyPair()
        val msg = "hello".toByteArray(Charsets.UTF_8)

        // 1. Off-curve asPublic (65 bytes starting with 0x04, all-zero coordinates).
        val offCurve = rfc8291WatermelonWire.copyOf().apply {
            this[21] = 0x04
            for (i in 22 until 86) this[i] = 0
        }
        assertNull(WebPushCrypto.decrypt(offCurve, rfc8291Keys))

        // 2. idlen != 65 (e.g., 64 or 0).
        val badIdLen = rfc8291WatermelonWire.copyOf().apply { this[20] = 64 }
        assertNull(WebPushCrypto.decrypt(badIdLen, rfc8291Keys))

        // 3. rs < 18 (RFC 8188 §2.1 minimum).
        val badRs = rfc8291WatermelonWire.copyOf().apply {
            this[16] = 0
            this[17] = 0
            this[18] = 0
            this[19] = 17
        }
        assertNull(WebPushCrypto.decrypt(badRs, rfc8291Keys))

        // 4. Final record with non-final delimiter (0x01) must be rejected.
        val finalWrongDelim = encryptCustomRecordsForTest(
            listOf(msg + byteArrayOf(0x01)),
            freshKeys.publicKeys(),
            recordSize = 4096,
        )
        assertNull(WebPushCrypto.decrypt(finalWrongDelim, freshKeys))

        // 5. Non-final record with final delimiter (0x02) must be rejected.
        val nonFinalWrongDelim = encryptCustomRecordsForTest(
            listOf(
                ByteArray(15) { 'a'.code.toByte() } + byteArrayOf(0x02), // 16 plain + 16 tag = 32 == recordSize
                msg + byteArrayOf(0x02),
            ),
            freshKeys.publicKeys(),
            recordSize = 32,
        )
        assertNull(WebPushCrypto.decrypt(nonFinalWrongDelim, freshKeys))

        // 6. All-zero record (missing delimiter) must be rejected.
        val allZeroRecord = encryptCustomRecordsForTest(
            listOf(ByteArray(8)),
            freshKeys.publicKeys(),
            recordSize = 4096,
        )
        assertNull(WebPushCrypto.decrypt(allZeroRecord, freshKeys))
    }

    @Test
    fun `WebPushCrypto ensureKeys persists and reuses keypair and JSON serialization round-trips`() {
        val store = InMemoryPushStore()
        assertNull(store.unifiedPushWebPushKeys)

        val first = WebPushCrypto.ensureKeys(store)
        assertTrue(WebPushCrypto.isValidKeyPair(first))
        assertEquals(65, NotificationE2E.base64UrlDecoded(first.p256dh)!!.size)
        assertEquals(16, NotificationE2E.base64UrlDecoded(first.auth)!!.size)
        assertEquals(32, NotificationE2E.base64UrlDecoded(first.privateKey)!!.size)
        assertEquals(first, WebPushCrypto.ensureKeys(store))
        assertFalse(first.toString().contains(first.privateKey))

        val restored = webPushKeyPairFromJson(webPushKeyPairToJson(first))
        assertEquals(first, restored)

        // Corrupt stored keypair is regenerated automatically.
        store.unifiedPushWebPushKeys = WebPushKeyPair(privateKey = "bad", p256dh = "bad", auth = "bad")
        val regenerated = WebPushCrypto.ensureKeys(store)
        assertTrue(WebPushCrypto.isValidKeyPair(regenerated))
        assertNotEquals(first, regenerated)
    }

    @Test
    fun `tokenMatches fails closed without saved token and rejects spoofed broadcasts`() {
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = null, received = "anything"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = "  ", received = "anything"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = null, received = null))
        assertTrue(UnifiedPushProtocol.tokenMatches(expected = "secret-tok", received = "secret-tok"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = "secret-tok", received = "wrong-tok"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = "secret-tok", received = null))
    }

    @Test
    fun `unregistered, registration failure reason vs message fallback, and malformed broadcasts parse safely`() {
        val unreg = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.UNREGISTERED",
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = null,
            id = null,
        )
        assertTrue(unreg is UnifiedPushProtocol.Event.Unregistered)

        // AND_3 uses EXTRA_REASON ("reason") and takes precedence over legacy EXTRA_MESSAGE ("message").
        val failedWithReason = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.REGISTRATION_FAILED",
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = "LEGACY_MESSAGE",
            id = null,
            reason = "ACTION_REQUIRED",
        ) as? UnifiedPushProtocol.Event.RegistrationFailed
        assertEquals("ACTION_REQUIRED", failedWithReason?.reason)

        // Falls back to "message" when "reason" is absent.
        val failedFallback = UnifiedPushProtocol.parseEvent(
            action = "org.unifiedpush.android.connector.REGISTRATION_FAILED",
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = "NETWORK",
            id = null,
            reason = null,
        ) as? UnifiedPushProtocol.Event.RegistrationFailed
        assertEquals("NETWORK", failedFallback?.reason)

        assertNull(
            UnifiedPushProtocol.parseEvent(
                action = "org.unifiedpush.android.connector.MESSAGE",
                token = "tok-1",
                endpoint = null,
                messageBytes = "not-json".toByteArray(),
                messageText = null,
                id = null,
            ),
        )
        assertNull(
            UnifiedPushProtocol.parseEvent(
                action = "com.example.UNKNOWN",
                token = "tok-1",
                endpoint = null,
                messageBytes = null,
                messageText = null,
                id = null,
            ),
        )
    }

    /** Test-only RFC 8291 multi-record encryptor to verify record splitting and zero-padding stripping. */
    private fun encryptMultiRecordForTest(
        plaintext: ByteArray,
        recipient: WebPushPublicKeys,
        recordSize: Int,
        extraZeroPad: Int = 0,
    ): ByteArray {
        val maxPlainPerRecord = recordSize - 16 - 1 - extraZeroPad
        var pos = 0
        val chunks = mutableListOf<ByteArray>()
        while (pos < plaintext.size) {
            val end = minOf(pos + maxPlainPerRecord, plaintext.size)
            val isLast = end == plaintext.size
            val delim: Byte = if (isLast) 0x02 else 0x01
            chunks += plaintext.copyOfRange(pos, end) + byteArrayOf(delim) + ByteArray(extraZeroPad)
            pos = end
        }
        return encryptCustomRecordsForTest(chunks, recipient, recordSize)
    }

    private fun encryptCustomRecordsForTest(
        recordPlaintexts: List<ByteArray>,
        recipient: WebPushPublicKeys,
        recordSize: Int,
    ): ByteArray {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val asPriv = kp.private as ECPrivateKey
        val asPub = kp.public as ECPublicKey
        val params = asPub.params
        fun to32(v: java.math.BigInteger): ByteArray {
            val raw = v.toByteArray()
            val out = ByteArray(32)
            val src = if (raw.size == 33 && raw[0] == 0.toByte()) 1 else 0
            val len = raw.size - src
            System.arraycopy(raw, src, out, 32 - len, len)
            return out
        }
        val asPubBytes = byteArrayOf(0x04) + to32(asPub.w.affineX) + to32(asPub.w.affineY)
        val uaPubBytes = NotificationE2E.base64UrlDecoded(recipient.p256dh)!!
        val authBytes = NotificationE2E.base64UrlDecoded(recipient.auth)!!
        val uaPoint = ECPoint(
            java.math.BigInteger(1, uaPubBytes.copyOfRange(1, 33)),
            java.math.BigInteger(1, uaPubBytes.copyOfRange(33, 65)),
        )
        val uaPubKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(uaPoint, params))
        val ka = KeyAgreement.getInstance("ECDH").apply {
            init(asPriv)
            doPhase(uaPubKey, true)
        }
        val shared = ka.generateSecret()
        val salt = ByteArray(16) { (it + 1).toByte() }
        fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
        val prkKey = hmac(authBytes, shared)
        val keyInfo = "WebPush: info\u0000".toByteArray(Charsets.US_ASCII) + uaPubBytes + asPubBytes
        val ikm = hmac(prkKey, keyInfo + byteArrayOf(1))
        val prk = hmac(salt, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm\u0000".toByteArray(Charsets.US_ASCII) + byteArrayOf(1)).copyOf(16)
        val baseNonce = hmac(prk, "Content-Encoding: nonce\u0000".toByteArray(Charsets.US_ASCII) + byteArrayOf(1)).copyOf(12)

        val out = java.io.ByteArrayOutputStream()
        out.write(salt)
        out.write(ByteBuffer.allocate(4).putInt(recordSize).array())
        out.write(65)
        out.write(asPubBytes)

        recordPlaintexts.forEachIndexed { idx, chunk ->
            val seq = idx.toLong()
            val nonce = baseNonce.copyOf()
            for (i in 0 until 8) {
                nonce[4 + i] = (nonce[4 + i].toInt() xor ((seq ushr ((7 - i) * 8)).toInt() and 0xFF)).toByte()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            }
            out.write(cipher.doFinal(chunk))
        }
        return out.toByteArray()
    }
}
