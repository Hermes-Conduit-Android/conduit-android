package app.conduit.android.phone

import app.conduit.android.location.SealingScheme
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

class PhoneSyncCryptoTest {

    private fun agreePair(deviceId: String = "dev0123456789abcdef"): Pair<SealingScheme.SessionKey, SealingScheme.SessionKey> {
        val device = PhoneCrypto.scheme.newDeviceKeys()
        val hostPriv = X25519.generatePrivateKey()
        val hostPub = X25519.publicFromPrivate(hostPriv)
        val kid = PhoneCrypto.scheme.keyId(device.publicKey, hostPub)

        val phoneKey = PhoneCrypto.scheme.agree(device, deviceId, NotificationE2E.base64Url(hostPub), kid)

        val shared = X25519.computeSharedSecret(hostPriv, device.publicKey)
        fun hostDerive(purpose: String): ByteArray {
            val info = purpose.toByteArray() + "\n$deviceId\n".toByteArray() + device.publicKey + hostPub
            return Hkdf.computeHkdf("HmacSha256", shared, "conduit-phone-v1".toByteArray(), info, 32)
        }
        val hostKey = SealingScheme.SessionKey(
            kid = kid,
            key = hostDerive("conduit-phone-v1 ingest device-to-host"),
            deviceId = deviceId,
            extras = mapOf(
                PhoneCrypto.EXCHANGE_REQUEST_KEY to hostDerive("conduit-phone-v1 exchange device-to-host"),
                PhoneCrypto.EXCHANGE_ANSWER_KEY to hostDerive("conduit-phone-v1 exchange host-to-device"),
            ),
        )
        return phoneKey to hostKey
    }

    @Test
    fun `keyId matches conduit-phone-kid SHA-256 first 32 hex chars`() {
        val devPub = ByteArray(32) { it.toByte() }
        val hostPub = ByteArray(32) { (it + 32).toByte() }
        val expected = MessageDigest.getInstance("SHA-256")
            .digest("conduit-phone-kid\n".toByteArray() + devPub + hostPub)
            .joinToString("") { "%02x".format(it) }
            .take(32)
        assertEquals(expected, PhoneCrypto.scheme.keyId(devPub, hostPub))
    }

    @Test
    fun `agree rejects mismatched kid or malformed host key`() {
        val device = PhoneCrypto.scheme.newDeviceKeys()
        val hostPub = X25519.publicFromPrivate(X25519.generatePrivateKey())
        try {
            PhoneCrypto.scheme.agree(device, "dev1", NotificationE2E.base64Url(hostPub), "0".repeat(32))
            fail("Expected kid mismatch failure")
        } catch (e: SealingScheme.Failure) {
            assertTrue(e.message.orEmpty().contains("key id"))
        }
        try {
            PhoneCrypto.scheme.agree(device, "dev1", "not-32-bytes", "0".repeat(32))
            fail("Expected malformed host key failure")
        } catch (e: SealingScheme.Failure) {
            assertTrue(e.message.orEmpty().contains("malformed"))
        }
    }

    @Test
    fun `three derived HKDF keys are distinct and match host side`() {
        val (phoneKey, hostKey) = agreePair()
        assertArrayEquals(hostKey.key, phoneKey.key)
        assertArrayEquals(hostKey.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY], phoneKey.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY])
        assertArrayEquals(hostKey.extras[PhoneCrypto.EXCHANGE_ANSWER_KEY], phoneKey.extras[PhoneCrypto.EXCHANGE_ANSWER_KEY])
        assertFalse(phoneKey.key.contentEquals(phoneKey.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY]))
        assertFalse(phoneKey.key.contentEquals(phoneKey.extras[PhoneCrypto.EXCHANGE_ANSWER_KEY]))
        assertFalse(
            phoneKey.extras[PhoneCrypto.EXCHANGE_REQUEST_KEY]!!
                .contentEquals(phoneKey.extras[PhoneCrypto.EXCHANGE_ANSWER_KEY]),
        )
    }

    @Test
    fun `ingest envelope round-trips and rejects tampered AAD or tag`() {
        val (phoneKey, hostKey) = agreePair("dev-ingest")
        val plain = """{"batch_id":"b1","events":{"full":true}}""".toByteArray()
        val env = PhoneCrypto.scheme.envelope(plain, phoneKey, batchId = "b1")
        assertEquals("1", env["v"]?.jsonPrimitive?.content)
        assertEquals("dev-ingest", env["device_id"]?.jsonPrimitive?.content)
        assertEquals(phoneKey.kid, env["kid"]?.jsonPrimitive?.content)
        assertEquals("b1", env["batch_id"]?.jsonPrimitive?.content)

        val opened = PhoneCrypto.scheme.open(env, hostKey)
        assertNotNull(opened)
        assertArrayEquals(plain, opened)

        // Tampered batch_id breaks AAD authentication.
        val wrongBatch = JsonObject(env + ("batch_id" to JsonPrimitive("b2")))
        assertNull(PhoneCrypto.scheme.open(wrongBatch, hostKey))

        // Tampered ciphertext breaks Poly1305 tag.
        val rawCt = NotificationE2E.base64UrlDecoded(env["ct"]!!.jsonPrimitive.content)!!
        rawCt[0] = (rawCt[0].toInt() xor 0xFF).toByte()
        val tamperedCt = JsonObject(env + ("ct" to JsonPrimitive(NotificationE2E.base64Url(rawCt))))
        assertNull(PhoneCrypto.scheme.open(tamperedCt, hostKey))
    }

    @Test
    fun `exchange request and answer round-trip with exact AAD binding`() {
        val (phoneKey, hostKey) = agreePair("dev-ex")
        val reqPlain = """{"call_id":"c1","results":[]}""".toByteArray()
        val reqEnv = PhoneCrypto.exchangeEnvelope(reqPlain, op = "changes", key = phoneKey, callId = "c1")
        assertEquals("changes", reqEnv["op"]?.jsonPrimitive?.content)
        assertEquals("c1", reqEnv["call_id"]?.jsonPrimitive?.content)

        val openedReq = PhoneCrypto.openExchangeRequest(reqEnv, op = "changes", key = hostKey)
        assertArrayEquals(reqPlain, openedReq)
        // Wrong op fails AAD check.
        assertNull(PhoneCrypto.openExchangeRequest(reqEnv, op = "voice", key = hostKey))

        val ansPlain = """{"call_id":"c1","changes":[]}""".toByteArray()
        val ansEnv = PhoneCrypto.sealExchangeAnswer(ansPlain, op = "changes", key = hostKey, callId = "c1")
        assertArrayEquals(ansPlain, PhoneCrypto.openExchangeAnswer(ansEnv, op = "changes", key = phoneKey, callId = "c1"))

        // Wrong callId, wrong op, or wrong direction key all fail.
        assertNull(PhoneCrypto.openExchangeAnswer(ansEnv, op = "changes", key = phoneKey, callId = "c2"))
        assertNull(PhoneCrypto.openExchangeAnswer(ansEnv, op = "voice", key = phoneKey, callId = "c1"))
        assertNull(PhoneCrypto.openExchangeAnswer(reqEnv, op = "changes", key = phoneKey, callId = "c1"))
    }
}
