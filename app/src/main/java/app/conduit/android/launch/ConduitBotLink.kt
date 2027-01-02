package app.conduit.android.launch

import java.net.URI

/**
 * A `conduit://bot/<profile>` link: opens a bot's canonical Bot Chat by its profile name
 * (matching iOS `ConduitAppLink.bot(profile:)` in `Conduit/Services/ConduitAppLink.swift`).
 *
 * Scheme and host match case-insensitively, the profile is the path without its leading `/`
 * (no inner `/`), and it must be a plain token (`[A-Za-z0-9_.:-]{1,128}`).
 */
data class ConduitBotLink(val profile: String, val dashboardId: String? = null) {
    companion object {
        private const val MAX_TOKEN = 128
        private val TOKEN = Regex("[A-Za-z0-9_.:-]{1,$MAX_TOKEN}")

        /** The link, or null for anything that isn't a well-formed bot link. */
        fun parse(uri: String): ConduitBotLink? = runCatching { parseOrThrow(uri) }.getOrNull()

        private fun parseOrThrow(uri: String): ConduitBotLink? {
            val parsed = URI(uri)
            if (parsed.scheme?.lowercase() != "conduit" || parsed.host?.lowercase() != "bot") return null
            if (parsed.rawUserInfo != null || parsed.port != -1 || parsed.rawFragment != null) return null
            val profile = parsed.path?.removePrefix("/") ?: return null
            if (!TOKEN.matches(profile)) return null
            return ConduitBotLink(profile)
        }
    }
}
