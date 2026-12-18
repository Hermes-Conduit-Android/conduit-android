package app.conduit.android.data

import app.conduit.android.net.DashboardUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The address form's error states (iOS `ConnectionSetupValidationError`). */
sealed class ConnectionSetupValidationError : Exception() {
    data object METHOD_REQUIRED : ConnectionSetupValidationError()
    data object INVALID_HOST : ConnectionSetupValidationError()
    data object INVALID_PORT : ConnectionSetupValidationError()
    data object HTTPS_REQUIRED : ConnectionSetupValidationError()
    data object SCHEME_REQUIRED : ConnectionSetupValidationError()
    data object INVALID_URL : ConnectionSetupValidationError()
    data object CREDENTIALS_REQUIRED : ConnectionSetupValidationError()

    override val message: String
        get() = when (this) {
            METHOD_REQUIRED -> tr("Choose how this device will reach Hermes.")
            INVALID_HOST -> tr("Enter a valid host or IP address.")
            INVALID_PORT -> tr("Enter a port between 1 and 65535.")
            HTTPS_REQUIRED -> tr("Enter the full HTTPS dashboard address.")
            SCHEME_REQUIRED -> tr("Choose HTTP or HTTPS to match the address Hermes supplied.")
            INVALID_URL -> tr("Enter a valid dashboard URL.")
            CREDENTIALS_REQUIRED -> tr("Enter your Hermes dashboard username and password.")
        }
}

/** Scheme a LAN or Tailscale endpoint can carry (iOS `ConnectionSetupScheme`). */
enum class ConnectionSetupScheme(val rawValue: String) {
    HTTP("http"),
    HTTPS("https"),
}

/** One host/port pair typed on a route's form (iOS `ConnectionSetupEndpoint`). */
data class ConnectionSetupEndpoint(val host: String = "", val port: String = "")

/**
 * Session-only address form values, after iOS `ConnectionSetupDraft`. Each
 * route keeps its own inputs across Back; selecting a route never consumes
 * another route's stale fields.
 *
 * [reverseProxyURL] carries the full HTTPS address for both the existing
 * reverse-proxy route and the Cloudflare Tunnel route (its public HTTPS
 * address). [existingServerURL] / [usesExistingAddress] cover the Settings
 * "current connection" entry, which edits the address already in use without
 * decomposing it into host and port.
 */
data class ConnectionSetupDraft(
    val accessMethod: AccessMethod? = null,
    val lan: ConnectionSetupEndpoint = ConnectionSetupEndpoint(),
    val tailscale: ConnectionSetupEndpoint = ConnectionSetupEndpoint(),
    val tailscaleScheme: ConnectionSetupScheme? = null,
    val reverseProxyURL: String = "",
    val existingServerURL: String = "",
    val usesExistingAddress: Boolean = false,
    val username: String = "",
    val password: String = "",
) {
    /** Never print the password in logs, crash reports or test failures. */
    override fun toString(): String =
        "ConnectionSetupDraft(accessMethod=$accessMethod, lan=$lan, tailscale=$tailscale, tailscaleScheme=$tailscaleScheme, reverseProxyURL=$reverseProxyURL, existingServerURL=$existingServerURL, usesExistingAddress=$usesExistingAddress, username=$username, password=redacted)"

    /** Whether the operator typed any credential at all (iOS `hasCredentialInput`). */
    val hasCredentialInput: Boolean
        get() = username.isNotBlank() || password.isNotBlank()

    /** Both fields present; an empty-credential login is never sent. */
    val hasUsableCredentials: Boolean
        get() = username.isNotBlank() && password.isNotBlank()

    /** The route card's title (iOS `methodTitle`). */
    val methodTitle: String
        get() = when {
            usesExistingAddress -> tr("Current dashboard address")
            else -> when (accessMethod) {
                AccessMethod.LAN -> tr("Same network")
                AccessMethod.TAILSCALE -> tr("Tailscale")
                AccessMethod.CLOUDFLARE -> tr("Cloudflare Tunnel (free)")
                AccessMethod.REVERSE_PROXY -> tr("Existing HTTPS domain")
                null -> tr("Choose a connection method")
            }
        }
}

/** A validated address plus optional credentials (iOS `ConnectionSetupResult`); credentials never print. */
data class ConnectionSetupResult(
    val serverURL: String,
    val username: String = "",
    val password: String = "",
) {
    val hasUsableCredentials: Boolean get() = username.isNotBlank() && password.isNotBlank()

    override fun toString(): String =
        "ConnectionSetupResult(serverURL=$serverURL, username=$username, password=redacted)"
}

/** The address/credentials a validated [ConnectionSetupDraft] produces (iOS `testConfiguration` / `result`). */
fun ConnectionSetupDraft.testConfiguration(): ConnectionSetupResult =
    ConnectionSetupResult(
        serverURL = ConnectionSetupAddressBuilder.build(this),
        username = username.trim(),
        password = password,
    )

/** Like [testConfiguration] but requires usable credentials. */
fun ConnectionSetupDraft.result(): ConnectionSetupResult {
    if (!hasUsableCredentials) throw ConnectionSetupValidationError.CREDENTIALS_REQUIRED
    return testConfiguration()
}

/**
 * Builds the dashboard base URL from a [ConnectionSetupDraft] without DNS or
 * network I/O (iOS `ConnectionSetupAddressBuilder`). Transport policy belongs
 * to [DashboardUrl] — including for a preserved existing address.
 */
object ConnectionSetupAddressBuilder {

    fun build(draft: ConnectionSetupDraft): String {
        if (draft.usesExistingAddress) return fullURL(draft.existingServerURL, requireHTTPS = false)
        return when (draft.accessMethod) {
            AccessMethod.LAN -> endpoint(draft.lan, ConnectionSetupScheme.HTTP, portRequired = true)
            AccessMethod.TAILSCALE -> {
                val host = draft.tailscale.host.trim()
                val scheme = if (isServeHostname(host)) {
                    ConnectionSetupScheme.HTTPS
                } else {
                    // Validate the host before asking for a scheme for blank or
                    // malformed input. Raw IPs never silently become HTTPS.
                    if (ipv6Literal(host) == null) validateHost(host)
                    draft.tailscaleScheme ?: throw ConnectionSetupValidationError.SCHEME_REQUIRED
                }
                endpoint(draft.tailscale, scheme, portRequired = false)
            }
            AccessMethod.CLOUDFLARE, AccessMethod.REVERSE_PROXY ->
                fullURL(draft.reverseProxyURL, requireHTTPS = true)
            null -> throw ConnectionSetupValidationError.METHOD_REQUIRED
        }
    }

    /** A Tailscale Serve hostname (`*.ts.net`) always uses HTTPS. */
    fun isServeHostname(host: String): Boolean = host.trim().lowercase().endsWith(".ts.net")

    private fun endpoint(
        input: ConnectionSetupEndpoint,
        scheme: ConnectionSetupScheme,
        portRequired: Boolean,
    ): String {
        val host = input.host.trim()
        val ipv6 = ipv6Literal(host)
        if (ipv6 == null) validateHost(host)
        val port = validatedPort(input.port, required = portRequired)
        val authority = ipv6?.let { "[$it]" } ?: host
        return permitted("${scheme.rawValue}://$authority" + (port?.let { ":$it" } ?: ""))
    }

    private fun fullURL(input: String, requireHTTPS: Boolean): String {
        val address = input.trim()
        if (address.isEmpty()) {
            throw if (requireHTTPS) ConnectionSetupValidationError.HTTPS_REQUIRED else ConnectionSetupValidationError.INVALID_URL
        }
        val schemeEnd = address.indexOf("://")
        val scheme = if (schemeEnd >= 0) address.substring(0, schemeEnd).lowercase() else ""
        // Check the scheme before the port: a bare host or http:// on a route
        // that needs HTTPS is HTTPS_REQUIRED, not INVALID_PORT.
        if (requireHTTPS && scheme != "https") {
            throw if (scheme == "http" || scheme.isEmpty()) ConnectionSetupValidationError.HTTPS_REQUIRED
            else ConnectionSetupValidationError.INVALID_URL
        }
        // Inspect only the authority (before [/?#]) so query values never look
        // like ports, and reject embedded credentials: this URL becomes the
        // dashboard base URL, not a place to carry a user:pass@.
        val authority = (if (schemeEnd >= 0) address.substring(schemeEnd + 3) else address)
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if ('@' in authority) throw ConnectionSetupValidationError.INVALID_URL
        val port = authorityPort(authority)
        if (port != null) {
            if (port.isEmpty() || port.any { it !in '0'..'9' }) throw ConnectionSetupValidationError.INVALID_PORT
            val number = port.toIntOrNull() ?: throw ConnectionSetupValidationError.INVALID_PORT
            if (number !in 1..65535) throw ConnectionSetupValidationError.INVALID_PORT
        }
        val parsed = address.toHttpUrlOrNull()
            ?: throw if (requireHTTPS) ConnectionSetupValidationError.HTTPS_REQUIRED else ConnectionSetupValidationError.INVALID_URL
        if (requireHTTPS && parsed.scheme != "https") throw ConnectionSetupValidationError.HTTPS_REQUIRED
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) throw ConnectionSetupValidationError.INVALID_URL
        return permitted(address)
    }

    /** The port text after the host in an authority, or null when none was typed. */
    private fun authorityPort(authority: String): String? {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            val rest = authority.substring(close + 1)
            return if (rest.startsWith(":")) rest.drop(1) else null
        }
        val colon = authority.lastIndexOf(':')
        return if (colon >= 0) authority.substring(colon + 1) else null
    }

    private fun permitted(address: String): String =
        try {
            DashboardUrl.normalize(address)
        } catch (_: IllegalArgumentException) {
            throw ConnectionSetupValidationError.INVALID_URL
        }

    private fun validatedPort(input: String, required: Boolean): Int? {
        val value = input.trim()
        if (value.isEmpty() && !required) return null
        if (value.isEmpty() || value.any { it !in '0'..'9' }) throw ConnectionSetupValidationError.INVALID_PORT
        val port = value.toIntOrNull() ?: throw ConnectionSetupValidationError.INVALID_PORT
        if (port !in 1..65535) throw ConnectionSetupValidationError.INVALID_PORT
        return port
    }

    /**
     * The address of an IPv6 literal typed bare (`fd00::5`) or in brackets
     * (`[fd00::5]`), lowercased; null for anything else. A zone (`%en0`) is
     * not taken: a typed one can't be told from a percent-encoding.
     */
    fun ipv6Literal(value: String): String? {
        var host = value.trim()
        if (host.startsWith("[") && host.endsWith("]")) host = host.drop(1).dropLast(1)
        if (!host.contains(":") || host.contains("%")) return null
        if (host.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' && it != '.' }) return null
        // Pure in-memory parse through OkHttp: never DNS, never a main-thread
        // network call (InetAddress.getByName falls through to the resolver
        // for incomplete literals like "fd00:").
        val parsed = "http://[$host]".toHttpUrlOrNull() ?: return null
        return parsed.host.takeIf { ':' in it }?.lowercase()
    }

    private fun validateHost(host: String) {
        val labels = host.split(".")
        val valid = host.isNotEmpty() && host.length <= 253 && labels.all { label ->
            label.isNotEmpty() && label.length <= 63 && label.first() != '-' && label.last() != '-' &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        }
        if (!valid) throw ConnectionSetupValidationError.INVALID_HOST
        if (host.all { it in '0'..'9' || it == '.' }) {
            val ipv4 = labels.size == 4 && labels.all { label ->
                val n = label.toIntOrNull()
                n != null && n in 0..255
            }
            if (!ipv4) throw ConnectionSetupValidationError.INVALID_HOST
        }
    }

}

/**
 * Address handed from the guided setup (or Settings > Connection Setup) to
 * the sign-in screen that follows, consumed once when that screen opens.
 */
object ConnectionSetupHandoff {
    @Volatile var pending: ConnectionSetupResult? = null

    fun take(): ConnectionSetupResult? = pending.also { pending = null }
}
