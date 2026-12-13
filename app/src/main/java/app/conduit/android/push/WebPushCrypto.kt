package app.conduit.android.push

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.*
import java.security.interfaces.*
import java.security.spec.*
import javax.crypto.*
import javax.crypto.spec.*

/** Receiver WebPush RFC 8291 key material (base64url: 32B scalar, 65B point, 16B auth). */
data class WebPushKeyPair(val privateKey: String, val p256dh: String, val auth: String) {
    fun publicKeys(): WebPushPublicKeys = WebPushPublicKeys(p256dh = p256dh, auth = auth)
    override fun toString(): String = "WebPushKeyPair(p256dh=$p256dh)"
}

/** Public portion of [WebPushKeyPair] sent to the push relay as `webpush_keys`. */
data class WebPushPublicKeys(val p256dh: String, val auth: String) {
    fun toJson(): JsonObject = buildJsonObject {
        put("p256dh", p256dh)
        put("auth", auth)
    }
}

/** Pure-JVM RFC 8291 / RFC 8188 (`aes128gcm`) P-256 key generation and decryption. */
object WebPushCrypto {
    private const val HEADER_BYTES = 86 // 16B salt + 4B rs + 1B idlen + 65B uncompressed P-256 key
    private val p256Params: ECParameterSpec by lazy { (newEcKeyPair().public as ECPublicKey).params }

    private class DecodedKeys(val scalar: BigInteger, val pub: ByteArray, val auth: ByteArray)

    // KeyPairGenerator works on Android API 26-27 (unlike AlgorithmParameters("EC")).
    private fun newEcKeyPair(random: SecureRandom = SecureRandom()) =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()

    fun generateKeyPair(random: SecureRandom = SecureRandom()): WebPushKeyPair {
        val kp = newEcKeyPair(random)
        val point = (kp.public as ECPublicKey).w
        val pub = byteArrayOf(0x04) + toUnsigned32(point.affineX) + toUnsigned32(point.affineY)
        return WebPushKeyPair(
            privateKey = NotificationE2E.base64Url(toUnsigned32((kp.private as ECPrivateKey).s)),
            p256dh = NotificationE2E.base64Url(pub),
            auth = NotificationE2E.base64Url(ByteArray(16).also(random::nextBytes)),
        )
    }

    fun ensureKeys(store: PushStore): WebPushKeyPair = synchronized(store) {
        store.unifiedPushWebPushKeys?.takeIf(::isValidKeyPair)
            ?: generateKeyPair().also { store.unifiedPushWebPushKeys = it }
    }

    fun isValidKeyPair(keyPair: WebPushKeyPair?): Boolean = keyPair != null && decodeKeys(keyPair) != null

    /** Decrypts an RFC 8291 / RFC 8188 `aes128gcm` payload, or returns null if invalid. */
    fun decrypt(payload: ByteArray, keyPair: WebPushKeyPair): ByteArray? {
        if (payload.size < HEADER_BYTES + 17) return null
        val keys = decodeKeys(keyPair) ?: return null
        val rs = ByteBuffer.wrap(payload, 16, 4).int.toLong() and 0xFFFF_FFFFL
        if (rs < 18L || (payload[20].toInt() and 0xFF) != 65) return null
        val asPublic = payload.copyOfRange(21, HEADER_BYTES)
        val peerPoint = decodeUncompressedPoint(asPublic) ?: return null

        return try {
            val kf = KeyFactory.getInstance("EC")
            val sharedSecret = KeyAgreement.getInstance("ECDH").run {
                init(kf.generatePrivate(ECPrivateKeySpec(keys.scalar, p256Params)))
                doPhase(kf.generatePublic(ECPublicKeySpec(peerPoint, p256Params)), true)
                generateSecret().let { if (it.size == 32) it else toUnsigned32(BigInteger(1, it)) }
            }
            val keyInfo = "WebPush: info\u0000".toByteArray() + keys.pub + asPublic
            val ikm = hkdfExpand(hmacSha256(keys.auth, sharedSecret), keyInfo, 32)
            val prk = hmacSha256(payload.copyOfRange(0, 16), ikm)
            val keySpec = SecretKeySpec(hkdfExpand(prk, "Content-Encoding: aes128gcm\u0000".toByteArray(), 16), "AES")
            val baseNonce = hkdfExpand(prk, "Content-Encoding: nonce\u0000".toByteArray(), 12)

            val output = ByteArrayOutputStream()
            var offset = HEADER_BYTES
            var seq = 0L
            while (offset < payload.size) {
                val chunkLen = minOf(rs, (payload.size - offset).toLong()).toInt()
                if (chunkLen <= 16) return null
                val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, xorNonce(baseNonce, seq++)))
                    doFinal(payload, offset, chunkLen)
                }
                val delimIdx = plain.indexOfLast { it != 0.toByte() }
                val expectedDelim: Byte = if (offset + chunkLen == payload.size) 0x02 else 0x01
                if (delimIdx < 0 || plain[delimIdx] != expectedDelim) return null
                output.write(plain, 0, delimIdx)
                offset += chunkLen
            }
            output.toByteArray()
        } catch (e: Exception) {
            if (e is GeneralSecurityException || e is IllegalArgumentException) null else throw e
        }
    }

    private fun decodeKeys(keyPair: WebPushKeyPair): DecodedKeys? {
        val priv = NotificationE2E.base64UrlDecoded(keyPair.privateKey)?.takeIf { it.size == 32 } ?: return null
        val pub = NotificationE2E.base64UrlDecoded(keyPair.p256dh)?.takeIf { it.size == 65 } ?: return null
        val auth = NotificationE2E.base64UrlDecoded(keyPair.auth)?.takeIf { it.size == 16 } ?: return null
        val scalar = BigInteger(1, priv).takeIf { it > BigInteger.ZERO && it < p256Params.order } ?: return null
        return if (decodeUncompressedPoint(pub) != null) DecodedKeys(scalar, pub, auth) else null
    }

    private fun decodeUncompressedPoint(bytes: ByteArray): ECPoint? {
        if (bytes.size != 65 || bytes[0] != 0x04.toByte()) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val curve = p256Params.curve
        val p = (curve.field as ECFieldFp).p
        if (x >= p || y >= p) return null
        val lhs = y.modPow(BigInteger.valueOf(2), p)
        val rhs = x.modPow(BigInteger.valueOf(3), p).add(curve.a.multiply(x)).add(curve.b).mod(p)
        return if (lhs == rhs) ECPoint(x, y) else null
    }

    private fun toUnsigned32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val src = if (raw.size == 33 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - src
        require(len in 1..32) { "Scalar/coordinate exceeds 32 bytes" }
        return ByteArray(32).also { System.arraycopy(raw, src, it, 32 - len, len) }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray =
        hmacSha256(prk, info + 1.toByte()).copyOf(length)

    private fun xorNonce(base: ByteArray, seq: Long): ByteArray = base.copyOf().also { out ->
        for (i in 0..7) out[4 + i] = (out[4 + i].toInt() xor (seq ushr ((7 - i) * 8)).toInt()).toByte()
    }
}
