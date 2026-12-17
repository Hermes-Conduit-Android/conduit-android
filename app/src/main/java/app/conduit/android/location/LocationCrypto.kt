package app.conduit.android.location

import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.ChaCha20Poly1305
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/**
 * Sealed end-to-end uploads, ported from iOS `Shared/Location/LocationCrypto.swift`
 * and `Conduit/Health/HealthSyncCrypto.swift`: the phone and the Hermes profile
 * agree a key by X25519 (`POST …/key`); every batch is sealed with
 * ChaCha20-Poly1305 under an HKDF-SHA256 key, and the associated data binds it to
 * the key id, the device and the batch id. Location and health each have their own
 * labels and keys, so either can be on, off or wiped without the other.
 *
 * Pure Kotlin on Tink (pure Java, works on minSdk 26). Must match the notifier's
 * stores; both check a vector in the plugin's tests.
 */
class SealingScheme(
    private val salt: String,
    private val ingestInfo: String,
    private val kidLabel: String,
    private val aadTag: String,
    /** The other directions agreed in the same step (voice reads, maps); each gets its own key. */
    private val extraInfos: Map<String, String> = emptyMap(),
) {
    class Failure(message: String) : Exception(message)

    /** The agreed key as this phone keeps it. [extras] holds the per-direction keys by name. */
    class SessionKey(val kid: String, val key: ByteArray, val deviceId: String, val extras: Map<String, ByteArray> = emptyMap())

    /** A fresh device key pair: private scalar and public key. */
    class DeviceKeys(val privateKey: ByteArray, val publicKey: ByteArray)

    fun newDeviceKeys(): DeviceKeys {
        val priv = X25519.generatePrivateKey()
        return DeviceKeys(priv, X25519.publicFromPrivate(priv))
    }

    fun keyId(devicePublic: ByteArray, hostPublic: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(kidLabel.toByteArray() + devicePublic + hostPublic)
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /** The key both sides derive once the host answers `…/key`. */
    fun agree(device: DeviceKeys, deviceId: String, hostPublicKey: String, kid: String): SessionKey {
        val hostPublic = NotificationE2E.base64UrlDecoded(hostPublicKey)?.takeIf { it.size == 32 }
            ?: throw Failure("malformed host key")
        // The host derives the id the same way: a mismatch means the answer isn't for this key.
        if (keyId(device.publicKey, hostPublic) != kid) throw Failure("key id mismatch")
        val shared = try {
            X25519.computeSharedSecret(device.privateKey, hostPublic)
        } catch (e: java.security.GeneralSecurityException) {
            throw Failure("malformed host key")
        }

        fun derived(purpose: String): ByteArray {
            val info = purpose.toByteArray() + "\n$deviceId\n".toByteArray() + device.publicKey + hostPublic
            return Hkdf.computeHkdf("HmacSha256", shared, salt.toByteArray(), info, 32)
        }
        return SessionKey(kid, derived(ingestInfo), deviceId, extraInfos.mapValues { derived(it.value) })
    }

    fun aad(kid: String, deviceId: String, batchId: String): ByteArray =
        taggedAad("ingest", kid, deviceId, batchId)

    /** Associated data for a sealed reply in one direction ([tag] is "spots" for Walking past). */
    fun taggedAad(tag: String, kid: String, deviceId: String, batchId: String): ByteArray =
        listOf(aadTag, tag, "kid=$kid", "dev=$deviceId", "batch=$batchId").joinToString("\n").toByteArray()

    /** The `…/ingest` body for a batch's JSON. */
    fun envelope(plaintext: ByteArray, key: SessionKey, batchId: String, deviceId: String = key.deviceId): JsonObject {
        // Tink prepends its random 12-byte nonce; the wire carries it apart from ciphertext+tag.
        val sealed = ChaCha20Poly1305(key.key).encrypt(plaintext, aad(key.kid, deviceId, batchId))
        return envelopeOf(key.kid, deviceId, batchId, sealed.copyOfRange(0, NONCE_BYTES), sealed.copyOfRange(NONCE_BYTES, sealed.size))
    }

    private fun envelopeOf(kid: String, deviceId: String, batchId: String, nonce: ByteArray, ct: ByteArray): JsonObject =
        JsonObject(
            mapOf<String, JsonElement>(
                "v" to JsonPrimitive(1),
                "device_id" to JsonPrimitive(deviceId),
                "kid" to JsonPrimitive(kid),
                "batch_id" to JsonPrimitive(batchId),
                "nonce" to JsonPrimitive(NotificationE2E.base64Url(nonce)),
                "ct" to JsonPrimitive(NotificationE2E.base64Url(ct)),
            ),
        )

    /**
     * Opens a host's sealed reply (`{nonce, ct}`, base64url) under [tag]'s
     * associated data; null when there is none, it doesn't open, or it is
     * malformed (iOS `openSpotsPlaintext`, with the tag left to the caller).
     */
    fun openReply(tag: String, reply: JsonElement?, key: SessionKey, batchId: String): ByteArray? =
        openSealed(reply, key.key, taggedAad(tag, key.kid, key.deviceId, batchId))

    /** Opens an envelope this scheme sealed: a test, and nothing else, needs it on the phone. */
    fun open(envelope: JsonObject, key: SessionKey): ByteArray? {
        val batchId = (envelope["batch_id"] as? JsonPrimitive)?.content ?: return null
        return openSealed(envelope, key.key, aad(key.kid, key.deviceId, batchId))
    }

    companion object {
        const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16

        /** Opens a `{nonce, ct}` ChaCha20-Poly1305 body under [rawKey] and [aad]; null when malformed or invalid. */
        fun openSealed(body: JsonElement?, rawKey: ByteArray, aad: ByteArray): ByteArray? {
            val obj = body as? JsonObject ?: return null
            val nonce = (obj["nonce"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.let(NotificationE2E::base64UrlDecoded) ?: return null
            val ct = (obj["ct"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.let(NotificationE2E::base64UrlDecoded) ?: return null
            if (nonce.size != NONCE_BYTES || ct.size < TAG_BYTES) return null
            return try {
                ChaCha20Poly1305(rawKey).decrypt(nonce + ct, aad)
            } catch (_: java.security.GeneralSecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

object LocationCrypto {
    /** Location's labels (iOS `LocationCrypto`). The maps keys iOS agrees are left out: Android answers no maps lookups. */
    val scheme = SealingScheme(
        salt = "conduit-location-v1",
        ingestInfo = "conduit-location-v1 ingest device-to-host",
        kidLabel = "conduit-location-kid\n",
        aadTag = "conduit-location/1",
        extraInfos = mapOf(
            "voiceRequest" to "conduit-location-v1 voice device-to-host",
            "voiceAnswer" to "conduit-location-v1 voice host-to-device",
            "mapsRequest" to "conduit-location-v1 maps host-to-device",
            "mapsAnswer" to "conduit-location-v1 maps device-to-host",
        ),
    )

    /**
     * The reply to a batch that carried `spot_entries`, sealed by the host
     * with the ingest key under its own associated data (iOS `spotsAAD` /
     * `openSpotsPlaintext`); nil when there's none or it doesn't open.
     */
    fun openSpotsReply(reply: JsonElement?, key: SealingScheme.SessionKey, batchId: String): ByteArray? =
        scheme.openReply("spots", reply, key, batchId)
}

object HealthCrypto {
    /** Health's labels (iOS `HealthSyncCrypto`). */
    val scheme = SealingScheme(
        salt = "conduit-health-v1",
        ingestInfo = "conduit-health-v1 ingest device-to-host",
        kidLabel = "conduit-health-kid\n",
        aadTag = "conduit-health/1",
        extraInfos = mapOf(
            "voiceRequest" to "conduit-health-v1 voice device-to-host",
            "voiceAnswer" to "conduit-health-v1 voice host-to-device",
        ),
    )
}
