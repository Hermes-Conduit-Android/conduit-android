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
    /** Reads the chat's ticks (null body) or saves one; null when the chat has no id to file them under yet. */
    private val request: suspend (body: JsonObject?) -> JsonObject?,
    private val onFailed: (Throwable) -> Unit,
) {
    private val order = Mutex()
    private var saving = 0

    /** Where a card's ticks are in [CardTicks]: each chat has its own. */
    fun key(card: ChecklistCard): String = key(ChecklistKey.of(card))

    private fun key(checklist: String) = "${chat()}\u001F$checklist"

    fun read() {
        scope.launch {
            try {
                keep(order.withLock { request(null) })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // The ticks this phone already shows stay; the next draw asks again.
            }
        }
    }

    /** Ticks the item at once, then saves that one change; a refused save puts it back. */
    fun toggle(card: ChecklistCard, item: String) {
        val key = key(card)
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
        saving++
        scope.launch {
            // A tick made just before leaving the chat is still saved.
            withContext(NonCancellable) {
                val answer = try {
                    order.withLock { request(body) }
                } catch (t: Throwable) {
                    // A plugin without the route: ticks stay on this phone, as before.
                    if ((t as? DashboardHttpException)?.status !in NO_ROUTE) {
                        CardTicks.setChecklist(key, item, !ticked)
                        onFailed(t)
                    }
                    null
                } finally {
                    saving--
                }
                keep(answer)
            }
        }
    }

    /** Takes the host's ticks, unless a newer tap is still on its way there. */
    private fun keep(answer: JsonObject?) {
        if (saving > 0) return
        val ticks = answer?.get("ticks") as? JsonObject ?: return
        for ((checklist, items) in ticks) {
            CardTicks.checklists[key(checklist)] = (items as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
                .toSet()
        }
    }

    companion object {
        const val PATH = "/api/plugins/conduit_push/boards/checklists"
        private val NO_ROUTE = setOf(404, 405, 501)
    }
}
