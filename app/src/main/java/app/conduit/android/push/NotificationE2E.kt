package app.conduit.android.push

import com.google.crypto.tink.subtle.ChaCha20Poly1305
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encrypted notification content (#431), the Android port of iOS
 * `Shared/NotificationE2E.swift`.
 *
 * Each relay pairing gets a 32-byte root secret created on this phone and
 * handed to the Hermes notifier plugin over the dashboard connection, so it
 * never passes through the push relay or FCM. Both sides derive separate keys
 * from it with HKDF-SHA256 (gateway → device content, device → gateway clarify
 * answers) and seal with ChaCha20-Poly1305. The associated data binds every
 * envelope to its pairing and to the fields the relay can see.
 *
 * Wire format and derivation mirror the plugin's `e2e.py`; the unit tests
 * check both against vectors it produced (`fixtures/e2e_vectors.json`).
 *
 * ChaCha20-Poly1305 comes from Tink (already on the classpath through
 * `androidx.security:security-crypto`): `javax.crypto` only knows
 * "ChaCha20-Poly1305" from API 28 and this app's minSdk is 26, while Tink's
 * implementation is pure Java and runs everywhere. Tink's `Aead` always takes
 * a random nonce and returns it prepended, so the envelope's own 12-byte nonce
 * is put in front of the ciphertext for opening (the protocol carries it
 * out-of-band).
 *
 * Pure Kotlin/JVM: no Android classes, so the crypto can be tested on the JVM.
 */
object NotificationE2E {

    /** The payload member carrying the envelope (iOS `userInfoKey`). */
    const val userInfoKey = "conduit_e2e"

    /** A push older than this is stale and shows generic text. */
    const val maxAgeMs: Long = 24 * 60 * 60 * 1000

    /** A push this far in the future is not trusted either. */
    const val maxClockSkewMs: Long = 60 * 60 * 1000

    /**
     * A key this old is rotated with a new handover (plugin
     * `e2e.KEY_MAX_AGE_S`).
     */
    const val keyMaxAgeMs: Long = 7L * 24 * 3600 * 1000

    /**
     * How long a replaced key is kept, here and on the host: pushes and
     * answers sealed with it before the rotation still open (plugin
     * `e2e.PREVIOUS_KEY_GRACE_S`).
     */
    const val previousKeyGraceMs: Long = 7L * 24 * 3600 * 1000

    private val SALT = "conduit-e2e-v1".toByteArray(Charsets.UTF_8)
    private val PUSH_INFO = "conduit-e2e-v1 push gateway-to-device".toByteArray(Charsets.UTF_8)
    private val ANSWER_INFO = "conduit-e2e-v1 answer device-to-gateway".toByteArray(Charsets.UTF_8)
    private const val AAD_TAG = "conduit-e2e/1"

    private const val NONCE_BYTES = 12
    private const val SECRET_BYTES = 32
    private const val TAG_BYTES = 16
    private const val MAX_INFLATED_BYTES = 64 * 1024

    private val KID = Regex("^[0-9a-f]{32}$")
    private val TOKEN = Regex("^[0-9a-f]{16}$")
    private val B64URL = Regex("^[A-Za-z0-9_-]*$")

    private val random = SecureRandom()

    /** The two directional keys of one pairing. */
    class Keys(val push: ByteArray, val answer: ByteArray)

    /** HKDF-SHA256 (RFC 5869) for the push and answer keys of [secret]. */
    fun keys(secret: ByteArray): Keys = Keys(hkdf(secret, PUSH_INFO), hkdf(secret, ANSWER_INFO))

    /** One pairing's key as this phone stores it (iOS `E2EKeyRecord`). */
    data class KeyRecord(
        val kid: String,
        val secret: ByteArray,
        val installationId: String,
        val gatewayId: String,
        val dashboardId: String?,
        val profile: String?,
        val createdAt: Long,
        /** When a rotation replaced this key; it still opens pushes. */
        val retiredAt: Long? = null,
    ) {
        fun retired(at: Long?): KeyRecord = copy(retiredAt = at)

        // ByteArray's identity equals would make two records of one key unequal.
        override fun equals(other: Any?): Boolean =
            other is KeyRecord && kid == other.kid && secret.contentEquals(other.secret) &&
                installationId == other.installationId && gatewayId == other.gatewayId &&
                dashboardId == other.dashboardId && profile == other.profile &&
                createdAt == other.createdAt && retiredAt == other.retiredAt

        override fun hashCode(): Int = kid.hashCode()
    }

    /** The `conduit_e2e` object exactly as the relay forwarded it. */
    class Envelope(
        val kid: String,
        val msg: String,
        val iat: Long,
        val tok: String,
        val z: Int,
        val req: String,
        val nonce: ByteArray,
        val ciphertext: ByteArray,
    ) {
        /** Identifies one sealed message across deliveries (replay checks). */
        val replayKey: String get() = "$kid:$msg"

        companion object {
            /** The envelope in [value], or null when it isn't one this build reads. */
            fun parse(value: JsonObject?): Envelope? {
                if (value == null) return null
                if (value.int("v") != 1) return null
                val kid = value.string("kid")?.takeIf { KID.matches(it) } ?: return null
                val msg = value.string("msg")?.takeIf { it.isNotEmpty() } ?: return null
                val iat = (value["iat"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: return null
                val tok = value.string("tok")?.takeIf { TOKEN.matches(it) } ?: return null
                val z = value.int("z")?.takeIf { it == 0 || it == 1 } ?: return null
                val req = value.string("req") ?: return null
                val nonce = value.string("n")?.let { base64UrlDecoded(it) }
                    ?.takeIf { it.size == NONCE_BYTES } ?: return null
                val ciphertext = value.string("ct")?.let { base64UrlDecoded(it) }
                    ?.takeIf { it.size >= TAG_BYTES } ?: return null
                return Envelope(kid, msg, iat, tok, z, req, nonce, ciphertext)
            }
        }
    }

    /** How a delivered notification may be used (iOS `Evaluation`). */
    sealed interface Evaluation {
        /** No envelope, from a pairing that never set up encryption: plaintext. */
        data object Legacy : Evaluation

        /** Unauthenticated: generic text only, no routing and no decision card. */
        data class Untrusted(val type: String?) : Evaluation

        data class Verified(
            val record: KeyRecord,
            val envelope: Envelope,
            val type: String,
            /** The decrypted content: title, body, session_id, profile, decision… */
            val content: JsonObject,
        ) : Evaluation {
            /**
             * The routing payload read after a tap, built only from
             * authenticated data: the decrypted content, the type bound in the
             * associated data, and the gateway and dashboard this key was
             * provisioned for (never the relay's routing stub).
             */
            fun routingPayload(): JsonObject {
                val routed = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
                for ((key, value) in content) {
                    if (key !in BANNER_FIELDS) routed[key] = value
                }
                routed["type"] = JsonPrimitive(type)
                routed["gateway_id"] = JsonPrimitive(record.gatewayId)
                record.dashboardId?.let { routed["dashboard_id"] = JsonPrimitive(it) }
                return JsonObject(routed)
            }
        }
    }

    /** The content fields a banner shows, which are not routing. */
    private val BANNER_FIELDS = setOf("title", "body", "title_label", "session_title", "headline", "place")

    /** The routing fields that say which push this is and where it's from. */
    private val ROUTING_IDENTITY = listOf("type", "session_id", "profile", "gateway", "gateway_id", "dashboard_id")

    /** The relay's routing stub (top-level `conduit`, else `body.conduit`). */
    fun routingStub(userInfo: JsonObject): JsonObject? =
        userInfo["conduit"] as? JsonObject ?: ((userInfo["body"] as? JsonObject)?.get("conduit") as? JsonObject)

    /**
     * A plaintext push's routing, from the copy that carries the most. The
     * relay keeps a structured decision, a call's details, a turn's room and a report's feed
     * only in `body.conduit`, with the top-level `conduit` reduced to a routing
     * stub for raw readers, so whichever copy carries one wins, nested first.
     */
    fun plaintextRouting(userInfo: JsonObject): JsonObject {
        val direct = userInfo["conduit"] as? JsonObject
        val nested = (userInfo["body"] as? JsonObject)?.get("conduit") as? JsonObject

        fun carriesMore(copy: JsonObject?): Boolean =
            copy?.get("decision") is JsonObject || copy?.get("call") is JsonObject || copy?.get("room") is JsonObject ||
                copy?.get("feed") is JsonObject

        fun agreesWithStub(copy: JsonObject): Boolean {
            if (direct == null) return true
            return ROUTING_IDENTITY.all { (copy[it] as? JsonPrimitive)?.contentOrNull == (direct[it] as? JsonPrimitive)?.contentOrNull }
        }
        if (nested != null && carriesMore(nested) && agreesWithStub(nested)) return nested
        if (carriesMore(direct)) return direct ?: JsonObject(emptyMap())
        return direct ?: nested ?: JsonObject(emptyMap())
    }

    /**
     * Whether a delivered push may be used, the Android port of iOS
     * `NotificationE2E.evaluate`.
     *
     * @param knownGatewayIds the keyless relay pairings plaintext may still be
     *   trusted from (see [knownGatewayIds]); frozen when the first key was
     *   stored.
     * @param keysProvisioned whether this phone ever stored a key: with it set,
     *   an empty [records] means the keys couldn't be read, so any pairing may
     *   be an encrypted one.
     */
    fun evaluate(
        userInfo: JsonObject,
        records: List<KeyRecord>,
        knownGatewayIds: Set<String>,
        keysProvisioned: Boolean,
        now: Long = System.currentTimeMillis(),
    ): Evaluation {
        val stub = routingStub(userInfo)
        val type = stub?.string("type")?.trim()?.takeIf { it.isNotEmpty() }
        val envelopeObject = userInfo[userInfoKey] as? JsonObject
            ?: return plaintextEvaluation(stub, type, records, knownGatewayIds, keysProvisioned)
        val envelope = Envelope.parse(envelopeObject) ?: return Evaluation.Untrusted(type)
        val kind = type ?: return Evaluation.Untrusted(null)
        val record = records.firstOrNull { it.kid == envelope.kid } ?: return Evaluation.Untrusted(type)
        val issuedAt = envelope.iat * 1000
        if (issuedAt < now - maxAgeMs || issuedAt > now + maxClockSkewMs) return Evaluation.Untrusted(type)
        val aad = pushAad(
            kid = record.kid,
            installationId = record.installationId,
            gatewayId = record.gatewayId,
            msg = envelope.msg,
            type = kind,
            iat = envelope.iat,
            tok = envelope.tok,
            z = envelope.z,
            requestId = envelope.req,
        )
        val opened = open(keys(record.secret).push, envelope.nonce, envelope.ciphertext, aad)
            ?: return Evaluation.Untrusted(type)
        val content = readContent(opened, compressed = envelope.z == 1) ?: return Evaluation.Untrusted(type)
        // A decision answers to the request the ciphertext is bound to.
        val decision = content["decision"] as? JsonObject
        val requestId = decision?.string("request_id")
        if (requestId != null && requestId != envelope.req) return Evaluation.Untrusted(type)
        return Evaluation.Verified(record, envelope, kind, content)
    }

    private fun plaintextEvaluation(
        stub: JsonObject?,
        type: String?,
        records: List<KeyRecord>,
        knownGatewayIds: Set<String>,
        keysProvisioned: Boolean,
    ): Evaluation {
        // With no key at all, today's plaintext behavior. Once this phone
        // holds any key, plaintext is trusted only from a keyless pairing it
        // already knew about when it stored its first key: naming a keyed
        // pairing, no pairing, or any pairing listed since is a downgrade.
        if (records.isEmpty()) {
            // Keys were stored but none could be read: every pairing may be
            // an encrypted one, so no plaintext is trusted.
            return if (keysProvisioned) Evaluation.Untrusted(type) else Evaluation.Legacy
        }
        val gatewayId = stub?.string("gateway_id")?.trim().orEmpty()
        if (gatewayId.isEmpty() || gatewayId !in knownGatewayIds || records.any { it.gatewayId == gatewayId }) {
            return Evaluation.Untrusted(type)
        }
        return Evaluation.Legacy
    }

    /** The key this phone can still seal a pairing's answers with: the newest not replaced. */
    fun currentRecord(gatewayId: String, installationId: String?, records: List<KeyRecord>): KeyRecord? =
        records
            .filter { it.gatewayId == gatewayId && it.installationId == installationId && it.retiredAt == null }
            .maxByOrNull { it.createdAt }

    /** Replaced keys past the grace period, which nothing opens with anymore. */
    fun expiredRecords(records: List<KeyRecord>, now: Long = System.currentTimeMillis()): List<KeyRecord> =
        records.filter { record -> record.retiredAt?.let { now - it >= previousKeyGraceMs } ?: false }

    /** A new pairing key: a random secret and an unrelated random key id (iOS `newRecord`). */
    fun newRecord(
        installationId: String,
        gatewayId: String,
        dashboardId: String?,
        profile: String?,
        now: Long = System.currentTimeMillis(),
    ): KeyRecord = KeyRecord(
        kid = newKid(),
        secret = randomBytes(SECRET_BYTES),
        installationId = installationId,
        gatewayId = gatewayId,
        dashboardId = dashboardId,
        profile = profile,
        createdAt = now,
    )

    /** A random key id, unrelated to any secret: 32 lowercase hex digits. */
    fun newKid(): String = randomBytes(16).joinToString("") { "%02x".format(it) }

    /** Random bytes from the platform's cryptographic generator. */
    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    /**
     * The keyless pairings plaintext may still come from, after the relay
     * lists [listed]. Before this phone holds a key, that's whatever the relay
     * lists. After, the set only shrinks: a pairing first listed once
     * encryption is on never joins.
     */
    fun knownGatewayIds(listed: Set<String>, previous: Set<String>, holdsKeys: Boolean): Set<String> =
        if (holdsKeys) previous.intersect(listed) else listed

    /** The associated data of a sealed push. */
    fun pushAad(
        kid: String,
        installationId: String,
        gatewayId: String,
        msg: String,
        type: String,
        iat: Long,
        tok: String,
        z: Int,
        requestId: String,
    ): ByteArray = listOf(
        AAD_TAG, "push", "kid=$kid", "inst=$installationId", "gw=$gatewayId",
        "msg=$msg", "type=$type", "iat=$iat", "tok=$tok", "z=$z", "req=$requestId",
    ).joinToString("\n").toByteArray(Charsets.UTF_8)

    /** The associated data of a sealed clarify answer. */
    fun answerAad(
        kid: String,
        installationId: String,
        gatewayId: String,
        requestId: String,
        questionId: String,
    ): ByteArray = listOf(
        AAD_TAG, "answer", "kid=$kid", "inst=$installationId", "gw=$gatewayId",
        "req=$requestId", "qid=$questionId",
    ).joinToString("\n").toByteArray(Charsets.UTF_8)

    /** base64url without padding, as the protocol writes it. */
    fun base64Url(data: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    /** A base64url value decoded, or null when it isn't one. */
    fun base64UrlDecoded(value: String): ByteArray? {
        if (!B64URL.matches(value) || value.length % 4 == 1) return null
        return try {
            java.util.Base64.getUrlDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * The sealed content in [data]: JSON, raw-deflated when [compressed]
     * (the plugin's `z: 1`, which Apple's Compression framework calls zlib).
     */
    private fun readContent(data: ByteArray, compressed: Boolean): JsonObject? {
        val raw = if (compressed) inflate(data) ?: return null else data
        return try {
            Json.parseToJsonElement(raw.toString(Charsets.UTF_8)) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Raw DEFLATE inflate, bounded: a valid envelope never inflates past this. */
    private fun inflate(data: ByteArray): ByteArray? {
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val read = try {
                    inflater.inflate(buffer)
                } catch (e: DataFormatException) {
                    return null
                }
                if (read == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) return null
                    continue
                }
                out.write(buffer, 0, read)
                if (out.size() > MAX_INFLATED_BYTES) return null
            }
            // Bytes after the stream's end: not a valid envelope.
            if (inflater.remaining > 0) return null
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    /** ChaCha20-Poly1305 open, or null when the tag doesn't match. */
    private fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray? =
        try {
            ChaCha20Poly1305(key).decrypt(nonce + ciphertext, aad)
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

    /** HKDF-SHA256 (RFC 5869), 32 bytes out. */
    private fun hkdf(secret: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SALT, "HmacSHA256"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(32)
        var block = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < out.size) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            val take = minOf(block.size, out.size - offset)
            System.arraycopy(block, 0, out, offset, take)
            offset += take
            counter++
        }
        return out
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
