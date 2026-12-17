package app.conduit.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** Optional offline disk cache backing [BotWorkStore.hydrateFromCache] and [BotWorkStore.refresh]. */
interface BotWorkCache {
    fun read(profile: String): String?
    fun write(profile: String, rawJson: String)
    fun clear() {}
}

/** Last refusal message for a bot's work, optionally scoped to a specific workstream/question ref. */
data class BotWorkRefusal(
    val ref: String?,
    val text: String,
)

/** Outcome of an action dispatched to a workstream (iOS `AppState.WorkstreamActOutcome`). */
enum class WorkstreamActOutcome {
    DONE,
    /** Not sent, or the plugin answered that it did not perform the action. */
    REFUSED,
    /** Sent with no answer back (timeout/dropped connection); the plugin may have performed it. */
    UNKNOWN,
}

/** Fencing token preventing stale reads from overwriting newer state (iOS `BotWorkStore.ReadMark`). */
data class BotWorkReadMark(
    val epoch: Int,
    val actionCount: Int,
)

/** Immutable snapshot of [BotWorkStore] state exposed over [StateFlow]. */
data class BotWorkStoreState(
    val snapshots: Map<String, BotWorkSnapshot> = emptyMap(),
    val resolvedLists: Map<String, BotWorkResolvedList> = emptyMap(),
    val refusals: Map<String, BotWorkRefusal> = emptyMap(),
    val unread: Set<String> = emptySet(),
    /** Actions currently in flight, keyed by `"$profile\u001F$ref"`. */
    val acting: Set<String> = emptySet(),
    /** Profiles currently executing a snapshot read. */
    val reading: Set<String> = emptySet(),
    /** Union of all known workstream session IDs across all bots (excluding voice call jobs). */
    val workstreamSessionIds: Set<String> = emptySet(),
    val workstreamsGeneration: Int = 0,
) {
    /** Profiles currently loading a page of resolved work. */
    val loadingResolved: Set<String>
        get() = resolvedLists.filterValues { it.isLoading }.keys

    /** Profiles whose work failed to read and have no cached snapshot to display. */
    val couldNotRead: Set<String>
        get() = unread.filterTo(LinkedHashSet()) { it !in snapshots }

    fun snapshot(profile: String): BotWorkSnapshot? = snapshots[profile]

    fun resolvedList(profile: String): BotWorkResolvedList? = resolvedLists[profile]

    fun refusal(profile: String, ref: String? = null): String? {
        val entry = refusals[profile] ?: return null
        if (ref != null && entry.ref != ref) return null
        return entry.text
    }

    fun isActing(ref: String, profile: String): Boolean =
        BotWorkStore.actingKey(profile, ref) in acting

    fun isReading(profile: String): Boolean = profile in reading

    fun isLoadingResolved(profile: String): Boolean = resolvedLists[profile]?.isLoading == true

    fun couldNotRead(profile: String): Boolean = snapshots[profile] == null && profile in unread
}

/**
 * Pure-Kotlin reactive store for each bot's workstreams, resolved history, refusals, optimistic
 * mutations, and stale-read fencing (iOS `BotWorkStore` + `AppState+BotWorkstreams.swift`).
 */
class BotWorkStore(
    private val api: () -> BotWorkApi? = { null },
    private val cache: BotWorkCache? = null,
    private val isConnected: () -> Boolean = { true },
    private val servesWorkstreams: () -> Boolean = { true },
    private val backgroundScope: CoroutineScope? = null,
    var onWorkstreamsChanged: (() -> Unit)? = null,
    var onWorkstreamActed: ((profile: String, ref: String, actionWire: String, sessionIds: Set<String>, requestId: String?) -> Unit)? = null,
    var onQuestionAnswered: ((profile: String, questionId: String) -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        api: BotWorkApi,
        cache: BotWorkCache? = null,
        isConnected: () -> Boolean = { true },
        servesWorkstreams: () -> Boolean = { true },
        backgroundScope: CoroutineScope? = null,
        onWorkstreamsChanged: (() -> Unit)? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        api = { api },
        cache = cache,
        isConnected = isConnected,
        servesWorkstreams = servesWorkstreams,
        backgroundScope = backgroundScope,
        onWorkstreamsChanged = onWorkstreamsChanged,
        ioDispatcher = ioDispatcher,
    )

    private val lock = Any()
    private val _state = MutableStateFlow(BotWorkStoreState())
    val state: StateFlow<BotWorkStoreState> = _state.asStateFlow()

    private var epoch: Int = 0
    private val actionCounts = HashMap<String, Int>()
    private val rereads = HashSet<String>()

    // --- Fencing marks ---

    fun mark(profile: String): BotWorkReadMark = synchronized(lock) {
        BotWorkReadMark(epoch = epoch, actionCount = actionCounts[profile] ?: 0)
    }

    fun isCurrent(mark: BotWorkReadMark, profile: String): Boolean = synchronized(lock) {
        mark == BotWorkReadMark(epoch = epoch, actionCount = actionCounts[profile] ?: 0)
    }

    fun noteAction(profile: String) {
        synchronized(lock) {
            actionCounts[profile] = (actionCounts[profile] ?: 0) + 1
        }
    }

    // --- Direct state accessors & mutators ---

    /** Returns all known session IDs for workstream [ref] in [profile] across open and resolved lists. */
    fun sessionIdsForWork(profile: String, ref: String): Set<String> = buildSet {
        snapshot(profile)?.items?.firstOrNull { it.ref.equals(ref, ignoreCase = true) }
            ?.sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        resolvedList(profile)?.items?.firstOrNull { it.ref.equals(ref, ignoreCase = true) }
            ?.sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    }

    fun snapshot(profile: String): BotWorkSnapshot? = _state.value.snapshots[profile]

    fun resolvedList(profile: String): BotWorkResolvedList? = _state.value.resolvedLists[profile]

    fun refusal(profile: String, ref: String? = null): String? = _state.value.refusal(profile, ref)

    fun couldNotRead(profile: String): Boolean = _state.value.couldNotRead(profile)

    fun isActing(ref: String, profile: String): Boolean = _state.value.isActing(ref, profile)

    fun isReading(profile: String): Boolean = _state.value.isReading(profile)

    fun setSnapshot(snapshot: BotWorkSnapshot) {
        var changedSessions = false
        synchronized(lock) {
            val cur = _state.value
            val nextUnread = cur.unread - snapshot.profile
            if (cur.snapshots[snapshot.profile] == snapshot && nextUnread == cur.unread) return
            val nextSnapshots = cur.snapshots + (snapshot.profile to snapshot)
            val nextIds = computeSessionIds(nextSnapshots)
            changedSessions = nextIds != cur.workstreamSessionIds
            _state.value = cur.copy(
                snapshots = nextSnapshots,
                unread = nextUnread,
                workstreamSessionIds = nextIds,
                workstreamsGeneration = if (changedSessions) cur.workstreamsGeneration + 1 else cur.workstreamsGeneration,
            )
        }
        if (changedSessions) onWorkstreamsChanged?.invoke()
    }

    fun noteUnread(profile: String) {
        synchronized(lock) {
            val cur = _state.value
            if (cur.snapshots[profile] != null || profile in cur.unread) return
            _state.value = cur.copy(unread = cur.unread + profile)
        }
    }

    fun retryReading(profile: String) {
        synchronized(lock) {
            val cur = _state.value
            if (profile !in cur.unread) return
            _state.value = cur.copy(unread = cur.unread - profile)
        }
    }

    fun setResolvedList(list: BotWorkResolvedList?, profile: String) {
        synchronized(lock) {
            val cur = _state.value
            if (cur.resolvedLists[profile] == list) return
            val next = if (list == null) cur.resolvedLists - profile else cur.resolvedLists + (profile to list)
            _state.value = cur.copy(resolvedLists = next)
        }
    }

    /**
     * A row the user resolved joins the top of the Resolved list (starting one with `hasMore = true`
     * if none was loaded yet so its chat still finds it); a reopened row leaves it.
     */
    fun fileResolved(item: BotWorkItem, profile: String) {
        synchronized(lock) {
            val cur = _state.value
            val existing = cur.resolvedLists[profile]
            val next = if (existing == null) {
                if (!item.isClosed) return
                BotWorkResolvedList(items = listOf(item), hasMore = true)
            } else {
                val filtered = existing.items.filterNot { it.ref == item.ref }
                val updatedItems = if (item.isClosed) listOf(item) + filtered else filtered
                existing.copy(items = updatedItems)
            }
            if (existing == next) return
            _state.value = cur.copy(resolvedLists = cur.resolvedLists + (profile to next))
        }
    }

    fun replaceItem(item: BotWorkItem, profile: String, reopened: Boolean = false) {
        val current = snapshot(profile) ?: return
        val next = if (reopened) current.reopening(item) else current.replacing(item)
        setSnapshot(next)
    }

    fun applyAnswer(questionId: String, answer: BotQuestionAnswer, profile: String) {
        val current = snapshot(profile) ?: return
        setSnapshot(current.answering(questionId, answer))
    }

    fun setRefusal(text: String?, profile: String, ref: String? = null) {
        synchronized(lock) {
            val cur = _state.value
            val nextRefusal = text?.let { BotWorkRefusal(ref = ref, text = it) }
            if (cur.refusals[profile] == nextRefusal) return
            val nextMap = if (nextRefusal == null) cur.refusals - profile else cur.refusals + (profile to nextRefusal)
            _state.value = cur.copy(refusals = nextMap)
        }
    }

    fun beginActing(ref: String, profile: String): Boolean = beginActingEpoch(ref, profile) != null

    fun endActing(ref: String, profile: String) {
        synchronized(lock) {
            val key = actingKey(profile, ref)
            val cur = _state.value
            if (key !in cur.acting) return
            _state.value = cur.copy(acting = cur.acting - key)
        }
    }

    private fun beginActingEpoch(ref: String, profile: String): Int? = synchronized(lock) {
        val key = actingKey(profile, ref)
        val cur = _state.value
        if (key in cur.acting) return null
        _state.value = cur.copy(acting = cur.acting + key)
        epoch
    }

    private fun endActingIfEpoch(ref: String, profile: String, expectedEpoch: Int) {
        synchronized(lock) {
            if (epoch != expectedEpoch) return
            val key = actingKey(profile, ref)
            val cur = _state.value
            if (key !in cur.acting) return
            _state.value = cur.copy(acting = cur.acting - key)
        }
    }

    fun beginReading(profile: String): Boolean = beginReadingEpoch(profile) != null

    fun endReading(profile: String) {
        synchronized(lock) {
            val cur = _state.value
            if (profile !in cur.reading) return
            _state.value = cur.copy(reading = cur.reading - profile)
        }
    }

    private fun beginReadingEpoch(profile: String): Int? = synchronized(lock) {
        val cur = _state.value
        if (profile in cur.reading) return null
        _state.value = cur.copy(reading = cur.reading + profile)
        epoch
    }

    private fun endReadingIfEpoch(profile: String, expectedEpoch: Int) {
        synchronized(lock) {
            if (epoch != expectedEpoch) return
            val cur = _state.value
            if (profile !in cur.reading) return
            _state.value = cur.copy(reading = cur.reading - profile)
        }
    }

    fun readAgain(profile: String) {
        synchronized(lock) { rereads += profile }
    }

    fun takeReadAgain(profile: String): Boolean = synchronized(lock) {
        rereads.remove(profile)
    }

    private fun takeReadAgainIfEpoch(profile: String, expectedEpoch: Int): Boolean = synchronized(lock) {
        if (epoch != expectedEpoch) return false
        rereads.remove(profile)
    }

    /** Clears all dashboard-scoped state and increments [epoch] so in-flight reads are dropped. */
    fun switchDashboard() {
        var changedSessions = false
        synchronized(lock) {
            val cur = _state.value
            epoch += 1
            rereads.clear()
            changedSessions = cur.workstreamSessionIds.isNotEmpty()
            _state.value = BotWorkStoreState(
                workstreamsGeneration = if (changedSessions) cur.workstreamsGeneration + 1 else cur.workstreamsGeneration,
            )
        }
        if (changedSessions) onWorkstreamsChanged?.invoke()
    }

    /** Alias for [switchDashboard] matching iOS `BotWorkStore.clear()`. */
    fun clear() = switchDashboard()

    // --- Offline cache hydration ---

    /**
     * Hydrates a cached snapshot for [profile] with `isKept = true` if no live snapshot is present.
     */
    fun hydrateFromCache(profile: String): BotWorkSnapshot? {
        snapshot(profile)?.let { return it }
        val parsed = readCachedSnapshot(profile) ?: return null
        setSnapshot(parsed)
        return parsed
    }

    private fun readCachedSnapshot(profile: String): BotWorkSnapshot? {
        val raw = cache?.read(profile)?.takeIf { it.isNotBlank() } ?: return null
        val json = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        return BotWorkSnapshot.parse(json, profile = profile)?.copy(isKept = true)
    }

    // --- Async operations ---

    /**
     * Hydrates cached work if available (on [ioDispatcher]), then fetches the latest snapshot from
     * the plugin. Deduplicates concurrent reads per profile and loops once if [afterAction]
     * requested a reread.
     */
    suspend fun refresh(profile: String, afterAction: Boolean = false) {
        if (!servesWorkstreams()) return
        if (snapshot(profile) == null && cache != null) {
            val cacheEpoch = synchronized(lock) { epoch }
            val cached = withContext(ioDispatcher) { readCachedSnapshot(profile) }
            if (cached != null && synchronized(lock) { epoch == cacheEpoch } && snapshot(profile) == null) {
                setSnapshot(cached)
            }
        }
        if (!isConnected()) {
            noteUnread(profile)
            return
        }
        val client = api()
        if (client == null) {
            noteUnread(profile)
            return
        }
        val startEpoch = beginReadingEpoch(profile)
        if (startEpoch == null) {
            if (afterAction) readAgain(profile)
            return
        }
        try {
            do {
                val mark = mark(profile)
                if (mark.epoch != startEpoch) break
                try {
                    val fetched = client.fetchSnapshot(profile)
                    if (!isCurrent(mark, profile)) continue
                    if (cache != null) {
                        withContext(ioDispatcher) {
                            if (isCurrent(mark, profile)) {
                                cache.write(profile, fetched.rawJson)
                            }
                        }
                    }
                    if (!isCurrent(mark, profile)) continue
                    setSnapshot(fetched.snapshot)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    if (isCurrent(mark, profile)) noteUnread(profile)
                }
            } while (takeReadAgainIfEpoch(profile, startEpoch))
        } finally {
            endReadingIfEpoch(profile, startEpoch)
        }
    }

    /** Sends a direct workstream action (`send`, `stop`, `continue`, `check`, `approve`, `deny`). */
    suspend fun act(
        profile: String,
        ref: String,
        action: BotWorkAction,
        text: String? = null,
        requestId: String? = null,
    ): WorkstreamActOutcome = actWire(
        profile = profile,
        ref = ref,
        actionWire = action.wire,
        isReopen = false,
        text = text,
        requestId = requestId,
    )

    /** Sends a management action (`pin`, `unpin`, `resolve`, `reopen`, `leave_alone`, `coordinate`). */
    suspend fun act(
        profile: String,
        ref: String,
        action: BotWorkManageAction,
    ): WorkstreamActOutcome = actWire(
        profile = profile,
        ref = ref,
        actionWire = action.wire,
        isReopen = action == BotWorkManageAction.REOPEN,
        text = null,
        requestId = null,
    )

    private suspend fun actWire(
        profile: String,
        ref: String,
        actionWire: String,
        isReopen: Boolean,
        text: String?,
        requestId: String?,
    ): WorkstreamActOutcome {
        val startEpoch = beginActingEpoch(ref, profile) ?: return WorkstreamActOutcome.REFUSED
        try {
            setRefusal(null, profile)
            noteAction(profile)
            val client = api() ?: throw IOException("Not connected")
            val updated = client.act(
                profile = profile,
                ref = ref,
                actionWire = actionWire,
                text = text,
                requestId = requestId,
            )
            if (synchronized(lock) { epoch } != startEpoch) return WorkstreamActOutcome.DONE
            noteAction(profile)
            val priorSessions = sessionIdsForWork(profile, ref)
            if (updated != null) {
                replaceItem(updated, profile, reopened = isReopen)
                fileResolved(updated, profile)
            }
            val sessionIds = priorSessions + sessionIdsForWork(profile, ref) +
                listOfNotNull(updated?.sessionId?.trim()?.takeIf { it.isNotEmpty() })
            onWorkstreamActed?.invoke(profile, ref, actionWire, sessionIds, requestId)
            launchBackgroundRefresh(profile)
            return WorkstreamActOutcome.DONE
        } catch (e: Throwable) {
            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            val outcome = if (BotWorkApi.workstreamActMayHaveLanded(e)) {
                WorkstreamActOutcome.UNKNOWN
            } else {
                WorkstreamActOutcome.REFUSED
            }
            if (synchronized(lock) { epoch } == startEpoch) {
                setRefusal(BotWorkApi.workstreamActRefusal(e), profile, ref = ref)
                launchBackgroundRefresh(profile)
            }
            return outcome
        } finally {
            endActingIfEpoch(ref, profile, startEpoch)
        }
    }

    /** Answers or dismisses a coordination question optimistically and refreshes in the background. */
    suspend fun answerQuestion(
        profile: String,
        questionId: String,
        answer: BotQuestionAnswer,
    ): Boolean {
        val startEpoch = beginActingEpoch(questionId, profile) ?: return false
        try {
            setRefusal(null, profile)
            noteAction(profile)
            val client = api() ?: throw IOException("Not connected")
            client.answerQuestion(profile, questionId, answer)
            if (synchronized(lock) { epoch } != startEpoch) return true
            noteAction(profile)
            applyAnswer(questionId, answer, profile)
            onQuestionAnswered?.invoke(profile, questionId)
            launchBackgroundRefresh(profile)
            return true
        } catch (e: Throwable) {
            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            if (synchronized(lock) { epoch } != startEpoch) return false
            setRefusal(BotWorkApi.questionAnswerRefusal(e), profile, ref = questionId)
            launchBackgroundRefresh(profile)
            return false
        } finally {
            endActingIfEpoch(questionId, profile, startEpoch)
        }
    }

    /**
     * Loads the first page (`more = false`) or next page (`more = true`) of resolved work,
     * deduplicating by `ref`, restarting from the top if an action landed mid-load, and marking
     * `failed = true` for retry on error or offline state.
     */
    suspend fun loadResolved(profile: String, more: Boolean = false) {
        if (!servesWorkstreams()) return
        val existing = resolvedList(profile) ?: BotWorkResolvedList()
        if (!isConnected()) {
            if (!existing.isLoading && !existing.failed) {
                setResolvedList(existing.copy(failed = true), profile)
            }
            return
        }
        if (existing.isLoading) return
        val before = if (more) existing.nextBefore else null
        setResolvedList(existing.copy(isLoading = true, failed = false), profile)
        val mark = mark(profile)
        try {
            val client = api() ?: throw IOException("Not connected")
            val page = client.fetchResolved(profile, before = before)
            if (mark(profile).epoch != mark.epoch) return
            if (!isCurrent(mark, profile)) {
                val stale = (resolvedList(profile) ?: existing).copy(isLoading = false)
                setResolvedList(stale, profile)
                loadResolved(profile, more = false)
                return
            }
            val now = resolvedList(profile) ?: existing
            val shown = if (more) now.items else emptyList()
            val seenRefs = shown.mapTo(HashSet()) { it.ref }
            val merged = shown + page.items.filter { it.ref !in seenRefs }
            setResolvedList(
                now.copy(
                    items = merged,
                    hasMore = page.hasMore,
                    isLoading = false,
                    failed = false,
                ),
                profile,
            )
        } catch (e: CancellationException) {
            if (mark(profile).epoch == mark.epoch) {
                val now = resolvedList(profile) ?: existing
                setResolvedList(now.copy(isLoading = false), profile)
            }
            throw e
        } catch (_: Throwable) {
            if (mark(profile).epoch != mark.epoch) return
            val now = resolvedList(profile) ?: existing
            setResolvedList(now.copy(isLoading = false, failed = true), profile)
        }
    }

    // --- Session lookup helpers ---

    /** Every known workstream session ID across all loaded bots (excluding voice call jobs). */
    fun allWorkstreamSessionIds(): Set<String> = _state.value.workstreamSessionIds

    fun isWorkstreamSession(sessionId: String): Boolean =
        sessionId.isNotEmpty() && sessionId in _state.value.workstreamSessionIds

    fun isWorkstreamSession(ids: Set<String>): Boolean =
        ids.any { it.isNotEmpty() && it in _state.value.workstreamSessionIds }

    /** Finds the workstream owning [sessionId] across open snapshots and loaded resolved lists. */
    fun itemForSession(sessionId: String, profile: String? = null): Pair<String, BotWorkItem>? =
        if (sessionId.isEmpty()) null else itemForSession(setOf(sessionId), profile)

    /** Finds the workstream owning any of [ids] across open snapshots and loaded resolved lists. */
    fun itemForSession(ids: Set<String>, profile: String? = null): Pair<String, BotWorkItem>? {
        if (ids.isEmpty()) return null
        val cur = _state.value
        if (profile != null) {
            cur.snapshots[profile]?.item(ids)?.let { return profile to it }
            cur.resolvedLists[profile]?.items?.firstOrNull {
                it.kind == BotWorkKind.WORKSTREAM && it.fromCall.isEmpty() && it.sessionId in ids
            }?.let { return profile to it }
            return null
        }
        for ((p, snap) in cur.snapshots) {
            snap.item(ids)?.let { return p to it }
        }
        for ((p, list) in cur.resolvedLists) {
            list.items.firstOrNull {
                it.kind == BotWorkKind.WORKSTREAM && it.fromCall.isEmpty() && it.sessionId in ids
            }?.let { return p to it }
        }
        return null
    }

    /**
     * Returns the bot profile owning any of [ids], including resolved workstreams known only via
     * `knownSessionIds` when the Resolved list has not been fetched yet.
     */
    fun workstreamProfile(forSession: Set<String>): String? {
        if (forSession.isEmpty()) return null
        itemForSession(forSession)?.let { return it.first }
        val snaps = _state.value.snapshots
        return snaps.keys.sorted().firstOrNull { p ->
            snaps[p]?.sessionIds?.any { it in forSession } == true
        }
    }

    private fun launchBackgroundRefresh(profile: String) {
        backgroundScope?.launch { refresh(profile, afterAction = true) }
    }

    private fun computeSessionIds(snapshots: Map<String, BotWorkSnapshot>): Set<String> {
        val ids = HashSet<String>()
        for (snap in snapshots.values) {
            ids.addAll(snap.sessionIds)
        }
        return ids
    }

    companion object {
        fun actingKey(profile: String, ref: String): String = "$profile\u001F$ref"
    }
}
