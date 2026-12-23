package app.conduit.android.ui.cards

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.proto.CardCode
import app.conduit.android.proto.ComposedCard
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** How a card's state reaches the chat's host (`/boards/card-state`), fixed to the chat and dashboard it was made on. */
class CardStateAccess(
    /** Asks the chat's host: null reads `{states}`, a body saves one card's `{key, title, state}`. Throws when it can't. */
    private val request: suspend (body: JsonObject?) -> JsonObject?,
) {
    /** A card back on screen reads after the save it left with, never past it. */
    private val order = Mutex()

    /** The states the host kept for the chat, by card key; null when it couldn't say. */
    suspend fun read(): JsonObject? = ask(null)?.get("states") as? JsonObject

    /** False when the state didn't reach the host. */
    suspend fun save(body: JsonObject): Boolean = ask(body) != null

    private suspend fun ask(body: JsonObject?): JsonObject? = order.withLock {
        try {
            request(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val CAPABILITY = "card-state"
        const val PATH = "/api/plugins/conduit_push/boards/card-state"
    }
}

/**
 * An interactive card's code while it's on screen (iOS `CardProgram`): each
 * change goes to the card's worker, which answers the card as it should now
 * show. One that takes too long is stopped, and the card shows as it came,
 * its run buttons off. Use from the main thread.
 */
class CardProgram(
    private val card: ComposedCard,
    private val access: CardStateAccess?,
    private val runtime: CardRuntimeHost,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    /** The card as its code draws it now; null while it starts. */
    var drawn by mutableStateOf<ComposedCard?>(null)
        private set

    /** The code took too long or failed. */
    var stopped by mutableStateOf(false)
        private set

    /** Counts the code's answers, so a field catches up with one even when the card it drew is the same. */
    var answers by mutableIntStateOf(0)
        private set

    private var worker: String? = null

    /** One ask at a time, in order. */
    private val order = Mutex()
    private var lastId = 0
    private val awaiting = mutableMapOf<Int, CompletableDeferred<JsonObject?>>()

    /** Each field's newest change not answered yet. */
    private val pending = mutableMapOf<String, Int>()
    private var changes = 0

    /** Where the card starts again after the page went down. */
    private var lastState: JsonObject? = null
    private var saver: CardStateSaver? = null
    private var hostUnread = false

    /** The page's losses: all of them, and those that caught this card's code working. */
    private var losses = 0
    private var busyLosses = 0
    private var asking = false

    /** The code drew the card and still runs, so its run buttons work. */
    val running: Boolean get() = drawn != null && !stopped

    /** A change the code hasn't answered: the field shows what was typed, not what was drawn. */
    fun isPending(field: String): Boolean = field in pending

    fun start() = launch(again = null)

    /** Stops the code; a save waiting goes now. */
    fun end() {
        stopWorker()
        saver?.flush()
        saver = null
    }

    /** A field's new value, at its place in the card ("sections.0.items.1"). */
    fun change(path: String, field: String, value: String) {
        val mine = ++changes
        pending[field] = mine
        send(event(path, value)) { if (pending[field] == mine) pending.remove(field) }
    }

    /** A field still being typed (not a number yet): an answer to an earlier change doesn't overwrite it. */
    fun hold(field: String) {
        pending[field] = ++changes
    }

    /** A run button tapped, at its place ("actions.0"). */
    fun run(path: String) = send(event(path, null)) {}

    private fun event(path: String, value: String?) = buildJsonObject {
        put("path", path)
        value?.let { put("value", it) }
    }

    /**
     * [again] is the state the card last had, when the page went down under
     * it. The host is read then too, since another device may have changed
     * the card: what it keeps wins, unless a change made here still waits to
     * be saved. A save replaces the card's whole state, so a card whose kept
     * state couldn't be read saves nothing.
     */
    private fun launch(again: JsonObject?) {
        val worker = UUID.randomUUID().toString()
        this.worker = worker
        runtime.listen(worker) { heard(it, worker) }
        scope.launch {
            order.withLock {
                var saved = again
                var fromHost = false
                if (access != null && "state" in card.json && (again == null || saver?.isSettled != false)) {
                    val states = access.read()
                    if (this@CardProgram.worker != worker) return@withLock
                    hostUnread = states == null
                    if (hostUnread) saver = null
                    states?.get(CardCode.stateKey(card))?.let {
                        saved = CardCode.saved(it)
                        fromHost = true
                    }
                }
                val answer = ask(worker, LOAD_MS) {
                    put("op", "load")
                    put("card", card.json)
                    saved?.let { put("saved", it) }
                }
                if (this@CardProgram.worker != worker) return@withLock
                val state = answer?.takeIf(::drew)?.get("state") as? JsonObject ?: return@withLock fail()
                // What it starts with is kept already, or the card's own: only the user's changes are saved.
                val written = CardCode.entries(card.json, state)
                if (saver == null && !hostUnread && access != null) {
                    saver = CardStateSaver(access, written, scope)
                } else if (fromHost) {
                    saver?.hostHas(written)
                }
                answered(answer)
            }
        }
    }

    private fun send(event: JsonObject, done: () -> Unit) {
        val worker = worker ?: return done()
        scope.launch {
            order.withLock {
                val answer = ask(worker, EVENT_MS) {
                    put("op", "event")
                    put("event", event)
                }
                done()
                if (this@CardProgram.worker != worker) return@withLock
                when {
                    answer == null -> fail()
                    drew(answer) -> answered(answer)
                    // Only errors: the field shows what was drawn last.
                    else -> answers++
                }
            }
        }
    }

    private suspend fun ask(
        worker: String,
        limitMs: Long,
        message: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject? {
        // The page has a time limit of its own to start: the card's counts once it's up.
        if (this.worker != worker || !runtime.prepare() || this.worker != worker) return null
        val id = ++lastId
        val answer = CompletableDeferred<JsonObject?>()
        awaiting[id] = answer
        asking = true
        try {
            runtime.post(
                worker,
                buildJsonObject {
                    put("id", id)
                    message()
                },
            )
            return withTimeoutOrNull(limitMs) { answer.await() }
        } finally {
            asking = false
            awaiting.remove(id)
        }
    }

    private fun drew(answer: JsonObject): Boolean = answer["card"] is JsonObject && answer["state"] is JsonObject

    private fun heard(reply: CardReply, from: String) {
        if (worker != from) return
        when (reply) {
            is CardReply.Answer -> (reply.answer["id"] as? JsonPrimitive)?.intOrNull?.let { awaiting[it]?.complete(reply.answer) }
            CardReply.Failed -> fail()
            CardReply.PageLost -> {
                // Any card can take the page down for all of them: one whose code was
                // working when it went may be the cause, so it starts again only so often.
                losses++
                if (asking) busyLosses++
                if (losses > MAX_LOSSES || busyLosses > MAX_BUSY_LOSSES) return fail()
                worker = null
                resumeAll()
                launch(again = lastState)
            }
        }
    }

    private fun resumeAll() = awaiting.values.toList().forEach { it.complete(null) }

    private fun stopWorker() {
        worker?.let(runtime::forget)
        worker = null
        resumeAll()
        pending.clear()
    }

    private fun fail() {
        stopWorker()
        stopped = true
        drawn = card
    }

    private fun answered(answer: JsonObject) {
        drawn = card.redrawn(CardCode.checked(card.json, answer["card"] as JsonObject))
        answers++
        val state = answer["state"] as JsonObject
        lastState = state
        val entries = CardCode.entries(card.json, state)
        saver?.want(
            entries,
            buildJsonObject {
                put("key", CardCode.stateKey(card))
                card.title?.let { put("title", it) }
                put("state", entries)
            },
        )
    }

    companion object {
        private const val LOAD_MS = 2_000L
        private const val EVENT_MS = 500L
        private const val MAX_BUSY_LOSSES = 2
        private const val MAX_LOSSES = 6
    }
}

/**
 * One card's saves (iOS `CardStateSaver`): a second after the last change,
 * one at a time, and only what the host doesn't have yet.
 */
internal class CardStateSaver(
    private val access: CardStateAccess,
    private var kept: JsonArray,
    /** Outlives the card's view, so the last save goes. */
    private val scope: CoroutineScope,
) {
    private var waiting: Pair<JsonArray, JsonObject>? = null
    private var timer: Job? = null
    private var inFlight = false

    /** Nothing waits to reach the host, or is on its way. */
    val isSettled: Boolean get() = waiting == null && !inFlight

    fun hostHas(state: JsonArray) {
        kept = state
    }

    fun want(state: JsonArray, body: JsonObject) {
        timer?.cancel()
        // Back to what's kept, with nothing on its way that would undo it.
        waiting = if (state == kept && !inFlight) null else state to body
        if (waiting != null) {
            timer = scope.launch {
                delay(SAVE_AFTER_MS)
                send()
            }
        }
    }

    fun flush() {
        timer?.cancel()
        send()
    }

    private fun send() {
        // One on its way sends what waits once it lands.
        if (inFlight) return
        val next = waiting ?: return
        waiting = null
        inFlight = true
        scope.launch {
            val saved = access.save(next.second)
            inFlight = false
            if (saved) kept = next.first
            val newer = waiting
            when {
                // Not kept: it goes again with the next change or on flush, never in a loop.
                newer == null -> if (!saved) waiting = next
                newer.first == kept -> waiting = null
                timer?.isActive != true -> send()
            }
        }
    }

    private companion object {
        const val SAVE_AFTER_MS = 1_000L
    }
}
