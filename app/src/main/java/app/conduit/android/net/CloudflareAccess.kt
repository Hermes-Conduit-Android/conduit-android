package app.conduit.android.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Cloudflare Access credentials for one dashboard origin: the service token
 * (iOS `CloudflareAccessCredentials`) — the two headers Cloudflare's edge
 * accepts for a dashboard behind a Tunnel and an Access policy — and/or the
 * interactive session cookie an in-WebView Access login harvested (#124).
 * An origin binds them to the dashboard they were entered for, so a switch
 * to another dashboard never sends them there (iOS stores the origin beside
 * the token, `KeychainHelper.loadCloudflareAccess`).
 */
data class CloudflareAccessToken(
    val origin: String,
    val clientId: String,
    val clientSecret: String,
    /**
     * The interactive edge session (`CF_Authorization=…`, #124), sanitized to
     * Access pairs only; blank for a plain service token. Never logged.
     */
    val cfCookieHeader: String = "",
) {
    /** True when a service-token pair rides with this token. */
    val hasServiceToken: Boolean get() = clientId.isNotBlank() && clientSecret.isNotBlank()

    /** True when an interactive Access cookie rides with this token. */
    val hasCookie: Boolean get() = cfCookieHeader.isNotBlank()

    companion object {
        /**
         * The token for [baseUrl]'s origin, or null when the id, the secret or
         * the address is unusable. [baseUrl] is normalized first, so
         * `https://x` and `https://x:443` have one origin (OkHttp's effective
         * port), and any path prefix is left out of it. [cfCookieHeader] (an
         * interactive Access session, when both were gathered) is sanitized
         * to `CF_Authorization` pairs before it is kept.
         */
        fun of(
            baseUrl: String,
            clientId: String,
            clientSecret: String,
            cfCookieHeader: String = "",
        ): CloudflareAccessToken? {
            val id = clientId.trim()
            val secret = clientSecret.trim()
            if (id.isEmpty() || secret.isEmpty()) return null
            val origin = originOf(baseUrl) ?: return null
            return CloudflareAccessToken(
                origin, id, secret,
                CloudflareAccessCookies.sanitize(cfCookieHeader),
            )
        }

        /**
         * A cookie-only token for an interactive Access sign-in (#124): the
         * service-token fields stay blank, and null comes back when the
         * address is unusable or [cfCookieHeader] holds no Access cookie.
         */
        fun forCookie(baseUrl: String, cfCookieHeader: String): CloudflareAccessToken? {
            val cookie = CloudflareAccessCookies.sanitize(cfCookieHeader)
            if (cookie.isEmpty()) return null
            val origin = originOf(baseUrl) ?: return null
            return CloudflareAccessToken(origin, "", "", cookie)
        }

        /**
         * Whatever this dashboard carries: the service token when one is
         * configured (the interactive cookie, if also gathered, rides
         * alongside it), else the cookie alone, else null.
         */
        fun ofAny(
            baseUrl: String,
            clientId: String,
            clientSecret: String,
            cfCookieHeader: String = "",
        ): CloudflareAccessToken? =
            of(baseUrl, clientId, clientSecret, cfCookieHeader)
                ?: forCookie(baseUrl, cfCookieHeader)
    }
}

/** The `scheme://host:port` requests to [baseUrl] are sent to, or null when it isn't an HTTP(S) URL. */
internal fun originOf(baseUrl: String): String? = runCatching {
    originOf(DashboardUrl.normalize(baseUrl).toHttpUrl())
}.getOrNull()

internal fun originOf(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"

/** The service token one connection's client adds now: set on sign-in, cleared on sign-out. */
open class CloudflareAccessCell {
    @Volatile var current: CloudflareAccessToken? = null
}

/** The shared client's token: the dashboard on screen's. A kept combined dashboard has a cell of its own. */
object CloudflareAccessHolder : CloudflareAccessCell()

/**
 * Adds the Access headers to every request to the token's own origin. The
 * shared client carries the login probe, the ticket fetch, REST and the
 * WebSocket handshake, so one interceptor covers them all (iOS adds the pair
 * per request instead). A request to any other origin passes untouched, and
 * the values are never logged.
 */
class CloudflareAccessInterceptor(private val token: () -> CloudflareAccessToken?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val access = token() ?: return chain.proceed(chain.request())
        val request = chain.request()
        if (originOf(request.url) != access.origin) return chain.proceed(request)
        val builder = request.newBuilder()
        if (access.hasServiceToken) {
            // header() replaces: a caller's own CF-Access headers never stack on these.
            builder
                .header("CF-Access-Client-Id", access.clientId)
                .header("CF-Access-Client-Secret", access.clientSecret)
        }
        val cfCookie = CloudflareAccessCookies.sanitize(access.cfCookieHeader)
        if (cfCookie.isNotEmpty()) {
            // Merged, never replaced: a caller's own Cookie rides along, with
            // any stale CF_Authorization pair swapped for the stored one.
            val existing = request.headers("Cookie").joinToString("; ")
            builder.header("Cookie", CloudflareAccessCookies.merge(existing, cfCookie))
        }
        return chain.proceed(builder.build())
    }
}
