package app.conduit.android.data

import app.conduit.android.net.RpcError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The page that draws a screen, as the model drives it (iOS `BotScreenPage`). */
interface BotScreenPage {
    fun startStream(viewOnly: Boolean, tag: Int)
    fun streamOpened()
    fun streamData(base64: String)
    fun streamClosed(code: Int)
    fun stopStream()
    fun setViewOnly(viewOnly: Boolean)
    fun sendKeysyms(keysyms: List<Int>)
}

/** The app's end of the RFB stream. */
interface BotScreenStreamSocket {
    fun send(bytes: ByteArray)
    fun close()
}

interface BotScreenStreamListener {
    fun onOpen()
    fun onBytes(bytes: ByteArray)
    fun onClosed(code: Int)
}

fun interface BotScreenStreamOpener {
    suspend fun open(path: String, ticket: String, listener: BotScreenStreamListener): BotScreenStreamSocket?
}

sealed interface BotScreenStream {
    data object Idle : BotScreenStream
    data object Connecting : BotScreenStream
    data object Live : BotScreenStream
    data class Lost(val reason: String) : BotScreenStream
}

sealed interface BotScreenAvailability {
    data object Loading : BotScreenAvailability
    data object Unsupported : BotScreenAvailability
    data object Available : BotScreenAvailability
    data class Failed(val message: String) : BotScreenAvailability
}

data class BotScreenUiState(
    val availability: BotScreenAvailability = BotScreenAvailability.Loading,
    val status: BotScreenStatus? = null,
    val stream: BotScreenStream = BotScreenStream.Idle,
    val busy: Boolean = false,
    val error: String? = null,
    val viewerHash: String? = null,
    val installLog: List<String> = emptyList(),
    val isInstalling: Boolean = false,
    val sudoRequestId: String? = null,
) {
    val iHold: Boolean get() = status?.lease?.isHeld(viewerHash) ?: false
    val someoneElseHolds: Boolean get() = (status?.lease?.isHuman ?: false) && !iHold
}

/**
 * One bot's screen as a view shows it: status, live stream, lease, in-app install with sudo
 * prompt, sandbox image switch, and owed hand-back retries across close, backgrounding, and
 * reconnects (iOS `BotScreenModel`). The page draws; this owns the socket.
 */
class BotScreenModel(
    val profile: String,
    private val api: BotScreenApi,
    private val opener: BotScreenStreamOpener,
    private val scope: CoroutineScope,
    private val releaseScope: CoroutineScope = scope,
    dashboardId: String? = null,
    private val retryDelaysMs: List<Long> = DEFAULT_RELEASE_RETRY_DELAYS_MS,
) {
    val stateKey: String = stateKey(profile, dashboardId)

    private val _state = MutableStateFlow(BotScreenUiState())
    val state: StateFlow<BotScreenUiState> = _state.asStateFlow()

    @Volatile private var page: BotScreenPage? = null
    @Volatile private var socket: BotScreenStreamSocket? = null
    @Volatile private var attachGeneration = 0
    private var viewerId: String? = viewerIdFor(stateKey)
    private var pendingSudo: Pair<String, String>? = null
    private var installsEnded = 0
    private var leaveGeneration = 0
    private var rapidEvictions = 0
    private var dialedAt = 0L
    private var away = false

    init {
        viewerId?.let { id -> _state.update { it.copy(viewerHash = BotScreenLease.hash(id)) } }
        scope.launch { api.events.collect(::handleEvent) }
    }

    // --- reads and actions ---

    suspend fun load() {
        // Drain a hand-back owed from an earlier failed close/background release before reading status.
        if (owedReleaseFor(stateKey) != null) {
            sendOwedRelease(profile, api, stateKey, delaysMs = emptyList())?.let(::applyLease)
        }
        try {
            val next = api.status(profile) ?: run {
                _state.update { it.copy(availability = BotScreenAvailability.Unsupported) }
                return
            }
            apply(next)
            _state.update {
                it.copy(
                    availability = if (next.isSupported) BotScreenAvailability.Available else BotScreenAvailability.Unsupported,
                    error = if (it.busy || it.isInstalling) it.error else null,
                )
            }
            if (next.isRunning && _state.value.stream == BotScreenStream.Idle) attach()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcError) {
            val avail = if (e.code == BotScreenApi.METHOD_NOT_FOUND) BotScreenAvailability.Unsupported else BotScreenAvailability.Failed(e.message.orEmpty())
            _state.update { it.copy(availability = avail) }
        } catch (e: Exception) {
            _state.update { it.copy(availability = BotScreenAvailability.Failed(e.message ?: tr("Couldn't read the screen."))) }
        }
    }

    suspend fun start() = perform {
        api.start(profile)?.let(::apply)
        if (_state.value.status?.isRunning == true) attach()
    }

    suspend fun stop() = perform {
        val next = api.stop(profile)
        detach()
        next?.let(::apply)
    }

    suspend fun install() {
        _state.update { it.copy(installLog = emptyList(), error = null, busy = true) }
        val ended = installsEnded
        try {
            val started = api.install(profile)
            if (installsEnded == ended) _state.update { it.copy(isInstalling = started) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (installsEnded == ended && !_state.value.isInstalling) {
                _state.update { it.copy(error = e.message ?: tr("Something went wrong.")) }
            }
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    suspend fun continueAfterInstall() {
        _state.update { it.copy(installLog = emptyList(), error = null) }
        load()
    }

    suspend fun answerSudo(password: String) {
        val id = _state.value.sudoRequestId ?: return
        _state.update { it.copy(sudoRequestId = null) }
        val failure = try {
            if (api.respondToDisplaySudo(id, password)) null else tr("Something went wrong.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: tr("Something went wrong.")
        } ?: return
        _state.update { cur ->
            val restore = cur.sudoRequestId == null && cur.isInstalling && api.pendingDisplaySudo().containsKey(id)
            cur.copy(sudoRequestId = if (restore) id else cur.sudoRequestId, error = failure)
        }
    }

    suspend fun switchImage(approve: Boolean) = perform {
        api.switchSandboxImage(profile, approve)?.let(::apply)
    }

    /** Take over: the person's keyboard and pointer drive the screen; the bot's screen tools are refused until they hand back. */
    suspend fun takeOver() {
        val id = viewerId ?: return
        synchronized(storeLock) { owedReleases.remove(stateKey) }
        val leave = leaveGeneration
        perform {
            val lease = api.acquire(profile, id)
            if (leave != leaveGeneration) {
                synchronized(storeLock) { owedReleases[stateKey] = id }
                spawnOwedRelease(profile, api, stateKey, releaseScope, retryDelaysMs)
            } else {
                applyLease(lease)
            }
        }
    }

    /** Hand back: the bot has control again. */
    suspend fun handBack(force: Boolean = false) {
        val id = viewerId
        val owedId = if (force) null else id
        if (owedId != null) synchronized(storeLock) { owedReleases[stateKey] = owedId; beginReleaseLocked(stateKey) }
        try {
            perform {
                val lease = try {
                    api.release(profile, owedId, force)
                } catch (e: RpcError) {
                    if (e.code != BotScreenApi.INTERNAL_ERROR && id != null) clearOwedIfMatching(stateKey, id)
                    throw e
                }
                if (id != null) clearOwedIfMatching(stateKey, id)
                applyLease(lease)
            }
            if (owedId != null && owedReleaseFor(stateKey) == owedId) {
                spawnOwedRelease(profile, api, stateKey, releaseScope, retryDelaysMs) { lease ->
                    _state.update { it.copy(error = null) }
                    applyLease(lease)
                }
            }
        } catch (e: CancellationException) {
            if (owedId != null && owedReleaseFor(stateKey) == owedId) {
                spawnOwedRelease(profile, api, stateKey, releaseScope, retryDelaysMs)
            }
            throw e
        } finally {
            if (owedId != null) synchronized(storeLock) { endReleaseLocked(stateKey) }
        }
    }

    /** When [reconnecting] is true (reconnect or config change), detaches without releasing the user's hold. */
    fun close(reconnecting: Boolean = false) {
        if (reconnecting) detach() else leave(onRelease = null)
    }

    /** The app went to the background: hand back any hold and close the stream until [foregrounded]. */
    fun backgrounded() {
        away = true
        leave(onRelease = ::applyLease)
    }

    /** Returns true if the model was previously backgrounded and should reload on return. */
    fun foregrounded(): Boolean {
        val wasAway = away
        away = false
        return wasAway
    }

    private fun leave(onRelease: ((BotScreenLease) -> Unit)?) {
        leaveGeneration++
        val id = viewerId
        if (_state.value.iHold && id != null) {
            val shouldSpawn = synchronized(storeLock) {
                if (releaseInFlightLocked(stateKey) && owedReleases[stateKey] == id) false
                else { owedReleases[stateKey] = id; true }
            }
            if (shouldSpawn) spawnOwedRelease(profile, api, stateKey, releaseScope, retryDelaysMs, onRelease)
        }
        detach()
    }

    fun type(text: String) {
        if (_state.value.iHold) BotScreenKey.keysyms(text).chunked(BotScreenKey.BATCH).forEach { page?.sendKeysyms(it) }
    }

    fun press(key: BotScreenKey) {
        if (_state.value.iHold) page?.sendKeysyms(listOf(key.keysym))
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    private suspend fun perform(work: suspend () -> Unit) {
        _state.update { it.copy(busy = true) }
        try {
            work()
            _state.update { it.copy(error = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: tr("Something went wrong.")) }
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    private fun apply(next: BotScreenStatus) {
        val wasRunning = _state.value.status?.isRunning ?: false
        val buffered = pendingSudo.also { pendingSudo = null }
        val openSudoId = when {
            buffered != null && buffered.second.isNotEmpty() && buffered.second == next.profileKey -> buffered.first
            next.profileKey.isNotEmpty() -> api.pendingDisplaySudo().entries.firstOrNull { it.value == next.profileKey }?.key
            else -> null
        }
        _state.update { cur ->
            val adoptSudo = cur.sudoRequestId == null && openSudoId != null
            cur.copy(
                status = keepingNewerLease(cur.status, next),
                isInstalling = cur.isInstalling || adoptSudo,
                sudoRequestId = if (adoptSudo) openSudoId else cur.sudoRequestId,
            )
        }
        page?.setViewOnly(!_state.value.iHold)
        if (wasRunning && !next.isRunning) detach()
    }

    private fun keepingNewerLease(previous: BotScreenStatus?, next: BotScreenStatus): BotScreenStatus =
        if (previous != null && previous.isRunning && next.isRunning && next.lease.epoch < previous.lease.epoch) {
            next.copy(lease = previous.lease)
        } else {
            next
        }

    private fun applyLease(lease: BotScreenLease) {
        var changed = false
        _state.update { cur ->
            val status = cur.status ?: return@update cur
            if (lease.epoch < status.lease.epoch) return@update cur
            changed = true
            cur.copy(status = status.copy(lease = lease))
        }
        if (changed) page?.setViewOnly(!_state.value.iHold)
    }

    // --- live events ---

    private fun handleEvent(event: BotScreenEvent) {
        when (event) {
            is BotScreenEvent.Display -> handleDisplayEvent(event.type, event.payload)
            is BotScreenEvent.SudoRequested -> {
                if (event.requestId.isEmpty()) return
                val status = _state.value.status
                if (status == null) pendingSudo = event.requestId to event.profileKey
                else if (event.profileKey == status.profileKey) {
                    _state.update { it.copy(isInstalling = true, sudoRequestId = event.requestId) }
                }
            }
            is BotScreenEvent.SudoCancelled -> {
                if (_state.value.sudoRequestId == event.requestId) _state.update { it.copy(sudoRequestId = null) }
                if (pendingSudo?.first == event.requestId) pendingSudo = null
            }
        }
    }

    private fun handleDisplayEvent(type: String, payload: JsonObject) {
        val status = _state.value.status ?: return
        val key = payload.botScreenStr("profile_key").orEmpty()
        if (key.isEmpty() || key != status.profileKey) return
        when (type) {
            "display.lease" -> applyLease(BotScreenLease.parse(payload["lease"]))
            "display.status" -> {
                val next = BotScreenStatus.parse(payload) ?: return
                apply(next)
                if (next.isRunning && _state.value.stream == BotScreenStream.Idle) scope.launch { attach() }
            }
            "display.install.log" -> {
                val line = payload.botScreenStr("line") ?: return
                _state.update { cur ->
                    val updated = (cur.installLog + line).takeLast(MAX_LOG_LINES)
                    cur.copy(isInstalling = true, installLog = updated)
                }
            }
            "display.install.done" -> {
                installsEnded++
                val code = (payload["code"] as? JsonPrimitive)?.intOrNull ?: 1
                _state.update { it.copy(isInstalling = false, sudoRequestId = null) }
                (payload["status"] as? JsonObject)?.let(BotScreenStatus::parse)?.let(::apply)
                _state.update { cur ->
                    if (code == 0) cur.copy(installLog = emptyList())
                    else cur.copy(
                        error = if (code == -2) tr("This host has no sudo. Run the install command on the host yourself.")
                        else tr("The install didn't finish. Its log is below."),
                    )
                }
            }
        }
    }

    // --- the stream ---

    /** Watches the screen: a ticket from `display.observe`, then the RFB stream, handed to the page. */
    suspend fun attach() {
        val page = page ?: return
        if (away || _state.value.status?.isRunning != true) return
        detach()
        val generation = ++attachGeneration
        _state.update { it.copy(stream = BotScreenStream.Connecting) }
        try {
            val observed = api.observe(profile, viewerId) ?: throw IOException(tr("The screen's answer couldn't be read."))
            if (generation != attachGeneration) return
            viewerId = observed.viewerId
            synchronized(storeLock) { viewerIds[stateKey] = observed.viewerId }
            _state.update { it.copy(viewerHash = BotScreenLease.hash(observed.viewerId)) }
            observed.status?.let { next ->
                _state.update { it.copy(status = keepingNewerLease(it.status, next)) }
                page.setViewOnly(!_state.value.iHold)
            }
            page.startStream(viewOnly = !_state.value.iHold, tag = generation)
            dialedAt = System.currentTimeMillis()
            val buffer = BotScreenStreamBuffer()
            val drainScheduled = AtomicBoolean(false)
            // 0 = pending, 1 = onOpen arrived before socket assigned, 2 = socket assigned.
            val openState = AtomicInteger(0)
            val dialed = opener.open(
                observed.path,
                observed.ticket,
                object : BotScreenStreamListener {
                    override fun onOpen() {
                        scope.launch {
                            if (generation != attachGeneration) return@launch
                            if (!openState.compareAndSet(0, 1)) {
                                opened(generation, buffer, drainScheduled)
                            }
                        }
                    }

                    override fun onBytes(bytes: ByteArray) {
                        if (generation != attachGeneration) return
                        if (buffer.append(bytes) && drainScheduled.compareAndSet(false, true)) {
                            scope.launch { drainStream(generation, buffer, drainScheduled) }
                        }
                    }

                    override fun onClosed(code: Int) {
                        scope.launch { ended(generation, code) }
                    }
                },
            )
            if (generation != attachGeneration) {
                dialed?.close()
                return
            }
            socket = dialed
            if (dialed == null) {
                _state.update { it.copy(stream = BotScreenStream.Lost(tr("The screen's stream was lost."))) }
            } else if (openState.getAndSet(2) == 1) {
                opened(generation, buffer, drainScheduled)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == attachGeneration) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: tr("The screen's stream was lost.")
                _state.update { it.copy(stream = BotScreenStream.Lost(msg)) }
            }
        }
    }

    fun detach() {
        attachGeneration++
        socket?.close()
        socket = null
        page?.stopStream()
        _state.update { it.copy(stream = BotScreenStream.Idle) }
    }

    suspend fun pageReady(ready: BotScreenPage) {
        if (page != null && page !== ready) detach()
        page = ready
        if (_state.value.status?.isRunning == true && _state.value.stream == BotScreenStream.Idle) attach()
    }

    fun pageGone(gone: BotScreenPage) {
        if (page != null && page !== gone) return
        detach()
        page = null
    }

    /** WebView renderer crashed: surface Lost with Reconnect instead of leaving a dead black frame. */
    fun pageRenderProcessGone(gone: BotScreenPage) {
        if (page != null && page !== gone) return
        pageGone(gone)
        _state.update { it.copy(stream = BotScreenStream.Lost(tr("The screen's stream was lost."))) }
    }

    private fun isCurrent(tag: Int?) = tag == attachGeneration

    fun pageSent(base64: String, tag: Int?) {
        if (!isCurrent(tag)) return
        val bytes = try { Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { return }
        socket?.send(bytes)
    }

    fun pageConnected(tag: Int?) {
        if (isCurrent(tag) && _state.value.stream == BotScreenStream.Connecting) {
            _state.update { it.copy(stream = BotScreenStream.Live) }
        }
    }

    fun pageClosedStream(tag: Int?) {
        if (isCurrent(tag)) socket?.close()
    }

    fun pageFailed(reason: String, tag: Int?) {
        val now = _state.value.stream
        if (!isCurrent(tag) || (now != BotScreenStream.Connecting && now != BotScreenStream.Live)) return
        detach()
        _state.update { it.copy(stream = BotScreenStream.Lost(reason.ifEmpty { tr("The screen's stream was lost.") })) }
    }

    fun pageDisconnected(clean: Boolean, tag: Int?, reason: String? = null) {
        if (!clean) pageFailed(reason?.trim().orEmpty(), tag)
    }

    private fun flushPieces(generation: Int, pieces: List<String>): Boolean {
        val activePage = page ?: return false
        for (piece in pieces) {
            if (generation != attachGeneration) return false
            activePage.streamData(piece)
        }
        return true
    }

    private fun opened(generation: Int, buffer: BotScreenStreamBuffer, drainScheduled: AtomicBoolean) {
        if (generation != attachGeneration) return
        page?.streamOpened() ?: return
        if (!flushPieces(generation, buffer.markOpenedAndDrain())) return
        if (drainScheduled.compareAndSet(false, true)) drainStream(generation, buffer, drainScheduled)
    }

    private fun drainStream(generation: Int, buffer: BotScreenStreamBuffer, drainScheduled: AtomicBoolean) {
        while (true) {
            drainScheduled.set(false)
            if (generation != attachGeneration) return
            val pieces = buffer.drain()
            if (pieces.isEmpty() || !flushPieces(generation, pieces)) return
        }
    }

    private suspend fun ended(generation: Int, code: Int) {
        if (generation != attachGeneration) return
        page?.streamClosed(code)
        socket = null
        if (code == BotScreenApi.CONTROL_TAKEN_CODE) {
            rapidEvictions = if (System.currentTimeMillis() - dialedAt < 10_000) rapidEvictions + 1 else 1
            if (rapidEvictions <= BotScreenApi.MAX_RAPID_EVICTIONS) {
                _state.update { it.copy(stream = BotScreenStream.Idle) }
                attach()
                return
            }
            _state.update { it.copy(stream = BotScreenStream.Lost(tr("Someone else took control of the screen."))) }
            return
        }
        _state.update {
            it.copy(stream = if (code == NORMAL_CLOSURE) BotScreenStream.Idle else BotScreenStream.Lost(tr("The screen's stream was lost.")))
        }
        load()
    }

    companion object {
        private const val NORMAL_CLOSURE = 1000
        const val MAX_LOG_LINES = 400
        val DEFAULT_RELEASE_RETRY_DELAYS_MS: List<Long> = listOf(1_000L, 3_000L, 9_000L)

        private val storeLock = Any()
        private val viewerIds = HashMap<String, String>()
        private val owedReleases = HashMap<String, String>()
        private val releasesInFlight = HashMap<String, Int>()

        fun stateKey(profile: String, dashboardId: String? = null): String =
            if (dashboardId.isNullOrEmpty()) profile else "$profile\u001F$dashboardId"

        internal fun viewerIdFor(key: String): String? = synchronized(storeLock) { viewerIds[key] }
        internal fun owedReleaseFor(key: String): String? = synchronized(storeLock) { owedReleases[key] }

        private fun releaseInFlightLocked(key: String): Boolean = (releasesInFlight[key] ?: 0) > 0
        private fun beginReleaseLocked(key: String) { releasesInFlight[key] = (releasesInFlight[key] ?: 0) + 1 }
        private fun endReleaseLocked(key: String) {
            val left = (releasesInFlight[key] ?: 1) - 1
            if (left > 0) releasesInFlight[key] = left else releasesInFlight.remove(key)
        }
        private fun clearOwedIfMatching(key: String, viewerId: String) = synchronized(storeLock) {
            if (owedReleases[key] == viewerId) owedReleases.remove(key)
        }

        private inline fun <T> withReleaseSlot(key: String, block: () -> T): T {
            synchronized(storeLock) { beginReleaseLocked(key) }
            return try { block() } finally { synchronized(storeLock) { endReleaseLocked(key) } }
        }

        private fun spawnOwedRelease(
            profile: String,
            api: BotScreenApi,
            key: String,
            scope: CoroutineScope,
            delaysMs: List<Long>,
            onSuccess: ((BotScreenLease) -> Unit)? = null,
        ) {
            synchronized(storeLock) { beginReleaseLocked(key) }
            scope.launch {
                sendOwedRelease(profile, api, key, delaysMs)?.let { onSuccess?.invoke(it) }
            }.invokeOnCompletion {
                synchronized(storeLock) { endReleaseLocked(key) }
            }
        }

        /** Sends the owed release for [key], retrying on transport errors and JSON-RPC `-32603`. */
        internal suspend fun sendOwedRelease(
            profile: String,
            api: BotScreenApi,
            key: String,
            delaysMs: List<Long> = DEFAULT_RELEASE_RETRY_DELAYS_MS,
        ): BotScreenLease? = withReleaseSlot(key) {
            var attempt = 0
            while (true) {
                val viewerId = owedReleaseFor(key) ?: return null
                try {
                    return api.release(profile, viewerId).also { clearOwedIfMatching(key, viewerId) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is RpcError && e.code != BotScreenApi.INTERNAL_ERROR) {
                        clearOwedIfMatching(key, viewerId)
                        return null
                    }
                    if (attempt >= delaysMs.size) return null
                    delay(delaysMs[attempt++])
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

        /** Clears process-scoped Bot Screen state on sign-out or dashboard switch. */
        fun clearAllForSignOut() = synchronized(storeLock) {
            viewerIds.clear()
            owedReleases.clear()
            releasesInFlight.clear()
        }

        internal fun resetForTesting() = clearAllForSignOut()
    }
}
