package app.conduit.android.ui

import app.conduit.android.computer.ComputerHost
import app.conduit.android.computer.ComputerLink
import app.conduit.android.computer.ComputerPairing
import app.conduit.android.data.MiniAppParse
import app.conduit.android.net.DashboardUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * Parsed `conduit://connect?...` sign-in code (iOS `DashboardConnectLink`).
 * `url` is normalized via [DashboardUrl.normalize]; secrets are omitted from [toString].
 */
data class ConnectLink(
    val url: String,
    val username: String?,
    val password: String?,
    val token: String?,
    val cfClientId: String? = null,
    val cfClientSecret: String? = null,
    val name: String? = null,
) {
    override fun toString() = "ConnectLink($url)"

    /** What a QR code scanned on the sign-in screen says (iOS `DashboardConnectLink.Scan`). */
    sealed interface Scan {
        data class Link(val link: ConnectLink) : Scan
        data class Address(val address: String) : Scan
        data class ComputerSignIn(val link: ComputerLink) : Scan
        data object Unreadable : Scan
    }

    companion object {
        const val MAX_NAME_LENGTH = 40
        private const val ZWJ = 0x200D
        private val KNOWN_KEYS = setOf("url", "username", "password", "token", "name")
        private val WHITESPACE = Regex("\\s+")

        /** The sign-in a computer sent for one dashboard (iOS `ComputerSignIn.Host.connectLink`). */
        fun of(host: ComputerHost): ConnectLink {
            val access = ComputerPairing.cloudflareAccess(host)
            val password = host.password?.takeIf { host.method == "password" && it.isNotEmpty() }
            return ConnectLink(
                url = DashboardUrl.normalize(host.url),
                username = if (password != null) host.username?.trim()?.ifEmpty { null } else null,
                password = password,
                token = host.token?.takeIf { host.method == "token" && it.isNotEmpty() },
                cfClientId = access?.first,
                cfClientSecret = access?.second,
                name = host.displayName,
            )
        }

        /** Parses `conduit://connect?...`; refuses extra paths, missing/credentialed `url`, and duplicated known keys. */
        fun parse(uri: String): ConnectLink? {
            val trimmed = uri.trim()
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd < 0 || !trimmed.substring(0, schemeEnd).equals("conduit", ignoreCase = true)) return null
            val rest = trimmed.substring(schemeEnd + 3)
            val qIdx = rest.indexOf('?')
            if (qIdx < 0) return null
            val hostAndPath = rest.substring(0, qIdx)
            if (!hostAndPath.equals("connect", ignoreCase = true) && !hostAndPath.equals("connect/", ignoreCase = true)) return null

            val params = parseQueryUnique(rest.substring(qIdx + 1).substringBefore('#')) ?: return null
            val rawUrl = params["url"]?.trim()?.ifEmpty { null } ?: return null
            val normalizedUrl = runCatching { DashboardUrl.normalize(rawUrl) }.getOrNull() ?: return null
            val parsedUrl = normalizedUrl.toHttpUrlOrNull() ?: return null
            if (parsedUrl.username.isNotEmpty() || parsedUrl.password.isNotEmpty()) return null
            return ConnectLink(
                url = normalizedUrl,
                username = params["username"]?.trim()?.ifEmpty { null },
                password = params["password"]?.ifEmpty { null },
                token = params["token"]?.ifEmpty { null },
                name = displayName(params["name"]),
            )
        }

        /** Reads a QR code on the sign-in screen (iOS `DashboardConnectLink.scan`). */
        fun scan(text: String): Scan {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return Scan.Unreadable
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd >= 0) {
                val scheme = trimmed.substring(0, schemeEnd).lowercase()
                if (scheme == "conduit") {
                    ComputerLink.parse(trimmed)?.takeIf { it.kind == ComputerLink.Kind.SignIn }
                        ?.let { return Scan.ComputerSignIn(it) }
                    return parse(trimmed)?.let(Scan::Link) ?: Scan.Unreadable
                }
                if (scheme != "http" && scheme != "https") return Scan.Unreadable
                val url = trimmed.toHttpUrlOrNull() ?: return Scan.Unreadable
                if (!isCleanAddress(url) || (scheme == "http" && SignInViewModel.insecureWarning(trimmed))) {
                    return Scan.Unreadable
                }
                return Scan.Address(trimmed)
            }
            val bare = trimmed.removePrefix("//").ifEmpty { return Scan.Unreadable }
            val url = "https://$bare".toHttpUrlOrNull() ?: return Scan.Unreadable
            val plausibleHost = '.' in url.host || ':' in url.host ||
                url.host.equals("localhost", ignoreCase = true) || url.port != 443
            return if (isCleanAddress(url) && plausibleHost) Scan.Address(trimmed) else Scan.Unreadable
        }

        /** Cleans a code/computer dashboard name and cuts to [MAX_NAME_LENGTH] whole grapheme clusters. */
        fun displayName(raw: String?): String? {
            if (raw == null) return null
            val cleaned = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val cp = raw.codePointAt(i)
                i += Character.charCount(cp)
                when (Character.getType(cp).toByte()) {
                    Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> cleaned.append(' ')
                    Character.FORMAT -> if (cp == ZWJ) cleaned.appendCodePoint(cp)
                    else -> cleaned.appendCodePoint(cp)
                }
            }
            val collapsed = cleaned.toString().trim().split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
            var end = 0
            var clusters = 0
            while (end < collapsed.length && clusters < MAX_NAME_LENGTH) {
                end = nextGraphemeEnd(collapsed, end)
                clusters++
            }
            return collapsed.substring(0, end).trim { it.isWhitespace() || it.code == ZWJ }.ifEmpty { null }
        }

        /** UAX #29-aware cluster boundary: joins across ZWJ only for emoji sequences (GB11), not ordinary letters. */
        private fun nextGraphemeEnd(text: String, start: Int): Int {
            val rawEnd = MiniAppParse.clusterEnd(text, start)
            var searchFrom = start
            var prevPictographic = isEmojiPictographic(text.codePointAt(start))
            while (true) {
                val zwjIdx = text.indexOf(ZWJ.toChar(), searchFrom)
                if (zwjIdx < 0 || zwjIdx >= rawEnd) return rawEnd
                val afterZwj = if (zwjIdx + 1 < rawEnd) text.codePointAt(zwjIdx + 1) else -1
                if (!prevPictographic || afterZwj < 0 || !isEmojiPictographic(afterZwj)) return zwjIdx + 1
                prevPictographic = true
                searchFrom = zwjIdx + 1 + Character.charCount(afterZwj)
            }
        }

        private fun isEmojiPictographic(cp: Int): Boolean =
            cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2300..0x23FF || cp == 0x203C || cp == 0x2049 || cp == 0x3030 || cp == 0x303D || cp == 0x3297 || cp == 0x3299

        private fun isCleanAddress(url: okhttp3.HttpUrl) =
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null

        private fun parseQueryUnique(raw: String?): Map<String, String>? {
            if (raw.isNullOrBlank()) return emptyMap()
            val result = LinkedHashMap<String, String>()
            for (part in raw.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val key = percentDecode(if (eq < 0) part else part.substring(0, eq))
                val value = percentDecode(if (eq < 0) "" else part.substring(eq + 1))
                if (key in KNOWN_KEYS && result.containsKey(key)) return null
                result.putIfAbsent(key, value)
            }
            return result
        }

        private fun percentDecode(text: String): String =
            runCatching { URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8.name()) }
                .getOrDefault(text)
    }
}

/** Process-wide holder for a pending connect link delivered via an intent or scanner. */
object ConnectLinkBus {
    /** One connect-link arrival with a unique [id], so redelivering an identical link still emits. */
    data class Arrival(val id: Long, val link: ConnectLink)

    private val _arrival = MutableStateFlow<Arrival?>(null)
    val arrival: StateFlow<Arrival?> = _arrival.asStateFlow()
    private val _pending = MutableStateFlow<ConnectLink?>(null)
    val pending: StateFlow<ConnectLink?> = _pending.asStateFlow()
    private val seq = AtomicLong(0)

    fun set(link: ConnectLink) {
        _arrival.value = Arrival(seq.incrementAndGet(), link)
        _pending.value = link
    }

    fun consume() {
        _arrival.value = null
        _pending.value = null
    }
}
