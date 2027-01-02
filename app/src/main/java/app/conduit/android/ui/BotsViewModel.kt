package app.conduit.android.ui

import app.conduit.android.data.tr
import app.conduit.android.data.AnimatedPicture
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.BotCategories
import app.conduit.android.data.BotLiveChats
import app.conduit.android.data.BotLiveStatus
import app.conduit.android.data.BotCategoryOps
import app.conduit.android.data.BotCategoryStore
import app.conduit.android.data.BotCategorySection
import app.conduit.android.data.BotChatGateway
import app.conduit.android.data.BotChatOpener
import app.conduit.android.data.BotEditorDraft
import app.conduit.android.data.BotLastReply
import app.conduit.android.data.BotManager
import app.conduit.android.data.BotOrder
import app.conduit.android.data.BotWorkFeed
import app.conduit.android.data.BotOrderSync
import app.conduit.android.data.BotOrderSyncLedger
import app.conduit.android.data.BotPictureStore
import app.conduit.android.data.BotPortraitStatus
import app.conduit.android.data.BotProfileDetails
import app.conduit.android.data.BotSaveResult
import app.conduit.android.data.BotSearch
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.ChatCache
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.KeptDashboard
import app.conduit.android.data.NeedsYouItem
import app.conduit.android.data.NeedsYouKind
import app.conduit.android.data.NeedsYouStore
import app.conduit.android.net.SocketState
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.GroupRoom
import app.conduit.android.push.ChatReplyHandoff
import android.graphics.BitmapFactory
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The rest of the combined group on Bots Home (iOS stage 4c): the other dashboards' bots, with what
 * is known of each by [BotProfile.key], mixed with this dashboard's in the group's one order.
 */
data class CombinedBots(
    /** Every combined dashboard's badge, in Saved Dashboards order. */
    val marks: List<DashboardMark> = emptyList(),
    val onScreenId: String? = null,
    val bots: List<BotProfile> = emptyList(),
    val statuses: Map<String, BotPortraitStatus> = emptyMap(),
    val waitingChatTitles: Map<String, String> = emptyMap(),
    val pictures: Map<String, ImageBitmap> = emptyMap(),
    val moving: Map<String, ByteArray> = emptyMap(),
    val opening: String? = null,
    val asked: AskedChat? = null,
    val lastReplies: Map<String, BotLastReply> = emptyMap(),
    val error: String? = null,
    val notice: String? = null,
    /** Kept on this phone by dashboard and bot; each Hermes keeps its own order for its own bots. */
    val order: BotOrder = BotOrder(),
) {
    private fun dashboardOf(bot: BotProfile): String? = bot.dashboardId ?: onScreenId

    fun mark(bot: BotProfile): DashboardMark? = marks.firstOrNull { it.dashboardId == dashboardOf(bot) }

    fun orderKey(bot: BotProfile): String = "${dashboardOf(bot)}\u001F${bot.name}"

    /** [own] and the others' visible bots; until arranged, a dashboard's follow in Saved Dashboards order. */
    fun arrange(own: List<BotProfile>): List<BotProfile> {
        val all = own + bots.filterNot { it.isHiddenByMeta }
        val bySaved = marks.flatMap { mark -> all.filter { dashboardOf(it) == mark.dashboardId } }
        return order.arrange(bySaved, ::orderKey)
    }
}
/** The bots whose statuses are read, by name: a changed one means reading them again. */
internal fun shownNames(roster: List<BotProfile>): List<String> = roster.filterNot { it.isHiddenByMeta }.map { it.name }

/** Where an Ask goes: a bot's profile and its Bot Chat's stored id, on another combined dashboard when one is named. */
data class AskedChat(val profile: String, val stored: String, val dashboardId: String? = null)

/** What Bots Home shows (iOS `V2BotsView` + `BotRosterView`). */
data class BotsUiState(
    /** Every bot Hermes listed, hidden ones included. */
    val roster: List<BotProfile> = emptyList(),
    val loading: Boolean = true,
    val loadFailed: Boolean = false,
    /** The gateway has no `profiles.list` answer Bot Mode can read. */
    val unsupported: Boolean = false,
    val query: String = "",
    /** The bot whose chat is opening. */
    val opening: String? = null,
    /** The chat an Ask is to be sent in, until the screen opens it. */
    val asked: AskedChat? = null,
    val error: String? = null,
    /** The order the person set by moving portraits; empty follows Hermes' (pinned, then newest activity). */
    val order: BotOrder = BotOrder(),
    /** Bot pictures read from `profiles.get_asset`, by profile name. */
    val pictures: Map<String, ImageBitmap> = emptyMap(),
    /** The file of each picture in [pictures] that moves, for the faces that play it. */
    val moving: Map<String, ByteArray> = emptyMap(),
    /** What each bot is doing now, by profile name; a bot with no entry is idle. */
    val statuses: Map<String, BotPortraitStatus> = emptyMap(),
    /** The title of the chat each bot waits in, by profile name; no entry when the live registry names none. */
    val waitingChatTitles: Map<String, String> = emptyMap(),
    /** What a bot last said in its Bot Chat, by that chat's id. */
    val lastReplies: Map<String, BotLastReply> = emptyMap(),
    /** A sentence about the last management action (Made a copy, Could not update...). */
    val notice: String? = null,
    /** The order of the category headings the person set (synced as `bots.categories`). */
    val categoryOrder: BotOrder = BotOrder(),
    /** Folded headings by key, on this device only. */
    val folded: Set<String> = emptySet(),
    /** The combined group's other bots; null while there is no group. */
    val combined: CombinedBots? = null,
) {
    fun statusOf(bot: BotProfile): BotPortraitStatus? =
        if (bot.dashboardId == null) statuses[bot.name] else combined?.statuses?.get(bot.key)

    fun waitingTitleOf(bot: BotProfile): String? =
        if (bot.dashboardId == null) waitingChatTitles[bot.name] else combined?.waitingChatTitles?.get(bot.key)

    fun pictureOf(bot: BotProfile): ImageBitmap? =
        if (bot.dashboardId == null) pictures[bot.name] else combined?.pictures?.get(bot.key)

    fun movingOf(bot: BotProfile): ByteArray? =
        if (bot.dashboardId == null) moving[bot.name] else combined?.moving?.get(bot.key)

    fun isOpening(bot: BotProfile): Boolean =
        bot.key == if (bot.dashboardId == null) opening else combined?.opening

    /** What [bot] last said in its Bot Chat, once read. */
    fun lastReplyOf(bot: BotProfile): BotLastReply? = bot.canonicalSession?.id?.let { chat ->
        if (bot.dashboardId == null) lastReplies[chat] else combined?.lastReplies?.get("${bot.dashboardId}\u001F$chat")
    }

    /** Whether some bot's chat is being opened, on any dashboard. */
    val opensChat: Boolean get() = opening != null || combined?.opening != null

    /** What the shown order names [bot] by. */
    fun orderKey(bot: BotProfile): String = combined?.orderKey(bot) ?: bot.name

    /** Bots hidden by their own settings, behind the disclosure. */
    val hidden: List<BotProfile>
        get() = BotProfile.displayOrder((roster + combined?.bots.orEmpty()).filter { it.isHiddenByMeta })

    /**
     * The bots Bots Home can draw: not hidden by their own settings, in the
     * person's order with pinned bots first, each group in that order (iOS
     * `AppState.orderedBots`).
     */
    val visible: List<BotProfile> get() {
        val own = order.arrange(BotProfile.displayOrder(roster.filter { !it.isHiddenByMeta })) { it.name }
        val arranged = combined?.arrange(own) ?: own
        return arranged.filter { it.isPinned } + arranged.filterNot { it.isPinned }
    }

    /** The bots the search leaves (iOS `BotSearch.matches`). */
    val shown: List<BotProfile> get() = visible.filter { BotSearch.matches(it, query) }

    /** Search is offered once there are three bots or more, and stays while it holds a query. */
    val offersSearch: Boolean get() = BotSearch.offered(visible.size) || BotSearch.isActive(query)

    /** Headings over the bots' categories, or null to draw none (iOS `BotCategories.sections`). */
    val sections: List<BotCategorySection<BotProfile>>? get() =
        BotCategories.sections(shown, categoryOrder) { it.category?.name }
}

/** Where the bots' order is kept on this device (iOS keeps it in `bots.order`). */
interface BotOrderStore {
    fun load(): List<String>
    fun save(names: List<String>)
}

class BotsViewModel(
    private val connection: ConduitConnection,
    private val orderStore: BotOrderStore? = null,
    /** Shares the bots' order with the host (`bots.order`); null keeps it on this device. */
    private val orderSync: BotOrderSync? = null,
    private val orderLedger: BotOrderSyncLedger? = null,
    /** Reads one bot's workstreams from the plugin (`BotWorkFeed.PATH`); null leaves every pill idle. */
    private val workFeed: (suspend (profile: String) -> kotlinx.serialization.json.JsonObject?)? = null,
    /** Where the headings' order and folds are kept; null keeps them for this run only. */
    private val categoryStore: BotCategoryStore? = null,
    /** Shares the headings' order with the host (`bots.categories`); null keeps it on this device. */
    private val categorySync: BotOrderSync? = null,
    private val categoryLedger: BotOrderSyncLedger? = null,
    /** The durable bot-picture copy, shared with the pickers and headers; null reads the host every time. */
    private val pictureStore: BotPictureStore? = null,
    /** App-scoped reactive store for bots' workstreams; falls back to [workFeed] only when null. */
    private val botWorkStore: BotWorkStore? = null,
    /** App-scoped store for waiting chats / approvals / questions across profiles. */
    private val needsYouStore: NeedsYouStore? = null,
    /** Active dashboard scope passed to [NeedsYouStore.apply] so drops from Chat/Bots always match. */
    private val dashboardIdProvider: (() -> String?)? = null,
    /** Whether the connected plugin reports `bot-workstreams` capability. */
    private val servesBotWorkstreamsProvider: () -> Boolean = { connection.servesBotWorkstreams },
    /** Receives the bot roster for the launcher chat index. */
    private val onBotsIndexed: ((List<BotProfile>) -> Unit)? = null,
    /** Keeps the last roster on the phone so Bots shows before the socket opens; null keeps none. */
    private val rosterCache: ChatCache? = null,
    /** The dashboard address [rosterCache] keeps the roster under; null when none is known. */
    private val rosterDashboard: () -> String? = { null },
    /** The connected combined group; its other dashboards' bots join this list. Null keeps to one dashboard. */
    group: StateFlow<List<CombinedDashboard>>? = null,
    private val groupOrderStore: BotOrderStore? = null,
    /** One kept dashboard's bots, read and managed over its own connection. */
    private val botsOf: ((KeptDashboard) -> BotsViewModel)? = null,
    /** Reads statuses with each roster, for a kept dashboard no screen asks for. */
    private val readsStatusesWithRoster: Boolean = false,
    /** A bot was deleted, and its profile's chats with it. */
    private val onBotDeleted: (profile: String) -> Unit = {},
    /** Reads the newest reply in a chat's saved history; null when there is none to show. */
    private val lastReply: suspend (sessionId: String, profile: String) -> BotLastReply? = { _, _ -> null },
    /** Hands words typed on Bots Home to the chat that is about to open. */
    private val sendToChat: (stored: String, text: String) -> Unit = { stored, text -> ChatReplyHandoff.put(null, stored, text) },
) : ViewModel() {

    /** What is typed in a bot's Ask field, by profile name: kept here so a rotation or another tab keeps it. */
    val askDrafts = mutableStateMapOf<String, String>()
    private var askJob: kotlinx.coroutines.Job? = null


    private val others = LinkedHashMap<String, Pair<KeptDashboard, BotsViewModel>>()

    /** The bots of the combined dashboard [id], or these for none. Null once that one isn't connected any more. */
    fun on(id: String?): BotsViewModel? = if (id == null) this else others[id]?.second

    /** Runs [act] on the dashboard [bot] lives on when that isn't this one; false leaves it to this one. */
    private fun actedElsewhere(bot: BotProfile, act: BotsViewModel.(BotProfile) -> Unit): Boolean {
        val id = bot.dashboardId ?: return false
        others[id]?.second?.act(bot.copy(dashboardId = null))
        return true
    }

    private suspend fun followGroup(members: List<CombinedDashboard>) {
        val kept = members.mapNotNull { it.kept }
        val gone = others.filterValues { (dashboard, _) -> dashboard !in kept }
        gone.forEach { (id, other) ->
            others.remove(id)
            other.second.viewModelScope.cancel()
        }
        if (kept.isEmpty()) {
            _state.update { it.copy(combined = null) }
            return
        }
        val bots = kept.map { dashboard ->
            others.getOrPut(dashboard.id) { dashboard to checkNotNull(botsOf)(dashboard) }.second.state
        }
        combine(bots) { it.toList() }.collect { states ->
            val byId = kept.map { it.id }.zip(states)
            fun <T> keyed(values: (BotsUiState) -> Map<String, T>): Map<String, T> =
                byId.flatMap { (id, bots) -> values(bots).map { (name, value) -> "$id\u001F$name" to value } }.toMap()
            _state.update {
                it.copy(
                    combined = CombinedBots(
                        marks = members.map { member -> member.mark },
                        onScreenId = members.firstOrNull { member -> member.kept == null }?.id,
                        bots = byId.flatMap { (id, bots) ->
                            BotProfile.displayOrder(bots.roster).map { bot -> bot.copy(dashboardId = id) }
                        },
                        statuses = keyed(BotsUiState::statuses),
                        waitingChatTitles = keyed(BotsUiState::waitingChatTitles),
                        pictures = keyed(BotsUiState::pictures),
                        moving = keyed(BotsUiState::moving),
                        asked = byId.firstNotNullOfOrNull { (id, bots) -> bots.asked?.copy(dashboardId = id) },
                        lastReplies = keyed(BotsUiState::lastReplies),
                        opening = byId.firstNotNullOfOrNull { (id, bots) -> bots.opening?.let { name -> "$id\u001F$name" } },
                        error = states.firstNotNullOfOrNull(BotsUiState::error),
                        notice = states.firstNotNullOfOrNull(BotsUiState::notice),
                        order = it.combined?.order ?: BotOrder(groupOrderStore?.load().orEmpty()),
                    ),
                )
            }
        }
    }

    override fun onCleared() {
        others.values.forEach { (_, bots) -> bots.viewModelScope.cancel() }
    }

    private var statusJob: kotlinx.coroutines.Job? = null
    private var pendingStatusRefresh: Boolean = false
    private var legacySnapshots: Map<String, BotWorkSnapshot> = emptyMap()
    private var liveChatRows: Map<String, List<BotLiveStatus.Row>> = emptyMap()
    private var roomsCache: List<GroupRoom> = emptyList()

    /**
     * Reads every shown bot's work, live sessions, talking rooms, and waits once (iOS
     * `refreshBotWork` + `BotPortraitStatus.of`). Reacts live to [BotWorkStore] and
     * [NeedsYouStore] updates without polling.
     *
     * If invoked while a status refresh is already in flight (for example when plugin capabilities
     * arrive mid-initial-refresh), queues exactly one follow-up pass once the active pass finishes.
     */
    fun refreshStatuses() {
        if (botWorkStore == null && workFeed == null && needsYouStore == null && connection.groupsApi() == null) return
        if (statusJob?.isActive == true) {
            pendingStatusRefresh = true
            return
        }
        // This dashboard's bots alone: the group's others are asked over their own connections.
        val bots = _state.value.roster.filterNot { it.isHiddenByMeta }.map { it.name }
        if (bots.isEmpty()) return
        pendingStatusRefresh = false
        statusJob = viewModelScope.launch {
            var shouldRerun = false
            try {
                val groups = connection.groupsApi()
                val rooms = try {
                    if (groups != null) groups.list() else emptyList()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                roomsCache = rooms
                talking = try {
                    if (groups != null && rooms.isNotEmpty()) {
                        BotLiveStatus.readTalking(groups, rooms, talking)
                    } else {
                        BotLiveStatus.Talking(emptySet(), emptyMap())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    talking
                }

                val workStore = botWorkStore
                val feed = workFeed
                val waitingStore = needsYouStore
                val waitingApi = if (waitingStore != null && connection.servesWaitingList) {
                    connection.needsYouApi()
                } else {
                    null
                }
                val servesWork = servesBotWorkstreamsProvider()

                val results = bots.map { name ->
                    async {
                        val legacySnapshot = if (workStore != null) {
                            if (servesWork) {
                                try {
                                    workStore.refresh(name)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // Keep cached/last snapshot on transient refresh errors.
                                }
                            }
                            null
                        } else if (feed != null && servesWork) {
                            try {
                                feed(name)?.let { BotWorkFeed.snapshot(it) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        } else {
                            null
                        }

                        if (waitingStore != null && waitingApi != null) {
                            try {
                                val waits = waitingApi.fetchWaiting(name)
                                if (waits != null) {
                                    val scopeId = dashboardIdProvider?.invoke() ?: waitingStore.currentDashboardId()
                                    waitingStore.apply(waits, profile = name, dashboardId = scopeId)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Keep last known waits on transient errors.
                            }
                        }

                        val rows = try {
                            connection.activeSessions(name)?.let { BotLiveStatus.rows(it) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        Triple(name, legacySnapshot, rows)
                    }
                }.map { it.await() }

                if (workStore == null) {
                    val updatedLegacy = HashMap<String, BotWorkSnapshot>()
                    for ((name, snap, _) in results) {
                        if (snap != null) updatedLegacy[name] = snap
                    }
                    legacySnapshots = updatedLegacy
                }
                val updatedRows = HashMap(liveChatRows)
                for ((name, _, rows) in results) {
                    if (rows != null) updatedRows[name] = rows else updatedRows.remove(name)
                }
                liveChatRows = updatedRows
                recomputeStatuses()
            } finally {
                statusJob = null
                if (pendingStatusRefresh && currentCoroutineContext().isActive) {
                    pendingStatusRefresh = false
                    shouldRerun = true
                }
            }
            if (shouldRerun) {
                refreshStatuses()
            }
        }
    }

    /** Current workstream snapshot for [profile] from [BotWorkStore] or legacy fallback. */
    fun workSnapshot(profile: String): BotWorkSnapshot? =
        botWorkStore?.snapshot(profile) ?: legacySnapshots[profile]

    /**
     * Resolves whether tapping [profile]'s portrait status pill should jump directly to a
     * waiting regular chat (`NeedsYouItem`) or open `BotOverviewSheet` (`null`), matching
     * iOS `BotPortraitCell.chatWaitThePillOpens` (`V2BotsHome.swift:1440-1446`).
     */
    fun chatWaitForPillTap(
        profile: String,
        status: BotPortraitStatus,
        servesBotWorkstreams: Boolean = servesBotWorkstreamsProvider(),
    ): NeedsYouItem? = BotsWorkstreamsLogic.chatWaitThePillOpens(
        profile = profile,
        status = status,
        snapshot = workSnapshot(profile),
        servesBotWorkstreams = servesBotWorkstreams,
        needsYouItems = needsYouStore?.items?.value.orEmpty(),
        liveRows = liveChatRows[profile],
    )

    private fun recomputeStatuses() {
        val bots = _state.value.roster.map { it.name }
        if (bots.isEmpty()) return
        val servesWork = servesBotWorkstreamsProvider()
        val waits = needsYouStore?.items?.value.orEmpty()
        val nextStatuses = LinkedHashMap<String, BotPortraitStatus>()
        val nextTitles = LinkedHashMap<String, String>()
        for (name in bots) {
            val snapshot = if (servesWork) workSnapshot(name) else null
            val chats = BotsWorkstreamsLogic.botLiveChats(
                profile = name,
                rows = liveChatRows[name],
                needsYouItems = waits,
                leavingOut = snapshot?.sessionIds.orEmpty(),
            )
            // While work waits, a tap opens the overview instead (chatWaitThePillOpens), so no chat is named.
            if (snapshot?.isOn != true || snapshot.needsYouCount == 0) {
                BotsWorkstreamsLogic.waitingRow(liveChatRows[name], snapshot?.sessionIds.orEmpty())
                    ?.title?.takeIf { it.isNotEmpty() }?.let { nextTitles[name] = it }
            }
            val talkingIn = BotLiveStatus.talkingRoomNames(name, roomsCache, talking.ids)
            val status = if (snapshot == null && chats == null && talkingIn.isEmpty()) {
                null
            } else {
                BotPortraitStatus.of(snapshot, talkingIn, chats)
            }
            if (status != null && status != BotPortraitStatus.Idle) {
                nextStatuses[name] = status
            }
        }
        _state.update { st ->
            if (st.statuses == nextStatuses && st.waitingChatTitles == nextTitles) st
            else st.copy(statuses = nextStatuses, waitingChatTitles = nextTitles)
        }
    }

    private var talking = BotLiveStatus.Talking(emptySet(), emptyMap())

    private var orderSyncJob: kotlinx.coroutines.Job? = null

    /** One sync of the order, a moment after the last change here; a failed one is tried again next time. */
    private fun scheduleOrderSync(delayMillis: Long = ORDER_SYNC_DELAY_MS) {
        val sync = orderSync ?: return
        orderSyncJob?.cancel()
        orderSyncJob = viewModelScope.launch {
            kotlinx.coroutines.delay(delayMillis)
            try {
                val result = sync.sync(_state.value.order.names, orderLedger?.load())
                // A move made while the request was out is not overwritten: it syncs on its own.
                result.adopt?.let { names ->
                    _state.update { it.copy(order = BotOrder(names)) }
                    orderStore?.save(names)
                }
                orderLedger?.save(result.synced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A host without the plugin's prefs route keeps the order on this device.
            }
        }
    }


    private val _state = MutableStateFlow(BotsUiState())
    val state: StateFlow<BotsUiState> = _state.asStateFlow()

    private val opener = BotChatOpener(
        object : BotChatGateway {
            override suspend fun find(profile: String): List<BotChatLookupRow>? =
                connection.findBotChatSession(profile)

            override suspend fun create(profile: String): String? = connection.createBotChat(profile)
        },
    )

    /** The pictures being fetched or fetched already, each with its revision; null when that wasn't known. */
    private val pictureRequested = HashMap<String, String?>()
    private val pictureJobs = HashMap<String, kotlinx.coroutines.Job>()
    private var rosterJob: kotlinx.coroutines.Job? = null

    /** Whether this Hermes injects the bot-to-bot protocol into every session itself. */
    private var serverInjectsProtocol = false

    init {
        orderStore?.let { store -> _state.update { it.copy(order = BotOrder(store.load())) } }
        categoryStore?.let { store ->
            _state.update { it.copy(categoryOrder = BotOrder(store.loadOrder()), folded = store.loadFolded()) }
        }
        // The saved roster shows at once; the live one replaces it once the socket opens.
        rosterDashboard()?.let { rosterCache?.loadBots(it) }?.let { saved ->
            _state.update { it.copy(roster = saved.bots, loading = false) }
            loadPictures(saved.bots)
        }
        // A saved sign-in's socket opens later: load again once it reopens.
        viewModelScope.launch { connection.reconnected.collect { reload() } }
        // A chat, the app coming back to the front or a picture that changed on the host brings a newer one.
        viewModelScope.launch {
            connection.botRosters.collect { snapshot ->
                val before = shownNames(_state.value.roster)
                _state.update { it.copy(roster = snapshot.bots, loading = false, loadFailed = false) }
                loadPictures(snapshot.bots)
                if (readsStatusesWithRoster && shownNames(snapshot.bots) != before) refreshStatuses()
            }
        }
        // React live to shared workstream snapshots, waiting items, and plugin capability updates.
        botWorkStore?.let { store ->
            viewModelScope.launch { store.state.collect { recomputeStatuses() } }
        }
        needsYouStore?.let { store ->
            viewModelScope.launch {
                var before = emptySet<String>()
                store.items.collect { items ->
                    recomputeStatuses()
                    // A wait that ended leaves the bots' chats as they were last read, still waiting: read them again.
                    val listed = items.mapTo(HashSet()) { it.id }
                    val ended = before.any { it !in listed }
                    before = listed
                    if (ended) refreshStatuses()
                }
            }
        }
        viewModelScope.launch {
            connection.pluginCapabilities.collect { if (readsStatusesWithRoster) refreshStatuses() else recomputeStatuses() }
        }
        group?.let { dashboards -> viewModelScope.launch { dashboards.collectLatest(::followGroup) } }
        reload()
    }

    /** Bots Home came up: the other dashboards' statuses are read once too. */
    fun refreshOtherStatuses() = others.values.forEach { (_, bots) -> bots.refreshStatuses() }

    /** A pull on Bots Home: this dashboard's bots and the group's, each over its own connection, every picture included. */
    fun refresh() {
        reload(everyPicture = true)
        refreshStatuses()
        others.values.forEach { (_, bots) -> bots.refresh() }
    }

    /** Reads the bots' names and pictures again while Bots Home shows, unless a read is out already. */
    fun recheckRoster() {
        others.values.forEach { (_, bots) -> bots.recheckRoster() }
        if (rosterJob?.isActive == true || connection.state.value != SocketState.Open) return
        rosterJob = viewModelScope.launch {
            try {
                connection.botRoster() // shown from `botRosters`
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // What shows stays.
            }
        }
    }

    fun reload(everyPicture: Boolean = false) {
        if (connection.state.value != SocketState.Open) {
            // Say it is loading until the socket opens; `reconnected` loads then.
            return
        }
        rosterJob = viewModelScope.launch {
            _state.update { it.copy(loading = it.roster.isEmpty(), loadFailed = false) }
            try {
                val snapshot = connection.botRoster()
                _state.update {
                    if (snapshot == null) it.copy(loading = false, loadFailed = true)
                    else it.copy(roster = snapshot.bots, loading = false, unsupported = false)
                }
                if (snapshot != null) {
                    rosterDashboard()?.let { rosterCache?.saveBots(it, snapshot) }
                    serverInjectsProtocol = snapshot.supportsBotProtocol
                    loadPictures(snapshot.bots, again = everyPicture)
                    if (readsStatusesWithRoster) refreshStatuses() else recomputeStatuses()
                    scheduleOrderSync(delayMillis = 0)
                    scheduleCategorySync(delayMillis = 0)
                    onBotsIndexed?.invoke(snapshot.bots)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isSocketDown(e) && connection.state.value != SocketState.Open) {
                    _state.update { it.copy(loading = it.roster.isEmpty(), loadFailed = false, error = null) }
                    return@launch
                }
                // A gateway old enough to lack profiles.list has no Bot Mode.
                val missing = (e as? app.conduit.android.net.RpcError)?.code == -32601
                _state.update { it.copy(loading = false, loadFailed = !missing, unsupported = missing) }
            }
        }
    }

    fun setQuery(query: String) = _state.update { it.copy(query = query) }

    fun clearError() {
        _state.update { it.copy(error = null) }
        others.values.forEach { (_, bots) -> bots.clearError() }
    }

    /** Opens [bot]'s Bot Chat; [onOpen] gets the stored id and the bot's profile (its chat's state.db). */
    fun openChat(bot: BotProfile, onOpen: (String, String?) -> Unit) {
        if (actedElsewhere(bot) { openChat(it, onOpen) }) return
        if (_state.value.opening != null) return
        // Not connected yet: open the chat the roster names straight away, so a
        // message typed there waits and goes out once connected.
        val known = bot.canonicalSession?.let { it.resolvedId?.trim()?.ifEmpty { null } ?: it.id.trim().ifEmpty { null } }
        if (known != null && connection.state.value != SocketState.Open) return onOpen(known, bot.name)
        _state.update { it.copy(opening = bot.name, error = null) }
        viewModelScope.launch {
            val result = opener.open(bot)
            _state.update { it.copy(opening = null) }
            result.fold(
                onSuccess = { stored -> onOpen(stored, bot.name) },
                onFailure = { e -> _state.update { it.copy(error = dashboardErrorMessage(e)) } },
            )
        }
    }

    /**
     * Sends [bot]'s Ask field to its Bot Chat (iOS `askBotFromHome`): finds the chat, then
     * [BotsUiState.asked] has the screen open it. The words stay in the field until [takeAsked].
     */
    fun ask(bot: BotProfile) {
        if (actedElsewhere(bot) { ask(it) }) return
        if (askDrafts[bot.name].isNullOrBlank() || _state.value.opening != null) return
        val notSent = tr("Conduit couldn't confirm that chat on Hermes, so nothing was sent. Try again.")
        if (connection.state.value != SocketState.Open) return _state.update { it.copy(error = notSent) }
        val dashboard = rosterDashboard()
        _state.update { it.copy(opening = bot.name, error = null) }
        askJob = viewModelScope.launch {
            val stored = opener.open(bot).getOrNull()?.takeIf { rosterDashboard() == dashboard }
            _state.update {
                if (stored == null) it.copy(opening = null, error = notSent) else it.copy(asked = AskedChat(bot.name, stored))
            }
        }
    }

    /** The chat an Ask found, once: its words leave the field for that chat as the screen opens it. */
    fun takeAsked(): AskedChat? {
        val asked = _state.value.asked
            ?: return others.firstNotNullOfOrNull { (id, other) -> other.second.takeAsked()?.copy(dashboardId = id) }
        _state.update { it.copy(asked = null, opening = null) }
        askDrafts.remove(asked.profile)?.let { sendToChat(asked.stored, it.trim()) }
        return asked
    }

    /** The person left before the chat was found: nothing is sent and the words stay in the field. */
    fun cancelAsk() {
        others.values.forEach { (_, bots) -> bots.cancelAsk() }
        if (askJob?.isActive != true && _state.value.asked == null) return
        askJob?.cancel()
        _state.update { it.copy(asked = null, opening = null) }
    }

    /** Reads [bot]'s last reply again. One already shown stays when the read fails or finds none. */
    suspend fun refreshLastReply(bot: BotProfile) {
        if (bot.dashboardId != null) {
            others[bot.dashboardId]?.second?.refreshLastReply(bot.copy(dashboardId = null))
            return
        }
        val chat = bot.canonicalSession ?: return
        val reply = lastReply(chat.resolvedId?.ifEmpty { null } ?: chat.id, bot.name) ?: return
        _state.update { it.copy(lastReplies = it.lastReplies + (chat.id to reply)) }
    }

    // --- pictures (iOS `loadBotAvatarIfNeeded`) ---

    /** Reads the pictures of the bots that have one and aren't read yet, or whose picture changed; [again] reads each. */
    private fun loadPictures(bots: List<BotProfile>, again: Boolean = false) {
        for (bot in bots) {
            if (!bot.hasAvatar) {
                // A picture removed elsewhere stops showing, on disk too.
                pictureJobs.remove(bot.name)?.cancel()
                pictureRequested -= bot.name
                dropPicture(bot.name)
                pictureStore?.let { store ->
                    viewModelScope.launch(Dispatchers.IO) { store.remove(bot.name) }
                }
                continue
            }
            val revision = bot.pictureRevision
            if (bot.name in pictureRequested && !again) {
                val seen = pictureRequested[bot.name]
                if (revision == null || revision == seen) continue
                if (seen == null && pictureStore == null) {
                    // Read from the host this run, so it is the picture the first revision names.
                    pictureRequested[bot.name] = revision
                    continue
                }
            }
            pictureRequested[bot.name] = revision
            fetchPicture(bot.name, revision, forceRefresh = again)
        }
    }

    /** [replaced]: the person just gave the bot a new picture here, so the stored one must not come back. */
    private fun fetchPicture(name: String, revision: String?, forceRefresh: Boolean = false, replaced: Boolean = false) {
        // An older picture must not arrive after the newer one.
        pictureJobs.remove(name)?.cancel()
        pictureJobs[name] = viewModelScope.launch {
            val store = pictureStore
            val bytes = if (store == null) {
                try {
                    connection.botAvatar(name)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            } else {
                // Dropped first, so a failed re-read can never resurrect
                // the old picture from disk.
                if (replaced) withContext(Dispatchers.IO) { store.remove(name) }
                store.resolve(
                    name,
                    fetch = { connection.botAvatar(name) },
                    scope = viewModelScope,
                    forceRefresh = forceRefresh || replaced,
                    revision = revision,
                    onRefreshed = { fresh -> publishPicture(name, fresh) },
                )
            }
            val shown = bytes != null && publishPicture(name, bytes)
            val outdated = withContext(Dispatchers.IO) { pictureStore?.isOutdated(name, revision) == true }
            if (!shown || outdated) {
                // Read again with the next roster.
                pictureRequested.remove(name)
            }
        }
    }

    /** Decodes [bytes] as [name]'s picture and shows it; false when they are not a picture. */
    private fun publishPicture(name: String, bytes: ByteArray): Boolean {
        val bitmap = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return false
        val moves = AnimatedPicture.parse(bytes)?.isAnimated == true
        _state.update {
            it.copy(
                pictures = it.pictures + (name to bitmap),
                moving = if (moves) it.moving + (name to bytes) else it.moving - name,
            )
        }
        return true
    }

    private fun dropPicture(name: String) {
        if (name !in _state.value.pictures) return
        _state.update { it.copy(pictures = it.pictures - name, moving = it.moving - name) }
    }

    /** Reads [name]'s picture again after the person changed it. */
    fun reloadPicture(name: String) {
        pictureRequested[name] = null
        fetchPicture(name, revision = null, replaced = true)
    }

    // --- order (iOS `AppState+BotOrder`) ---

    /** A portrait dropped before [target] (null: at the end), among the bots [shown], all by [BotsUiState.orderKey]. */
    fun moveBot(moved: String, before: String?, shown: List<String>) {
        val combined = _state.value.combined ?: return setOrder(_state.value.order.moving(moved, before, shown))
        val order = combined.order.moving(moved, before, shown)
        _state.update { it.copy(combined = it.combined?.copy(order = order)) }
        groupOrderStore?.save(order.names)
    }

    /** Moves [name] one place earlier (-1) or later (+1) among [shown]: Reorder Bots' steps. */
    fun stepBot(name: String, delta: Int, shown: List<String>) {
        val at = shown.indexOf(name)
        if (at < 0) return
        val to = at + delta
        if (to !in shown.indices) return
        // Moving before the one it passes, or before the one after it, or to the end.
        val before = if (delta < 0) shown[to] else shown.getOrNull(to + 1)
        moveBot(name, before, shown)
    }

    private fun setOrder(order: BotOrder) {
        _state.update { it.copy(order = order) }
        orderStore?.save(order.names)
        scheduleOrderSync()
    }

    // --- category headings (iOS `AppState+BotCategories`, `BotCategoryHeading`) ---

    private var categorySyncJob: kotlinx.coroutines.Job? = null

    private fun scheduleCategorySync(delayMillis: Long = ORDER_SYNC_DELAY_MS) {
        val sync = categorySync ?: return
        categorySyncJob?.cancel()
        categorySyncJob = viewModelScope.launch {
            kotlinx.coroutines.delay(delayMillis)
            try {
                val result = sync.sync(_state.value.categoryOrder.names, categoryLedger?.load())
                result.adopt?.let { names ->
                    _state.update { it.copy(categoryOrder = BotOrder(names)) }
                    categoryStore?.saveOrder(names)
                }
                categoryLedger?.save(result.synced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A host without the plugin's prefs route keeps the headings' order on this device.
            }
        }
    }

    private fun setCategoryOrder(order: BotOrder) {
        if (order == _state.value.categoryOrder) return
        _state.update { it.copy(categoryOrder = order) }
        categoryStore?.saveOrder(order.names)
        scheduleCategorySync()
    }

    /** A heading moved one place ([step] -1 or 1) among the shown ones. */
    fun moveCategory(name: String, step: Int) {
        val shown = BotCategoryOps.names(_state.value.sections)
        setCategoryOrder(BotCategoryOps.moving(_state.value.categoryOrder, name, step, shown))
    }

    /** Folds or unfolds a heading (by its section id). */
    fun toggleFold(sectionId: String) {
        val folded = BotCategoryOps.toggled(_state.value.folded, sectionId)
        _state.update { it.copy(folded = folded) }
        categoryStore?.saveFolded(folded)
    }

    /** Renames a category on every bot it holds, keeping its place and its fold. */
    fun renameCategory(old: String, to: String) {
        val new = BotCategories.clean(to) ?: return
        if (new == old) return
        setCategoryOrder(BotCategoryOps.renaming(_state.value.categoryOrder, old, new))
        val folded = BotCategoryOps.refolding(_state.value.folded, old, new)
        _state.update { it.copy(folded = folded) }
        categoryStore?.saveFolded(folded)
        refile(old, new)
    }

    /** Files every bot under [old] under [to] instead (null: takes them out), on each dashboard that has some. */
    private fun refile(old: String, to: String?) {
        manage { manager ->
            manager.refile(old, to, _state.value.roster)?.let { message -> _state.update { it.copy(error = message) } }
        }
        others.values.forEach { (_, bots) -> bots.refile(old, to) }
    }

    /** Deletes a category: its bots go back to Other; nothing else changes. */
    fun deleteCategory(name: String) = refile(name, null)

    /** Files [bot] under [name] (null: takes it out of its category). */
    fun fileBot(bot: BotProfile, name: String?) {
        if (actedElsewhere(bot) { fileBot(it, name) }) return
        manage { manager ->
            manager.fileUnder(bot, name, _state.value.roster)?.let { message -> _state.update { it.copy(error = message) } }
        }
    }

    /** The categories a bot can be filed under, in the headings' order. */
    fun categoryNames(): List<String> = BotCategoryOps.names(BotCategories.sections(_state.value.visible, _state.value.categoryOrder) { it.category?.name })

    // --- management (iOS `AppState+BotMode`) ---

    fun showNotice(message: String) = _state.update { it.copy(notice = message) }

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
        others.values.forEach { (_, bots) -> bots.clearNotice() }
    }

    private suspend fun afterWrite() {
        // The roster read again so what was written shows.
        try {
            connection.botRoster()?.let { snapshot ->
                _state.update { it.copy(roster = snapshot.bots) }
                loadPictures(snapshot.bots)
                onBotsIndexed?.invoke(snapshot.bots)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The next reload brings it.
        }
    }

    fun setPinned(bot: BotProfile, pinned: Boolean) {
        if (actedElsewhere(bot) { setPinned(it, pinned) }) return
        manage { manager ->
            manager.setPinned(bot, pinned)?.let { message -> _state.update { it.copy(error = message) } }
        }
    }

    fun setHidden(bot: BotProfile, hidden: Boolean) {
        if (actedElsewhere(bot) { setHidden(it, hidden) }) return
        manage { manager ->
            manager.setHidden(bot, hidden)?.let { message -> _state.update { it.copy(error = message) } }
        }
    }

    fun duplicate(bot: BotProfile) {
        if (actedElsewhere(bot) { duplicate(it) }) return
        manage { manager ->
            val taken = _state.value.roster.map { it.name }
            val message = manager.duplicate(bot, taken)
            _state.update { it.copy(notice = message) }
        }
    }

    fun canDelete(bot: BotProfile): Boolean =
        if (bot.dashboardId != null) others[bot.dashboardId]?.second?.canDelete(bot.copy(dashboardId = null)) == true
        else connection.botManager()?.canDelete(bot, connection.savedCredentials()?.profile ?: "default") ?: false

    fun delete(bot: BotProfile) {
        if (actedElsewhere(bot) { delete(it) }) return
        manage { manager ->
            val message = manager.delete(bot, connection.savedCredentials()?.profile ?: "default")
            if (message != null) _state.update { it.copy(error = message) }
            else {
                onBotDeleted(bot.name)
                dropPicture(bot.name)
                pictureStore?.let { store -> withContext(Dispatchers.IO) { store.remove(bot.name) } }
            }
        }
    }

    private fun manage(block: suspend (BotManager) -> Unit) {
        val manager = connection.botManager() ?: run {
            _state.update { it.copy(error = tr("Connect to Hermes to manage bots.")) }
            return
        }
        viewModelScope.launch {
            try {
                block(manager)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = dashboardErrorMessage(e)) }
            }
            afterWrite()
        }
    }

    /** `profiles.describe` for the editor; null when it can't be read. */
    suspend fun describe(bot: BotProfile): BotProfileDetails? = try {
        connection.botManager()?.describe(bot.name)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** A new bot's Start From capabilities read from [profile]; null when they can't be read. */
    suspend fun capabilitiesOf(profile: String) = describe(profileName = profile)?.capabilities

    private suspend fun describe(profileName: String): BotProfileDetails? = try {
        connection.botManager()?.describe(profileName)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Creates a bot (iOS `createBot`). */
    suspend fun create(draft: BotEditorDraft): BotSaveResult {
        val manager = connection.botManager() ?: return BotSaveResult.Failed(tr("Connect to Hermes to manage bots."))
        val roster = _state.value.roster
        val profiles = try { connection.profiles() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
        val result = manager.createBot(draft, roster, profiles, serverInjectsProtocol)
        if (result is BotSaveResult.Saved) {
            afterWrite()
            // The bot's name is its slug: its picture (if any) is read for the tile.
            val slug = app.conduit.android.data.BotProfileSlug.slug(draft.name)
            if (draft.newAvatarPng != null) reloadPicture(slug)
        }
        return result
    }

    /** Saves an edit (iOS `updateBot`). */
    suspend fun update(bot: BotProfile, draft: BotEditorDraft, loaded: BotProfileDetails?): BotSaveResult {
        val manager = connection.botManager() ?: return BotSaveResult.Failed(tr("Connect to Hermes to manage bots."))
        val result = manager.updateBot(bot, draft, loaded)
        if (result is BotSaveResult.Saved) {
            if (draft.newAvatarPng != null) reloadPicture(bot.name)
            if (draft.removesAvatar && draft.newAvatarPng == null) {
                pictureRequested.remove(bot.name)
                dropPicture(bot.name)
                pictureStore?.let { store -> withContext(Dispatchers.IO) { store.remove(bot.name) } }
            }
            afterWrite()
        }
        return result
    }

    /** Confirms a model pin the gateway asked about. */
    suspend fun confirmModel(bot: BotProfile, provider: String, model: String): BotSaveResult {
        val manager = connection.botManager() ?: return BotSaveResult.Failed(tr("Connect to Hermes to manage bots."))
        val result = manager.saveModel(bot.name, provider, model, confirmed = true)
        afterWrite()
        return result
    }
}

private const val ORDER_SYNC_DELAY_MS = 2_000L

/** Remembers the order as of the last sync with the host. */
class DeviceBotOrderLedger(context: android.content.Context) : BotOrderSyncLedger {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_device", android.content.Context.MODE_PRIVATE)
    override fun load(): String? = prefs.getString(KEY, null)
    override fun save(value: String?) {
        prefs.edit().apply { if (value == null) remove(KEY) else putString(KEY, value) }.apply()
    }

    private companion object {
        const val KEY = "conduit.bots.order.synced"
    }
}

/** The bots' order kept on this device (iOS keeps it as the synced `bots.order`). */
class DeviceBotOrderStore(context: android.content.Context, private val key: String = KEY) : BotOrderStore {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_device", android.content.Context.MODE_PRIVATE)

    override fun load(): List<String> =
        prefs.getString(key, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    override fun save(names: List<String>) {
        prefs.edit().putString(key, names.joinToString("\n")).apply()
    }

    companion object {
        private const val KEY = "conduit.bots.order"

        /** The combined group's order, by dashboard and bot. */
        const val COMBINED_KEY = "conduit.bots.order.combined"
    }
}

/** The headings' order and folds kept on this device (iOS keeps the order as the synced `bots.categories`). */
class DeviceBotCategoryStore(context: android.content.Context) : BotCategoryStore {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_device", android.content.Context.MODE_PRIVATE)

    override fun loadOrder(): List<String> =
        prefs.getString(ORDER, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    override fun saveOrder(names: List<String>) {
        prefs.edit().putString(ORDER, names.joinToString("\n")).apply()
    }

    override fun loadFolded(): Set<String> =
        prefs.getString(FOLDED, null)?.split('\n')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    override fun saveFolded(keys: Set<String>) {
        prefs.edit().putString(FOLDED, keys.joinToString("\n")).apply()
    }

    private companion object {
        const val ORDER = "conduit.botCategoryOrder"
        const val FOLDED = "conduit.botCategories.folded"
    }
}

/** Remembers the headings' order as of the last sync with the host. */
class DeviceBotCategoryLedger(context: android.content.Context) : BotOrderSyncLedger {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_device", android.content.Context.MODE_PRIVATE)
    override fun load(): String? = prefs.getString(KEY, null)
    override fun save(value: String?) {
        prefs.edit().apply { if (value == null) remove(KEY) else putString(KEY, value) }.apply()
    }

    private companion object {
        const val KEY = "conduit.bots.categories.synced"
    }
}

/**
 * Snapshot ready-count observation key for finish-ripple detection
 * (iOS `BotPortraitCell.ReadyCount`, `V2BotsHome.swift:1829-1839`).
 */
data class BotReadyCountSample(
    val dashboardKey: String?,
    val count: Int?,
    val isKept: Boolean,
) {
    companion object {
        fun of(dashboardKey: String?, snapshot: BotWorkSnapshot?): BotReadyCountSample =
            BotReadyCountSample(
                dashboardKey = dashboardKey,
                count = snapshot?.readyCount,
                isKept = snapshot?.isKept ?: false,
            )
    }
}

/**
 * Pure finish-ripple detection and animation geometry matching iOS `BotPortraitCell` +
 * `BotPortraitMotion` (`V2BotsHome.swift:1561-1565, 2657-2658, 2743-2752`).
 */
object BotFinishRipple {
    /** Expanding green ring ripple duration (iOS `BotPortraitMotion.ripple = 1.2s`). */
    const val RIPPLE_DURATION_MS: Long = 1_200L

    /** Green corner checkmark visibility duration (iOS `BotPortraitMotion.finishShown = 1600ms`). */
    const val BADGE_DURATION_MS: Long = 1_600L

    /**
     * Returns true iff [next] is a live ready-count increase over [previous] on the same
     * dashboard. Cold-start disk-cache hydration (`previous.isKept == true`), dashboard
     * switches, initial mounts, and equal/decreased counts never fire a ripple.
     */
    fun shouldRipple(previous: BotReadyCountSample?, next: BotReadyCountSample): Boolean {
        if (previous == null) return false
        if (previous.dashboardKey != next.dashboardKey) return false
        if (previous.isKept || next.isKept) return false
        val was = previous.count ?: return false
        val now = next.count ?: return false
        return now > was
    }

    /** Returns `(scale, alpha)` for the expanding ring at [elapsedMs] after completion. */
    fun rippleFrame(elapsedMs: Long): Pair<Float, Float> {
        val progress = (elapsedMs.toFloat() / RIPPLE_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        val scale = 1f + 0.9f * progress
        val alpha = 0.9f * (1f - progress)
        return scale to alpha
    }
}

/** Resolved navigation action when the user taps a [NeedsYouItem] row. */
sealed interface NeedsYouTapAction {
    data class OpenGroupRoom(val roomId: String) : NeedsYouTapAction
    data class OpenChat(
        val sessionId: String,
        val profile: String,
        /** False for workstream waits and asked-questions: open chat directly without scrolling to a card. */
        val revealsCard: Boolean,
        val isWorkstream: Boolean,
    ) : NeedsYouTapAction
}

/** What waits on the user in a lone bot's chats, rooms and work. */
data class BotWaits(
    /** The newest one the host listed; null when only the bot's status says something waits. */
    val newest: NeedsYouItem?,
    val count: Int,
    /** Whether the waiting list has them all. */
    val allListed: Boolean,
)

/**
 * Pure Bots Home & Needs You workstreams coordination logic ported from iOS
 * `AppState+LiveStatusEveryProfile.swift`, `V2BotsHome.swift`, and `AppState+NeedsYou.swift`.
 */
object BotsWorkstreamsLogic {

    /**
     * Merges profile-scoped `session.active_list` rows with [NeedsYouStore] items for [profile],
     * excluding workstream sessions in [leavingOut] and asked-questions (`asked != null`, which
     * `BotWorkSnapshot.needsYouCount` already counts).
     */
    fun botLiveChats(
        profile: String,
        rows: List<BotLiveStatus.Row>?,
        needsYouItems: List<NeedsYouItem>,
        leavingOut: Set<String> = emptySet(),
    ): BotLiveChats? {
        val waits = needsYouItems.count { item ->
            item.roomId == null &&
                item.asked == null &&
                item.profile.equals(profile, ignoreCase = true) &&
                item.sessionIds.none { it in leavingOut }
        }
        val fromRegistry = rows?.let { BotLiveStatus.chats(it, leavingOut) }
        if (fromRegistry == null) {
            return if (waits > 0) BotLiveChats(waiting = waits, working = 0) else null
        }
        return fromRegistry.copy(waiting = maxOf(fromRegistry.waiting, waits))
    }

    /**
     * Returns the newest regular-chat wait for [profile] (iOS `AppState.newestBotChatWait`):
     * prefers [needsYouItems] (sorted newest-first), falling back to a profile-scoped
     * `session.active_list` row whose status is `"waiting"`.
     */
    fun newestBotChatWait(
        profile: String,
        needsYouItems: List<NeedsYouItem>,
        liveRows: List<BotLiveStatus.Row>? = null,
        leavingOut: Set<String> = emptySet(),
    ): NeedsYouItem? {
        needsYouItems.firstOrNull { item ->
            item.roomId == null &&
                item.asked == null &&
                item.profile.equals(profile, ignoreCase = true) &&
                item.sessionIds.none { it in leavingOut }
        }?.let { return it }

        val row = waitingRow(liveRows, leavingOut) ?: return null
        val openId = row.storedId.ifEmpty { row.runtimeId }
        return NeedsYouItem(
            waitId = "registry:$openId",
            profile = profile,
            kind = NeedsYouKind.APPROVAL,
            sessionIds = listOf(openId),
        )
    }

    /**
     * The `session.active_list` row of the chat [newestBotChatWait] opens when the waiting list has
     * none; null when no row waits, or the rows can't be told to be one profile's.
     */
    fun waitingRow(liveRows: List<BotLiveStatus.Row>?, leavingOut: Set<String> = emptySet()): BotLiveStatus.Row? {
        if (liveRows == null || !liveRows.all { it.profileScoped }) return null
        return liveRows.lastOrNull { row ->
            row.status == "waiting" && row.ids.isNotEmpty() && row.ids.none { it in leavingOut }
        }
    }

    /**
     * Determines what tapping a portrait status pill opens (iOS `BotPortraitCell.chatWaitThePillOpens`):
     * returns a regular chat [NeedsYouItem] iff [status] is [BotPortraitStatus.NeedsYou] and the bot
     * has zero workstream waits (`work.needsYouCount == 0`); otherwise returns null so the caller
     * opens `BotOverviewSheet`.
     */
    fun chatWaitThePillOpens(
        profile: String,
        status: BotPortraitStatus,
        snapshot: BotWorkSnapshot?,
        servesBotWorkstreams: Boolean,
        needsYouItems: List<NeedsYouItem>,
        liveRows: List<BotLiveStatus.Row>? = null,
    ): NeedsYouItem? {
        if (status !is BotPortraitStatus.NeedsYou) return null
        val activeSnapshot = if (servesBotWorkstreams) snapshot else null
        val workNeedsYou = if (activeSnapshot?.isOn == true) activeSnapshot.needsYouCount else 0
        if (workNeedsYou > 0) return null
        return newestBotChatWait(
            profile = profile,
            needsYouItems = needsYouItems,
            liveRows = liveRows,
            leavingOut = activeSnapshot?.sessionIds.orEmpty(),
        )
    }

    /**
     * Resolves a tap on a [NeedsYouItem] row in `SessionsScreen`'s Needs You sheet:
     * - Group room waits open the group room.
     * - Workstream & asked-question rows carry `revealsCard == false` so the target chat opens
     *   directly without attempting to scroll to an inline approval card.
     */
    fun resolveNeedsYouTap(item: NeedsYouItem): NeedsYouTapAction? {
        item.roomId?.takeIf { it.isNotBlank() }?.let { roomId ->
            return NeedsYouTapAction.OpenGroupRoom(roomId)
        }
        val sessionId = item.sessionIds.firstOrNull { it.isNotBlank() } ?: return null
        return NeedsYouTapAction.OpenChat(
            sessionId = sessionId,
            profile = item.profile,
            revealsCard = item.revealsCard,
            isWorkstream = item.kind == NeedsYouKind.WORKSTREAM,
        )
    }

    /** The waits behind a lone bot's Needs You row; null when nothing waits. */
    fun waits(profile: String, needsYouItems: List<NeedsYouItem>, status: BotPortraitStatus?): BotWaits? {
        val listed = needsYouItems.filter { it.profile.equals(profile, ignoreCase = true) }
        // The status leaves rooms out, and counts waits an older plugin doesn't list.
        val inRooms = listed.count { it.roomId != null }
        val count = inRooms + maxOf(listed.size - inRooms, (status as? BotPortraitStatus.NeedsYou)?.count ?: 0)
        return if (count == 0) null else BotWaits(listed.firstOrNull(), count, allListed = listed.size == count)
    }

    /** Waiting count for [profile] on a profile chip without double-counting work + store waits. */
    fun waitingCountForProfile(
        profile: String,
        botStatuses: Map<String, BotPortraitStatus>,
        needsYouItems: List<NeedsYouItem>,
    ): Int {
        val statusCount = botStatuses.entries
            .firstOrNull { it.key.equals(profile, ignoreCase = true) }
            ?.value
            ?.let { (it as? BotPortraitStatus.NeedsYou)?.count }
            ?: 0
        val storeCount = needsYouItems.count { it.profile.equals(profile, ignoreCase = true) }
        return maxOf(statusCount, storeCount)
    }

    /** Bots whose status says `NeedsYou` but have no explicit item in [needsYouItems]. */
    fun uncoveredNeedsYouBots(
        needsYouItems: List<NeedsYouItem>,
        botStatuses: Map<String, BotPortraitStatus>,
    ): List<Pair<String, Int>> {
        val coveredProfiles = needsYouItems.mapTo(HashSet()) { it.profile.lowercase() }
        return botStatuses.entries.mapNotNull { (profile, status) ->
            val count = (status as? BotPortraitStatus.NeedsYou)?.count ?: 0
            if (count > 0 && profile.lowercase() !in coveredProfiles) profile to count else null
        }
    }

    /** Aggregate Needs You badge count across [needsYouItems], uncovered bots, and unread chats. */
    fun totalNeedsYouCount(
        needsYouItems: List<NeedsYouItem>,
        botStatuses: Map<String, BotPortraitStatus>,
        unreadSessionsCount: Int,
    ): Int {
        val uncovered = uncoveredNeedsYouBots(needsYouItems, botStatuses).sumOf { it.second }
        return needsYouItems.size + uncovered + unreadSessionsCount
    }
}
