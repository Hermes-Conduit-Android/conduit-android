package app.conduit.android.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Words for an existing chat's composer (Pulse Do it / Ask, iOS
 * `prefillComposer`), held until THAT chat's screen takes them once. One at a
 * time: a newer handoff replaces the older. Keyed by dashboard (null matches
 * only null) and the chat route's stored id; it lapses after [LIFETIME_MS] so
 * it never turns up in that chat later. Never sends.
 */
object ChatComposerHandoff {
    const val LIFETIME_MS = 2 * 60_000L

    data class Pending(val dashboardId: String?, val stored: String, val text: String, val atMs: Long)

    private val lock = Any()
    private val _pending = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> = _pending.asStateFlow()

    fun put(dashboardId: String?, stored: String, text: String, nowMs: Long = System.currentTimeMillis()) {
        if (stored.isBlank() || text.isBlank()) return
        synchronized(lock) { _pending.value = Pending(dashboardId, stored, text, nowMs) }
    }

    /** The words held for this chat, or null; a stale entry is dropped. */
    fun take(dashboardId: String?, stored: String, nowMs: Long = System.currentTimeMillis()): String? = synchronized(lock) {
        val p = _pending.value ?: return null
        if (nowMs - p.atMs > LIFETIME_MS) {
            _pending.value = null
            return null
        }
        if (p.dashboardId != dashboardId || p.stored != stored) return null
        _pending.value = null
        p.text
    }

    fun clear() = synchronized(lock) { _pending.value = null }
}

/**
 * The composer after a handoff. Diverges from iOS on purpose: iOS replaces the
 * draft, but we never clobber one. Blank draft takes [text]; a draft already
 * holding it (a second tap) stays; otherwise [text] follows a blank line.
 */
fun mergeComposerDraft(draft: String, text: String): String = when {
    draft.isBlank() -> text
    text in draft -> draft
    else -> draft + "\n\n" + text
}
