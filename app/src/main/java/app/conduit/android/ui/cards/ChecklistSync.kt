package app.conduit.android.ui.cards

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.ChecklistCard
import app.conduit.android.proto.ChecklistKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * One chat's checklist ticks, kept on the host (`/boards/checklists`, the
 * plugin's `checklist_store.py`), so they outlive the app, every Conduit
 * shows the same ones, and Hermes hears what changed at the chat's next turn.
 * Use from the main thread.
 */
class ChecklistSync(
    private val chat: () -> String,
    private val scope: CoroutineScope,
    /**
     * The call that reads this chat's ticks (null body) or saves one, fixed to
     * the dashboard and chat on screen now; null when the chat has no id to
     * file them under yet.
     */
    private val host: () -> (suspend (body: JsonObject?) -> JsonObject?)?,
    private val onFailed: (Throwable) -> Unit,
) {
    private val order = Mutex()
    private var saving = 0

    /** The host's ticks are still to be read: not asked yet, no answer yet, or one [keep] couldn't take. */
    private var unread = false

    /** An item's saves on their way, and whether the host last had it ticked. */
    private class Pending(var saves: Int, var ticked: Boolean)
    private val pending = mutableMapOf<Pair<String, String>, Pending>()

    /** Where a card's ticks are in [CardTicks]: each chat has its own. */
    fun key(card: ChecklistCard): String = key(ChecklistKey.of(card))

    private fun key(checklist: String, chat: String = chat()) = "$chat\u001F$checklist"

    fun read() {
        val chat = chat()
        val request = host()
        unread = true
        if (request == null) return
        scope.launch {
            try {
                val answer = order.withLock { request(null) }
                if (keep(chat, answer) && chat == chat()) unread = false
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // The ticks this phone already shows stay until [readAgain]; a plugin without the route has none.
                unread = (t as? DashboardHttpException)?.status !in NO_ROUTE
            }
        }
    }

    /** The connection is back: asks again unless the last read was answered. One still on its way may yet fail. */
    fun readAgain() {
        if (unread) read()
    }

    /** Ticks the item at once, then saves that one change; a refused save puts it back. */
    fun toggle(card: ChecklistCard, item: String) {
        val chat = chat()
        val key = key(card)
        val request = host()
        val ticked = CardTicks.toggleChecklist(key, item)
        val body = buildJsonObject {
            put("key", ChecklistKey.of(card))
            put("title", card.title.orEmpty())
            put("items", JsonArray(card.checklist.map { JsonPrimitive(it.text) }))
            putJsonObject("change") {
                put("item", item)
                put("ticked", ticked)
            }
        }
        val place = key to item.lowercase()
        val saves = pending.getOrPut(place) { Pending(0, !ticked) }
        saves.saves++
        saving++
        scope.launch {
            // A tick made just before leaving the chat is still saved.
            withContext(NonCancellable) {
                var failure: Throwable? = null
                val answer = try {
                    order.withLock { request?.invoke(body) }
                } catch (t: Throwable) {
                    // A plugin without the route: ticks stay on this phone, as before.
                    if ((t as? DashboardHttpException)?.status !in NO_ROUTE) failure = t
                    null
                }
                saving--
                if (failure == null) saves.ticked = ticked
                if (--saves.saves == 0) {
                    pending.remove(place)
                    CardTicks.setChecklist(key, item, saves.ticked)
                }
                failure?.let(onFailed)
                keep(chat, answer)
                // No answer: the host may have saved it.
                if ((failure as? DashboardHttpException)?.status == 0) unread = true
                if (saving == 0) readAgain()
            }
        }
    }

    /** Takes the host's ticks; false while a newer tap is still on its way there. */
    private fun keep(chat: String, answer: JsonObject?): Boolean {
        if (saving > 0) return false
        val ticks = answer?.get("ticks") as? JsonObject ?: return true
        for ((checklist, items) in ticks) {
            CardTicks.checklists[key(checklist, chat)] = (items as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
                .toSet()
        }
        return true
    }

    companion object {
        const val PATH = "/api/plugins/conduit_push/boards/checklists"
        private val NO_ROUTE = setOf(404, 405, 501)
    }
}
