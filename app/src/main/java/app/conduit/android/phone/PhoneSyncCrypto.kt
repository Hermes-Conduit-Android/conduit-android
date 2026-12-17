package app.conduit.android.phone

import app.conduit.android.location.SealingScheme
import app.conduit.android.location.string
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.ChaCha20Poly1305
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * End-to-end sealing for calendar, reminders, and phone sync (`conduit-phone-v1`),
 * ported from iOS `Conduit/Phone/PhoneSyncCrypto.swift`.
 */
object PhoneCrypto {
    const val EXCHANGE_REQUEST_KEY = "exchangeRequest"
    const val EXCHANGE_ANSWER_KEY = "exchangeAnswer"
    private const val AAD_TAG = "conduit-phone/1"

    val scheme = SealingScheme(
        salt = "conduit-phone-v1",
        ingestInfo = "conduit-phone-v1 ingest device-to-host",
        kidLabel = "conduit-phone-kid\n",
        aadTag = AAD_TAG,
        extraInfos = mapOf(
            EXCHANGE_REQUEST_KEY to "conduit-phone-v1 exchange device-to-host",
            EXCHANGE_ANSWER_KEY to "conduit-phone-v1 exchange host-to-device",
        ),
    )

    fun exchangeAad(direction: String, op: String, kid: String, deviceId: String, callId: String): ByteArray =
        "$AAD_TAG\nexchange-$direction\nop=$op\nkid=$kid\ndev=$deviceId\ncall=$callId".toByteArray()

    fun exchangeEnvelope(
        plaintext: ByteArray, op: String, key: SealingScheme.SessionKey,
        deviceId: String = key.deviceId, callId: String,
    ): JsonObject {
        val (nonce, ct) = seal("request", EXCHANGE_REQUEST_KEY, plaintext, op, key, deviceId, callId)
        return buildJsonObject {
            put("v", 1); put("device_id", deviceId); put("kid", key.kid)
            put("call_id", callId); put("op", op); put("nonce", nonce); put("ct", ct)
        }
    }

    fun openExchangeAnswer(
        answer: JsonElement?, op: String, key: SealingScheme.SessionKey,
        deviceId: String = key.deviceId, callId: String,
    ): ByteArray? = open("answer", EXCHANGE_ANSWER_KEY, answer, op, key, deviceId, callId)

    internal fun openExchangeRequest(envelope: JsonObject, op: String, key: SealingScheme.SessionKey): ByteArray? {
        val callId = envelope.string("call_id") ?: return null
        return open("request", EXCHANGE_REQUEST_KEY, envelope, op, key, envelope.string("device_id") ?: key.deviceId, callId)
    }

    internal fun sealExchangeAnswer(
        plaintext: ByteArray, op: String, key: SealingScheme.SessionKey,
        deviceId: String = key.deviceId, callId: String,
    ): JsonObject {
        val (nonce, ct) = seal("answer", EXCHANGE_ANSWER_KEY, plaintext, op, key, deviceId, callId)
        return buildJsonObject { put("nonce", nonce); put("ct", ct) }
    }

    private fun seal(
        direction: String, keyName: String, plaintext: ByteArray, op: String,
        key: SealingScheme.SessionKey, deviceId: String, callId: String,
    ): Pair<String, String> {
        val raw = key.extras[keyName] ?: throw SealingScheme.Failure("missing $keyName key")
        val sealed = ChaCha20Poly1305(raw).encrypt(plaintext, exchangeAad(direction, op, key.kid, deviceId, callId))
        return NotificationE2E.base64Url(sealed.copyOfRange(0, SealingScheme.NONCE_BYTES)) to
            NotificationE2E.base64Url(sealed.copyOfRange(SealingScheme.NONCE_BYTES, sealed.size))
    }

    private fun open(
        direction: String, keyName: String, body: JsonElement?, op: String,
        key: SealingScheme.SessionKey, deviceId: String, callId: String,
    ): ByteArray? {
        val raw = key.extras[keyName] ?: return null
        return SealingScheme.openSealed(body, raw, exchangeAad(direction, op, key.kid, deviceId, callId))
    }
}
