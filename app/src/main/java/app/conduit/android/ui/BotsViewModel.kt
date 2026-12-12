package app.conduit.android.ui

import app.conduit.android.data.tr
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.BotCategories
import app.conduit.android.data.BotLiveStatus
import app.conduit.android.data.BotCategoryOps
import app.conduit.android.data.BotCategoryStore
import app.conduit.android.data.BotCategorySection
import app.conduit.android.data.BotChatGateway
import app.conduit.android.data.BotChatOpener
import app.conduit.android.data.BotEditorDraft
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
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotProfile
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val error: String? = null,
    /** The order the person set by moving portraits; empty follows Hermes' (pinned, then newest activity). */
    val order: BotOrder = BotOrder(),
    /** Bot pictures read from `profiles.get_asset`, by profile name. */
    val pictures: Map<String, ImageBitmap> = emptyMap(),
    /** What each bot is doing now, by profile name; a bot with no entry is idle. */
    val statuses: Map<String, BotPortraitStatus> = emptyMap(),
    /** A sentence about the last management action (Made a copy, Could not update...). */
    val notice: String? = null,
    /** The order of the category headings the person set (synced as `bots.categories`). */
    val categoryOrder: BotOrder = BotOrder(),
    /** Folded headings by key, on this device only. */
    val folded: Set<String> = emptySet(),
) {
    /**
     * The bots Bots Home can draw: not hidden by their own settings, in the
     * person's order with pinned bots first, each group in that order (iOS
     * `AppState.orderedBots`).
     */
    val visible: List<BotProfile> get() {
        val arranged = order.arrange(BotProfile.displayOrder(roster.filter { !it.isHiddenByMeta })) { it.name }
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
) : ViewModel() {

    private var statusJob: kotlinx.coroutines.Job? = null

    /**
     * Reads every shown bot's work and sets its status pill (iOS
     * `refreshBotWork` + `BotPortraitStatus.of`). A bot whose read fails
     * (a host without the plugin's workstreams) keeps no pill.
     */
    fun refreshStatuses() {
        val feed = workFeed ?: return
        if (statusJob?.isActive == true) return
        val bots = _state.value.visible.map { it.name }
        if (bots.isEmpty()) return
        statusJob = viewModelScope.launch {
            // Rooms talking now (one groups.state each) and each bot's chats from its profile's live registry.
            val groups = connection.groupsApi()
            val rooms = try { if (groups != null) groups.list() else emptyList() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            talking = try {
                if (groups != null && rooms.isNotEmpty()) BotLiveStatus.readTalking(groups, rooms, talking) else BotLiveStatus.Talking(emptySet(), emptyMap())
            } catch (e: CancellationException) { throw e } catch (e: Exception) { talking }
            val results = bots.map { name ->
                async {
                    val snapshot = try {
                        feed(name)?.let { BotWorkFeed.snapshot(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    val chats = try {
                        connection.activeSessions(name)?.let { BotLiveStatus.chats(BotLiveStatus.rows(it), snapshot?.workstreamSessionIds.orEmpty()) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    val talkingIn = BotLiveStatus.talkingRoomNames(name, rooms, talking.ids)
                    // A bot the plugin can't read and nothing else says anything about keeps no pill.
                    val status = if (snapshot == null && chats == null && talkingIn.isEmpty()) null else BotPortraitStatus.of(snapshot, talkingIn, chats)
                    name to status
                }
            }.map { it.await() }
            _state.update { st ->
                st.copy(statuses = results.mapNotNull { (n, s) -> if (s == null || s == BotPortraitStatus.Idle) null else n to s }.toMap())
            }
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

    /** The pictures being fetched or fetched already for the roster's current `has_avatar` set. */
    private val pictureRequested = HashSet<String>()

    /** Whether this Hermes injects the bot-to-bot protocol into every session itself. */
    private var serverInjectsProtocol = false

    init {
        orderStore?.let { store -> _state.update { it.copy(order = BotOrder(store.load())) } }
        categoryStore?.let { store ->
            _state.update { it.copy(categoryOrder = BotOrder(store.loadOrder()), folded = store.loadFolded()) }
        }
        // A saved sign-in's socket opens later: load again once it reopens.
        viewModelScope.launch { connection.reconnected.collect { reload() } }
        reload()
    }

    fun reload() {
        if (connection.state.value != SocketState.Open) {
            // Say it is loading until the socket opens; `reconnected` loads then.
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(loading = it.roster.isEmpty(), loadFailed = false) }
            try {
                val snapshot = connection.botRoster()
                _state.update {
                    if (snapshot == null) it.copy(loading = false, loadFailed = true)
                    else it.copy(roster = snapshot.bots, loading = false, unsupported = false)
                }
                if (snapshot != null) {
                    serverInjectsProtocol = snapshot.supportsBotProtocol
                    loadPictures(snapshot.bots)
                    scheduleOrderSync(delayMillis = 0)
                    scheduleCategorySync(delayMillis = 0)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A gateway old enough to lack profiles.list has no Bot Mode.
                val missing = (e as? app.conduit.android.net.RpcError)?.code == -32601
                _state.update { it.copy(loading = false, loadFailed = !missing, unsupported = missing) }
            }
        }
    }

    fun setQuery(query: String) = _state.update { it.copy(query = query) }

    fun clearError() = _state.update { it.copy(error = null) }

    /** Opens [bot]'s Bot Chat; [onOpen] gets the stored id and the bot's profile (its chat's state.db). */
    fun openChat(bot: BotProfile, onOpen: (String, String?) -> Unit) {
        if (_state.value.opening != null) return
        _state.update { it.copy(opening = bot.name, error = null) }
        viewModelScope.launch {
            val result = opener.open(bot)
            _state.update { it.copy(opening = null) }
            result.fold(
                onSuccess = { stored -> onOpen(stored, bot.name) },
                onFailure = { e -> _state.update { it.copy(error = e.message ?: "Couldn't open the chat.") } },
            )
        }
    }

    // --- pictures (iOS `loadBotAvatarIfNeeded`) ---

    /** Reads the pictures of the bots that have one and aren't read yet. */
    private fun loadPictures(bots: List<BotProfile>) {
        for (bot in bots) {
            if (!bot.hasAvatar) {
                // A picture removed elsewhere stops showing, on disk too.
                if (pictureRequested.remove(bot.name)) _state.update { it.copy(pictures = it.pictures - bot.name) }
                pictureStore?.let { store ->
                    viewModelScope.launch(Dispatchers.IO) { store.remove(bot.name) }
                }
                continue
            }
            if (!pictureRequested.add(bot.name)) continue
            fetchPicture(bot.name)
        }
    }

    private fun fetchPicture(name: String, forceRefresh: Boolean = false) {
        viewModelScope.launch {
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
                // A forced read (the picker just uploaded a new picture)
                // drops the stored copy first, so a failed re-read can
                // never resurrect the old picture from disk.
                if (forceRefresh) withContext(Dispatchers.IO) { store.remove(name) }
                store.resolve(
                    name,
                    fetch = { connection.botAvatar(name) },
                    scope = viewModelScope,
                    forceRefresh = forceRefresh,
                    onRefreshed = { fresh -> publishPicture(name, fresh) },
                )
            }
            val shown = bytes != null && publishPicture(name, bytes)
            if (!shown) {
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
        _state.update { it.copy(pictures = it.pictures + (name to bitmap)) }
        return true
    }

    /** Reads [name]'s picture again after the person changed it. */
    fun reloadPicture(name: String) {
        pictureRequested.add(name)
        fetchPicture(name, forceRefresh = true)
    }

    // --- order (iOS `AppState+BotOrder`) ---

    /** A portrait dropped before [target] (null: at the end), among the bots [shown]. */
    fun moveBot(moved: String, before: String?, shown: List<String>) = setOrder(_state.value.order.moving(moved, before, shown))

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
        manage { manager ->
            manager.refile(old, new, _state.value.roster)?.let { message -> _state.update { it.copy(error = message) } }
        }
    }

    /** Deletes a category: its bots go back to Other; nothing else changes. */
    fun deleteCategory(name: String) = manage { manager ->
        manager.refile(name, null, _state.value.roster)?.let { message -> _state.update { it.copy(error = message) } }
    }

    /** Files [bot] under [name] (null: takes it out of its category). */
    fun fileBot(bot: BotProfile, name: String?) = manage { manager ->
        manager.fileUnder(bot, name, _state.value.roster)?.let { message -> _state.update { it.copy(error = message) } }
    }

    /** The categories a bot can be filed under, in the headings' order. */
    fun categoryNames(): List<String> = BotCategoryOps.names(BotCategories.sections(_state.value.visible, _state.value.categoryOrder) { it.category?.name })

    // --- management (iOS `AppState+BotMode`) ---

    fun showNotice(message: String) = _state.update { it.copy(notice = message) }

    fun clearNotice() = _state.update { it.copy(notice = null) }

    private suspend fun afterWrite() {
        // The roster read again so what was written shows.
        try {
            connection.botRoster()?.let { snapshot ->
                _state.update { it.copy(roster = snapshot.bots) }
                loadPictures(snapshot.bots)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The next reload brings it.
        }
    }

    fun setPinned(bot: BotProfile, pinned: Boolean) = manage { manager ->
        manager.setPinned(bot, pinned)?.let { message -> _state.update { it.copy(error = message) } }
    }

    fun setHidden(bot: BotProfile, hidden: Boolean) = manage { manager ->
        manager.setHidden(bot, hidden)?.let { message -> _state.update { it.copy(error = message) } }
    }

    fun duplicate(bot: BotProfile) = manage { manager ->
        val taken = _state.value.roster.map { it.name }
        val message = manager.duplicate(bot, taken)
        _state.update { it.copy(notice = message) }
    }

    fun canDelete(bot: BotProfile): Boolean =
        connection.botManager()?.canDelete(bot, connection.savedCredentials()?.profile ?: "default") ?: false

    fun delete(bot: BotProfile) = manage { manager ->
        val message = manager.delete(bot, connection.savedCredentials()?.profile ?: "default")
        if (message != null) _state.update { it.copy(error = message) }
        else {
            _state.update { it.copy(pictures = it.pictures - bot.name) }
            pictureStore?.let { store -> withContext(Dispatchers.IO) { store.remove(bot.name) } }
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
                _state.update { it.copy(error = e.message ?: "Couldn't update the bot.") }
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
                _state.update { it.copy(pictures = it.pictures - bot.name) }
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
class DeviceBotOrderStore(context: android.content.Context) : BotOrderStore {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_device", android.content.Context.MODE_PRIVATE)

    override fun load(): List<String> =
        prefs.getString(KEY, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    override fun save(names: List<String>) {
        prefs.edit().putString(KEY, names.joinToString("\n")).apply()
    }

    private companion object {
        const val KEY = "conduit.bots.order"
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
