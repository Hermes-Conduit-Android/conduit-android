package app.conduit.android.push

import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Bridges live Hermes Gateway WebSocket [StreamEvent]s into instant (<1s)
 * Direct Connection alerts and immediate watcher sweeps while Direct
 * notifications are armed (including when backgrounded inside
 * [DirectNotificationService]).
 *
 * Shares dedupe keys with [DirectHostPushWatcher] so a live WS approval or
 * clarify prompt never double-notifies on the subsequent `/waiting` sweep.
 */
class DirectWebSocketBridge(
    private val events: Flow<StreamEvent>,
    private val activeProfile: () -> String,
    private val resolveProfile: (String) -> String = { activeProfile() },
    private val readProfileName: (String) -> String? = { null },
    private val isEnabled: () -> Boolean,
    private val memory: DirectPollMemory,
    private val memoryScope: () -> String = { "" },
    private val resolveDurableSessionId: (String) -> String? = { null },
    private val onAlert: (DirectAlert) -> Unit,
    /** True while the app is in use on another screen than the alert's chat: left unclaimed for the watcher to hold (#597). */
    private val isHeld: (DirectAlert) -> Boolean = { false },
    private val onTriggerSweep: (String) -> Unit,
) {
    private val lock = Any()

    @Volatile
    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (collectJob?.isActive == true) return
            collectJob = scope.launch {
                events.collect { event ->
                    if (!isEnabled()) return@collect
                    try {
                        handleEvent(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // One malformed event must never kill the live bridge.
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            collectJob?.cancel()
            collectJob = null
        }
    }

    private fun scopedKey(raw: String): String {
        val scope = memoryScope().trim()
        return if (scope.isEmpty()) raw else "$scope|$raw"
    }

    private fun resolveSession(raw: String?): Pair<String?, List<String>> {
        val sessionId = raw.clean()
        val durableId = sessionId?.let(resolveDurableSessionId).clean()
        return durableId to listOfNotNull(durableId, sessionId).distinct()
    }

    internal fun handleEvent(event: StreamEvent) {
        val profile = (
            event.sessionId.clean()?.let(resolveProfile) ?: activeProfile()
            ).trim().ifEmpty { DirectHostPushWatcher.DEFAULT_PROFILE }
        val profileName = readProfileName(profile)
        when (event) {
            is StreamEvent.ApprovalRequest -> {
                val approval = event.approval
                val sessionId = approval.sessionId.trim().ifEmpty { event.sessionId.trim() }
                val key = approval.requestId.trim().ifEmpty {
                    "${sessionId}:${NotificationActions.commandSHA(approval.command).take(16)}"
                }
                val waitKey = scopedKey("wait:$profile:$key")
                val wsKey = scopedKey("wsapproval:$profile:$key")
                if (memory.hasSeen(waitKey) || !memory.claim(wsKey)) return
                val (durableId, allIds) = resolveSession(sessionId)
                val rawCommand = approval.command.takeIf { it.isNotBlank() }
                val decision = buildJsonObject {
                    put("kind", "approval")
                    put("session_key", durableId ?: sessionId)
                    approval.requestId.clean()?.let { put("request_id", it) }
                    approval.description?.let { put("description", it) }
                    put("push_answers", true)
                    if (rawCommand != null) {
                        put("command", rawCommand)
                        put("command_sha", NotificationActions.commandSHA(rawCommand))
                    }
                }
                val alert = DirectAlert(
                    id = "wait:$profile:$key",
                    type = "approval.needed",
                    profile = profile,
                    profileName = profileName,
                    sessionId = sessionId.clean(),
                    durableSessionId = durableId ?: sessionId.clean(),
                    sessionIds = allIds,
                    body = approval.description,
                    command = rawCommand,
                    decision = decision,
                    collapseId = "direct-wait-$profile-$key",
                    waitId = approval.requestId.clean(),
                    waitKind = NotificationTracker.WAIT_KIND_APPROVAL,
                )
                // The watcher's `/waiting` sweep holds it, and raises it once the app is left if still waiting.
                if (isHeld(alert)) return
                memory.claim(waitKey)
                onAlert(alert)
            }
            is StreamEvent.ClarifyRequest -> {
                val clarify = event.activity
                val sessionId = event.sessionId.clean()
                val (durableId, allIds) = resolveSession(sessionId)
                val key = clarify.requestId.trim().ifEmpty { sessionId ?: "clarify" }
                val waitKey = scopedKey("wait:$profile:$key")
                val askedKey = scopedKey("asked:$profile:$key")
                val wsKey = scopedKey("wsclarify:$profile:$key")
                if (memory.hasSeen(waitKey) || memory.hasSeen(askedKey) || !memory.claim(wsKey)) return
                val alert = DirectAlert(
                    id = "wait:$profile:$key",
                    type = "input.needed",
                    profile = profile,
                    profileName = profileName,
                    sessionId = sessionId,
                    durableSessionId = durableId ?: sessionId,
                    sessionIds = allIds,
                    body = clarify.displayQuestion,
                    collapseId = "direct-wait-$profile-$key",
                    waitId = clarify.requestId.clean(),
                    waitKind = NotificationTracker.WAIT_KIND_CLARIFY,
                )
                if (isHeld(alert)) return
                memory.claim(waitKey)
                memory.claim(askedKey)
                onAlert(alert)
            }
            is StreamEvent.Error -> {
                val sessionId = event.sessionId.clean() ?: return
                val (durableId, allIds) = resolveSession(sessionId)
                val message = event.message.clean()
                val digest = NotificationActions.commandSHA("$sessionId:${message.orEmpty()}").take(16)
                val alertId = "wserror:$profile:$digest"
                if (!memory.claim(scopedKey(alertId))) return
                onAlert(
                    DirectAlert(
                        id = alertId,
                        type = "turn.failed",
                        profile = profile,
                        profileName = profileName,
                        sessionId = sessionId,
                        durableSessionId = durableId ?: sessionId,
                        sessionIds = allIds,
                        body = message,
                        collapseId = "direct-error-$profile-${durableId ?: sessionId}",
                    ),
                )
            }
            is StreamEvent.MessageComplete -> {
                val (durableId, _) = resolveSession(event.sessionId)
                if (VisibleChat.matches(sessionId = event.sessionId, storedSessionId = durableId, profile = profile)) return
                onTriggerSweep(profile)
            }
            else -> Unit
        }
    }
}
