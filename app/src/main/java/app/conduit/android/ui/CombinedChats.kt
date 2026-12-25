package app.conduit.android.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.PulseFeedPage
import app.conduit.android.data.SessionManagement
import app.conduit.android.data.SessionSource
import app.conduit.android.data.SessionsFilter
import app.conduit.android.data.chatSource
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.SocketState
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.SessionSummary
import app.conduit.android.proto.StreamEvent
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** One chat in Chats > All: the dashboard it lives on, its profile there, and its marks. */
data class CombinedChat(
    val mark: DashboardMark,
    val profile: String,
    val session: SessionSummary,
    val done: Boolean = false,
) {
    val key: String get() = "${mark.dashboardId}|$profile|${session.id}"
}

data class CombinedChatsState(
    val chats: List<CombinedChat> = emptyList(),
    /** Chats already in [chats] for another dashboard: one Hermes saved twice, or a copy of one. */
    val copies: List<CombinedChat> = emptyList(),
    val refreshing: Boolean = false,
    /** False until one dashboard has answered. */
    val loaded: Boolean = false,
    val error: String? = null,
) {
    /** The sources the filter menu offers in All. */
    val listedSources: Set<SessionSource> get() = (chats + copies).mapTo(HashSet()) { it.session.chatSource }

    /**
     * The chats a filter and search leave: each once, or all of [dashboardId]'s when one is picked. Chosen [sources]
     * list their chats alone, a copy too when only it has the source; else each chat follows what Show in Chats leaves
     * out on its own dashboard and profile ([hiddenOf]), except a pinned one or one searched for (iOS `chatListHides`).
     */
    internal fun shown(
        filter: SessionsFilter,
        local: LocalChatFilter,
        query: String,
        dashboardId: String? = null,
        sources: Set<SessionSource> = emptySet(),
        hiddenOf: (CombinedChat) -> Set<SessionSource> = { emptySet() },
    ): List<CombinedChat> = when (dashboardId) {
        null -> if (sources.isEmpty()) chats else (chats + copies).filter { it.session.chatSource in sources }
            .distinctBy { it.profile to it.session.id }.sortedByDescending { it.session.updatedAt ?: 0.0 }
        else -> (chats + copies).filter { it.mark.dashboardId == dashboardId }.sortedByDescending { it.session.updatedAt ?: 0.0 }
    }.filter { chat ->
        val session = chat.session
        val progressOk = when (filter) {
            SessionsFilter.All -> true
            SessionsFilter.InProgress -> !chat.done
            SessionsFilter.Done -> chat.done
            // Scheduled runs are listed per profile; picking the filter leaves All.
            SessionsFilter.Scheduled -> false
        }
        val localOk = when (local) {
            LocalChatFilter.None -> true
            LocalChatFilter.Pinned -> session.pinned
            LocalChatFilter.Unread -> session.unread == true
        }
        val sourceOk = if (sources.isNotEmpty()) session.chatSource in sources
        else session.pinned || query.isNotBlank() || session.chatSource !in hiddenOf(chat)
        progressOk && localOk && sourceOk && (
            query.isBlank() || listOf(session.title, session.preview.orEmpty(), chat.profile, chat.mark.name)
                .any { it.contains(query, ignoreCase = true) }
            )
    }
}

/**
 * Chats > All in a combined group (iOS stage 4b): every profile's newest chats on every combined
 * dashboard in one list. Each profile shows as it answers, so one that is slow or down keeps what it
 * showed and holds nothing up, and a change goes to the chat's own dashboard and profile.
 */
@OptIn(FlowPreview::class)
class CombinedChatsViewModel(
    private val group: StateFlow<List<CombinedDashboard>>,
    /** A dashboard's bots' work: its unlisted workstream chats belong to the Work panel. */
    private val workOf: (CombinedDashboard) -> BotWorkStore? = { it.kept?.botWork },
    /** A chat was marked Done, or archived or deleted ([gone]). */
    private val onCleared: (member: CombinedDashboard, chat: CombinedChat, gone: Boolean) -> Unit = { _, _, _ -> },
    /** A change went through, so other lists with the chat are out of date; [gone]: it was archived or deleted. */
    private val onChanged: (member: CombinedDashboard, chat: CombinedChat, gone: Boolean) -> Unit = { _, _, _ -> },
    /** A chat was deleted for good; an archived one keeps its category. */
    private val onDeleted: (CombinedChat) -> Unit = {},
) : ViewModel() {
    private val _state = MutableStateFlow(CombinedChatsState())
    val state: StateFlow<CombinedChatsState> = _state.asStateFlow()

    /** What a dashboard last answered, by profile; a read that fails leaves it. */
    private class Answers {
        val chats = LinkedHashMap<String, List<SessionSummary>>()
        val done = HashMap<String, Set<String>>()
        var pulse: PulseFeedPage? = null

        var reads = 0
        /** The last read whose chats are all in: an earlier one still on its way is out of date. */
        var finished = 0
        /** Raised when a change is through: a read begun before may not show it. */
        var changes = 0
    }

    private val answers = LinkedHashMap<String, Answers>()

    /** A change on its way to Hermes, shown over whatever is read meanwhile; null drops the row. */
    private class Edit(val key: String, val show: (CombinedChat) -> CombinedChat?)

    private val edits = mutableListOf<Edit>()

    init {
        viewModelScope.launch {
            group.collectLatest { members ->
                answers.keys.retainAll(members.mapTo(HashSet()) { it.id })
                publish()
                coroutineScope {
                    for (member in members) {
                        launch { read(member) }
                        launch { member.link.reconnected.collect { read(member) } }
                        launch {
                            member.link.events.filterIsInstance<StreamEvent.SessionsChanged>()
                                .debounce(CHANGE_DEBOUNCE_MS)
                                .collect { read(member) }
                        }
                        // A workstream found later takes its chat out of the list, as in the ordinary one.
                        workOf(member)?.let { work ->
                            launch { work.state.map { it.workstreamsGeneration }.distinctUntilChanged().collect { publish() } }
                        }
                    }
                }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(refreshing = true) }
            try {
                coroutineScope { group.value.forEach { launch { read(it) } } }
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    /** Returns once every profile's chats are in, or given up on. Their marks come when they come. */
    private suspend fun read(member: CombinedDashboard) {
        if (member.link.state.value != SocketState.Open) return
        val known = answers.getOrPut(member.id, ::Answers)
        val read = ++known.reads
        val changes = known.changes
        var again = false
        fun keep(store: Answers.() -> Unit) {
            if (answers[member.id] !== known || known.finished > read) return
            if (known.changes != changes) {
                if (!again) viewModelScope.launch { read(member) }
                again = true
                return
            }
            known.store()
            publish()
        }
        val profiles = attempt { member.link.profiles() } ?: return
        viewModelScope.launch {
            launch { attempt { member.link.pulseApi()?.feed(proposals = false, looks = false) }?.let { keep { pulse = it } } }
            for (profile in profiles) launch { attempt { member.link.doneIds(profile) }?.let { keep { done[profile] = it } } }
        }
        coroutineScope {
            for (profile in profiles) launch {
                attempt { member.link.profileChats(profile, CHATS_PER_PROFILE) }?.let { keep { chats[profile] = it } }
            }
        }
        keep {
            chats.keys.retainAll(profiles.toSet())
            finished = read
        }
    }

    /** Newest first; one Hermes saved at two addresses lists a chat once, as the dashboard on screen's. */
    private fun publish() {
        val listed = HashSet<Pair<String, String>>()
        val (chats, copies) = group.value.sortedBy { it.kept != null }.flatMap(::chatsOf)
            .partition { listed.add(it.profile to it.session.id) }
        fun shown(rows: List<CombinedChat>) = rows
            .mapNotNull { row -> edits.filter { it.key == row.key }.fold(row as CombinedChat?) { chat, edit -> chat?.let(edit.show) } }
            .sortedByDescending { it.session.updatedAt ?: 0.0 }
        _state.update { state ->
            state.copy(chats = shown(chats), copies = shown(copies), loaded = chats.isNotEmpty() || answers.values.any { it.finished > 0 })
        }
    }

    private fun chatsOf(member: CombinedDashboard): List<CombinedChat> {
        val known = answers[member.id] ?: return emptyList()
        val workstreams = workOf(member)?.allWorkstreamSessionIds().orEmpty()
        return known.chats.flatMap { (profile, rows) ->
            SessionManagement.visible(rows, workstreamSessionIds = workstreams)
                .filterNot { SessionManagement.isPulseHome(it, known.pulse?.homeChatId, known.pulse?.profile) }
                .map { CombinedChat(member.mark, profile, it, done = it.id in known.done[profile].orEmpty()) }
        }
    }

    fun setPinned(chat: CombinedChat, pinned: Boolean) =
        change(chat, { it.copy(session = it.session.copy(pinned = pinned)) }) {
            setPinned(chat.session.id, pinned, chat.profile)
        }

    fun setDone(chat: CombinedChat, done: Boolean) {
        val before = answers[chat.mark.dashboardId]?.changes ?: 0
        change(
            chat,
            { it.copy(done = done) },
            clears = done,
            // Every mark of the profile, another device's too. Without them, or when another change went
            // through meanwhile, they are read again: this answer may be the older one.
            landed = { marks -> if (marks != null && changes == before + 1) this.done[chat.profile] = marks else rereadMarks(chat) },
        ) { setDone(listOf(chat.session.id), done, chat.profile) }
    }

    fun rename(chat: CombinedChat, title: String) {
        val name = SessionManagement.normalizedTitle(title, chat.session.title) ?: return
        change(chat, { it.copy(session = it.session.copy(title = name)) }, landed = { kept -> retitle(chat, kept) }) {
            renameProfileChat(chat.session.id, name, chat.profile)
        }
    }

    fun archive(chat: CombinedChat) = change(chat, { null }, clears = true) {
        setArchived(chat.session.id, archived = true, profile = chat.profile)
        // Its pin goes too; a refusal here doesn't undo the archive.
        if (chat.session.pinned) attempt { setPinned(chat.session.id, pinned = false, profile = chat.profile) }
    }

    fun delete(chat: CombinedChat) = change(chat, { null }, clears = true) {
        deleteSession(chat.session.id, chat.profile)
        onDeleted(chat)
    }

    /** Shows [show] at once, then writes it there; a refused write puts the row back, says why and reads again. */
    private fun <R> change(
        chat: CombinedChat,
        show: (CombinedChat) -> CombinedChat?,
        clears: Boolean = false,
        landed: Answers.(R) -> Unit = {},
        write: suspend ConduitConnection.() -> R,
    ) {
        val member = group.value.firstOrNull { it.id == chat.mark.dashboardId } ?: return
        val edit = Edit(chat.key, show)
        edits += edit
        publish()
        viewModelScope.launch {
            try {
                val answer = withTimeout(ANSWER_LIMIT_MS) { member.link.write() }
                answers[member.id]?.apply {
                    land(chat, show)
                    landed(answer)
                }
                edits -= edit
                // The row as Hermes has it now: of two changes, the last to go through decides.
                publish()
                onChanged(member, chat, show(chat) == null)
                if (clears) onCleared(member, chat, show(chat) == null)
            } catch (e: Exception) {
                if (isCancellation(e)) throw e
                edits -= edit
                publish()
                _state.update { it.copy(error = "${member.mark.name}: ${dashboardErrorMessage(e)}") }
                read(member)
            }
        }
    }

    private fun rereadMarks(chat: CombinedChat) {
        val member = group.value.firstOrNull { it.id == chat.mark.dashboardId } ?: return
        val known = answers[member.id] ?: return
        val changes = known.changes
        viewModelScope.launch {
            val marks = attempt { member.link.doneIds(chat.profile) } ?: return@launch
            // A change that went through meanwhile may not show in them.
            if (known.changes != changes) return@launch rereadMarks(chat)
            known.done[chat.profile] = marks
            publish()
        }
    }

    private fun Answers.retitle(chat: CombinedChat, title: String) {
        chats[chat.profile] = chats[chat.profile].orEmpty().map { if (it.id == chat.session.id) it.copy(title = title) else it }
    }

    private fun Answers.land(chat: CombinedChat, show: (CombinedChat) -> CombinedChat?) {
        val id = chat.session.id
        val marks = done[chat.profile].orEmpty()
        changes++
        chats[chat.profile] = chats[chat.profile].orEmpty().mapNotNull { row ->
            if (row.id != id) return@mapNotNull row
            val changed = show(chat.copy(session = row, done = id in marks))
            done[chat.profile] = if (changed?.done == true) marks + id else marks - id
            changed?.session
        }
    }

    private suspend fun <T> attempt(read: suspend () -> T): T? = try {
        withTimeoutOrNull(ANSWER_LIMIT_MS) { read() }
    } catch (e: Exception) {
        if (isCancellation(e)) throw e
        null
    }

    private fun isCancellation(e: Exception) = e is CancellationException && e !is TimeoutCancellationException

    private companion object {
        /** iOS reads the 50 newest of every profile (#2637). */
        const val CHATS_PER_PROFILE = 50
        const val CHANGE_DEBOUNCE_MS = 2_000L
        /** The shared client waits without end for an answer; this list doesn't. */
        const val ANSWER_LIMIT_MS = 30_000L
    }
}

/** The list of Chats > All: Pinned, then the rest by day, each row on its own dashboard. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CombinedChatList(
    chats: List<CombinedChat>,
    state: CombinedChatsState,
    bottomPadding: Dp,
    onRefresh: () -> Unit,
    row: @Composable (CombinedChat) -> Unit,
) {
    PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().conduitSoftEdgeFade(top = 10.dp, bottom = 20.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding),
        ) {
            if (chats.isEmpty()) {
                item(key = "empty") {
                    ConduitEmptyState(
                        icon = Icons.Rounded.Forum,
                        title = if (state.loaded) tr("No matching chats") else tr("Updating…"),
                        description = "",
                    )
                }
            }
            val (pinned, rest) = chats.partition { it.session.pinned }
            if (pinned.isNotEmpty()) {
                item(key = "pinned") { ConduitSectionHeader(title = tr("Pinned"), count = pinned.size) }
                items(pinned, key = { it.key }) { row(it) }
            }
            rest.groupBy { chat -> daySectionKey(chat.session.updatedAt ?: 0.0, System.currentTimeMillis()) }
                .forEach { (day, dayChats) ->
                    item(key = "day-$day") { ConduitSectionHeader(title = daySectionTitle(day), count = dayChats.size) }
                    items(dayChats, key = { it.key }) { row(it) }
                }
        }
    }
}
