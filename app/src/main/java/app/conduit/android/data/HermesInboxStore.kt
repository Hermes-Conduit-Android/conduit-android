package app.conduit.android.data

import app.conduit.android.net.RpcError
import app.conduit.android.net.SocketState
import app.conduit.android.proto.StreamEvent
import app.conduit.android.ui.ConduitConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * App-scoped coordinator for Hermes' scheduled-job Inbox (`inbox.list` / `inbox.read`),
 * mirroring iOS `AppState+HermesInbox.swift` and `HermesInboxReader`.
 */
class HermesInboxStore(
    private val connection: ConduitConnection,
    private val scope: CoroutineScope,
    private val dashboardScope: () -> String?,
    private val activeProfile: () -> String,
    private val isForeground: () -> Boolean = { true },
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val pollIntervalMs: (Boolean) -> Long = { if (it) CHANGE_EVENTS_POLL_MS else FALLBACK_POLL_MS },
    private val loadErrorText: () -> String = { tr("Could not load Inbox.") },
) {
    private val lock = Any()
    private val _state = MutableStateFlow(HermesInboxState())
    val state: StateFlow<HermesInboxState> = _state.asStateFlow()

    private var inFlightJob: Job? = null
    private var inFlightToken = 0L
    private var scopeGeneration = 0L
    private var rerunRequested = false
    private var coalesceJob: Job? = null
    private var pollJob: Job? = null
    private var foreground = isForeground()

    init {
        scope.launch { connection.events.filterIsInstance<StreamEvent.SessionsChanged>().collect { scheduleRefresh() } }
        scope.launch {
            connection.reconnected.collect {
                val shouldRefresh = synchronized(lock) { canPollLocked() && inFlightJob?.isActive != true }
                if (shouldRefresh) refresh()
            }
        }
        scope.launch {
            connection.state.collect { st ->
                if (st == SocketState.Open) syncPolling(refreshImmediately = true)
                else synchronized(lock) { cancelBackgroundLoopsLocked() }
            }
        }
    }

    fun currentScopeKey(): String = HermesInboxState.scopeKey(dashboardScope(), activeProfile())

    fun onProfileChanged(profile: String) {
        val nextScope = HermesInboxState.scopeKey(dashboardScope(), profile)
        synchronized(lock) {
            cancelAllLocked()
            _state.value = _state.value.enterScope(nextScope, resetAvailability = false)
        }
        syncPolling(refreshImmediately = true)
    }

    fun resetForDashboardSwitch(targetDashboardId: String?) {
        val nextScope = HermesInboxState.scopeKey(targetDashboardId, activeProfile())
        synchronized(lock) {
            cancelAllLocked()
            _state.value = _state.value.enterScope(nextScope, resetAvailability = true)
        }
        syncPolling(refreshImmediately = true)
    }

    fun resetForSignOut() {
        synchronized(lock) {
            cancelAllLocked()
            _state.value = _state.value.resetForSignOut()
        }
    }

    fun onForegroundChanged(isForegroundNow: Boolean) {
        synchronized(lock) { foreground = isForegroundNow }
        if (isForegroundNow) syncPolling(refreshImmediately = true)
        else synchronized(lock) { cancelBackgroundLoopsLocked() }
    }

    /** Coalesces rapid `sessions.changed` events into one `inbox.list` after [debounceMs]. */
    fun scheduleRefresh() {
        synchronized(lock) {
            if (!canPollLocked() || coalesceJob?.isActive == true) return
            coalesceJob = scope.launch {
                delay(debounceMs)
                val allowed = synchronized(lock) {
                    coalesceJob = null
                    canPollLocked()
                }
                if (allowed) refresh()
            }
        }
    }

    /** Fetches `inbox.list`, collapsing concurrent callers into at most one follow-up fetch. */
    suspend fun refresh() {
        val jobToAwait = synchronized(lock) {
            ensureScopeLocked()
            if (connection.state.value != SocketState.Open) return
            inFlightJob?.takeIf { it.isActive }?.also { rerunRequested = true } ?: startRefreshLoopLocked()
        }
        jobToAwait.join()
    }

    /** Optimistically marks [sessionId] read or unread, then confirms or rolls back on failure. */
    suspend fun markRead(sessionId: String, read: Boolean = true): HermesInboxReadOutcome {
        val (targetScope, token, generation) = synchronized(lock) {
            val scopeKey = currentScopeKey()
            val (next, writeToken) = _state.value.beginOptimisticRead(sessionId, read, inScope = scopeKey)
            _state.value = next
            Triple(scopeKey, writeToken, scopeGeneration)
        }
        if (token == null) return HermesInboxReadOutcome.UNCHANGED
        fun rollback(): HermesInboxReadOutcome {
            val stillInScope = synchronized(lock) {
                val valid = scopeGeneration == generation && currentScopeKey() == targetScope
                if (valid) {
                    _state.value = _state.value.rollbackOptimisticRead(sessionId, read, token, inScope = targetScope)
                }
                valid
            }
            return if (stillInScope) HermesInboxReadOutcome.FAILED else HermesInboxReadOutcome.UNCHANGED
        }
        if (connection.state.value != SocketState.Open) return rollback()
        return try {
            val serverUnread = connection.inboxMarkRead(sessionId, read)
            synchronized(lock) {
                if (scopeGeneration != generation || currentScopeKey() != targetScope) return HermesInboxReadOutcome.UNCHANGED
                _state.value = _state.value.confirmOptimisticRead(sessionId, serverUnread, token, inScope = targetScope)
            }
            HermesInboxReadOutcome.CHANGED
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            rollback()
        }
    }

    /** Opens an Inbox run session and asynchronously marks it read if unread. */
    fun openItem(item: HermesInboxItem, onOpenChat: (String, String?) -> Unit) {
        onOpenChat(item.sessionId, activeProfile())
        if (item.unread) scope.launch { markRead(item.sessionId, read = true) }
    }

    private fun startRefreshLoopLocked(): Job {
        val token = ++inFlightToken
        rerunRequested = false
        return scope.launch {
            try {
                while (true) {
                    synchronized(lock) { rerunRequested = false }
                    fetchOnce(token)
                    val shouldRerun = synchronized(lock) { rerunRequested && autoRefreshAllowedLocked() && inFlightToken == token }
                    if (!shouldRerun) break
                }
            } finally {
                synchronized(lock) { if (inFlightToken == token) inFlightJob = null }
            }
        }.also { inFlightJob = it }
    }

    private suspend fun fetchOnce(token: Long) {
        val (targetScope, fetchedAtEpoch) = synchronized(lock) {
            val scopeKey = ensureScopeLocked()
            if (connection.state.value != SocketState.Open || inFlightToken != token) return
            scopeKey to _state.value.readStateEpoch
        }
        try {
            val response = connection.inboxList(HermesInboxListResponse.DEFAULT_LIMIT)
            synchronized(lock) {
                if (inFlightToken != token || currentScopeKey() != targetScope) return
                val (next, applied) = _state.value.applyList(response, inScope = targetScope, fetchedAtEpoch = fetchedAtEpoch)
                _state.value = next
                if (!applied && _state.value.scope == targetScope) rerunRequested = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (inFlightToken != token || currentScopeKey() != targetScope) return
                if (e is RpcError && e.code == METHOD_NOT_FOUND) {
                    _state.value = _state.value.applyUnsupported(inScope = targetScope)
                    cancelBackgroundLoopsLocked()
                } else {
                    _state.value = _state.value.applyError(loadErrorText(), inScope = targetScope)
                }
            }
        }
    }

    private fun syncPolling(refreshImmediately: Boolean) {
        synchronized(lock) {
            pollJob?.cancel()
            pollJob = null
            if (!canPollLocked()) return
            pollJob = scope.launch {
                if (refreshImmediately && isAutoRefreshAllowed()) refresh()
                while (isActive && canPoll()) {
                    delay(pollIntervalMs(connection.sendsChangeEvents))
                    if (!isActive || !canPoll()) break
                    refresh()
                }
            }
        }
    }

    private fun ensureScopeLocked(): String =
        currentScopeKey().also { if (_state.value.scope != it) _state.value = _state.value.enterScope(it) }

    private fun cancelBackgroundLoopsLocked() {
        coalesceJob?.cancel()
        coalesceJob = null
        pollJob?.cancel()
        pollJob = null
    }

    private fun cancelAllLocked() {
        cancelBackgroundLoopsLocked()
        inFlightJob?.cancel()
        inFlightJob = null
        inFlightToken++
        scopeGeneration++
        rerunRequested = false
    }

    private fun canPoll(): Boolean = synchronized(lock) { canPollLocked() }
    private fun canPollLocked(): Boolean = foreground && isForeground() && autoRefreshAllowedLocked()
    private fun isAutoRefreshAllowed(): Boolean = synchronized(lock) { autoRefreshAllowedLocked() }
    private fun autoRefreshAllowedLocked(): Boolean = connection.state.value == SocketState.Open && !_state.value.unsupported

    companion object {
        const val METHOD_NOT_FOUND = -32601
        const val DEFAULT_DEBOUNCE_MS = 1_500L
        const val FALLBACK_POLL_MS = 60_000L
        const val CHANGE_EVENTS_POLL_MS = 300_000L
    }
}
