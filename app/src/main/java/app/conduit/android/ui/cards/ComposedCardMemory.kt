package app.conduit.android.ui.cards

import androidx.compose.runtime.mutableStateMapOf
import app.conduit.android.proto.ButtonCard
import app.conduit.android.proto.ComposedCard

/**
 * What the user typed in a composed card's fields and whether it was opened,
 * kept for the session while the card is drawn again (a board's tab
 * switched back to), by the card's normalized JSON and the chat: a changed
 * card starts over, and the same card in another chat starts on its own
 * (iOS `RichCardFieldMemory`, `RichComposedCard.swift:236-280`).
 */
class ComposedFieldMemory {
    data class Kept(val values: Map<String, String>, val open: Boolean)

    private class Entry(val card: String, val chat: String, val kept: Kept)

    /** Least recently kept first, so the card being typed in stays. */
    private val entries = mutableListOf<Entry>()

    fun kept(card: ComposedCard, chat: String): Kept? {
        if (chat.isEmpty()) return null
        val json = card.json.toString()
        return entries.lastOrNull { it.card == json && it.chat == chat }?.kept
    }

    fun keep(card: ComposedCard, chat: String, values: Map<String, String>, open: Boolean) {
        if (chat.isEmpty()) return
        val json = card.json.toString()
        entries.removeAll { it.card == json && it.chat == chat }
        entries += Entry(json, chat, Kept(values, open))
        while (entries.size > MaxCards) entries.removeAt(0)
    }

    companion object {
        const val MaxCards = 50
        val shared = ComposedFieldMemory()
    }
}

/**
 * The taps on their way or sent, so a button shows it went until Hermes
 * shows the card again (a new card is new buttons) or two minutes pass once
 * it went. A tap still on its way keeps its spinner however slow (iOS
 * `RichCardTapMemory`, `RichComposedCard.swift:282-330`).
 */
class ComposedTapMemory(private val now: () -> Long = System::currentTimeMillis) {
    enum class State { Sending, Sent }

    private class Tap(val state: State, val at: Long)

    private val taps = mutableStateMapOf<String, Tap>()

    /** A button on a card in a chat: the same card in another chat wasn't tapped. */
    fun key(card: ButtonCard, button: String, chat: String): String =
        "$chat\u001F${card.json}\u001F$button"

    fun state(key: String): State? {
        val tap = taps[key] ?: return null
        return tap.state.takeIf { it == State.Sending || now() - tap.at < HoldMillis }
    }

    /** When a sent tap's hold ends, for redrawing the button then; null for any other. */
    fun heldUntil(key: String): Long? =
        taps[key]?.takeIf { it.state == State.Sent }?.let { it.at + HoldMillis }

    fun set(key: String, state: State?) {
        val stale = taps.filterValues { it.state != State.Sending && now() - it.at >= HoldMillis }.keys
        stale.forEach { taps.remove(it) }
        if (state == null) taps.remove(key) else taps[key] = Tap(state, now())
    }

    companion object {
        const val HoldMillis = 120_000L
        val shared = ComposedTapMemory()
    }
}
