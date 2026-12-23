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
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.SessionManagement
import app.conduit.android.data.SessionsFilter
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    val refreshing: Boolean = false,
    /** False until one dashboard has answered. */
    val loaded: Boolean = false,
    val error: String? = null,
) {
    /** The chats a filter and search leave, of [dashboardId] alone when one is picked. */
    internal fun shown(
        filter: SessionsFilter,
        local: LocalChatFilter,
        query: String,
        dashboardId: String? = null,
    ): List<CombinedChat> = chats.filter { chat ->
        if (dashboardId != null && chat.mark.dashboardId != dashboardId) return@filter false
        val session = chat.session
        val progressOk = when (filter) {
            SessionsFilter.All -> true
            SessionsFilter.InProgress -> !chat.done
            SessionsFilter.Done -> chat.done
            SessionsFilter.Scheduled -> false
        }
        val localOk = when (local) {
            LocalChatFilter.None -> true
            LocalChatFilter.Pinned -> session.pinned
            LocalChatFilter.Unread -> session.unread == true
        }
        progressOk && localOk && (
            query.isBlank() || listOf(session.title, session.preview.orEmpty(), chat.profile, chat.mark.name)
                .any { it.contains(query, ignoreCase = true) }
            )
    }
}

/**
 * Chats > All in a combined group (iOS stage 4b): every profile's newest chats on every combined
 * dashboard in one list. Each dashboard is read on its own, so one that is down keeps what it
 * showed and holds nothing up, and a change goes to the chat's own dashboard and profile.
 */
@OptIn(FlowPreview::class)
class CombinedChatsViewModel(
    private val group: StateFlow<List<CombinedDashboard>>,
    /** The unlisted workstream chats of a dashboard, which belong to the Work panel. */
    private val workstreamsOf: (CombinedDashboard) -> Set<String> = { emptySet() },
) : ViewModel() {
    private val _state = MutableStateFlow(CombinedChatsState())
    val state: StateFlow<CombinedChatsState> = _state.asStateFlow()

    /** What each dashboard last answered, by its id and then by profile. */
    private val answered = LinkedHashMap<String, Map<String, List<CombinedChat>>>()

    init {
        viewModelScope.launch {
            group.collectLatest { members ->
                answered.keys.retainAll(members.mapTo(HashSet()) { it.id })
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

    private suspend fun read(member: CombinedDashboard) {
        if (member.link.state.value != SocketState.Open) return
        val profiles = attempt { member.link.profiles() } ?: return
        val before = answered[member.id].orEmpty()
        val answers = coroutineScope {
            profiles.map { profile -> async { profile to (readProfile(member, profile) ?: before[profile].orEmpty()) } }.awaitAll()
        }
        if (group.value.none { it.id == member.id && it.link === member.link }) return
        answered[member.id] = answers.toMap(LinkedHashMap())
        publish()
    }

    private suspend fun readProfile(member: CombinedDashboard, profile: String): List<CombinedChat>? = coroutineScope {
        val done = async { attempt { member.link.doneIds(profile) }.orEmpty() }
        val rows = attempt { member.link.profileChats(profile, CHATS_PER_PROFILE) }
        rows?.let { chats ->
            val marks = done.await()
            SessionManagement.visible(chats, workstreamSessionIds = workstreamsOf(member))
                .map { CombinedChat(member.mark, profile, it, done = it.id in marks) }
        }
    }

    /** Newest first; one Hermes saved at two addresses lists a chat once, as the dashboard on screen's. */
    private fun publish() {
        val members = group.value
        val chats = members.sortedBy { it.kept != null }
            .flatMap { answered[it.id].orEmpty().values.flatten() }
            .distinctBy { it.profile to it.session.id }
            .sortedByDescending { it.session.updatedAt ?: 0.0 }
        _state.update { it.copy(chats = chats, loaded = answered.isNotEmpty()) }
    }

    fun setPinned(chat: CombinedChat, pinned: Boolean) =
        change(chat, { it.copy(session = it.session.copy(pinned = pinned)) }) {
            setPinned(chat.session.id, pinned, chat.profile)
        }

    fun setDone(chat: CombinedChat, done: Boolean) =
        change(chat, { it.copy(done = done) }) { setDone(listOf(chat.session.id), done, chat.profile) }

    fun rename(chat: CombinedChat, title: String) {
        val name = SessionManagement.normalizedTitle(title, chat.session.title) ?: return
        change(chat, { it.copy(session = it.session.copy(title = name)) }) {
            renameProfileChat(chat.session.id, name, chat.profile)
        }
    }

    fun archive(chat: CombinedChat) =
        change(chat, { null }) { setArchived(chat.session.id, archived = true, profile = chat.profile) }

    fun delete(chat: CombinedChat) = change(chat, { null }) { deleteSession(chat.session.id, chat.profile) }

    /** Shows [edit] at once (null drops the row), then writes it there; a refused write says why and reads again. */
    private fun change(chat: CombinedChat, edit: (CombinedChat) -> CombinedChat?, write: suspend ConduitConnection.() -> Unit) {
        val member = group.value.firstOrNull { it.id == chat.mark.dashboardId } ?: return
        answered[member.id] = answered[member.id].orEmpty().mapValues { (_, chats) ->
            chats.mapNotNull { if (it.key == chat.key) edit(it) else it }
        }
        publish()
        viewModelScope.launch {
            try {
                member.link.write()
            } catch (e: Exception) {
                if (isCancellation(e)) throw e
                _state.update { it.copy(error = "${member.mark.name}: ${dashboardErrorMessage(e)}") }
                read(member)
            }
        }
    }

    private suspend fun <T> attempt(read: suspend () -> T): T? = try {
        read()
    } catch (e: Exception) {
        if (isCancellation(e)) throw e
        null
    }

    private fun isCancellation(e: Exception) = e is CancellationException && e !is TimeoutCancellationException

    private companion object {
        /** iOS reads the 50 newest of every profile (#2637). */
        const val CHATS_PER_PROFILE = 50
        const val CHANGE_DEBOUNCE_MS = 2_000L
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
