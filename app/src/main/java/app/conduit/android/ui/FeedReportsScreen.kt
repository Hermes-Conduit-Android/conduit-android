package app.conduit.android.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MarkEmailRead
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.ArtifactLogic
import app.conduit.android.data.FeedLists
import app.conduit.android.data.FeedLook
import app.conduit.android.data.FeedLooks
import app.conduit.android.data.FeedMark
import app.conduit.android.data.FeedReportRow
import app.conduit.android.data.FeedReportsFilter
import app.conduit.android.data.FeedSeverity
import app.conduit.android.data.FeedsApi
import app.conduit.android.data.FeedsState
import app.conduit.android.data.FeedsStore
import app.conduit.android.data.feedErrorText
import app.conduit.android.data.formattingLocale
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.work.BotWorkTextRender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId

internal data class FeedReportsState(
    val filter: FeedReportsFilter,
    val loaded: List<FeedReportRow> = emptyList(),
    /** Each profile's cursor for its next page. */
    val cursors: Map<String, String> = emptyMap(),
    val failed: Map<String, String> = emptyMap(),
    val answered: Boolean = false,
    val loading: Boolean = true,
    val moreFailed: Boolean = false,
) {
    val rows: List<FeedReportRow> get() = FeedLists.shown(loaded, cursors)

    /**
     * The host marks everything up to a time and knows nothing of a severity or a search, so
     * "all" is only offered while the list hides no unread report it would mark.
     */
    val canMarkAllRead: Boolean
        get() = filter.severity == null && filter.query.isBlank() && rows.any { !it.report.read }
}

/** One feed's reports, or (feed null) every unmuted feed's, over each profile's own pages. */
internal class FeedReportsViewModel(
    private val store: FeedsStore,
    private val dashboard: String?,
    private val profile: String?,
    private val feed: String?,
) : ViewModel() {
    private val _state = MutableStateFlow(FeedReportsState(FeedReportsFilter(feed = feed, unread = feed == null)))
    val state: StateFlow<FeedReportsState> = _state.asStateFlow()

    private var reading: Job? = null
    private var paging: Job? = null
    private var syncing: Job? = null
    private var loadedAt = 0L

    /** Marks made while a list is being read, which may answer without them. */
    private var marksMeanwhile = listOf<FeedMark>()

    init {
        viewModelScope.launch {
            store.marks.collect { mark ->
                marksMeanwhile = marksMeanwhile + mark
                _state.update { it.copy(loaded = it.loaded.map(mark::applyTo)) }
            }
        }
        reload()
        // Android may restore this page before the app knows the dashboard's plugin.
        if (profile == null) viewModelScope.launch {
            store.state.first { it.sources.isNotEmpty() }
            if (reading?.isActive != true) reload()
        }
        // A report that arrives while the list is open joins it, unless the user has paged down.
        viewModelScope.launch {
            store.state.map { feeds ->
                listed(feeds).mapNotNull { row -> row.feed.latestAt?.let { row.feed.id to it } }.toSet()
            }.distinctUntilChanged().drop(1).collect { if (loadedAt > 0 && !paged) reload() }
        }
        // Read or unread on another device changes only the count.
        viewModelScope.launch {
            store.state.map { feeds -> listed(feeds).map { it.key to it.feed.unread }.toSet() }
                .distinctUntilChanged().drop(1).collect { syncReads() }
        }
    }

    private fun listed(feeds: FeedsState) =
        feeds.rows.filter { if (feed == null) !it.feed.muted else it.feed.id == feed && it.source.profile == profile }

    /** Takes the first page's read states for the rows shown, without adding, dropping or moving any. */
    private fun syncReads() {
        if (loadedAt == 0L || reading?.isActive == true) return
        syncing?.cancel()
        syncing = viewModelScope.launch {
            val filter = _state.value.filter
            val since = marksMeanwhile.size
            _state.value.loaded.map { it.profile }.distinct().forEach { profile ->
                val page = try {
                    store.api(dashboard).reports(profile, filter.copy(unread = false), null)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@forEach
                }
                val read = page.reports.associate { FeedReportRow(profile, it).key to it.read }
                val marks = store.marksInFlight() + marksMeanwhile.drop(since)
                _state.update { state ->
                    if (state.filter != filter) return@update state
                    state.copy(
                        loaded = state.loaded.map { row ->
                            val now = read[row.key] ?: return@map row
                            marks.fold(row.copy(report = row.report.copy(read = now))) { it, mark -> mark.applyTo(it) }
                        },
                    )
                }
            }
        }
    }

    private val paged: Boolean get() = _state.value.loaded.groupBy { it.profile }.any { it.value.size > FeedsApi.PAGE }

    fun filter(filter: FeedReportsFilter) {
        val old = _state.value.filter
        if (filter == old) return
        _state.update { FeedReportsState(filter) }
        reload(waitMs = if (filter.query != old.query) TYPING_MS else 0)
    }

    /** Reads the first page again unless the list is fresh or the user has paged down it. */
    fun reloadIfStale() {
        if (reading?.isActive != true && !paged && System.currentTimeMillis() - loadedAt > STALE_MS) reload()
    }

    fun reload(waitMs: Long = 0): Job {
        reading?.cancel()
        paging?.cancel()
        syncing?.cancel()
        return viewModelScope.launch {
            delay(waitMs)
            _state.update { it.copy(loading = true, moreFailed = false) }
            marksMeanwhile = store.marksInFlight()
            val profiles = profile?.let(::listOf) ?: run {
                if (store.state.value.answered.isEmpty()) store.refresh()
                withTimeoutOrNull(PROFILES_MS) { store.state.first { it.sources.isNotEmpty() } }?.sources?.map { it.profile }
            }
            if (profiles == null) {
                _state.update { it.copy(loading = false, failed = mapOf("" to tr(DashboardHttpException.NETWORK_MESSAGE))) }
                return@launch
            }
            _state.update { state ->
                state.copy(
                    loaded = state.loaded.filter { it.profile in profiles },
                    cursors = state.cursors.filterKeys { it in profiles },
                    failed = state.failed.filterKeys { it in profiles },
                )
            }
            profiles.map { launch { readFirstPage(it) } }.forEach { it.join() }
            _state.update { it.copy(loading = false) }
            loadedAt = System.currentTimeMillis()
        }.also { reading = it }
    }

    private suspend fun readFirstPage(profile: String) = read(
        profile,
        before = null,
        onFailure = { state, why -> state.copy(failed = state.failed + (profile to why)) },
    ) { state, rows, next ->
        state.copy(
            loaded = FeedLists.merged(state.loaded.filterNot { it.profile == profile } + rows),
            cursors = state.cursors.with(profile, next),
            failed = state.failed - profile,
            answered = true,
        )
    }

    fun loadMore() {
        if (paging?.isActive == true || reading?.isActive == true) return
        val cursors = _state.value.cursors
        _state.update { it.copy(moreFailed = false) }
        paging = viewModelScope.launch {
            FeedLists.profilesToPage(_state.value.loaded, cursors).forEach { profile ->
                launch {
                    read(profile, cursors[profile], onFailure = { state, _ -> state.copy(moreFailed = true) }) { state, rows, next ->
                        state.copy(loaded = FeedLists.merged(state.loaded + rows), cursors = state.cursors.with(profile, next))
                    }
                }
            }
        }
    }

    private suspend fun read(
        profile: String,
        before: String?,
        onFailure: (FeedReportsState, String) -> FeedReportsState,
        onPage: (FeedReportsState, List<FeedReportRow>, String?) -> FeedReportsState,
    ) {
        try {
            val page = store.api(dashboard).reports(profile, _state.value.filter, before)
            val rows = page.reports.map { FeedReportRow(profile, it) }
                .map { row -> marksMeanwhile.fold(row) { it, mark -> mark.applyTo(it) } }
            _state.update { onPage(it, rows, page.next) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { onFailure(it, feedErrorText(e)) }
        }
    }

    private fun Map<String, String>.with(profile: String, next: String?) =
        if (next == null) this - profile else this + (profile to next)

    suspend fun mark(row: FeedReportRow, read: Boolean): Boolean = store.mark(dashboard, row, read)

    /** Up to each profile's newest report on screen: one that lands meanwhile stays unread. */
    suspend fun markAllRead(): Boolean {
        val newest = _state.value.rows.groupBy { it.profile }.mapValues { (_, rows) -> rows.maxOf { it.report.at } }
        return store.readAll(dashboard, feed, newest)
    }

    private companion object {
        const val TYPING_MS = 350L
        const val PROFILES_MS = 10_000L
        const val STALE_MS = 30_000L
    }
}

@Composable
internal fun FeedReportsScreen(
    viewModel: FeedReportsViewModel,
    title: String,
    subtitle: String?,
    /** The feed's own unread count; null on the page over every feed. */
    feedUnread: Int?,
    /** Names a report's feed (and profile) where several are listed. */
    sourceOf: (FeedReportRow) -> String?,
    onOpen: (FeedReportRow) -> Unit,
    onBack: () -> Unit,
    /** The feed was deleted: the host lists nothing for it rather than refusing. */
    gone: Boolean = false,
    /** Each feed's mark, where several are listed; null for one feed's own page. */
    looks: FeedLooks? = null,
    /** What else can be done with the feed; a failure goes to the page's notice. */
    menu: (@Composable (close: () -> Unit, onFailure: (String) -> Unit) -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var severityOpen by remember { mutableStateOf(false) }

    fun marking(work: suspend () -> Boolean) {
        scope.launch { if (!work()) notice = tr("Couldn't update the read state.") }
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.reloadIfStale()
        onPauseOrDispose {}
    }
    FeedPage(
        title = title,
        subtitle = subtitle,
        onBack = onBack,
        notice = notice,
        onNoticeShown = { notice = null },
        onRefresh = { viewModel.reload().join() },
        actions = {
            ConduitCapsuleIconButton(Icons.Rounded.Search, tr("Search reports"), {
                searchOpen = !searchOpen
                if (!searchOpen) viewModel.filter(state.filter.copy(query = ""))
            }, tint = if (searchOpen) ConduitColors.Accent else null)
            Box {
                ConduitCapsuleIconButton(Icons.Rounded.MoreHoriz, tr("More"), { menuOpen = true })
                ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (state.canMarkAllRead) FeedMenuItem(tr("Mark All as Read"), Icons.Rounded.MarkEmailRead) {
                        menuOpen = false
                        marking(viewModel::markAllRead)
                    }
                    FeedMenuItem(tr("Severity"), Icons.Rounded.FilterList) { menuOpen = false; severityOpen = true }
                    menu?.invoke({ menuOpen = false }, { notice = it })
                }
                ConduitDropdownMenu(expanded = severityOpen, onDismissRequest = { severityOpen = false }) {
                    (listOf<FeedSeverity?>(null) + FeedSeverity.entries).forEach { severity ->
                        FeedMenuItem(severity?.title ?: tr("Every Severity"), severity?.icon ?: Icons.Rounded.FilterList) {
                            severityOpen = false
                            viewModel.filter(state.filter.copy(severity = severity))
                        }
                    }
                }
            }
        },
        header = {
            if (searchOpen) Box(Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp)) {
                ExtraSearchBar(state.filter.query, tr("Search titles and text")) { viewModel.filter(state.filter.copy(query = it)) }
            }
            FeedReportFilters(state.filter, feedUnread, viewModel::filter)
        },
    ) {
        if (state.failed.isNotEmpty()) item(key = "failed") {
            FeedPageNote(tr("Reports couldn't load"), state.failed.values.distinct().joinToString("\n"), tr("Try Again")) {
                viewModel.reload().join()
            }
        }
        val rows = state.rows
        if (rows.isEmpty()) item(key = "empty") {
            when {
                state.loading -> Box(Modifier.fillMaxWidth().padding(48.dp), Alignment.Center) {
                    CircularProgressIndicator(color = ConduitColors.Accent)
                }
                !state.answered -> Unit
                gone -> FeedPageNote(tr("This feed is gone from its host."))
                state.filter.query.isNotBlank() || state.filter.severity != null -> FeedPageNote(tr("Nothing here matches."))
                state.filter.unread -> ConduitEmptyState(Icons.Rounded.MarkEmailRead, tr("All caught up"), "")
                else -> ConduitEmptyState(
                    Icons.Rounded.Info,
                    tr("No reports yet"),
                    tr("Reports your scripts and services post to this feed show here. Its address and token are in Settings."),
                )
            }
        }
        rows.groupBy { dayStartMillis(it.report.at) }.forEach { (day, reports) ->
            item(key = "day:$day") { ConduitSectionHeader(ArtifactLogic.dayTitle(day, locale = formattingLocale())) }
            itemsIndexed(reports, key = { _, row -> row.key }) { index, row ->
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal)
                        .cardSlice(first = index == 0, last = index == reports.lastIndex),
                ) {
                    FeedReportListRow(
                        row = row,
                        source = sourceOf(row),
                        look = looks?.of(row.report.feedId, row.report.feedName),
                        // On a list of unread reports only, every row would have it.
                        showsDot = !row.report.read && !(looks != null && state.filter.unread),
                        onOpen = { onOpen(row) },
                    ) { marking { viewModel.mark(row, !row.report.read) } }
                    if (index > 0) ConduitHairlineDivider(insetStart = if (looks == null) 28.dp else 58.dp, insetEnd = 0.dp)
                }
            }
        }
        if (state.cursors.isNotEmpty() && !state.loading) item(key = "more") {
            if (state.moreFailed) {
                FeedPageNote(tr("Reports couldn't load"), action = tr("Try Again")) { viewModel.loadMore() }
            } else {
                LaunchedEffect(state.cursors) { viewModel.loadMore() }
                Box(Modifier.fillMaxWidth().padding(16.dp), Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(20.dp), ConduitColors.Accent, strokeWidth = 2.dp)
                }
            }
        }
    }
}

private fun dayStartMillis(atSeconds: Double): Long = ZoneId.systemDefault().let { zone ->
    Instant.ofEpochMilli((atSeconds * 1000).toLong()).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
}

/**
 * A row's slice of its day's card: the rows of one day draw a single rounded card between them,
 * while each stays a list item of its own.
 */
@Composable
private fun Modifier.cardSlice(first: Boolean, last: Boolean): Modifier {
    val fill = ConduitColors.CardFill
    val stroke = ConduitColors.CardStroke
    val round = ConduitRadius.SettingsCard
    val top = if (first) round else 0.dp
    val bottom = if (last) round else 0.dp
    return clip(RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)).drawBehind {
        val radius = round.toPx()
        val line = 0.5.dp.toPx()
        // Past the slice's own edge where the card goes on, so the clip leaves only its sides.
        val from = if (first) 0f else -2 * radius
        val to = if (last) size.height else size.height + 2 * radius
        drawRoundRect(fill, Offset(0f, from), Size(size.width, to - from), CornerRadius(radius))
        drawRoundRect(
            stroke, Offset(line / 2, from + line / 2), Size(size.width - line, to - from - line), CornerRadius(radius), style = Stroke(line),
        )
    }
}

@Composable
private fun FeedReportFilters(filter: FeedReportsFilter, feedUnread: Int?, onFilter: (FeedReportsFilter) -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = ConduitSpacing.ScreenHorizontal),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    FilterChip(selected = !filter.unread, onClick = { onFilter(filter.copy(unread = false)) }, label = { Text(tr("All")) })
    FilterChip(
        selected = filter.unread,
        onClick = { onFilter(filter.copy(unread = true)) },
        label = { Text(if (feedUnread != null && feedUnread > 0) trf("%s unread", feedUnread) else tr("Unread")) },
    )
    filter.severity?.let { severity ->
        FilterChip(
            selected = true,
            onClick = { onFilter(filter.copy(severity = null)) },
            label = { Text(severity.title) },
            trailingIcon = { Icon(Icons.Rounded.Close, tr("Remove"), Modifier.size(18.dp)) },
        )
    }
}

internal val FeedSeverity.icon: ImageVector
    get() = when (this) {
        FeedSeverity.CRITICAL -> Icons.Rounded.ErrorOutline
        FeedSeverity.WARNING -> Icons.Rounded.WarningAmber
        FeedSeverity.INFO -> Icons.Rounded.Info
    }

internal val FeedSeverity.tint: Color
    @Composable get() = when (this) {
        FeedSeverity.CRITICAL -> ConduitColors.Destructive
        FeedSeverity.WARNING -> ConduitColors.Attention
        FeedSeverity.INFO -> ConduitColors.TextSecondary
    }

/** Beside a title in a list. Info is the usual case and gets none. */
@Composable
internal fun FeedSeverityIcon(severity: FeedSeverity, modifier: Modifier = Modifier) {
    if (severity != FeedSeverity.INFO) Icon(severity.icon, severity.title, modifier.size(16.dp), tint = severity.tint)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeedReportListRow(
    row: FeedReportRow,
    source: String?,
    look: FeedLook?,
    showsDot: Boolean,
    onOpen: () -> Unit,
    onToggleRead: () -> Unit,
) {
    val report = row.report
    val readState = if (report.read) tr("Read") else tr("Unread")
    val preview = remember(report.body) { BotWorkTextRender.plainPreview(report.body) }
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("inbox.report.${report.id}")
            .semantics(mergeDescendants = true) { stateDescription = readState }
            .combinedClickable(onClick = onOpen, onLongClickLabel = tr("More"), onLongClick = { menuOpen = true })
            .padding(horizontal = 12.dp, vertical = 11.dp),
    ) {
        if (look == null) {
            // The slot stays when there is no dot, so every title starts level.
            Box(Modifier.width(16.dp).padding(top = 6.dp)) { if (showsDot) UnreadDot() }
        } else {
            Box(Modifier.padding(end = 12.dp)) {
                FeedMarkCircle(look, size = 34.dp)
                if (showsDot) UnreadDot(Modifier.align(Alignment.TopEnd))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            source?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = ConduitColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                FeedSeverityIcon(report.severity, Modifier.padding(top = 2.dp))
                Text(
                    report.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (report.read) FontWeight.Medium else FontWeight.Bold,
                    color = ConduitColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (preview.isNotEmpty()) {
                Text(preview, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(
            formatFeedTime(report.at),
            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
            color = ConduitColors.TextSecondary,
            maxLines = 1,
            modifier = Modifier.padding(start = 10.dp, top = 2.dp),
        )
    }
    ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
        FeedMenuItem(
            if (report.read) tr("Mark as Unread") else tr("Mark as Read"),
            if (report.read) Icons.Rounded.MarkEmailUnread else Icons.Rounded.MarkEmailRead,
        ) { menuOpen = false; onToggleRead() }
    }
}

@Composable
private fun UnreadDot(modifier: Modifier = Modifier) = Box(modifier.size(8.dp).clip(CircleShape).background(ConduitColors.Accent))
