package app.conduit.android.net

import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.RegistryStorage
import app.conduit.android.data.tr
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * An extra request header for a reverse proxy in front of a dashboard that
 * checks one (Pangolin, Traefik forward-auth, nginx), after iOS'
 * `CustomHeaders.swift`. The value is a credential, so [toString] hides it.
 */
@Serializable
data class CustomHeader(val name: String, val value: String) {
    override fun toString(): String = "CustomHeader(name=$name, value=<redacted>)"
}

/** Why a header can't be sent. */
enum class CustomHeaderIssue {
    EmptyName, InvalidName, ReservedName, InvalidValue;

    val message: String
        get() = when (this) {
            EmptyName -> tr("Enter a header name.")
            InvalidName -> tr("This isn’t a valid header name. Use letters, digits, and dashes.")
            ReservedName -> tr("Conduit manages this header itself, so it can't be set here.")
            InvalidValue -> tr("Header values can't contain line breaks.")
        }
}

object CustomHeaderPolicy {
    /** Headers the transport or Conduit owns: setting one breaks the request instead of opening a proxy. */
    private val RESERVED_NAMES = setOf(
        "host", "cookie", "content-length", "content-type", "transfer-encoding",
        "connection", "upgrade", "keep-alive", "proxy-connection", "te", "trailer",
        "expect", "origin",
        // Not reserved on iOS: OkHttp only unzips an answer when it set this one itself.
        "accept-encoding",
    )
    private val TOKEN = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")

    fun issue(header: CustomHeader): CustomHeaderIssue? {
        val name = header.name.trim()
        val lowered = name.lowercase()
        return when {
            name.isEmpty() -> CustomHeaderIssue.EmptyName
            !TOKEN.matches(name) -> CustomHeaderIssue.InvalidName
            lowered in RESERVED_NAMES || lowered.startsWith("sec-") -> CustomHeaderIssue.ReservedName
            header.value.any { (it < ' ' && it != '\t') || it == '\u007F' } -> CustomHeaderIssue.InvalidValue
            else -> null
        }
    }

    /**
     * What to know about a header that saves but isn't always sent, or null.
     * Hermes takes a system browser sign-in only as `Authorization: Bearer`,
     * so those requests keep Conduit's own.
     */
    fun note(header: CustomHeader): String? =
        if (isAuthorization(header)) {
            tr("A sign-in through the system browser uses the Authorization header itself, so this one is left off its requests. Behind a proxy that needs this header, sign in with a password, or set HERMES_DASHBOARD_SESSION_TOKEN on the Hermes host and Conduit asks for that token instead.")
        } else {
            null
        }

    fun isAuthorization(header: CustomHeader): Boolean = header.name.trim().equals("Authorization", ignoreCase = true)

    /** The headers that may go on the wire: valid ones, names trimmed, the first one when a name repeats. */
    fun sendable(headers: List<CustomHeader>): List<CustomHeader> =
        headers.filter { issue(it) == null }
            .map { it.copy(name = it.name.trim()) }
            .distinctBy { it.name.lowercase() }

    /** The origin a server's headers are bound to. Only HTTPS has one, so cleartext requests never carry any. */
    fun origin(serverUrl: String): String? = originOf(serverUrl)?.takeIf { it.startsWith("https://") }
}

/**
 * The extra headers of every server, by origin: a header is only ever sent to
 * the server it was typed for. Sign Out keeps them, as they are the server's
 * settings and not a sign-in; Remove Dashboard forgets them.
 */
class CustomHeaderStore(openStorage: () -> RegistryStorage) {
    /** Opened on first use, which is off the main thread for a request: decrypting takes a moment. */
    private val storage by lazy(openStorage)
    private var cache: Map<String, List<CustomHeader>>? = null

    private fun all(): Map<String, List<CustomHeader>> = cache ?: runCatching {
        storage.read()?.let { Json.decodeFromString<Map<String, List<CustomHeader>>>(it) }
    }.getOrNull().orEmpty().also { cache = it }

    @Synchronized private fun saved(origin: String?): List<CustomHeader> = origin?.let { all()[it] }.orEmpty()

    /** Everything saved for this server, so the editor also shows what can't be sent. */
    fun headers(serverUrl: String): List<CustomHeader> = saved(CustomHeaderPolicy.origin(serverUrl))

    /** What this server's requests carry. */
    fun sendable(serverUrl: String): List<CustomHeader> = CustomHeaderPolicy.sendable(headers(serverUrl))

    /**
     * The headers for a sign-in page's first request in a WebView. As on iOS,
     * what the page loads after that goes without them.
     */
    fun pageHeaders(serverUrl: String): Map<String, String> = sendable(serverUrl).associate { it.name to it.value }

    /** Replaces this server's headers; blank rows are dropped. Does nothing without an HTTPS address. */
    @Synchronized fun setHeaders(serverUrl: String, headers: List<CustomHeader>) {
        val origin = CustomHeaderPolicy.origin(serverUrl) ?: return
        val kept = headers.filter { it.name.isNotBlank() || it.value.isNotEmpty() }
        val next = if (kept.isEmpty()) all() - origin else all() + (origin to kept)
        cache = next
        storage.write(Json.encodeToString(next))
    }

    /** A dashboard was removed: its headers go too, unless one of the [remaining] addresses is on the same server. */
    fun forget(serverUrl: String, remaining: List<String>) {
        val origin = CustomHeaderPolicy.origin(serverUrl)
        if (remaining.none { CustomHeaderPolicy.origin(it) == origin }) setHeaders(serverUrl, emptyList())
    }

    /** Whether a proxy in front of this server takes the `Authorization` header for itself. */
    fun sendsAuthorization(serverUrl: String): Boolean = sendable(serverUrl).any(CustomHeaderPolicy::isAuthorization)

    /** [request] with its server's headers. One the request already carries always wins. */
    fun applying(request: Request): Request {
        val missing = CustomHeaderPolicy.sendable(saved(originOf(request.url)))
            .filter { request.header(it.name) == null }
        if (missing.isEmpty()) return request
        val headers = request.headers.newBuilder()
        // The plain add() throws on a value outside ASCII.
        missing.forEach { headers.addUnsafeNonAscii(it.name, it.value) }
        return request.newBuilder().headers(headers.build()).build()
    }

    companion object {
        /** The app's store; in memory until `ConduitApp` opens the encrypted one. */
        @Volatile var shared = CustomHeaderStore { InMemoryRegistryStorage() }
    }
}

/**
 * Adds the extra headers to every request the shared client makes: probe,
 * login, ticket, REST, pictures and the WebSocket handshake. It comes after
 * [CloudflareAccessInterceptor], so the Access token wins.
 */
class CustomHeadersInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(CustomHeaderStore.shared.applying(chain.request()))
}
