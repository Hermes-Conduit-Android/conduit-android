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

/** Validated call target shown on the confirmation prompt before switching profiles or opening voice. */
data class CallBotPlan(
    val profile: String,
    val botName: String,
    val currentProfile: String,
    val switchedProfile: Boolean,
)

/** Outcome of read-only [CallBotAction.prepare] before asking the user to confirm. */
sealed interface CallBotPrepareResult {
    data class Ready(val plan: CallBotPlan) : CallBotPrepareResult
    data object AlreadyInCall : CallBotPrepareResult
    data object Failed : CallBotPrepareResult
}

/** Outcome of [CallBotAction.confirm] / [CallBotAction.start] before AppNav opens voice. */
sealed interface CallBotLaunchResult {
    data class Started(val profile: String, val switchedProfile: Boolean) : CallBotLaunchResult
    data object AlreadyInCall : CallBotLaunchResult
    data object Failed : CallBotLaunchResult
}

/**
 * Call a Bot (iOS `CallBotIntent`): parses `conduit://widget/v1/call?profile=<name>`
 * links and `CALL_BOT`/`CREATE_CALL` intents, validates the bot on the active dashboard,
 * and switches profiles only after explicit confirmation.
 */
object CallBotAction {
    const val ACTION_CALL_BOT = "app.conduit.android.action.CALL_BOT"
    const val ACTION_CREATE_CALL = "actions.intent.CREATE_CALL"
    const val PARAM_PARTICIPANT_NAME = "call.participant.name"
    const val EXTRA_PROFILE = "extra_profile"
    private const val MAX = 512

    fun title(): String = tr("Call a Bot")

    fun profileSwitchNotice(plan: CallBotPlan): String? =
        if (plan.switchedProfile) trf("This will switch your active profile from %s to %s.", plan.currentProfile, plan.profile) else null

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

    /**
     * Matches [requested] against [profiles] (exact, then unique case-insensitive),
     * then uniquely against [labels] (case-insensitive). Ambiguous matches return null.
     */
    fun resolveProfile(
        requested: String,
        profiles: List<String>,
        labels: Map<String, String> = emptyMap(),
    ): String? {
        val wanted = requested.trim().ifEmpty { return null }
        val names = profiles.map(String::trim).filter(String::isNotEmpty).distinct()
        names.firstOrNull { it == wanted }?.let { return it }
        names.filter { it.equals(wanted, ignoreCase = true) }.let { matches ->
            if (matches.isNotEmpty()) return matches.singleOrNull()
        }
        return names.filter { labels[it]?.trim().equals(wanted, ignoreCase = true) }.singleOrNull()
    }

    /** Validates [requested] against the live bot roster, else live profiles, else [fallbackProfiles]. */
    suspend fun validateProfile(
        connection: ConduitConnection,
        requested: String,
        fallbackProfiles: List<String> = emptyList(),
    ): String? = resolveBot(connection, requested, fallbackProfiles)?.first

    /**
     * Read-only validation before showing confirmation: guards against an active call and
     * resolves the target bot without switching or saving the active profile.
     */
    suspend fun prepare(
        connection: ConduitConnection,
        credentialStore: CredentialStore,
        request: CallBotRequest,
        fallbackProfiles: List<String> = emptyList(),
        activeCall: () -> Boolean = { false },
    ): CallBotPrepareResult {
        val current = connection.savedCredentials() ?: credentialStore.load() ?: return CallBotPrepareResult.Failed
        val wanted = request.profile.trim().ifEmpty { return CallBotPrepareResult.Failed }
        if (activeCall()) return CallBotPrepareResult.AlreadyInCall
        val (canonical, botName) = resolveBot(connection, wanted, fallbackProfiles + current.profile)
            ?: return CallBotPrepareResult.Failed
        return CallBotPrepareResult.Ready(CallBotPlan(canonical, botName, current.profile, canonical != current.profile))
    }

    /** Takes [queued] once if fresh (before suspending), then prepares a confirmation plan. */
    suspend fun prepareQueued(
        queued: CallBotRequest,
        connection: ConduitConnection,
        credentialStore: CredentialStore,
        fallbackProfiles: List<String> = emptyList(),
        activeCall: () -> Boolean = { false },
        nowMs: Long = System.currentTimeMillis(),
    ): CallBotPrepareResult? {
        val request = CallBotBus.take(queued, nowMs = nowMs) ?: return null
        return prepare(connection, credentialStore, request, fallbackProfiles, activeCall)
    }

    /** Executes a user-confirmed [plan]: re-checks active call and switches/saves profile if needed. */
    suspend fun confirm(
        connection: ConduitConnection,
        credentialStore: CredentialStore,
        plan: CallBotPlan,
        activeCall: () -> Boolean = { false },
    ): CallBotLaunchResult {
        val current = connection.savedCredentials() ?: credentialStore.load() ?: return CallBotLaunchResult.Failed
        if (activeCall()) return CallBotLaunchResult.AlreadyInCall
        val switched = plan.profile != current.profile
        if (switched) {
            val updated = current.copy(profile = plan.profile)
            orNull { connection.switchProfile(updated) } ?: return CallBotLaunchResult.Failed
            credentialStore.save(updated)
        }
        return CallBotLaunchResult.Started(plan.profile, switched)
    }

    /** Guards against an active call, validates the bot, and switches the active profile if needed. */
    suspend fun start(
        connection: ConduitConnection,
        credentialStore: CredentialStore,
        request: CallBotRequest,
        fallbackProfiles: List<String> = emptyList(),
        activeCall: () -> Boolean = { false },
    ): CallBotLaunchResult = when (val prepared = prepare(connection, credentialStore, request, fallbackProfiles, activeCall)) {
        is CallBotPrepareResult.Ready -> confirm(connection, credentialStore, prepared.plan, activeCall)
        CallBotPrepareResult.AlreadyInCall -> CallBotLaunchResult.AlreadyInCall
        CallBotPrepareResult.Failed -> CallBotLaunchResult.Failed
    }

    private suspend fun resolveBot(
        connection: ConduitConnection,
        requested: String,
        fallbackProfiles: List<String>,
    ): Pair<String, String>? {
        val wanted = requested.trim().ifEmpty { return null }
        if (connection.state.value == SocketState.Connecting) {
            withTimeoutOrNull(3_000) { connection.state.first { it != SocketState.Connecting } }
        }
        val bots = orNull { connection.botRoster()?.bots }.orEmpty()
            .mapNotNull { bot -> bot.name.trim().takeIf(String::isNotEmpty)?.let { it to bot } }
            .distinctBy { it.first }
        if (bots.isNotEmpty()) {
            bots.firstOrNull { (name, _) -> name == wanted }?.let { (name, bot) -> return name to bot.displayLabel }
            bots.filter { (name, _) -> name.equals(wanted, ignoreCase = true) }.let { matches ->
                if (matches.isNotEmpty()) return matches.singleOrNull()?.let { (name, bot) -> name to bot.displayLabel }
            }
            return bots.filter { (_, bot) ->
                bot.displayLabel.trim().equals(wanted, ignoreCase = true) ||
                    bot.displayName.trim().equals(wanted, ignoreCase = true)
            }.singleOrNull()?.let { (name, bot) -> name to bot.displayLabel }
        }
        val live = orNull { connection.profiles() }.orEmpty().map(String::trim).filter(String::isNotEmpty)
        return resolveProfile(wanted, live.ifEmpty { fallbackProfiles })?.let { it to it }
    }

    private fun clean(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX }

    private inline fun <T> orNull(block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
}
