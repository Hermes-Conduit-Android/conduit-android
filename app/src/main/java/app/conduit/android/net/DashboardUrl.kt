package app.conduit.android.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Pure-Kotlin normalization and composition of dashboard base URLs.
 *
 * No Android framework classes. All functions are deterministic.
 */
object DashboardUrl {

    /**
     * Normalize a user-entered dashboard base URL.
     *
     * - Adds `https://` when no scheme is present.
     * - Keeps `http` / `https` (lower-cased by OkHttp); rejects any other scheme.
     * - Strips surrounding whitespace, any query/fragment, and trailing slashes.
     * - Preserves an optional path prefix (e.g. `https://example.com/hermes`).
     *
     * @throws IllegalArgumentException if the input is blank, has an unsupported
     *   scheme, or cannot be parsed as an HTTP(S) URL.
     */
    fun normalize(input: String): String {
        val trimmed = input.trim()
        require(trimmed.isNotEmpty()) { "dashboard URL must not be blank" }

        val schemeSeparator = trimmed.indexOf("://")
        val candidate = if (schemeSeparator >= 0) {
            val scheme = trimmed.substring(0, schemeSeparator).lowercase()
            require(scheme == "http" || scheme == "https") { "unsupported URL scheme: $scheme" }
            trimmed
        } else {
            "https://$trimmed"
        }

        val url = try {
            candidate.toHttpUrl()
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("invalid dashboard URL: $input", e)
        }

        return url.newBuilder()
            .query(null)
            .fragment(null)
            .encodedPath(url.encodedPath.trimEnd('/').ifEmpty { "/" })
            .build()
            .toString()
            .trimEnd('/')
    }

    /**
     * Resolve [path] against the normalized [base], preserving any base path
     * prefix. [path] may start with or without `/`. Any base query/fragment is
     * dropped.
     */
    fun endpoint(base: String, path: String): HttpUrl {
        val baseUrl = normalize(base).toHttpUrl()
        val builder = baseUrl.newBuilder()
            .query(null)
            .fragment(null)

        val segments = path.trim('/')
        if (segments.isNotEmpty()) {
            builder.addPathSegments(segments)
        }
        return builder.build()
    }

    /**
     * WebSocket URL for `/api/ws` carrying a ws-ticket. `http`→`ws`,
     * `https`→`wss`; base path prefix and any base query/fragment are handled.
     */
    fun webSocket(base: String, ticket: String): String {
        val http = endpoint(base, "/api/ws")
        val wsScheme = if (http.scheme == "https") "wss" else "ws"
        val encoded = http.newBuilder()
            .addQueryParameter("ticket", ticket)
            .build()
            .toString()
        return WS_SCHEME_PREFIX.replace(encoded, "$wsScheme://")
    }

    /** True for explicit loopback hosts (`localhost`, `127.x.x.x`, `::1`) without DNS lookup. */
    fun isLoopbackHost(host: String): Boolean {
        val h = host.lowercase(java.util.Locale.ROOT).trim('[', ']').trimEnd('.')
        if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
        val parts = h.split('.')
        return parts.size == 4 &&
            parts[0] == "127" &&
            parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() in 0..255) }
    }

    /** Whether [input] names Hermes' own machine (`localhost`, `*.localhost`, `127.x`, `::1`, `0.0.0.0`). */
    fun isOnlyOnHermesComputer(input: String): Boolean {
        val host = runCatching { normalize(input).toHttpUrl().host }.getOrNull()
            ?.lowercase(java.util.Locale.ROOT)?.trim('[', ']')?.trimEnd('.') ?: return false
        return isLoopbackHost(host) || host.endsWith(".localhost") || host == "0.0.0.0"
    }

    /** Host (IPv6 in brackets), non-default port, and path prefix for lists and confirmation cards. */
    fun displayHost(url: String): String {
        val parsed = runCatching { normalize(url).toHttpUrl() }.getOrNull() ?: return url.trim()
        val host = if (':' in parsed.host && !parsed.host.startsWith("[")) "[${parsed.host}]" else parsed.host
        val withPort = if (parsed.port == HttpUrl.defaultPort(parsed.scheme)) host else "$host:${parsed.port}"
        val path = parsed.encodedPath.trim('/')
        return if (path.isEmpty()) withPort else "$withPort/$path"
    }

    private val WS_SCHEME_PREFIX = Regex("^https?://")
}
