package app.conduit.android.data

import android.annotation.SuppressLint
import app.conduit.android.net.AuthError
import app.conduit.android.net.withCancellableCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** What the HTTPS & certificates page offers for a server's certificate (iOS `ServerCertificateCheck`). */
sealed interface ServerCertificateCheck {
    data object AlreadyTrusted : ServerCertificateCheck

    /** Only [root] is untrusted, and the server sent it: installing it in Android's Settings is the fix. */
    data class Installable(val root: X509Certificate) : ServerCertificateCheck

    /** The same, but without `CA:TRUE`: Android's Settings refuses to install it. */
    data object NotAnAuthority : ServerCertificateCheck

    /** The server leaves out its root or a certificate between the root and its own. */
    data object ChainIncomplete : ServerCertificateCheck

    /** Installing a root wouldn't help, or the server couldn't be reached. */
    data class Failed(val failure: ConnectionSetupTestFailure) : ServerCertificateCheck
}

/** SHA-256 of the certificate, as `openssl x509 -fingerprint -sha256` prints it. */
val X509Certificate.sha256Fingerprint: String
    get() = MessageDigest.getInstance("SHA-256").digest(encoded).joinToString(":") { "%02X".format(it) }

/**
 * Reads the certificate the https server at [url] presents (iOS `ServerCertificateInspector`). It never accepts
 * one: the connection ends in the handshake, before any request is sent.
 */
suspend fun readServerCertificate(url: HttpUrl): ServerCertificateCheck = withContext(Dispatchers.IO) {
    val reader = ChainReader()
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(reader), null) }
    val client = OkHttpClient.Builder()
        .sslSocketFactory(tls.socketFactory, reader)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    val call = client.newCall(Request.Builder().url(url).head().build())
    try {
        withCancellableCall(call) { call.execute().close() }
    } catch (e: IOException) {
        if (reader.chain.isEmpty()) {
            return@withContext ServerCertificateCheck.Failed(ConnectionSetupTestFailure.of(AuthError.Network(e)))
        }
    }
    checkServerCertificate(reader.chain, url.host)
}

/**
 * Whether [phone] takes [chain] for [host], and what to do if not. A root is offered only if the same check
 * passes with it as the one trusted certificate; a server that changed its root may send several.
 */
internal fun checkServerCertificate(
    chain: List<X509Certificate>,
    host: String,
    phone: X509TrustManager = trustManager(root = null),
): ServerCertificateCheck {
    // The key exchange name isn't checked, but it can't be empty.
    fun X509TrustManager.accepts() = runCatching { checkServerTrusted(chain.toTypedArray(), "UNKNOWN") }.isSuccess
    fun X509Certificate.isCurrent() = runCatching { checkValidity() }.isSuccess
    val root = chain.firstOrNull {
        it.subjectX500Principal == it.issuerX500Principal && it.isCurrent() && trustManager(it).accepts()
    }
    return when {
        !OkHostnameVerifier.verify(host, chain.first()) ->
            ServerCertificateCheck.Failed(ConnectionSetupTestFailure.CERTIFICATE_NAME)
        phone.accepts() -> ServerCertificateCheck.AlreadyTrusted
        root != null ->
            if (root.basicConstraints < 0) ServerCertificateCheck.NotAnAuthority else ServerCertificateCheck.Installable(root)
        !chain.all { it.isCurrent() } -> ServerCertificateCheck.Failed(ConnectionSetupTestFailure.CERTIFICATE_DATE)
        chain.any { sent -> chain.none { it.subjectX500Principal == sent.issuerX500Principal } } -> ServerCertificateCheck.ChainIncomplete
        else -> ServerCertificateCheck.Failed(ConnectionSetupTestFailure.TLS)
    }
}

/** Android's own check: against the certificates this phone trusts, or against [root] alone. */
internal fun trustManager(root: X509Certificate?): X509TrustManager {
    val store = root?.let {
        KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("root", it)
        }
    }
    return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        .trustManagers.filterIsInstance<X509TrustManager>().first()
}

/** Keeps the chain a server presents and refuses every one. */
@SuppressLint("CustomX509TrustManager")
private class ChainReader : X509TrustManager {
    @Volatile var chain: List<X509Certificate> = emptyList()

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        this.chain = chain.toList()
        throw CertificateException("Conduit only reads this certificate")
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
