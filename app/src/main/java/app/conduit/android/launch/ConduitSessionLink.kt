package app.conduit.android.launch

import java.net.URI
import java.net.URLDecoder

/**
 * A `conduit://session/<id>?profile=<name>` link: the chat a workstream's
 * "Open Wn" link in the Bot Chat names, or one another app opens (#167).
 * Same rules as iOS `ConduitAppLink(externalURL:)`
 * (Conduit/Services/ConduitAppLink.swift) for `session`: scheme and host in
 * any case, the id is the path without its leading `/` (no inner `/`), the
 * first non-empty `profile` wins, and the id, profile and dashboard are plain
 * tokens. One parser serves both the intent and a tap inside a chat: on
 * Android neither grants more than the other for `session`.
 *
 * The plain-token check is also what keeps [app.conduit.android.ui.ChatStoredRoute.build]
 * safe: it puts the id in the route unencoded, so no `/`, `?`, `#` or `%` may
 * reach it.
 */
data class ConduitSessionLink(
    val sessionId: String,
    val profile: String?,
    val dashboard: String? = null,
    /** Only a return from the floating bubble can name a combined dashboard here. */
    internal val combinedId: String? = null,
) {
    companion object {
        private const val MAX_TOKEN = 128
        private val TOKEN = Regex("[A-Za-z0-9_.:-]{1,$MAX_TOKEN}")

        /** The link, or null for anything that isn't a well-formed session link. */
        fun parse(uri: String): ConduitSessionLink? = runCatching { parseOrThrow(uri) }.getOrNull()

        private fun parseOrThrow(uri: String): ConduitSessionLink? {
            val parsed = URI(uri)
            if (parsed.scheme?.lowercase() != "conduit" || parsed.host?.lowercase() != "session") return null
            if (parsed.rawUserInfo != null || parsed.port != -1 || parsed.rawFragment != null) return null
            // The path arrives decoded: the plugin's `quote(id, safe='')` %3A is a `:` again.
            val id = parsed.path?.removePrefix("/") ?: return null
            if (!isToken(id)) return null

            var profile: String? = null
            var dashboard: String? = null
            parsed.rawQuery?.takeIf { it.isNotEmpty() }?.split("&")?.forEach { part ->
                val eq = part.indexOf('=')
                if (eq < 0) return@forEach
                val name = URLDecoder.decode(part.substring(0, eq), "UTF-8")
                val value = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                when (name) {
                    "profile" -> if (value.isNotEmpty() && profile == null) {
                        if (!isToken(value)) return null
                        profile = value
                    }
                    "dashboard" -> if (value.isNotEmpty() && dashboard == null) {
                        if (!isToken(value)) return null
                        dashboard = value
                    }
                    // Unknown keys are ignored, as iOS does.
                }
            }
            return ConduitSessionLink(id, profile, dashboard)
        }

        private fun isToken(value: String) =
            TOKEN.matches(value) && value != "." && value != ".."

        /** Parses `conduit://new?profile=<token>`, returning the validated profile or null when absent/invalid. */
        internal fun parseProfileToken(value: String?): String? =
            value?.trim()?.takeIf { isToken(it) }
    }
}

/** A `conduit://new` link with an optional validated `profile` query parameter (without switching credentials). */
data class ConduitNewLink(val profile: String?) {
    companion object {
        fun parse(uri: String): ConduitNewLink? = runCatching {
            val parsed = URI(uri)
            if (parsed.scheme?.lowercase() != "conduit" || parsed.host?.lowercase() != "new") return null
            if (parsed.rawUserInfo != null || parsed.port != -1 || parsed.rawFragment != null) return null
            val path = parsed.path.orEmpty()
            if (path.isNotEmpty() && path != "/") return null
            var profile: String? = null
            parsed.rawQuery?.takeIf { it.isNotEmpty() }?.split("&")?.forEach { part ->
                val eq = part.indexOf('=')
                if (eq < 0) return@forEach
                val name = URLDecoder.decode(part.substring(0, eq), "UTF-8")
                val value = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                if (name == "profile" && value.isNotEmpty() && profile == null) {
                    profile = ConduitSessionLink.parseProfileToken(value) ?: return null
                }
            }
            ConduitNewLink(profile)
        }.getOrNull()
    }
}
