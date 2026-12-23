package app.conduit.android.computer

import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Random
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class PairingFailure {
    /** The code ran out, or the computer made a new one. */
    CodeGone,
    RateLimited,
    Unreachable,
}

class PairingException(val failure: PairingFailure) : Exception(failure.name)

/** This phone's one-time inbox for the computer's answer (iOS `ComputerSignIn.Inbox`). Its private keys never leave it. */
class ComputerInbox(val mailbox: HttpUrl) {
    private val signing = Ed25519Sign.KeyPair.newKeyPair()
    val signingKey: String = NotificationE2E.base64Url(signing.publicKey)
    val sealingKey: ByteArray = X25519.generatePrivateKey()

    /** What the computer shows the mailbox to leave its answer here. */
    val token: String = NotificationE2E.base64Url(Random.randBytes(32))

    /** The mailbox names an inbox by the hash of its owner's key. */
    val id: String = NotificationE2E.base64Url(ComputerPairing.sha256(signing.publicKey))

    /** What the computer opens: where to answer, and the key to seal to. */
    fun request(): ByteArray = buildJsonObject {
        put("v", 1)
        put("want", "signins")
        putJsonObject("reply") {
            put("inbox", id)
            put("token", token)
            put("key", NotificationE2E.base64Url(X25519.publicFromPrivate(sealingKey)))
        }
    }.toString().toByteArray()

    /** The owner's signature over one request (the notifier's `mailbox/README.md`, Protocol v1). */
    fun authorization(
        method: String,
        url: HttpUrl,
        body: ByteArray,
        seconds: Long = System.currentTimeMillis() / 1000,
        nonce: String = NotificationE2E.base64Url(Random.randBytes(18)),
    ): String {
        val name = if (':' in url.host) "[${url.host}]" else url.host
        val host = if (url.port == HttpUrl.defaultPort(url.scheme)) name else "$name:${url.port}"
        val target = url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty()
        val bodyHash = NotificationE2E.base64Url(ComputerPairing.sha256(body))
        val message = listOf("mailbox-v1", method, host, target, seconds, nonce, bodyHash).joinToString("\n")
        val signature = NotificationE2E.base64Url(Ed25519Sign(signing.privateKey).sign(message.toByteArray()))
        return "Mailbox-Ed25519 ts=$seconds,nonce=$nonce,sig=$signature"
    }
}

/** The rooms mailbox a computer's code names, where the phone and the computer leave each other sealed boxes. */
class ComputerMailbox(sharedClient: OkHttpClient) {
    /** The shared client waits forever on a read (it serves the socket); a call here lasts one long poll at most. */
    private val client = sharedClient.newBuilder()
        .callTimeout(POLL_SECONDS + 10L, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    /** Pair a Computer: leaves [hosts] in the computer's inbox and answers the four words both screens show. */
    suspend fun sendHosts(hosts: List<ComputerHost>, link: ComputerLink): List<String> =
        send(ComputerPairing.payload(hosts), link)

    /** Sign In from Your Computer: makes [inbox], asks the computer for its sign-ins and answers the four words. */
    suspend fun askForHosts(inbox: ComputerInbox, link: ComputerLink): List<String> {
        owner(inbox, "POST", "/v1/inboxes", "key" to inbox.signingKey)
        val tokenHash = NotificationE2E.base64Url(ComputerPairing.sha256(inbox.token.toByteArray()))
        owner(inbox, "PUT", "/v1/inboxes/${inbox.id}/senders/computer", "token_sha256" to tokenHash)
        return send(inbox.request(), link)
    }

    /** Waits until the computer's sign-ins are in [inbox]; the computer gives up when its code, [link], runs out. */
    suspend fun waitForHosts(inbox: ComputerInbox, link: ComputerLink): List<ComputerHost> {
        var after = 0L
        var failures = 0
        while (!link.hasExpired()) {
            val page = try {
                readPage(owner(inbox, "GET", "/v1/inboxes/${inbox.id}/envelopes?after=$after&wait=$POLL_SECONDS"))
            } catch (e: PairingException) {
                if (++failures == MAX_FAILURES) throw e
                delay(failures * 2_000L)
                continue
            }
            failures = 0
            page.envelopes.forEach { envelope ->
                val body = runCatching { Base64.getDecoder().decode(envelope.body) }.getOrNull()
                val opened = body?.let { ComputerPairing.open(it, inbox.sealingKey, inbox.id) }
                opened?.let(ComputerPairing::hosts)?.ifEmpty { null }?.let { return it }
            }
            after = maxOf(after, page.next)
        }
        throw PairingException(PairingFailure.CodeGone)
    }

    /** A captive portal's page isn't the mailbox's answer. */
    private fun readPage(body: String): Page =
        runCatching { json.decodeFromString<Page>(body) }.getOrElse { throw PairingException(PairingFailure.Unreachable) }

    /** Deletes [inbox] and whatever is left in it; the mailbox drops it by itself when this can't. */
    suspend fun delete(inbox: ComputerInbox) {
        try {
            owner(inbox, "DELETE", "/v1/inboxes/${inbox.id}")
        } catch (_: PairingException) {
        }
    }

    private suspend fun send(plaintext: ByteArray, link: ComputerLink): List<String> {
        val sealed = ComputerPairing.seal(plaintext, link.key, link.inbox)
        val request = Request.Builder()
            .url(endpoint(link.mailbox, "/v1/inboxes/${link.inbox}/envelopes"))
            .header("Authorization", "Bearer ${link.token}")
            .post(sealed.envelope.toRequestBody(JSON))
            .build()
        exchange(request, codeGone = setOf(401, 403, 404, 410))
        return ComputerPairing.words(link.key, sealed.ephemeralPublic)
    }

    private suspend fun owner(inbox: ComputerInbox, method: String, target: String, field: Pair<String, String>? = null): String {
        val url = endpoint(inbox.mailbox, target)
        val body = field?.let { (name, value) -> buildJsonObject { put(name, value) }.toString().toByteArray() }
        val request = Request.Builder()
            .url(url)
            .header("Authorization", inbox.authorization(method, url, body ?: ByteArray(0)))
            .method(method, body?.toRequestBody(JSON))
            .build()
        return exchange(request)
    }

    /** The mailbox answers at the root of its host, where the computer makes its inbox too. */
    private fun endpoint(mailbox: HttpUrl, target: String): HttpUrl =
        mailbox.resolve(target) ?: throw PairingException(PairingFailure.Unreachable)

    /** The answer's body, or a [PairingException]; a cancelled caller takes its request back. */
    private suspend fun exchange(request: Request, codeGone: Set<Int> = emptySet()): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                try {
                    val body = response.use { it.body?.string().orEmpty() }
                    when {
                        response.isSuccessful -> continuation.resume(body)
                        response.code in codeGone -> fail(PairingFailure.CodeGone)
                        response.code == 429 -> fail(PairingFailure.RateLimited)
                        else -> fail(PairingFailure.Unreachable)
                    }
                } catch (_: IOException) {
                    fail(PairingFailure.Unreachable)
                }
            }

            override fun onFailure(call: Call, e: IOException) = fail(PairingFailure.Unreachable)

            private fun fail(failure: PairingFailure) = continuation.resumeWithException(PairingException(failure))
        })
    }

    @Serializable
    private class Page(val envelopes: List<Envelope> = emptyList(), val next: Long = 0)

    @Serializable
    private class Envelope(val body: String = "")

    private companion object {
        const val POLL_SECONDS = 25
        const val MAX_FAILURES = 5
        val JSON = "application/json".toMediaType()
        val json = Json { ignoreUnknownKeys = true }
    }
}
