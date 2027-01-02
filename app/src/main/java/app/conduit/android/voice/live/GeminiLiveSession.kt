package app.conduit.android.voice.live

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * How the server ended a WebSocket: its close code and reason, or the HTTP
 * status when it refused the upgrade itself (iOS `GeminiLiveServerClose`).
 */
data class LiveServerClose(val code: Int, val reason: String, val isHttpStatus: Boolean = false) {
    /**
     * Codes that mean Google rejected what was sent (the setup, token or
     * model), which a retry won't change. An exhausted quota is final too.
     * Going away, abnormal, internal error, a bare rate limit and 5xx stay retryable.
     */
    val isRefusal: Boolean
        get() = when {
            isQuotaExhausted -> true
            isHttpStatus -> code in listOf(400, 401, 403, 404)
            else -> code in listOf(1003, 1007, 1008) || code in 4000..4999
        }

    val isQuotaExhausted: Boolean
        get() {
            val text = reason.lowercase().replace('_', ' ').split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            return "exceeded your current quota" in text || "resource exhausted" in text || "resource has been exhausted" in text
        }

    /** Google no longer has the session a resumption handle named. */
    val isResumptionLost: Boolean
        get() {
            val text = reason.lowercase()
            return listOf("session not found", "session expired", "session has expired", "expired session").any { it in text }
        }

    /** What the user is shown: the first line of Google's reason (capped), or the code. */
    val summary: String
        get() {
            var text = reason.lineSequence().firstOrNull().orEmpty()
            val pointer = text.indexOf("For more information on this error", ignoreCase = true)
            if (pointer >= 0) text = text.substring(0, pointer)
            text = text.trim()
            if (text.isEmpty()) return if (isHttpStatus) "HTTP $code" else trf("close code %s", code.toString())
            if (text.length <= 300) return text
            val capped = text.take(300)
            var cut = capped.lastIndexOf(' ')
            if (cut < 200) cut = capped.length
            return capped.substring(0, cut) + "…"
        }
}

/**
 * One logical Gemini Live conversation over one or more WebSockets (iOS
 * `GeminiLiveSession`, `Shared/GeminiLive/GeminiLiveSession.swift`). Every
 * connection gets a fresh single-use token from Hermes. A GoAway or a lost
 * socket reconnects with the latest session-resumption handle so the
 * conversation carries over; on a GoAway the old socket keeps carrying the
 * conversation until the new one is set up.
 * **Not built or run:** written without an Android SDK.
 */
class GeminiLiveSession(
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
    private val freshToken: suspend () -> GeminiLiveToken,
    /** The setup frame for a connection: the token's model and voice, and the handle to resume. */
    private val setup: (token: GeminiLiveToken, handle: String?) -> JsonObject,
    private val listener: Listener,
    /** Names the provider in what the user is told; the wire follows each token's own provider. */
    private val provider: DirectLiveProvider = DirectLiveProvider.Gemini,
    /** Grok only: opens the Hermes host's relay socket (a dashboard ticket, no provider key). */
    private val openRelay: (suspend (WebSocketListener) -> WebSocket?)? = null,
    /** Wait before reconnect attempt [attempt] (1-based); defaults to the dashboard's 1,2,4,8,16,30 s backoff. */
    private val reconnectDelayMs: (attempt: Int) -> Long = ::liveReconnectDelayMs,
    /** Existing voice logging goes through Logcat; tests can capture the reconnect trace. */
    private val log: (String) -> Unit = { android.util.Log.w("ConduitLive", it) },
) {
    interface Listener {
        /** Main thread: one decoded server event. */
        fun onEvent(event: GeminiLiveProtocol.ServerEvent)
        /** Main thread: the call is set up and ready for audio. */
        fun onReady()
        /** Main thread: the connection dropped and a new one is being opened. */
        fun onReconnecting()
        /** Main thread: the call can't go on; [message] is user-facing. */
        fun onFailed(message: String)
    }

    private class Connection(val wire: LiveWire?, val takesPhotos: Boolean) {
        @Volatile lateinit var socket: WebSocket
        @Volatile var ready = false
        @Volatile var close: LiveServerClose? = null
        val backlog = LiveAudioBacklog()
    }

    private val lock = Any()
    private var active: Connection? = null
    private var handoff: Connection? = null
    @Volatile private var handle: String? = null
    private var connectJob: Job? = null
    @Volatile private var stopped = false
    @Volatile private var attempts = 0

    val isOpen: Boolean get() = active?.ready == true

    fun start() = connect(reason = Reason.Start)

    fun send(message: JsonObject) {
        val connection = active ?: return
        if (connection.ready) write(connection.socket, connection.wire, message)
    }

    /** One Gemini-shaped frame onto a socket: as is, or as the frames Qwen's wire carries it in. */
    private fun write(socket: WebSocket, wire: LiveWire?, message: JsonObject) {
        if (wire == null) {
            socket.send(message.toString())
            return
        }
        try {
            wire.outbound(message).forEach { socket.send(it.toString()) }
        } catch (e: LiveWireException) {
            fail(wireMessage(e))
        }
    }

    /** Microphone audio, dropped when the connection is backed up rather than queued late. */
    fun sendAudio(pcm16: ByteArray) {
        val connection = active ?: return
        if (!connection.ready) return
        synchronized(connection) {
            if (!connection.backlog.admitsAudio(connection.socket.queueSize())) return
            val frame = (connection.wire?.audio(pcm16) ?: GeminiLiveProtocol.audioMessage(pcm16)).toString()
            connection.backlog.audioQueued(frame.length)
            connection.socket.send(frame)
        }
    }

    /** Shows the model a photo at once; false when it can't see one or the connection isn't up. */
    fun sendPhoto(jpeg: ByteArray): Boolean {
        val connection = active?.takeIf { it.ready && it.takesPhotos } ?: return false
        val message = GeminiLiveProtocol.imageMessage(jpeg)
        // Not between a microphone chunk and its place in the queue: Qwen wants audio first.
        synchronized(connection) {
            val frames = (connection.wire?.outbound(message) ?: listOf(message)).map { it.toString() }
            connection.backlog.photoQueued(frames.sumOf { it.length })
            return frames.all { connection.socket.send(it) }
        }
    }

    fun stop() {
        stopped = true
        connectJob?.cancel()
        synchronized(lock) {
            active?.socket?.close(NORMAL_CLOSURE, null)
            handoff?.socket?.close(NORMAL_CLOSURE, null)
            active = null
            handoff = null
        }
    }

    private enum class Reason { Start, GoAway, Lost }

    private fun connect(reason: Reason, delayMs: Long = 0L) {
        if (stopped) return
        connectJob?.cancel()
        connectJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (stopped) return@launch
            var stage = "token"
            try {
                val token = freshToken()
                if (stopped) return@launch
                stage = "credential"
                val wire: LiveWire? = when (token.provider) {
                    DirectLiveProvider.Qwen -> QwenLiveAdapter(token.voice)
                    DirectLiveProvider.Grok -> GrokLiveAdapter(token.voice)
                    DirectLiveProvider.Gemini -> null
                }
                if (wire != null) {
                    // Qwen and Grok have no resumption handle: a new connection is a fresh conversation.
                    handle = null
                    if (token.isQwen && !QwenLiveAdapter.isValidCredential(token.webSocketUrl, token.token)) {
                        throw GeminiLiveTokenException(tr("Invalid Qwen Live credential."))
                    }
                }
                stage = "dial"
                val connection = Connection(wire, token.takesPhotos)
                val socketListener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        write(webSocket, wire, setup(token, handle))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) = received(connection, text)

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = received(connection, bytes.utf8())

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        connection.close = LiveServerClose(code, reason)
                        webSocket.close(NORMAL_CLOSURE, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (connection.close == null) connection.close = LiveServerClose(code, reason)
                        ended(connection)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (connection.close == null && response != null) {
                            connection.close = LiveServerClose(response.code, response.message, isHttpStatus = true)
                        }
                        ended(connection)
                    }
                }
                val socket = if (token.provider == DirectLiveProvider.Grok) {
                    openRelay?.invoke(socketListener) ?: throw IOException(tr("Could not open the Grok Live connection."))
                } else {
                    val request = buildWebSocketRequest(token)
                    client.newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .pingInterval(PING_SECONDS, TimeUnit.SECONDS)
                        .build()
                        .newWebSocket(request, socketListener)
                }
                if (stopped) {
                    socket.close(NORMAL_CLOSURE, null)
                    return@launch
                }
                connection.socket = socket
                synchronized(lock) {
                    if (reason == Reason.GoAway && active != null) handoff = connection else active = connection
                }
            } catch (e: TimeoutCancellationException) {
                connectFailed(e, stage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connectFailed(e, stage)
            }
        }
    }

    /** A failure before a socket came up: retry only when the network or token service may recover. */
    private fun connectFailed(error: Exception, stage: String) {
        if (stopped) return
        if (!isTransient(error)) {
            log("live failed provider=${provider.key} reason=terminal stage=$stage kind=${errorKind(error)}")
            fail(dashboardErrorMessage(error))
            return
        }
        val kind = "$stage:${errorKind(error)}"
        retryAfter(kind, error = error) {
            val old = synchronized(lock) {
                val socket = active to handoff
                active = null
                handoff = null
                socket
            }
            if (old.first != null || old.second != null) {
                old.first?.socket?.close(NORMAL_CLOSURE, null)
                old.second?.socket?.close(NORMAL_CLOSURE, null)
                post { listener.onReconnecting() }
            }
        }
    }

    private fun isTransient(error: Exception): Boolean = when (error) {
        is GeminiLiveTokenException -> false
        is DashboardHttpException -> error.status == 0 || error.status == 429 || error.status in 500..599
        is TimeoutCancellationException -> true
        is IOException -> true
        else -> false
    }

    private fun errorKind(error: Throwable): String = when (error) {
        is DashboardHttpException -> if (error.status == 0) "offline" else "http-${error.status}"
        is TimeoutCancellationException -> "timeout"
        is IOException -> "offline"
        is GeminiLiveTokenException -> "token"
        else -> error::class.simpleName ?: "error"
    }

    /** Consumes one reconnect attempt, or fails the call when the budget is spent. */
    private fun retryAfter(
        kind: String,
        close: LiveServerClose? = null,
        error: Exception? = null,
        prepare: () -> Unit = {},
    ) {
        if (stopped) return
        val attempt = synchronized(lock) { ++attempts }
        if (attempt > MAX_RECONNECTS) {
            log("live failed provider=${provider.key} reason=exhausted attempts=$MAX_RECONNECTS kind=$kind")
            fail(
                close?.let { refusalMessage(it) }
                    ?: error?.let { dashboardErrorMessage(it) }
                    ?: trf("The connection to %s was lost.", provider.displayName),
            )
            return
        }
        prepare()
        val delayMs = reconnectDelayMs(attempt)
        log("live reconnect provider=${provider.key} attempt=$attempt delayMs=$delayMs kind=$kind")
        connect(Reason.Lost, delayMs)
    }

    private fun received(connection: Connection, text: String) {
        val wire = connection.wire
        val events = if (wire == null) {
            GeminiLiveProtocol.decode(text)
        } else {
            try {
                val mapped = wire.inbound(text)
                mapped.replies.forEach { connection.socket.send(it.toString()) }
                mapped.events
            } catch (e: LiveWireException) {
                fail(wireMessage(e))
                return
            }
        }
        for (event in events) {
            when (event) {
                GeminiLiveProtocol.ServerEvent.SetupComplete -> {
                    synchronized(lock) {
                        connection.ready = true
                        if (handoff === connection) {
                            // The new socket takes over; the old one closes.
                            active?.socket?.close(NORMAL_CLOSURE, null)
                            active = connection
                            handoff = null
                        }
                        attempts = 0
                    }
                    post { listener.onReady() }
                }
                is GeminiLiveProtocol.ServerEvent.ResumptionUpdate -> {
                    if (event.resumable && event.handle != null) handle = event.handle
                }
                is GeminiLiveProtocol.ServerEvent.GoAway -> {
                    post { listener.onEvent(event) }
                    if (connection === active && handoff == null) connect(Reason.GoAway)
                    continue
                }
                else -> Unit
            }
            // A socket handing over no longer carries the conversation.
            if (connection === active || connection === handoff) post { listener.onEvent(event) }
        }
    }

    private fun ended(connection: Connection) {
        if (stopped) return
        val close = connection.close
        synchronized(lock) {
            if (handoff === connection) { handoff = null; return }
            if (active !== connection) return   // the old socket of a handover
            active = null
        }
        if (close != null && isRefusal(close)) {
            if (close.isResumptionLost && handle != null) {
                // Google forgot the session: start the conversation fresh.
                handle = null
            } else {
                log("live failed provider=${provider.key} reason=refusal code=${close.code} http=${close.isHttpStatus} quota=${close.isQuotaExhausted}")
                fail(refusalMessage(close))
                return
            }
        }
        val kind = when {
            close == null -> if (connection.ready) "socket" else "dial"
            close.isHttpStatus -> "dial:http-${close.code}"
            else -> "socket:${close.code}"
        }
        retryAfter(kind, close = close) {
            post { listener.onReconnecting() }
        }
    }

    /** The relay's 4502 (xAI unreachable or dropped) is worth retrying; a redirect wants a browser session, which a retry can't give. */
    private fun isRefusal(close: LiveServerClose): Boolean = when {
        provider != DirectLiveProvider.Grok -> close.isRefusal
        close.isHttpStatus -> close.code in listOf(400, 401, 403, 404) || close.code in 300..399
        close.code == 4502 -> false
        else -> close.isRefusal
    }

    private fun refusalMessage(close: LiveServerClose): String = when {
        provider == DirectLiveProvider.Qwen -> trf("Qwen Live refused the connection: %s", close.summary)
        provider == DirectLiveProvider.Grok && close.isHttpStatus && close.code == 404 -> GeminiLiveAvailability.PluginMissing.userFacingReason(provider) ?: close.summary
        provider == DirectLiveProvider.Grok -> trf("Grok Live refused the connection: %s", close.summary)
        close.isQuotaExhausted -> tr("Gemini Live's quota on your Hermes server is used up.")
        else -> trf("Gemini Live refused the call: %s", close.summary)
    }

    private fun wireMessage(e: LiveWireException): String = if (provider == DirectLiveProvider.Grok) {
        val detail = e.detail?.lineSequence()?.firstOrNull()?.trim().orEmpty().let { if (it.length > 300) it.take(300) + "…" else it }
        if (detail.isEmpty()) tr("Grok Live refused the connection.") else trf("Grok Live refused the connection: %s", detail)
    } else when (e.kind) {
        LiveWireException.Kind.InvalidCredential -> tr("Invalid Qwen Live credential.")
        LiveWireException.Kind.InvalidFrame -> tr("Invalid Qwen Live event.")
        LiveWireException.Kind.ProviderFailure -> tr("Qwen Live request failed. Check the model, workspace and quota.")
    }

    private fun fail(message: String) {
        if (stopped) return
        post { listener.onFailed(message) }
        stop()
    }

    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    companion object {
        const val NORMAL_CLOSURE = 1000
        const val PING_SECONDS = 15L
        /** Reconnect attempts before a lost Direct Live call gives up: 1+2+4+8+16+30+30 = 91 s of wait. */
        const val MAX_RECONNECTS = 7
        /** About half a second of microphone audio: past it, a new chunk is dropped, not queued late. */
        const val MAX_QUEUED_AUDIO_BYTES = 16_000L

        /** Builds the WebSocket upgrade request with query or Bearer-header auth from [token]. */
        internal fun buildWebSocketRequest(token: GeminiLiveToken): Request =
            Request.Builder().url(token.connectUrl).apply {
                token.upgradeHeaders.forEach { (name, value) -> header(name, value) }
            }.build()
    }
}

/**
 * Delay before reconnect attempt [attempt] (1-based), matching the dashboard connection's backoff:
 * 1, 2, 4, 8, 16, 30, 30 seconds. The seven-attempt budget waits 91 s, enough for a minute offline.
 */
internal fun liveReconnectDelayMs(attempt: Int): Long =
    minOf(1_000L shl (attempt - 1).coerceAtLeast(0), 30_000L)

/**
 * Which microphone chunks still go out: a connection that is backed up drops them, but audio waiting
 * behind a photo isn't late until the photo has left the queue.
 */
internal class LiveAudioBacklog {
    private var photo = 0L
    private var behindPhoto = 0L

    fun photoQueued(bytes: Int) {
        photo += bytes
        behindPhoto = 0
    }

    fun audioQueued(bytes: Int) {
        behindPhoto += bytes
    }

    /** Whether one more chunk may join the [queued] bytes. */
    fun admitsAudio(queued: Long): Boolean {
        if (queued <= behindPhoto) photo = 0
        return queued <= GeminiLiveSession.MAX_QUEUED_AUDIO_BYTES + photo
    }
}
