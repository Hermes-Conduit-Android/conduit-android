package app.conduit.android.data

import app.conduit.android.net.AuthError
import app.conduit.android.net.AuthMode
import app.conduit.android.net.SocketState
import app.conduit.android.proto.StreamEvent
import app.conduit.android.ui.ConduitConnection
import app.conduit.android.ui.ConnectionAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How a combined dashboard is marked: its letter on its color (iOS `CombinedDashboardBadge`). */
data class DashboardMark(
    val dashboardId: String,
    val name: String,
    val letter: String,
    val colorIndex: Int,
)

/** The rules of the combined group (iOS `SavedDashboardRegistry.combinedGroupIDs`). */
object CombinedGroup {
    /** Dashboards connected at once, the one on screen included (iOS `combinedLiveDashboardCap`). */
    const val LIVE_CAP = 4

    /** The dashboards switched on, in Saved Dashboards order. One alone is no group. */
    fun members(dashboards: List<SavedDashboardEntry>): List<SavedDashboardEntry> =
        dashboards.filter { it.combined }.takeIf { it.size >= 2 }.orEmpty()

    /** Each member's badge: its first letter, or its place in the group where two names start alike. */
    fun marks(dashboards: List<SavedDashboardEntry>): List<DashboardMark> {
        val members = members(dashboards)
        fun letterOf(entry: SavedDashboardEntry) = entry.displayName.trim().take(1).uppercase()
        val shared = members.groupingBy(::letterOf).eachCount()
        return members.mapIndexed { index, entry ->
            val letter = letterOf(entry)
            DashboardMark(
                dashboardId = entry.id,
                name = entry.displayName,
                letter = if (letter.isEmpty() || shared.getValue(letter) > 1) "${index + 1}" else letter,
                colorIndex = index,
            )
        }
    }

    /** The members to keep connected beside the one on screen, which must be a signed-in member itself. */
    fun kept(dashboards: List<SavedDashboardEntry>, activeId: String?): List<SavedDashboardEntry> {
        val members = members(dashboards)
        if (members.none { it.id == activeId && it.signedIn }) return emptyList()
        return members.filter { it.id != activeId && it.credentials() != null }.take(LIVE_CAP - 1)
    }
}

/** How a kept dashboard is doing, as its row in Saved Dashboards says it (iOS `CombinedDashboardStatus`). */
enum class KeptStatus(private val labelEn: String) {
    Live("Connected in the background"),
    Connecting("Connecting…"),
    Down("Can't connect. Trying again."),
    SignInNeeded("Sign In required");

    val label: String get() = tr(labelEn)

    companion object {
        /** [started]: its first connect was asked for; it waits for the dashboard on screen before. */
        fun of(started: Boolean, connection: ConnectionStatus, error: AuthError?): KeptStatus = when {
            error is AuthError.BadCredentials || error is AuthError.SessionExpired -> SignInNeeded
            connection.connected -> Live
            !started || (connection.recovering && error == null) -> Connecting
            else -> Down
        }
    }
}

/**
 * One dashboard's own view of the registry, for its kept connection: renewed tokens are saved to its
 * entry, and nothing it does makes it active or signs it out.
 */
class KeptCredentialStore(private val registry: DashboardRegistry, private val id: String) : CredentialStore {
    /** Set when the connection is let go: a late request then finds no sign-in to use. */
    @Volatile var released = false

    /** The sign-in this connection runs on: only that one is replaced by its renewal. */
    @Volatile private var held: AuthMode? = registry.entry(id)?.credentials()?.mode

    override fun save(c: Credentials) {
        if (!released) registry.renewSignIn(id, held, c)?.let { held = it.mode }
    }

    override fun load(): Credentials? = if (released) null else registry.entry(id)?.credentials()?.also { held = it.mode }

    override fun saveLate(from: AuthMode?, c: Credentials) {
        val renewed = registry.renewSignIn(id, from, c) ?: return
        held = renewed.mode
        registry.onRenewedLate?.invoke(id, from, renewed)
    }

    override fun clear() = Unit
    override fun rememberedDashboard(): RememberedDashboard? = null
    override fun forgetDashboard() = Unit
    override fun remember(d: RememberedDashboard?) = Unit
}

/**
 * A combined dashboard kept connected beside the one on screen (iOS `KeptDashboardRuntime`), with
 * its own waits and bots' work. [scope] is its own and ends when it is let go.
 */
@OptIn(FlowPreview::class)
class KeptDashboard(
    val id: String,
    val baseUrl: String,
    val connection: Connection,
    val botWork: BotWorkStore,
    private val store: KeptCredentialStore,
    private val scope: CoroutineScope,
) {
    val link: ConduitConnection = ConnectionAdapter(connection)
    val needsYou = NeedsYouStore().apply { reset(id) }

    /** Hermes' speech there: its chats are read aloud and dictated through it, never through another dashboard. */
    val voice: VoiceBackend by lazy { hermesVoice(connection) }

    private val started = MutableStateFlow(false)

    val status: StateFlow<KeptStatus> =
        combine(started, connection.status, connection.lastError, KeptStatus::of)
            .stateIn(scope, SharingStarted.Eagerly, KeptStatus.Connecting)

    init {
        scope.launch {
            merge(
                connection.pluginCapabilities.map { },
                connection.reconnected,
                connection.events.filterIsInstance<StreamEvent.SessionsChanged>().map { }.debounce(CHANGE_DEBOUNCE_MS),
            ).collectLatest {
                while (true) {
                    readWaits()
                    delay(WAITS_POLL_MS)
                }
            }
        }
    }

    /** Connects with the saved sign-in unless it already is; the connection retries on its own from there. */
    fun connect() {
        if (started.compareAndSet(expect = false, update = true)) store.load()?.let(connection::resumeSaved)
    }

    /** Closes the connection until the next [connect]. What the screens read here stays. */
    fun pause() {
        if (started.compareAndSet(expect = true, update = false)) connection.release()
    }

    fun release() {
        // The connection first: from then on it hands a renewed token to `saveLate`, so none is lost in between.
        connection.release()
        store.released = true
        scope.cancel()
    }

    /** Every profile's waits here. One that can't be read keeps what it showed. */
    suspend fun readWaits() {
        if (connection.state.value != SocketState.Open || !connection.servesWaitingList) return
        val profiles = attempt { connection.profiles() } ?: return
        val api = connection.needsYouApi()
        for (profile in profiles) {
            attempt { api.fetchWaiting(profile) }?.let { needsYou.apply(it, profile, id) }
        }
        needsYou.forgetProfilesOtherThan(profiles.toSet())
    }

    private suspend fun <T> attempt(read: suspend () -> T): T? = try {
        read()
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        null
    }

    private companion object {
        const val WAITS_POLL_MS = 60_000L
        const val CHANGE_DEBOUNCE_MS = 2_000L
    }
}

/** A wait on another combined dashboard, for the Needs you list. */
data class CombinedWait(val mark: DashboardMark, val item: NeedsYouItem)

/** [waits] without those listed already in [here] or earlier: one Hermes saved at two addresses lists a wait on both. */
fun distinctWaits(waits: List<CombinedWait>, here: List<NeedsYouItem> = emptyList()): List<CombinedWait> =
    waits.fold(emptyList()) { kept, wait ->
        if ((here + kept.map { it.item }).any { NeedsYouItem.sameWaitAndChat(it, wait.item) }) kept else kept + wait
    }

/** One dashboard of the group as the screens read it: the one on screen ([kept] null), or a kept one. */
data class CombinedDashboard(
    val mark: DashboardMark,
    val link: ConduitConnection,
    val kept: KeptDashboard? = null,
) {
    val id: String get() = mark.dashboardId
}

/**
 * Keeps the combined group connected (iOS `AppState+CombinedDashboards`): while the dashboard on
 * screen is in the group, every other member has a connection of its own, so one that is down holds
 * nothing else up. Each lets go when it signs out, is removed, leaves the group or comes on screen.
 */
class CombinedDashboards(
    private val registry: DashboardRegistry,
    private val onScreen: ConduitConnection,
    private val scope: CoroutineScope,
    /** Raised while the app lock waits: nothing connects behind it. */
    private val locked: StateFlow<Boolean>,
    /** Whether this sign-in still needs the biometric unlock this launch hasn't had. */
    private val needsUnlock: (Credentials) -> Boolean,
    private val backgroundGraceMs: Long = 30_000L,
    private val open: (SavedDashboardEntry) -> KeptDashboard,
) {
    private val lock = Any()
    private val kept = LinkedHashMap<String, KeptDashboard>()
    private var networkUp = true
    private var paused = false
    private var bubble: KeptDashboard? = null

    internal fun keepForBubble(dashboard: KeptDashboard?) = synchronized(lock) {
        if (paused && bubble !== dashboard) bubble?.pause()
        bubble = dashboard
    }
    private var backgroundJob: Job? = null
    private var following: Job? = null
    private val unlocks = MutableStateFlow(0)

    private val _group = MutableStateFlow<List<CombinedDashboard>>(emptyList())

    /** The connected group in Saved Dashboards order; empty while there is nothing to combine. */
    val group: StateFlow<List<CombinedDashboard>> = _group.asStateFlow()

    /** The other dashboards' waits, newest first. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val waits: StateFlow<List<CombinedWait>> = group.flatMapLatest { members ->
        val others = members.mapNotNull { member -> member.kept?.let { member.mark to it.needsYou.items } }
        if (others.isEmpty()) flowOf(emptyList())
        else combine(others.map { it.second }) { lists ->
            distinctWaits(lists.flatMapIndexed { index, items -> items.map { CombinedWait(others[index].first, it) } })
                .sortedByDescending { it.item.since }
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun start() {
        if (following != null) return
        registry.onSignInTaken = ::letGo
        following = scope.launch {
            combine(registry.revision, locked, unlocks) { _, isLocked, _ -> isLocked }.collectLatest { isLocked ->
                // A switch leaves nothing active for a moment: the rest of the group stays connected over it.
                if (registry.activeId() == null) delay(SWITCH_SETTLE_MS)
                val members = sync(isLocked)
                if (members.isNotEmpty()) connectAfterOnScreen()
            }
        }
    }

    /** The biometric unlock passed after a dashboard was combined: it may connect now. */
    fun refresh() {
        unlocks.value += 1
    }

    /** The kept connection of [id], or null when it is on screen or not connected here. */
    fun kept(id: String?): KeptDashboard? = synchronized(lock) { kept[id] }

    private fun sync(isLocked: Boolean): List<KeptDashboard> = synchronized(lock) {
        val dashboards = registry.dashboards()
        val wanted = if (isLocked) emptyList() else {
            CombinedGroup.kept(dashboards, registry.activeId()).filterNot { needsUnlock(it.credentials()!!) }
        }
        kept.values.filter { k -> wanted.none { it.id == k.id && it.baseUrl == k.baseUrl } }.forEach { letGo(it.id) }
        for (entry in wanted) {
            if (entry.id in kept) continue
            kept[entry.id] = open(entry).also { if (!networkUp) it.connection.networkChanged(available = false) }
        }
        publish(dashboards)
        kept.values.toList()
    }

    /** The dashboard on screen connects first; one that is down holds the others up only this long. */
    private suspend fun connectAfterOnScreen() {
        withTimeoutOrNull(ON_SCREEN_FIRST_MS) { onScreen.state.first { it == SocketState.Open } }
        synchronized(lock) { if (!paused) kept.values.forEach { it.connect() } }
    }

    fun networkChanged(available: Boolean) = synchronized(lock) {
        networkUp = available
        kept.values.forEach { it.connection.networkChanged(available) }
    }

    /**
     * Conduit came on screen or left it. The group connects the first time Conduit is opened, not
     * when a notification starts the process; its connections close [backgroundGraceMs] after it leaves.
     */
    fun onForegroundChanged(foreground: Boolean) {
        backgroundJob?.cancel()
        if (!foreground) {
            backgroundJob = scope.launch {
                delay(backgroundGraceMs)
                synchronized(lock) {
                    ensureActive()
                    paused = true
                    kept.values.forEach { if (it !== bubble) it.pause() }
                }
            }
            return
        }
        start()
        synchronized(lock) {
            paused = false
            kept.values.forEach { it.connection.foregrounded() }
        }
        scope.launch { connectAfterOnScreen() }
    }

    private fun letGo(id: String) = synchronized(lock) {
        kept.remove(id)?.release()
        publish(registry.dashboards())
    }

    private fun publish(dashboards: List<SavedDashboardEntry>) {
        val activeId = registry.activeId()
        val members = CombinedGroup.marks(dashboards).mapNotNull { mark ->
            if (mark.dashboardId == activeId) CombinedDashboard(mark, onScreen)
            else kept[mark.dashboardId]?.let { CombinedDashboard(mark, it.link, it) }
        }
        _group.value = if (members.any { it.kept != null }) members else emptyList()
    }

    private companion object {
        const val SWITCH_SETTLE_MS = 1_000L
        const val ON_SCREEN_FIRST_MS = 5_000L
    }
}
