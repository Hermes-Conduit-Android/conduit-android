package app.conduit.android.data

import app.conduit.android.data.ConnectionSetupTestFailure.CERTIFICATE_DATE
import app.conduit.android.data.ConnectionSetupTestFailure.CERTIFICATE_NAME
import app.conduit.android.data.ConnectionSetupTestFailure.CERTIFICATE_UNTRUSTED
import app.conduit.android.data.ConnectionSetupTestFailure.NETWORK
import app.conduit.android.data.ConnectionSetupTestFailure.TLS
import app.conduit.android.data.ServerCertificateCheck.AlreadyTrusted
import app.conduit.android.data.ServerCertificateCheck.ChainIncomplete
import app.conduit.android.data.ServerCertificateCheck.Failed
import app.conduit.android.data.ServerCertificateCheck.Installable
import app.conduit.android.data.ServerCertificateCheck.NotAnAuthority
import app.conduit.android.data.TestCertificates.clientOnly
import app.conduit.android.data.TestCertificates.expired
import app.conduit.android.data.TestCertificates.homeCa
import app.conduit.android.data.TestCertificates.leaf
import app.conduit.android.data.TestCertificates.notAnAuthority
import app.conduit.android.data.TestCertificates.selfSigned
import app.conduit.android.net.AuthError
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

/** What the HTTPS & certificates page offers for a server (iOS `ServerCertificateProfileTests`). */
class ServerCertificateTest {
    private fun check(vararg chain: X509Certificate, host: String = "hermes.home.arpa", trusted: X509Certificate? = null) =
        checkServerCertificate(chain.toList(), host, trustManager(trusted))

    @Test
    fun `a chain with its root offers the root, not the server's certificate`() {
        assertEquals(Installable(homeCa), check(leaf, homeCa))
        assertEquals(
            "EA:64:3C:2D:12:A4:83:3A:B9:6F:18:C5:61:B4:52:87:18:7E:14:6D:C0:28:AB:61:AA:22:3E:74:0D:37:05:DE",
            homeCa.sha256Fingerprint,
        )
    }

    @Test
    fun `a server that sends more than its root, as after a new one, still offers the right one`() {
        assertEquals(Installable(homeCa), check(leaf, selfSigned, homeCa))
        assertEquals(Installable(homeCa), check(leaf, homeCa, expired))
    }

    @Test
    fun `a self-signed certificate is offered only when Android would install it`() {
        assertEquals(Installable(selfSigned), check(selfSigned))
        assertEquals(NotAnAuthority, check(notAnAuthority))
    }

    @Test
    fun `a server that leaves out part of its chain has nothing to save`() {
        assertEquals(ChainIncomplete, check(leaf))
        assertEquals("a root that didn't issue it", ChainIncomplete, check(leaf, selfSigned))
    }

    @Test
    fun `a trusted root needs nothing, unless the name is wrong`() {
        assertEquals(AlreadyTrusted, check(leaf, homeCa, trusted = homeCa))
        assertEquals(AlreadyTrusted, check(leaf, trusted = homeCa))
        assertEquals(Failed(CERTIFICATE_NAME), check(leaf, homeCa, host = "192.168.1.28", trusted = homeCa))
    }

    @Test
    fun `problems a new root wouldn't fix are named instead`() {
        assertEquals(Failed(CERTIFICATE_DATE), check(expired, homeCa))
        assertEquals(Failed(TLS), check(clientOnly, homeCa))
    }

    @Test
    fun `reading a server's certificate sends it nothing`() = runTest {
        TestCertificates.server(leaf, homeCa).use { server ->
            assertEquals(Installable(homeCa), readServerCertificate(server.url("/")))
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `a server without https or without an answer is not a certificate to install`() = runTest {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val url = "https://127.0.0.1:${server.localPort}".toHttpUrl()
        thread {
            server.accept().use {
                it.getInputStream().read(ByteArray(4096))
                it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
            }
        }
        assertEquals(Failed(TLS), readServerCertificate(url))
        server.close()
        assertEquals(Failed(NETWORK), readServerCertificate(url))
    }

    // --- what a refused certificate is called when connecting ---

    private suspend fun connecting(client: OkHttpClient, url: String): ConnectionSetupTestFailure? {
        var state = ConnectionSetupTestState()
        DashboardConnectionSetupProbe(client).run(ConnectionSetupResult(url)) { state = state.apply(it) }
        return state.failedFailure
    }

    /** A phone with "Home Test CA" installed. */
    private fun trustingHomeCa(): OkHttpClient {
        val trusting = trustManager(homeCa)
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trusting), null) }
        return OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trusting).build()
    }

    @Test
    fun `the connection test names a refused certificate and offers help`() = runTest {
        TestCertificates.server(leaf, homeCa).use { server ->
            assertEquals(CERTIFICATE_UNTRUSTED, connecting(OkHttpClient(), server.url("/").toString()))
            assertEquals(CERTIFICATE_NAME, connecting(trustingHomeCa(), "https://127.0.0.1:${server.port}"))
        }
        // Without its root: with it, Android's own check says "not trusted" and leaves the dates out.
        TestCertificates.server(expired).use { server ->
            assertEquals(CERTIFICATE_DATE, connecting(trustingHomeCa(), server.url("/").toString()))
        }
        assertTrue(listOf(CERTIFICATE_UNTRUSTED, CERTIFICATE_DATE, CERTIFICATE_NAME, TLS).all { it.offersCertificateHelp })
        assertFalse(NETWORK.offersCertificateHelp)
    }

    @Test
    fun `a secure connection that broke is a network problem`() {
        val lost = SSLException("Read error", SocketException("Connection reset"))
        assertEquals(NETWORK, ConnectionSetupTestFailure.of(AuthError.Network(lost)))
    }

    /** Conduit never accepts a certificate Android refuses (iOS `testNoSourceAcceptsAServerTrust`). */
    @Test
    fun `no other source has a say in which certificates are trusted`() {
        val overrides = Regex("X509TrustManager|sslSocketFactory|hostnameVerifier|onReceivedSslError|SslErrorHandler")
        val sources = File("src/main/java").walk().filter { it.extension == "kt" }.toList()
        assertTrue(sources.size > 100)
        assertEquals(listOf("ServerCertificate.kt"), sources.filter { overrides.containsMatchIn(it.readText()) }.map { it.name })
    }
}
