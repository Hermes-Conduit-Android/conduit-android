package app.conduit.android.data

import app.conduit.android.net.RpcError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The page that draws a screen, as the model drives it (iOS `BotScreenPage`). */
interface BotScreenPage {
    /** Starts a stream the page tags its messages with ([tag]). */
    fun startStream(viewOnly: Boolean, tag: Int)
    fun streamOpened()
    /** The stream's next bytes, base64. */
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
    /** Dials the screen's stream with a ticket from `display.observe`; null when it can't be reached. */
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
    /** The host can't have a screen, or its Hermes has no `display.*`. */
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
) {
    /** This view holds the screen. */
    val iHold: Boolean get() = status?.lease?.isHeld(viewerHash) ?: false

    /** Someone else (another device or window) took over. */
    val someoneElseHolds: Boolean get() = (status?.lease?.isHuman ?: false) && !iHold
}

/**
 * Bytes a stream sent before the page was told it opened. The socket pushes bytes on its own
 * thread while the open reaches the page on the main one, so the first bytes (the RFB banner)
 * can be offered to the page before `streamOpened` and would be dropped there; they wait here
 * and flush behind it, in order (iOS `BotScreenStreamPump` cannot lose them: it reads only
 * after `streamOpened`, issue 2216).
 */
private class BotScreenPendingBytes {
    val lock = Any()
    var opened = false
    val bytes = java.io.ByteArrayOutputStream()
}

/**
 * One bot's screen as a view shows it: status, the live stream and the lease (iOS `BotScreenModel`).
 * The page draws; this owns the socket. Not ported yet: the in-app install with its sudo prompt,
 * the sandbox image switch, the hand back owed across a failed release, "Who is using it".
 */
class BotScreenModel(
    val profile: String,
    private val api: BotScreenApi,
    private val opener: BotScreenStreamOpener,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(BotScreenUiState())
    val state: StateFlow<BotScreenUiState> = _state.asStateFlow()

    private var page: BotScreenPage? = null
    private var socket: BotScreenStreamSocket? = null
    private var viewerId: String? = null
    private var attachGeneration = 0
    private var leaveGeneration = 0
    private var rapidEvictions = 0
    private var dialedAt = 0L
    private var away = false

    // --- reads and actions ---

    suspend fun load() {
        try {
            val next = api.status(profile)
            if (next == null) {
                _state.update { it.copy(availability = BotScreenAvailability.Unsupported) }
                return
            }
            apply(next)
            _state.update {
                it.copy(
                    availability = if (next.isSupported) BotScreenAvailability.Available else BotScreenAvailability.Unsupported,
                    // Read fine again: an earlier action's error is over, unless one is still going.
                    error = if (it.busy) it.error else null,
                )
            }
            if (next.isRunning && _state.value.stream == BotScreenStream.Idle) attach()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcError) {
            _state.update {
                it.copy(availability = if (e.code == BotScreenApi.METHOD_NOT_FOUND) BotScreenAvailability.Unsupported else BotScreenAvailability.Failed(e.message.orEmpty()))
            }
        } catch (e: Exception) {
            _state.update { it.copy(availability = BotScreenAvailability.Failed(e.message ?: tr("Couldn't read the screen."))) }
        }
    }

    suspend fun start() = perform {
        api.start(profile)?.let { apply(it) }
        if (_state.value.status?.isRunning == true) attach()
    }

    suspend fun stop() = perform {
        // Detached once Hermes says it stopped: a failed stop keeps the live screen.
        val next = api.stop(profile)
        detach()
        next?.let { apply(it) }
    }

    /** Take over: the person's keyboard and pointer drive the screen; the bot's screen tools are refused until they hand back. */
    suspend fun takeOver() {
        val id = viewerId ?: return
        val leave = leaveGeneration
        perform {
            val lease = api.acquire(profile, id)
            if (leave != leaveGeneration) {
                // Nobody watches any more: the bot isn't kept off its screen.
                runCatching { api.release(profile, id) }
            } else {
                applyLease(lease)
            }
        }
    }

    /** Hand back: the bot has control again. */
    suspend fun handBack(force: Boolean = false) = perform {
        applyLease(api.release(profile, if (force) null else viewerId, force))
    }

    /** The view is going: the person's hold goes with it (as closing the pane does on Hermes Desktop), then the stream. */
    fun close() {
        leaveGeneration++
        releaseHold()
        detach()
    }

    /** The app went to the background: a takeover is handed back so the bot isn't kept off its screen, and the stream closes. */
    fun backgrounded() {
        away = true
        leaveGeneration++
        releaseHold()
        detach()
    }

    /** Back from the background: the read that follows ([load]) watches the screen again. */
    fun foregrounded() {
        away = false
    }

    private fun releaseHold() {
        val id = viewerId ?: return
        if (!_state.value.iHold) return
        scope.launch {
            try {
                applyLease(api.release(profile, id))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The lease runs out on the host.
            }
        }
    }

    /** Types [text] on the screen while this view holds it, in the page's batches. */
    fun type(text: String) {
        if (!_state.value.iHold) return
        BotScreenKey.keysyms(text).chunked(BotScreenKey.BATCH).forEach { page?.sendKeysyms(it) }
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
        _state.update { it.copy(status = keepingNewerLease(it.status, next)) }
        page?.setViewOnly(!_state.value.iHold)
        if (wasRunning && !next.isRunning) detach()
    }

    /** A status read before another device's takeover or hand back landed keeps the newer lease. */
    private fun keepingNewerLease(previous: BotScreenStatus?, next: BotScreenStatus): BotScreenStatus {
        // Across a stop or start the lease starts over: taken as it comes.
        if (previous == null || !previous.isRunning || !next.isRunning || next.lease.epoch >= previous.lease.epoch) return next
        return next.replacingLease(previous.lease)
    }

    private fun applyLease(lease: BotScreenLease) {
        val status = _state.value.status ?: return
        // A late answer never undoes a newer change another device made.
        if (lease.epoch < status.lease.epoch) return
        _state.update { it.copy(status = status.replacingLease(lease)) }
        page?.setViewOnly(!_state.value.iHold)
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
            // The id this view minted before keeps its hold across a reconnect.
            val observed = api.observe(profile, viewerId) ?: throw java.io.IOException(tr("The screen's answer couldn't be read."))
            if (generation != attachGeneration) return
            viewerId = observed.viewerId
            _state.update { it.copy(viewerHash = BotScreenLease.hash(observed.viewerId)) }
            observed.status?.let { next ->
                _state.update { it.copy(status = keepingNewerLease(it.status, next)) }
                page.setViewOnly(!_state.value.iHold)
            }
            page.startStream(viewOnly = !_state.value.iHold, tag = generation)
            dialedAt = System.currentTimeMillis()
            val pending = BotScreenPendingBytes()
            val dialed = opener.open(
                observed.path, observed.ticket,
                object : BotScreenStreamListener {
                    override fun onOpen() { scope.launch { opened(generation, pending) } }
                    override fun onBytes(bytes: ByteArray) {
                        if (generation != attachGeneration) return
                        // The page drops bytes handed to it before it was told the stream opened
                        // (its fake socket is not ready yet), and the RFB banner is the first
                        // thing the server sends: hold early bytes and flush them behind opened
                        // (iOS starts reading only after streamOpened; issue 2216).
                        synchronized(pending.lock) {
                            if (!pending.opened) {
                                pending.bytes.write(bytes)
                                return
                            }
                        }
                        page.streamData(java.util.Base64.getEncoder().encodeToString(bytes))
                    }
                    override fun onClosed(code: Int) { scope.launch { ended(generation, code) } }
                },
            )
            if (generation != attachGeneration) {
                dialed?.close()
                return
            }
            socket = dialed
            if (dialed == null) _state.update { it.copy(stream = BotScreenStream.Lost(tr("The screen's stream was lost."))) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == attachGeneration) _state.update { it.copy(stream = BotScreenStream.Lost(e.message.orEmpty())) }
        }
    }

    fun detach() {
        attachGeneration++
        socket?.close()
        socket = null
        page?.stopStream()
        _state.update { it.copy(stream = BotScreenStream.Idle) }
    }

    /** A page ready to draw: it takes the stream. */
    suspend fun pageReady(ready: BotScreenPage) {
        if (page != null && page !== ready) detach()
        page = ready
        if (_state.value.status?.isRunning == true && _state.value.stream == BotScreenStream.Idle) attach()
    }

    /** A page gone from the screen: its stream ends, unless another page has taken it since. */
    fun pageGone(gone: BotScreenPage) {
        if (page != null && page !== gone) return
        detach()
        page = null
    }

    private fun isCurrent(tag: Int?) = tag == attachGeneration

    /** Bytes the page sends (input, when this view holds the screen). */
    fun pageSent(base64: String, tag: Int?) {
        if (!isCurrent(tag)) return
        val bytes = try { java.util.Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { return }
        socket?.send(bytes)
    }

    fun pageConnected(tag: Int?) {
        if (!isCurrent(tag) || _state.value.stream != BotScreenStream.Connecting) return
        _state.update { it.copy(stream = BotScreenStream.Live) }
    }

    /** The page closed its end of the stream now open. */
    fun pageClosedStream(tag: Int?) {
        if (isCurrent(tag)) socket?.close()
    }

    /** The page's RFB handshake failed (the server refused it). */
    fun pageFailed(reason: String, tag: Int?) {
        val now = _state.value.stream
        if (!isCurrent(tag) || (now != BotScreenStream.Connecting && now != BotScreenStream.Live)) return
        detach()
        _state.update { it.copy(stream = BotScreenStream.Lost(reason.ifEmpty { tr("The screen's stream was lost.") })) }
    }

    private fun opened(generation: Int, pending: BotScreenPendingBytes) {
        if (generation != attachGeneration) return
        // Held across the flush so bytes arriving meanwhile queue behind the early ones, never ahead.
        synchronized(pending.lock) {
            pending.opened = true
            page?.streamOpened()
            val early = pending.bytes.toByteArray()
            pending.bytes.reset()
            if (early.isNotEmpty()) page?.streamData(java.util.Base64.getEncoder().encodeToString(early))
        }
    }

    private suspend fun ended(generation: Int, code: Int) {
        if (generation != attachGeneration) return
        page?.streamClosed(code)
        socket = null
        if (code == BotScreenApi.CONTROL_TAKEN_CODE) {
            // Someone took over from another device: watch again, on a fresh ticket, a few times at most if every attach is evicted at once.
            rapidEvictions = if (System.currentTimeMillis() - dialedAt < 10_000) rapidEvictions + 1 else 1
            if (rapidEvictions <= BotScreenApi.MAX_RAPID_EVICTIONS) {
                _state.update { it.copy(stream = BotScreenStream.Idle) }
                attach()
                return
            }
            _state.update { it.copy(stream = BotScreenStream.Lost(tr("Someone else took control of the screen."))) }
            return
        }
        _state.update { it.copy(stream = if (code == NORMAL_CLOSURE) BotScreenStream.Idle else BotScreenStream.Lost(tr("The screen's stream was lost."))) }
        load()
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
    }
}
