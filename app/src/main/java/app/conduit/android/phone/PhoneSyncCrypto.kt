package app.conduit.android.phone

import app.conduit.android.location.SealingScheme
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.ChaCha20Poly1305
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** End-to-end sealing for `/api/plugins/conduit_push/phone/...` (`conduit-phone-v1`). */
object PhoneCrypto {
    const val EXTRA_EXCHANGE_REQUEST = "exchangeRequest"
    const val EXTRA_EXCHANGE_ANSWER = "exchangeAnswer"
    private const val AAD_TAG = "conduit-phone/1"

    val scheme = SealingScheme(
        salt = "conduit-phone-v1",
        ingestInfo = "conduit-phone-v1 ingest device-to-host",
        kidLabel = "conduit-phone-kid\n",
        aadTag = AAD_TAG,
        extraInfos = mapOf(
            EXTRA_EXCHANGE_REQUEST to "conduit-phone-v1 exchange device-to-host",
            EXTRA_EXCHANGE_ANSWER to "conduit-phone-v1 exchange host-to-device",
        ),
    )

    fun exchangeAad(direction: String, op: String, kid: String, deviceId: String, callId: String): ByteArray =
        "$AAD_TAG\nexchange-$direction\nop=$op\nkid=$kid\ndev=$deviceId\ncall=$callId".toByteArray()

    /** The `/phone/exchange` request body sealed with the device-to-host exchange key. */
    fun exchangeEnvelope(
        plaintext: ByteArray,
        op: String,
        key: SealingScheme.SessionKey,
        deviceId: String = key.deviceId,
        callId: String,
    ): JsonObject {
        val rawKey = key.extras[EXTRA_EXCHANGE_REQUEST] ?: throw SealingScheme.Failure("missing exchange request key")
        val sealed = ChaCha20Poly1305(rawKey).encrypt(plaintext, exchangeAad("request", op, key.kid, deviceId, callId))
        return buildJsonObject {
            put("v", 1)
            put("device_id", deviceId)
            put("kid", key.kid)
            put("call_id", callId)
            put("op", op)
            put("nonce", NotificationE2E.base64Url(sealed.copyOfRange(0, SealingScheme.NONCE_BYTES)))
            put("ct", NotificationE2E.base64Url(sealed.copyOfRange(SealingScheme.NONCE_BYTES, sealed.size)))
        }
    }

    /** Opens the host's sealed `{nonce, ct}` answer to `/phone/exchange`, or null on failure. */
    fun openExchangeAnswer(
        answer: JsonElement?,
        op: String,
        key: SealingScheme.SessionKey,
        deviceId: String = key.deviceId,
        callId: String,
    ): ByteArray? = key.extras[EXTRA_EXCHANGE_ANSWER]?.let { rawKey ->
        SealingScheme.openSealed(answer, rawKey, exchangeAad("answer", op, key.kid, deviceId, callId))
    }
}
