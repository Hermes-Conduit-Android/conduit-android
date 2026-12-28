package app.conduit.android.push

/**
 * Bounded persisted deduplication memory for Direct Connection polling.
 *
 * Remembers opaque item identifiers (waiting approvals, questions, replies,
 * Pulse cards) across foreground polls and background [DirectPushJobService]
 * wakes so the same alert is never notified twice. Holds IDs only, never
 * titles or message content.
 *
 * Pure Kotlin/JVM: backed by [PushStore.directPollMemory] in production and
 * directly testable without Android framework dependencies.
 */
class DirectPollMemory(
    private val read: () -> List<String>,
    private val write: (List<String>) -> Unit,
    private val maxKeys: Int = DEFAULT_MAX_KEYS,
) {
    constructor(store: PushStore, maxKeys: Int = DEFAULT_MAX_KEYS) : this(
        read = { store.directPollMemory },
        write = { store.directPollMemory = it },
        maxKeys = maxKeys,
    )

    constructor(maxKeys: Int = DEFAULT_MAX_KEYS) : this(
        read = { emptyList() },
        write = {},
        maxKeys = maxKeys,
    )

    private val lock = Any()
    private var seen: LinkedHashSet<String>? = null

    init {
        require(maxKeys > 0) { "maxKeys must be positive" }
    }

    /**
     * Records [key] if it has not been announced yet.
     *
     * @return `true` the first time [key] is claimed; `false` on blank keys or
     *   any subsequent sighting while it remains in the bounded window.
     */
    fun claim(key: String): Boolean = synchronized(lock) {
        val clean = sanitize(key) ?: return false
        val keys = loadLocked()
        if (!keys.add(clean)) return false
        while (keys.size > maxKeys) {
            keys.remove(keys.first())
        }
        write(keys.toList())
        true
    }

    /** Whether [key] is currently remembered as already announced. */
    fun hasSeen(key: String): Boolean = synchronized(lock) {
        val clean = sanitize(key) ?: return false
        clean in loadLocked()
    }

    /** Clears all remembered keys (both in memory and in persistence). */
    fun clear() = synchronized(lock) {
        seen = LinkedHashSet()
        write(emptyList())
    }

    /** Number of IDs currently tracked. */
    fun size(): Int = synchronized(lock) {
        loadLocked().size
    }

    private fun loadLocked(): LinkedHashSet<String> {
        seen?.let { return it }
        val loaded = LinkedHashSet<String>()
        for (raw in read()) {
            sanitize(raw)?.let { loaded.add(it) }
        }
        while (loaded.size > maxKeys) {
            loaded.remove(loaded.first())
        }
        seen = loaded
        return loaded
    }

    private fun sanitize(key: String): String? =
        key.replace('\n', ' ').replace('\r', ' ').trim().takeIf { it.isNotEmpty() }

    companion object {
        const val DEFAULT_MAX_KEYS = 2048
    }
}
