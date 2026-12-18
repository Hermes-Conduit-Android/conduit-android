package app.conduit.android.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * How a dashboard signs in, decided from provider discovery — the Android
 * port of iOS' `DashboardSignInMode` (`DashboardSignIn.swift`). One
 * decision shared by every surface, so a dashboard can never be a password
 * dashboard on one screen and a browser dashboard on another.
 */
sealed interface DashboardSignInDecision {
    /** A password provider and no browser sign-in worth offering. */
    object Password : DashboardSignInDecision

    /**
     * Password sign-in, or the browser sign-in the user picks.
     * [provider] is pinned only when exactly one native-capable provider
     * exists; otherwise Hermes shows its own provider choice.
     */
    data class PasswordOrBrowser(val provider: String?) : DashboardSignInDecision

    /** No password: Hermes' native system-browser sign-in (`native_pkce`). */
    data class Browser(val provider: String?) : DashboardSignInDecision

    /**
     * The dashboard names an interactive provider but does not advertise
     * native sign-in (older Hermes). Conduit opens its embedded-browser
     * sign-in sheet for the dashboard's own `/login` page rather than
     * silently routing to a password or token form that cannot work.
     */
    object LegacyBrowser : DashboardSignInDecision

    /** Only Hermes' deployment session token is offered (`session-token`). */
    object SessionTokenOnly : DashboardSignInDecision

    /**
     * Discovery was answered by a redirect to a sign-in service: nothing
     * past it is visible yet (the Cloudflare-edge shape, issue #124). The
     * sign-in flow opens its embedded edge browser here, harvests the
     * `CF_Authorization` cookie, and re-runs discovery past the edge.
     */
    object InteractiveRequired : DashboardSignInDecision

    /** Recognizable Hermes naming no usable sign-in method. */
    object NoSignInMethod : DashboardSignInDecision
}

/**
 * Provider-answer checks, mirroring iOS' `HermesProviderCheck`.
 *
 * Current Hermes lists `supports_password` as a bool on every provider;
 * providers listed without the key at all are the pre-password shape.
 * Membership in the `/api/auth/providers` list is itself the
 * session-capability signal (the payload carries no `supports_session`).
 */
object DashboardProviderCheck {
    /** Hermes' provider for its deployment session token, as `/api/status` names it. */
    const val SESSION_TOKEN_PROVIDER = "session-token"

    fun supportsPassword(providers: List<JsonObject>): Boolean =
        providers.any { it["supports_password"]?.jsonPrimitive?.booleanOrNull == true }

    /** Providers that sign in through an interactive session, not a password. */
    fun nativeProviderNames(providers: List<JsonObject>): List<String> =
        providers.mapNotNull { provider ->
            if (provider["supports_password"]?.jsonPrimitive?.booleanOrNull == false) {
                provider["name"]?.jsonPrimitive?.contentOrNull
            } else {
                null
            }
        }

    /** Pre-password Hermes shape: no `supports_password` key, with a name. */
    fun hasLegacySessionProvider(providers: List<JsonObject>): Boolean =
        providers.any { provider ->
            provider["supports_password"] == null &&
                provider["name"]?.jsonPrimitive?.contentOrNull != null
        }

    /** Pin the provider only when discovery found exactly one native-capable one. */
    fun pinnedNativeProvider(providers: List<JsonObject>): String? =
        nativeProviderNames(providers).singleOrNull()

    fun advertisesNativeSignIn(authFlows: List<String>): Boolean =
        authFlows.contains("native_pkce")

    fun advertisesSessionToken(authProviders: List<String>): Boolean =
        authProviders.contains(SESSION_TOKEN_PROVIDER)

    /** A JSON value as a list of strings, or null when it is anything else. */
    fun stringList(element: kotlinx.serialization.json.JsonElement?): List<String>? {
        val array = element as? kotlinx.serialization.json.JsonArray ?: return null
        val values = array.map { (it as? JsonPrimitive)?.contentOrNull ?: return null }
        return values
    }
}
