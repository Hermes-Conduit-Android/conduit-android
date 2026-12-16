package app.conduit.android.launch

import android.content.Intent
import app.conduit.android.data.CredentialStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.SocketState
import app.conduit.android.ui.ConduitConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** A request to call a bot by profile name (or spoken display name). */
data class CallBotRequest(val profile: String)

/** Outcome of [CallBotAction.start] before AppNav opens voice. */
sealed interface CallBotLaunchResult {
    data class Started(val profile: String, val switchedProfile: Boolean) : CallBotLaunchResult
    data object AlreadyInCall : CallBotLaunchResult
    data object Failed : CallBotLaunchResult
}

/**
 * Call a Bot (iOS `CallBotIntent`): parses `conduit://widget/v1/call?profile=<name>`
 * links and `CALL_BOT`/`CREATE_CALL` intents, validates the bot on the active dashboard,
 * and switches profiles when needed.
 */
object CallBotAction {
    const val ACTION_CALL_BOT = "app.conduit.android.action.CALL_BOT"
    const val ACTION_CREATE_CALL = "actions.intent.CREATE_CALL"
    const val PARAM_PARTICIPANT_NAME = "call.participant.name"
    const val EXTRA_PROFILE = "extra_profile"
    private const val MAX = 512

    fun title(profile: String? = null): String =
        if (profile.isNullOrBlank()) tr("Call a Bot") else trf("Call %s", profile.trim())

    fun link(profile: String): String? =
        clean(profile)?.let { "conduit://widget/v1/call?profile=" + URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    fun parseLink(uri: String): CallBotRequest? = runCatching {
        val u = URI(uri)
        if (!u.scheme.equals("conduit", true) || !u.host.equals("widget", true)) return null
        if (u.rawUserInfo != null || u.port != -1 || u.rawFragment != null || u.rawPath != "/v1/call") return null
        val raw = u.rawQuery?.takeIf { it.startsWith("profile=") && '&' !in it } ?: return null
        clean(URLDecoder.decode(raw.removePrefix("profile="), "UTF-8"))?.let(::CallBotRequest)
    }.getOrNull()

    fun fromIntent(intent: Intent): CallBotRequest? {
        intent.data?.toString()?.let(::parseLink)?.let { return it }
        if (intent.action != ACTION_CALL_BOT && intent.action != ACTION_CREATE_CALL) return null
        return clean(intent.getStringExtra(EXTRA_PROFILE))?.let(::CallBotRequest)
    }

    /** Matches [requested] against [profiles] (exact, then case-insensitive), then [labels]. */
    fun resolveProfile(
        requested: String,
        profiles: List<String>,
        labels: Map<String, String> = emptyMap(),
    ): String? {
        val wanted = requested.trim().ifEmpty { return null }
        val names = profiles.map(String::trim).filter(String::isNotEmpty).distinct()
        return names.firstOrNull { it == wanted }
            ?: names.firstOrNull { it.equals(wanted, ignoreCase = true) }
            ?: names.firstOrNull { labels[it]?.trim() == wanted }
            ?: names.firstOrNull { labels[it]?.trim().equals(wanted, ignoreCase = true) }
    }

    /** Validates [requested] against the live bot roster, else live profiles, else [fallbackProfiles]. */
    suspend fun validateProfile(
        connection: ConduitConnection,
        requested: String,
        fallbackProfiles: List<String> = emptyList(),
    ): String? {
        val wanted = requested.trim().ifEmpty { return null }
        if (connection.state.value == SocketState.Connecting) {
            withTimeoutOrNull(3_000) { connection.state.first { it != SocketState.Connecting } }
        }
        val bots = catchNonCancel { connection.botRoster()?.bots }.orEmpty()
        if (bots.isNotEmpty()) {
            val names = bots.map { it.name.trim() }.filter(String::isNotEmpty)
            return resolveProfile(wanted, names, bots.associate { it.name.trim() to it.displayLabel })
                ?: resolveProfile(wanted, names, bots.associate { it.name.trim() to it.displayName })
        }
        val live = catchNonCancel { connection.profiles() }.orEmpty().map(String::trim).filter(String::isNotEmpty)
        return resolveProfile(wanted, live.ifEmpty { fallbackProfiles })
    }

    /** Guards against an active call, validates the bot, and switches the active profile if needed. */
    suspend fun start(
        connection: ConduitConnection,
        credentialStore: CredentialStore,
        request: CallBotRequest,
        fallbackProfiles: List<String> = emptyList(),
        activeCall: () -> Boolean = { false },
    ): CallBotLaunchResult {
        val current = connection.savedCredentials() ?: credentialStore.load() ?: return CallBotLaunchResult.Failed
        val wanted = request.profile.trim().ifEmpty { return CallBotLaunchResult.Failed }
        if (activeCall()) return CallBotLaunchResult.AlreadyInCall
        val canonical = validateProfile(connection, wanted, fallbackProfiles + current.profile)
            ?: return CallBotLaunchResult.Failed
        val switched = canonical != current.profile
        if (switched) {
            val updated = current.copy(profile = canonical)
            catchNonCancel { connection.switchProfile(updated) } ?: return CallBotLaunchResult.Failed
            credentialStore.save(updated)
        }
        return CallBotLaunchResult.Started(canonical, switched)
    }

    private fun clean(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX }

    private inline fun <T> catchNonCancel(block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
}
