package app.conduit.android.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * The open dashboard's [ChatMutes], shared by the Chats list and an open chat
 * (iOS `AppState+ChatMute.swift`). Call it from [scope]'s thread, the main one.
 */
class ChatMutesStore(
    private val scope: CoroutineScope,
    private val dashboardId: () -> String?,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** One request to the notifier plugin for a profile; throws when it fails. */
    private val request: suspend (method: String, path: String, profile: String, body: JsonObject?) -> JsonObject,
) {
    private val _mutes = MutableStateFlow(ChatMutes())
    val mutes: StateFlow<ChatMutes> = _mutes.asStateFlow()

    /** The mutes as the host last answered, without the changes still on their way to it. */
    private var known = ChatMutes()
    private var reading: Job? = null
    private val writes = Mutex()
    private var lastWrite = 0

    init {
        // A timed mute leaves the list when it ends (iOS `scheduleChatMuteEnd`).
        scope.launch {
            _mutes.collectLatest { mutes ->
                val end = mutes.nextEnd(nowMs()) ?: return@collectLatest
                delay(end - nowMs() + END_MARGIN_MS)
                _mutes.update { it.droppingEnded(nowMs()) }
            }
        }
    }

    /** Reads a profile's mutes. A change on its way is newer, and its answer carries them all. */
    fun read(profile: String) {
        if (writes.isLocked) return
        val dashboard = dashboardId()
        reading?.cancel()
        reading = scope.launch { if (ask("GET", profile, dashboard)) _mutes.value = known }
    }

    /**
     * Mutes a chat for [duration] (null unmutes it): shown at once, then on
     * the host, one change at a time. A refused one is put back without a
     * notice, as iOS does.
     */
    fun set(sessionIds: Collection<String>, duration: ChatMutes.Duration?, profile: String) {
        if (sessionIds.isEmpty()) return
        val dashboard = dashboardId()
        val write = ++lastWrite
        reading?.cancel()
        _mutes.update { it.setting(sessionIds, duration, profile, nowMs()) }
        scope.launch {
            writes.withLock {
                val body = ChatMutes.body(sessionIds, if (duration == null) 0 else duration.seconds)
                if (!ask("PUT", profile, dashboard, body)) ask("GET", profile, dashboard)
            }
            if (write == lastWrite) _mutes.value = known
        }
    }

    /** Asks the host for [known]; false when it didn't answer or another dashboard is open now. */
    private suspend fun ask(method: String, profile: String, dashboard: String?, body: JsonObject? = null): Boolean {
        if (dashboardId() != dashboard) return false
        val answer = try {
            request(method, ChatMutes.PATH, profile, body)
        } catch (_: Exception) {
            // A request that timed out throws a cancellation too; only this job's end stops it.
            currentCoroutineContext().ensureActive()
            return false
        }
        val mutes = ChatMutes.mutesFrom(answer, nowMs()) ?: return false
        if (dashboardId() != dashboard) return false
        known = known.replacing(mutes, profile, dashboard)
        return true
    }

    private companion object {
        const val END_MARGIN_MS = 50L
    }
}
