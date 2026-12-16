package app.conduit.android.launch

import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.location.SealedHostClient
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What a Log to Hermes run did with its event. */
sealed interface ShortcutLogOutcome {
    /** Sent, with this many events in all (the ones that waited included). */
    data class Logged(val sent: Int) : ShortcutLogOutcome

    /** It looked like a sign-in code, so it never left the phone. */
    data object SkippedCode : ShortcutLogOutcome
}

/** What a Log to Hermes run couldn't do, worded for the user (iOS `ShortcutLogError`). */
class ShortcutLogError(message: String) : Exception(message) {
    companion object {
        val Empty get() = ShortcutLogError(tr("There's nothing to log. Give Log to Hermes some details."))
        val TooOld get() = ShortcutLogError(tr("This event is older than the 30 days Hermes keeps, so it wasn't logged."))
        val PluginTooOld get() = ShortcutLogError(tr("Update the Conduit plugin on your Hermes host to log events. This one was kept on the phone and goes after the update."))
        fun pluginOff(remedy: String) = ShortcutLogError(trf("%s This one was kept on the phone and goes once the plugin is on.", remedy))
        val PluginMissing get() = ShortcutLogError(tr("Update the Conduit plugin on your Hermes host to log events. This one wasn't kept."))
        val NotConnected get() = ShortcutLogError(tr("Conduit couldn't reach Hermes, so this was kept on the phone. It goes with the next event, or open Conduit."))
        val NotReachable get() = ShortcutLogError(tr("Conduit couldn't reach Hermes, so this wasn't kept. Open Conduit once, then try again."))
        val NotStored get() = ShortcutLogError(tr("Conduit couldn't keep this on the phone. Open Conduit, then try again."))
    }
}

/**
 * App wiring for Log to Hermes: binds an event to the dashboard and profile
 * in use, queues it sealed on the phone until the host takes it, and drains
 * what waited on connect or when the plugin reports its inbox.
 */
class ShortcutInboxController(
    private val storage: ShortcutInboxStorage,
    private val scope: () -> ShortcutInboxScope?,
    private val capabilities: () -> NotifierPluginCapabilities,
    private val refreshCapabilities: suspend () -> NotifierPluginCapabilities,
    private val requestForScope: (ShortcutInboxScope, Long?) -> ShortcutInboxRequest?,
    private val deviceName: () -> String = { "Android" },
    private val now: () -> Long = System::currentTimeMillis,
) {
    val localState = ShortcutInboxLocalState()
    val gate = ShortcutInboxGate()

    fun activeScope(): ShortcutInboxScope? = scope()
    fun queue(scope: ShortcutInboxScope): ShortcutInboxQueue = ShortcutInboxQueue(storage, scope, localState, now)
    fun keys(scope: ShortcutInboxScope): ShortcutInboxKeyStore = ShortcutInboxKeyStore(storage, scope, localState)
    fun browser(scope: ShortcutInboxScope): ShortcutInboxBrowser = ShortcutInboxBrowser(queue(scope), keys(scope))
    fun request(scope: ShortcutInboxScope, deadlineMs: Long? = null): ShortcutInboxRequest? = requestForScope(scope, deadlineMs)

    suspend fun loadLocalState(scope: ShortcutInboxScope? = activeScope()) {
        if (scope != null) withContext(Dispatchers.IO) { localState.load(scope, queue(scope), keys(scope), now()) }
    }

    fun forgetDashboard(dashboardId: String) = ShortcutInboxQueue.forgetDashboard(dashboardId, storage, localState)

    suspend fun logShortcutEvent(
        event: ShortcutEvent,
        deadlineMs: Long = now() + RUN_TIME_MS,
    ): ShortcutLogOutcome {
        if (!event.carriesSomething) throw ShortcutLogError.Empty
        if (event.atEpochMs < now() - ShortcutInboxQueue.KEEP_MS) throw ShortcutLogError.TooOld
        if (ShortcutEventFilter.looksLikeCode(event)) return ShortcutLogOutcome.SkippedCode
        val current = scope() ?: throw ShortcutLogError.NotReachable
        val keys = keys(current)
        // Kept only where the host keeps events, or this inbox already agreed a key there.
        ensureSupported(deadlineMs, keys)
        val queue = queue(current)
        if (!queue.add(event)) throw ShortcutLogError.NotStored
        val request = requestForScope(current, deadlineMs) ?: throw ShortcutLogError.NotConnected
        val remaining = deadlineMs - now()
        if (remaining <= 0) throw ShortcutLogError.NotConnected
        val sender = ShortcutInboxSender(queue, keys, deviceName())
        return try {
            val sent = withTimeoutOrNull(remaining) { gate.run { sender.send(request) } }
                ?: throw ShortcutLogError.NotConnected
            ShortcutLogOutcome.Logged(sent)
        } catch (e: DashboardHttpException) {
            when {
                e.status == 404 -> throw SealedHostClient.pluginOffRemedy(e.detail)?.let(ShortcutLogError::pluginOff)
                    ?: ShortcutLogError.PluginTooOld
                e.status == 409 && HostKeyConflict.isNewerPluginStore(e.detail) -> throw ShortcutLogError.PluginTooOld
                else -> throw ShortcutLogError.NotConnected
            }
        } catch (e: ShortcutLogError) {
            throw e
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) throw ShortcutLogError.NotConnected else throw e
        } catch (_: Throwable) {
            throw ShortcutLogError.NotConnected
        }
    }

    /** Sends what waited for the dashboard and profile in use; bounded to [DRAIN_MS]. */
    suspend fun drainShortcutInbox() {
        withTimeoutOrNull(DRAIN_MS) {
            val current = scope() ?: return@withTimeoutOrNull
            loadLocalState(current)
            if (!capabilities().servesShortcutInbox) return@withTimeoutOrNull
            val request = requestForScope(current, now() + DRAIN_MS) ?: return@withTimeoutOrNull
            val queue = queue(current)
            if (queue.pending().isEmpty()) return@withTimeoutOrNull
            try {
                gate.run { ShortcutInboxSender(queue, keys(current), deviceName()).send(request) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Kept for the next connect or run.
            }
        }
    }

    private suspend fun ensureSupported(deadlineMs: Long, keys: ShortcutInboxKeyStore) {
        var caps = capabilities()
        if (caps.state is NotifierPluginCapabilities.State.Unknown) {
            val remaining = deadlineMs - now()
            if (remaining > 0) {
                caps = try {
                    withTimeoutOrNull(remaining.coerceAtMost(CAPABILITY_TIMEOUT_MS)) { refreshCapabilities() } ?: caps
                } catch (e: CancellationException) {
                    if (e is TimeoutCancellationException) caps else throw e
                } catch (_: Throwable) {
                    caps
                }
            }
        }
        when (caps.state) {
            is NotifierPluginCapabilities.State.Reported ->
                if (!caps.servesShortcutInbox) throw ShortcutLogError.PluginMissing
            NotifierPluginCapabilities.State.PredatesCapabilities -> throw ShortcutLogError.PluginMissing
            NotifierPluginCapabilities.State.Unknown -> if (keys.load() == null) throw ShortcutLogError.NotReachable
        }
    }

    companion object {
        const val RUN_TIME_MS = 25_000L
        const val DRAIN_MS = 10_000L
        private const val CAPABILITY_TIMEOUT_MS = 5_000L
    }
}
