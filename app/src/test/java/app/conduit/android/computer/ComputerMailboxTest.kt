package app.conduit.android.computer

import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.AesGcmJce
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The rooms mailbox as the phone uses it (the notifier's `mailbox/README.md`, Protocol v1). */
class ComputerMailboxTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val mailbox = ComputerMailbox(client)
    private val computer = X25519.generatePrivateKey()

    @Before fun start() = server.start()

    @After fun stop() = server.shutdown()

    private fun link(kind: String) =
        ComputerLink.parse(computerCode(kind, X25519.publicFromPrivate(computer), mailbox = server.url("/").toString()))!!

    private fun answer(code: Int = 200, body: String = "{}") = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    private fun taken(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    private fun failure(block: suspend () -> Unit): PairingFailure = runBlocking {
        try {
            block()
            throw AssertionError("expected a failure")
        } catch (e: PairingException) {
            e.failure
        }
    }

    @Test
    fun `sign-ins are left sealed in the computer's inbox`() = runBlocking {
        answer(201)
        val words = mailbox.sendHosts(listOf(ComputerHost("https://a.example", "token", token = "secret-token")), link("pair"))
        val request = taken()
        assertEquals("POST /v1/inboxes/$INBOX/envelopes HTTP/1.1", request.requestLine)
        assertEquals("Bearer tok_en-1", request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertTrue(body.startsWith("""{"v":1,"epk":""""))
        assertTrue("secret-token" !in body)
        assertEquals(4, words.size)
    }

    @Test
    fun `a send says why it failed`() {
        val send = suspend { mailbox.sendHosts(listOf(ComputerHost("https://a.example", "open")), link("pair")); Unit }
        listOf(401, 403, 404, 410).forEach { answer(it); assertEquals(PairingFailure.CodeGone, failure(send)) }
        answer(429)
        assertEquals(PairingFailure.RateLimited, failure(send))
        answer(500)
        assertEquals(PairingFailure.Unreachable, failure(send))
        server.shutdown()
        assertEquals(PairingFailure.Unreachable, failure(send))
    }

    @Test
    fun `asking for sign-ins makes a signed inbox and names it to the computer`() = runBlocking {
        repeat(3) { answer(201) }
        val inbox = ComputerInbox(server.url("/"))
        mailbox.askForHosts(inbox, link("signin"))

        val made = taken()
        assertEquals("POST /v1/inboxes HTTP/1.1", made.requestLine)
        assertSigned(made, inbox, """{"key":"${inbox.signingKey}"}""")
        val sender = taken()
        assertEquals("PUT /v1/inboxes/${inbox.id}/senders/computer HTTP/1.1", sender.requestLine)
        val hash = NotificationE2E.base64Url(ComputerPairing.sha256(inbox.token.toByteArray()))
        assertSigned(sender, inbox, """{"token_sha256":"$hash"}""")
        assertEquals("POST /v1/inboxes/$INBOX/envelopes HTTP/1.1", taken().requestLine)
        assertEquals(43, inbox.id.length)
        val key = NotificationE2E.base64Url(X25519.publicFromPrivate(inbox.sealingKey))
        assertEquals(
            """{"v":1,"want":"signins","reply":{"inbox":"${inbox.id}","token":"${inbox.token}","key":"$key"}}""",
            inbox.request().decodeToString(),
        )
    }

    /** The mailbox's own check (`mailbox/src/auth.mjs`): the signature covers the method, host, target, time and body. */
    private fun assertSigned(request: RecordedRequest, inbox: ComputerInbox, body: String) {
        assertEquals(body, request.body.readUtf8())
        val header = request.getHeader("Authorization")!!
        val (ts, nonce, signature) = Regex("Mailbox-Ed25519 ts=(\\d{1,12}),nonce=([\\w-]{16,64}),sig=([\\w-]{86})").matchEntire(header)!!.destructured
        val bodyHash = NotificationE2E.base64Url(ComputerPairing.sha256(body.toByteArray()))
        val message = "mailbox-v1\n${request.method}\n${request.getHeader("Host")}\n${request.path}\n$ts\n$nonce\n$bodyHash"
        Ed25519Verify(NotificationE2E.base64UrlDecoded(inbox.signingKey)!!)
            .verify(NotificationE2E.base64UrlDecoded(signature)!!, message.toByteArray())
    }

    @Test
    fun `an address signs its host as a URL parser gives it`() {
        val inbox = ComputerInbox("https://rooms.example/".toHttpUrl())
        val header = inbox.authorization("GET", "https://rooms.example:443/v1/x?after=0&wait=25".toHttpUrl(), ByteArray(0), 1_700_000_000, "nonce")
        val message = "mailbox-v1\nGET\nrooms.example\n/v1/x?after=0&wait=25\n1700000000\nnonce\n47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
        Ed25519Verify(NotificationE2E.base64UrlDecoded(inbox.signingKey)!!)
            .verify(NotificationE2E.base64UrlDecoded(header.substringAfter("sig="))!!, message.toByteArray())
    }

    /** Sealed as the desktop's `sealForPhone` does. */
    private fun answerTo(inbox: ComputerInbox, plaintext: String): String {
        val phoneKey = X25519.publicFromPrivate(inbox.sealingKey)
        val epk = X25519.publicFromPrivate(computer)
        val info = "conduit-pair-v1 computer-to-phone".toByteArray() + epk + phoneKey
        val key = Hkdf.computeHkdf("HmacSha256", X25519.computeSharedSecret(computer, phoneKey), "conduit-pair-v1".toByteArray(), info, 32)
        val box = AesGcmJce(key).encrypt(plaintext.toByteArray(), "conduit-pair/1\n${inbox.id}".toByteArray())
        val b64 = NotificationE2E::base64Url
        val envelope = """{"v":1,"epk":"${b64(epk)}","n":"${b64(box.copyOfRange(0, 12))}","c":"${b64(box.copyOfRange(12, box.size))}"}"""
        return Base64.getEncoder().encodeToString(envelope.toByteArray())
    }

    @Test
    fun `the computer's answer is waited for, past anything that isn't it`() = runBlocking {
        val inbox = ComputerInbox(server.url("/"))
        answer(body = """{"envelopes":[],"next":0}""")
        answer(body = """{"envelopes":[{"seq":4,"body":"bm90IGl0"}],"next":4}""")
        val host = """{"v":1,"hosts":[{"url":"https://a.example","method":"password","username":"eric","password":"pw"}]}"""
        answer(body = """{"envelopes":[{"seq":5,"body":"${answerTo(inbox, host)}","at":1}],"next":5}""")
        assertEquals(listOf(ComputerHost("https://a.example", "password", "eric", "pw")), mailbox.waitForHosts(inbox, link("signin")))
        assertEquals(
            listOf(0, 0, 4).map { "/v1/inboxes/${inbox.id}/envelopes?after=$it&wait=25" },
            List(3) { taken() }.onEach { assertSigned(it, inbox, "") }.map { it.path },
        )
    }

    @Test
    fun `one bad answer is asked again, and leaving takes the wait back`() = runBlocking {
        val inbox = ComputerInbox(server.url("/"))
        answer(body = "<html>Sign in to this Wi-Fi</html>")
        val waiting = async(Dispatchers.Default) { mailbox.waitForHosts(inbox, link("signin")) }
        taken()
        // The second poll gets no answer until the screen is left.
        taken()
        // The mailbox's client shares the app client's dispatcher.
        assertEquals(1, client.dispatcher.runningCallsCount())
        waiting.cancelAndJoin()
        withTimeout(5_000) { while (client.dispatcher.runningCallsCount() > 0) delay(10) }
    }

    @Test
    fun `the wait ends with the code`() {
        val expired = ComputerLink.parse(computerCode("signin", expires = 1_000))!!
        assertEquals(PairingFailure.CodeGone, failure { mailbox.waitForHosts(ComputerInbox(server.url("/")), expired) })
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an inbox is deleted, or left to the mailbox`() = runBlocking {
        val inbox = ComputerInbox(server.url("/"))
        answer(500)
        mailbox.delete(inbox)
        assertEquals("DELETE /v1/inboxes/${inbox.id} HTTP/1.1", taken().requestLine)
    }
}
