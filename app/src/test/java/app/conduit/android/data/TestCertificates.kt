package app.conduit.android.data

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Throwaway certificates for hermes.home.arpa and localhost, valid until 2126 and made with openssl:
 * `openssl req -x509` for the roots and `openssl x509 -req -CA` for what "Home Test CA" issued.
 */
object TestCertificates {
    val homeCa = parse(HOME_CA)

    /** Issued by [homeCa] for a server. */
    val leaf = parse(LEAF)

    /** Vouches for itself and is marked CA:TRUE, as `openssl req -x509` makes one by default. */
    val selfSigned = parse(SELF_SIGNED)

    /** Vouches for itself without the CA mark. */
    val notAnAuthority = parse(NOT_AN_AUTHORITY)

    /** Issued by [homeCa], but only for clients (extended key usage). */
    val clientOnly = parse(CLIENT_ONLY)

    /** Issued by [homeCa] for January 2025. */
    val expired = parse(EXPIRED)

    /** An https server on localhost that presents [chain]. The first has to be one [homeCa] issued: they share a key. */
    fun server(vararg chain: X509Certificate): MockWebServer {
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(LEAF_KEY)))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setKeyEntry("server", key, CharArray(0), chain)
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        return MockWebServer().apply {
            useHttps(tls.socketFactory, false)
            enqueue(MockResponse())
            start()
        }
    }

    private fun parse(der: String) = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(der))) as X509Certificate

    private const val HOME_CA =
        "MIIBYzCCAQqgAwIBAgIUCPh6KsUEajsHGWVHXsp+Nj8MTZUwCgYIKoZIzj0EAwIwFzEVMBMGA1UEAwwMSG9tZSBUZXN0IENBMCAXDTI2MTIyMz" +
        "E0NDQ1NFoYDzIxMjYxMTI5MTQ0NDU0WjAXMRUwEwYDVQQDDAxIb21lIFRlc3QgQ0EwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARGJDize9sS" +
        "00JQxyVMBN9yXSZ4G4y6gss2ES9NY4fFyPowMIXhIu/P4Y4Av6ThpIIPUJUdrTwhIpeNW/3e5FH4ozIwMDAPBgNVHRMBAf8EBTADAQH/MB0GA1" +
        "UdDgQWBBTEZnXQZjQjhOzmkGgvE1GyMIKFDDAKBggqhkjOPQQDAgNHADBEAiATu7nTZamCxx8kWDQWWsqou3479GUnIuQzUoybaXINzQIgOWai" +
        "2oe5u8FEHvxo1u8RAacTsRb2/7UVQrFaNN2Uwno="

    private const val LEAF =
        "MIIBtTCCAVugAwIBAgIULjhu/ZWFmYOF667iydBiooIWVgkwCgYIKoZIzj0EAwIwFzEVMBMGA1UEAwwMSG9tZSBUZXN0IENBMCAXDTI2MTIyMz" +
        "E0NDQ1NFoYDzIxMjYxMTI5MTQ0NDU0WjAbMRkwFwYDVQQDDBBoZXJtZXMuaG9tZS5hcnBhMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEWwdt" +
        "EigLGCTelZa0QUeSu3wula3QXhjgWALchhuG4wRleP/c5Zyr5NgCSuFMD0/pkGXAy0h0L+3N4MMjtGHrqKN/MH0wJgYDVR0RBB8wHYIQaGVybW" +
        "VzLmhvbWUuYXJwYYIJbG9jYWxob3N0MBMGA1UdJQQMMAoGCCsGAQUFBwMBMB0GA1UdDgQWBBQJe7reEFnP9SNIfnThx8d0E60WCzAfBgNVHSME" +
        "GDAWgBTEZnXQZjQjhOzmkGgvE1GyMIKFDDAKBggqhkjOPQQDAgNIADBFAiBh/SYuKGA1YtjuzE6tBmyzNkSHvGSivCOdN5Ag8TR+fgIhAKEbtI" +
        "pAN7SKZma7qBLG+ROKbxQwHrQpwkDgA/KIYOGL"

    private const val SELF_SIGNED =
        "MIIBlTCCATqgAwIBAgIUMTzwyFbSEH202jCSJzCk5g5zNhcwCgYIKoZIzj0EAwIwGzEZMBcGA1UEAwwQaGVybWVzLmhvbWUuYXJwYTAgFw0yNj" +
        "EyMjMxNDQ0NTRaGA8yMTI2MTEyOTE0NDQ1NFowGzEZMBcGA1UEAwwQaGVybWVzLmhvbWUuYXJwYTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IA" +
        "BPoc+0eZKtRnxq0X0onysGDw9OBJ6oRrg8TXcxJVOnQUuZpUEiqMxUwyAuL8TeeIMNVeLrTRODdP84VZgRyhgIGjWjBYMA8GA1UdEwEB/wQFMA" +
        "MBAf8wJgYDVR0RBB8wHYIQaGVybWVzLmhvbWUuYXJwYYIJbG9jYWxob3N0MB0GA1UdDgQWBBTtCNb43sVIE1YngdGvdOWVezO3UDAKBggqhkjO" +
        "PQQDAgNJADBGAiEAyA6uTuUjZt7qBtOMQG5eeptQNHWt+661qqqLVw44FE0CIQDSZ7XMqalxZEHXN25tT8XC2w97P9hYVx9JL8UhQMhMwA=="

    private const val NOT_AN_AUTHORITY =
        "MIIBgzCCASmgAwIBAgIUBdkn/Pgx0PFx2rkKF22OoSe49JwwCgYIKoZIzj0EAwIwGzEZMBcGA1UEAwwQaGVybWVzLmhvbWUuYXJwYTAgFw0yNj" +
        "EyMjMxNDQ0NTRaGA8yMTI2MTEyOTE0NDQ1NFowGzEZMBcGA1UEAwwQaGVybWVzLmhvbWUuYXJwYTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IA" +
        "BAOkgSEZSCccpWbXIhgoOtFE2oFo1wIQcLx09Dkq55MAjZt+91vrpYy7U0Uu1uC8PQb/zC+PX35mEU70NnKuysujSTBHMCYGA1UdEQQfMB2CEG" +
        "hlcm1lcy5ob21lLmFycGGCCWxvY2FsaG9zdDAdBgNVHQ4EFgQUfVdVXmVZKX6YcFFYpAOlII0371MwCgYIKoZIzj0EAwIDSAAwRQIhALD9kNBF" +
        "B+CekHO55L9gMAZSuB+fOvfaiQ8vgDuvejf8AiBXA+wwsBXveI3TZjBIwhP1qxzbQ+jl77S7Ukx227mD9w=="

    private const val CLIENT_ONLY =
        "MIIBtTCCAVugAwIBAgIULjhu/ZWFmYOF667iydBiooIWVgwwCgYIKoZIzj0EAwIwFzEVMBMGA1UEAwwMSG9tZSBUZXN0IENBMCAXDTI2MTIyMz" +
        "E0NDY1MFoYDzIxMjYxMTI5MTQ0NjUwWjAbMRkwFwYDVQQDDBBoZXJtZXMuaG9tZS5hcnBhMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEWwdt" +
        "EigLGCTelZa0QUeSu3wula3QXhjgWALchhuG4wRleP/c5Zyr5NgCSuFMD0/pkGXAy0h0L+3N4MMjtGHrqKN/MH0wJgYDVR0RBB8wHYIQaGVybW" +
        "VzLmhvbWUuYXJwYYIJbG9jYWxob3N0MBMGA1UdJQQMMAoGCCsGAQUFBwMCMB0GA1UdDgQWBBQJe7reEFnP9SNIfnThx8d0E60WCzAfBgNVHSME" +
        "GDAWgBTEZnXQZjQjhOzmkGgvE1GyMIKFDDAKBggqhkjOPQQDAgNIADBFAiBHxNE252TrdmFE+i3pXSEwyCIwASFWA7lO61og1SgpaAIhAI+Tjw" +
        "0Mp9n0xKengnoBsLyf73b82uAsr7MilVQs+RtE"

    private const val EXPIRED =
        "MIIBtDCCAVmgAwIBAgIULjhu/ZWFmYOF667iydBiooIWVg0wCgYIKoZIzj0EAwIwFzEVMBMGA1UEAwwMSG9tZSBUZXN0IENBMB4XDTI1MDEwMT" +
        "AwMDAwMFoXDTI1MDIwMTAwMDAwMFowGzEZMBcGA1UEAwwQaGVybWVzLmhvbWUuYXJwYTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABFsHbRIo" +
        "Cxgk3pWWtEFHkrt8LpWt0F4Y4FgC3IYbhuMEZXj/3OWcq+TYAkrhTA9P6ZBlwMtIdC/tzeDDI7Rh66ijfzB9MCYGA1UdEQQfMB2CEGhlcm1lcy" +
        "5ob21lLmFycGGCCWxvY2FsaG9zdDATBgNVHSUEDDAKBggrBgEFBQcDATAdBgNVHQ4EFgQUCXu63hBZz/UjSH504cfHdBOtFgswHwYDVR0jBBgw" +
        "FoAUxGZ10GY0I4Ts5pBoLxNRsjCChQwwCgYIKoZIzj0EAwIDSQAwRgIhAIB9m1xaMzPatjcacnvrecSCTgPlWoYoEbBIy9tiV2h8AiEA4fboUj" +
        "MsizJSGxnNidB4zVr65inHWIw0lYThcpI5mi8="

    private const val LEAF_KEY =
        "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg/shjvK9VKqwtfrLVbdmay+C39Tv48yf/CfNILA5EDuOhRANCAARbB20SKAsYJN" +
        "6VlrRBR5K7fC6VrdBeGOBYAtyGG4bjBGV4/9zlnKvk2AJK4UwPT+mQZcDLSHQv7c3gwyO0Yeuo"
}
