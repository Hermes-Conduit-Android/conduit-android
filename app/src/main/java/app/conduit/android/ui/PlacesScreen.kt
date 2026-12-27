package app.conduit.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.ArtifactFilter
import app.conduit.android.data.ArtifactItem
import app.conduit.android.data.ArtifactKind
import app.conduit.android.data.FeedRow
import app.conduit.android.data.FeedsState
import app.conduit.android.data.FeedsStore
import app.conduit.android.data.HermesInboxItem
import app.conduit.android.data.HermesInboxState
import app.conduit.android.data.HermesInboxStore
import app.conduit.android.data.ListedPage
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.PulseCard
import app.conduit.android.data.PulseFeedPage
import app.conduit.android.data.PulseLayout
import app.conduit.android.data.PulseText
import app.conduit.android.data.listPages
import app.conduit.android.data.tr
import app.conduit.android.proto.BotProfile
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitCountBadge
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitLiveDot
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.V2Tab
import app.conduit.android.ui.theme.V2Tab.*
import coil3.ImageLoader
import coil3.compose.AsyncImage
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun previewCards(cards: List<PulseCard>): List<PulseCard> {
    val layout = PulseLayout.of(cards)
    return (layout.open.filterNot { it.isHeld } +
        layout.briefs.flatMap { if (it.isSummary) listOf(it.card) else it.items }.filterNot { it.isCleared })
        .sortedByDescending { it.createdAt }.take(2)
}

internal fun previewArtifacts(items: List<ArtifactItem>) = items.filter { it.canOpen }
    .sortedWith(compareByDescending<ArtifactItem> { it.kind == ArtifactKind.Image }.thenByDescending { it.date })
    .distinctBy { it.id }.take(4)

internal fun FeedsState.forSignedInDashboard(store: FeedsStore?): FeedsState =
    takeIf { store?.isSignedInTo(dashboardId) == true } ?: FeedsState()

internal sealed interface PreviewReport {
    val at: Double

    data class Scheduled(val item: HermesInboxItem) : PreviewReport {
        override val at get() = item.deliveredAtSeconds
    }

    data class Latest(val row: FeedRow, override val at: Double) : PreviewReport
}

internal fun previewReports(items: List<HermesInboxItem>, feeds: FeedsState): List<PreviewReport> {
    val latest = feeds.rows.mapNotNull { row ->
        if (row.feed.muted) return@mapNotNull null
        row.feed.latestAt?.let { PreviewReport.Latest(row, it) }
    }
    return (items.map { PreviewReport.Scheduled(it) } + latest).sortedByDescending { it.at }.take(2)
}

/** With [noFeeds], a plugin without them, only the scheduled runs are waited for. */
internal fun inboxCaughtUp(inbox: HermesInboxState, feeds: FeedsState, noFeeds: Boolean = false): Boolean =
    inbox.loaded && (noFeeds || feeds.supported && feeds.failed.isEmpty() && feeds.sources.isNotEmpty() &&
        feeds.sources.all { it.profile in feeds.answered })

internal fun availablePlaces(caps: NotifierPluginCapabilities, unavailable: Set<V2Tab>) =
    V2Tab.optional.filter { tab ->
        when (tab) {
            PULSE -> caps.mayServe(NotifierPluginCapabilities.CAPABILITY_PULSE)
            ARTIFACTS -> caps.mayServe("artifacts")
            else -> tab !in unavailable
        }
    }

internal fun placeGroups(available: List<V2Tab>, full: Set<V2Tab>): List<List<V2Tab>> {
    val groups = mutableListOf<MutableList<V2Tab>>()
    for (tab in available) {
        if (groups.isEmpty() || tab in full || groups.last().first() in full) groups.add(mutableListOf())
        groups.last() += tab
    }
    return groups
}

internal data class PlaceOpening(
    val tab: V2Tab,
    val cardId: Int? = null,
    val artifact: ArtifactItem? = null,
    val page: ListedPage? = null,
)

/** How often Pulse was read, wherever it was opened. A read makes every count asked for before it old. */
internal object PulseReads {
    var count by mutableIntStateOf(0)
        private set

    fun mark() { count++ }
}

/** Lives above pushed pages, but never beyond a dashboard or profile change. */
internal class PlacesState {
    var opening by mutableStateOf<PlaceOpening?>(null)
    var cards by mutableStateOf<List<PulseCard>?>(null)
    /** The new cards, and the [PulseReads.count] when Hermes was asked for them. */
    private var counted by mutableStateOf(0 to 0)
    val unseen: Int get() = counted.first.takeIf { counted.second == PulseReads.count } ?: 0
    var artifacts by mutableStateOf<List<ArtifactItem>?>(null)
    var pages by mutableStateOf<List<ListedPage>?>(null)

    fun close() { opening = null }

    fun count(unseen: Int, asked: Int) { counted = unseen to asked }

    /** Pulse is one feed for the whole dashboard, so its count outlives a profile change. */
    fun keepCount(from: PlacesState) { counted = from.counted }

    suspend fun readPulse(read: suspend () -> PulseFeedPage) {
        val asked = PulseReads.count
        val feed = read()
        currentCoroutineContext().ensureActive()
        cards = previewCards(feed.cards)
        count(feed.unseen, asked)
    }

    suspend fun reload(
        connection: ConduitConnection,
        profile: String,
        available: List<V2Tab>,
        inbox: HermesInboxStore?,
        feeds: FeedsStore? = null,
    ) =
        coroutineScope {
            // One failed request leaves its preview alone and lets the others finish.
            fun read(tab: V2Tab, block: suspend () -> Unit) {
                if (tab in available) launch {
                    try {
                        block()
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
            read(PULSE) { connection.pulseApi()?.let { readPulse { it.feed() } } }
            read(INBOX) { inbox?.refresh() }
            read(INBOX) { feeds?.refresh() }
            read(PAGES) {
                val shown = pages.orEmpty()
                pages = connection.pageStores(profile, known = shown.map { it.store }).listPages(shown).take(3)
            }
            read(ARTIFACTS) {
                val api = connection.artifactsApi() ?: return@read
                val images = previewArtifacts(api.page(profile, filter = ArtifactFilter.Images, showMissing = false).items)
                artifacts = if (images.size == 4) images else {
                    previewArtifacts(images + api.page(profile, showMissing = false).items.filterNot { it.isVisual })
                }
            }
        }
}

@Composable
internal fun PlacesScreen(
    state: PlacesState,
    connection: ConduitConnection,
    profile: String,
    connected: Boolean,
    available: List<V2Tab>,
    inboxStore: HermesInboxStore?,
    feedsStore: FeedsStore?,
    feeds: FeedsState,
    criticalOnly: Set<String>,
    onNavigate: (String) -> Unit,
    inbox: HermesInboxState,
    unread: Int,
    bots: Map<String, BotProfile>,
    pictures: BotPictureCache,
    noFeeds: Boolean = false,
    onOpenChat: (String, String?) -> Unit,
) {
    var refresh by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(state, connected, available, refresh) {
        if (connected) state.reload(connection, profile, available, inboxStore, feedsStore)
        refreshing = false
    }
    val context = LocalContext.current
    val loader = remember(state, context) { ArtifactFeed(connection, profile).imageLoader(context) }
    DisposableEffect(loader) { onDispose { loader.shutdown() } }
    PullToRefreshBox(refreshing, { refreshing = true; refresh++ }) {
        PlacesContent(
            state, available, inbox, unread, loader,
            onReport = { inboxStore?.openItem(it, onOpenChat) },
            feeds = feeds, criticalOnly = criticalOnly, onNavigate = onNavigate, noFeeds = noFeeds,
        ) { card ->
            val name = card.profile.ifBlank { profile }
            val label = profileDisplayName(name, bots)
            val bot = bots[name]
            ClampedFontScale() {
                ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(textAlign = TextAlign.Center)) {
                    if (bot == null) NamedFace(name, label, ConduitSpacing.LG, pictures, fillInitialWidth = true)
                    else BotPictureFace(bot, ConduitSpacing.LG, pictures)
                }
            }
            if (card.seenAt == null) {
                Text(tr("New"), style = MaterialTheme.typography.labelMedium, color = ConduitColors.Accent)
            }
            Text(
                listOfNotNull(label, card.createdAt?.let { PulseText.relative(it) }).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = previewTextColor,
                maxLines = if (LocalDensity.current.fontScale >= 1.35f) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun PlacesContent(
    state: PlacesState,
    available: List<V2Tab>,
    inbox: HermesInboxState,
    unread: Int,
    loader: ImageLoader,
    onReport: (HermesInboxItem) -> Unit,
    feeds: FeedsState,
    criticalOnly: Set<String>,
    onNavigate: (String) -> Unit,
    noFeeds: Boolean = false,
    byline: @Composable RowScope.(PulseCard) -> Unit,
) {
    val reports = remember(inbox.items, feeds.rows) { previewReports(inbox.items, feeds) }
    val full = buildSet {
        if (!state.cards.isNullOrEmpty()) add(PULSE)
        if (!state.artifacts.isNullOrEmpty()) add(ARTIFACTS)
        if (reports.isNotEmpty()) add(INBOX)
        if (!state.pages.isNullOrEmpty()) add(PAGES)
    }
    val view = LocalView.current
    val shown = AppearanceSettings.placeOrder.filter { it in available }
    var reordering by rememberSaveable(shown.size > 1) { mutableStateOf(false) }
    if (reordering && shown.size > 1) {
        ReorderPlacesSheet(shown) { reordering = false }
    }
    SettingsSubpageScaffold(
        title = tr("Places"),
        contentTopPadding = ConduitSpacing.XXS,
        onBack = null,
        // After a move, show the new first section even when the old one was the scroll anchor.
        listState = key(AppearanceSettings.placeOrder) { rememberLazyListState() },
        actions = {
            if (shown.size > 1) ConduitControlCapsule {
                ConduitCapsuleIconButton(Icons.Rounded.SwapVert, tr("Reorder"), { Haptics.selection(view); reordering = true })
            }
        },
    ) {
        for (group in placeGroups(shown, full)) item(key = group.first().token) {
            val tab = group.first()
            val compact = tab !in full
            val headings = @Composable {
                group.forEachIndexed { index, place ->
                    if (index > 0) ConduitHairlineDivider()
                    val badge = when (place) {
                        PULSE -> state.unseen
                        INBOX -> unread
                        else -> 0
                    }
                    val hint = when {
                        !compact || badge > 0 -> null
                        place == PULSE && state.cards != null -> tr("All caught up")
                        place == INBOX && inboxCaughtUp(inbox, feeds, noFeeds) -> tr("All caught up")
                        place == ARTIFACTS && state.artifacts != null -> tr("No Artifacts Yet")
                        place == PAGES && state.pages != null -> tr("No Live Pages Yet")
                        else -> null
                    }
                    PlaceHeading(place, badge, hint) { state.opening = PlaceOpening(place) }
                }
            }
            if (compact) {
                ConduitSettingsCard { Column { headings() } }
            } else {
                Column {
                    headings()
                    when (tab) {
                        PULSE -> PulsePreview(state, byline)
                        ARTIFACTS -> ArtifactsPreview(state, loader)
                        INBOX -> InboxPreview(reports, feeds, criticalOnly, onReport, onNavigate)
                        PAGES -> PagesPreview(state)
                        else -> Unit
                    }
                }
            }
        }
    }
}

// Any preview can sit over the brightest part of the backdrop after a move.
private val previewTextColor: Color
    get() = lerp(ConduitColors.TextSecondary, ConduitColors.TextPrimary, 0.2f)

@Composable
private fun PulsePreview(state: PlacesState, byline: @Composable RowScope.(PulseCard) -> Unit) {
    BoxWithConstraints {
        val narrow = maxWidth < ConduitReadableWidth.SOLO_BOT_SPLIT
        val cards = state.cards.orEmpty()
        val card = @Composable { item: PulseCard, modifier: Modifier ->
            ConduitSettingsCard(modifier, onClick = { state.opening = PlaceOpening(PULSE, cardId = item.id) }) {
                Column(Modifier.padding(ConduitSpacing.MD), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.XS),
                    ) { byline(item) }
                    PreviewTitle(item.title.ifBlank { item.heading }, maxLines = if (narrow) 3 else 2)
                }
            }
        }
        if (narrow && LocalDensity.current.fontScale >= 1.35f) {
            Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                for (item in cards) card(item, Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                for (item in cards) card(item, Modifier.weight(1f).fillMaxHeight())
                if (cards.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ArtifactsPreview(state: PlacesState, loader: ImageLoader) {
    Row(horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
        val items = state.artifacts.orEmpty()
        for (item in items) {
            ConduitSettingsCard(
                Modifier.weight(1f).aspectRatio(1f),
                cornerRadius = ConduitRadius.AttachmentChip,
                onClick = { state.opening = PlaceOpening(ARTIFACTS, artifact = item) },
            ) {
                if (item.kind == ArtifactKind.Image) {
                    AsyncImage(
                        item.openPath ?: item.url, item.name, loader, Modifier.fillMaxSize(),
                        alignment = Alignment.TopCenter, contentScale = ContentScale.Crop,
                    )
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(ConduitSpacing.XS).clearAndSetSemantics { contentDescription = item.name },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(artifactKindIcon(item.kind), null, tint = ConduitColors.TextSecondary)
                        Text(
                            item.name, style = MaterialTheme.typography.labelSmall, color = ConduitColors.TextPrimary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        repeat(4 - items.size) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun InboxPreview(
    reports: List<PreviewReport>,
    feeds: FeedsState,
    criticalOnly: Set<String>,
    onReport: (HermesInboxItem) -> Unit,
    onNavigate: (String) -> Unit,
) {
    ConduitSettingsCard {
        Column {
            reports.forEachIndexed { index, report ->
                if (index > 0) ConduitHairlineDivider(insetStart = ConduitSpacing.LG)
                when (report) {
                    is PreviewReport.Scheduled -> {
                        val item = report.item
                        ReportRow(item.displayName, inboxPreviewText(item.preview, item.displayName), item.unread) {
                            onReport(item)
                        }
                    }
                    is PreviewReport.Latest -> {
                        val feed = report.row.feed
                        val unread = feeds.dotUnread(report.row, criticalOnly) > 0
                        val critical = unread && feed.criticalUnread > 0
                        val title = feed.latestTitle?.takeIf { it.isNotBlank() }
                        ReportRow(title ?: feed.name, if (title == null) "" else feed.name, unread, critical, previewTextColor) {
                            onNavigate(FeedRoutes.reports(feeds.dashboardId, report.row))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportRow(
    title: String,
    detail: String,
    unread: Boolean,
    critical: Boolean = false,
    detailColor: Color = ConduitColors.TextSecondary,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(onClick = onClick).padding(ConduitSpacing.MD),
        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
    ) {
        Box(Modifier.width(9.dp).padding(top = ConduitSpacing.XS)) {
            if (unread) ConduitLiveDot(
                modifier = Modifier.semantics {
                    contentDescription = if (critical) tr("critical report unread") else tr("Unread")
                },
                color = if (critical) ConduitColors.Destructive else ConduitColors.Accent,
                pulsing = false,
            )
        }
        Column {
            PreviewTitle(title)
            PreviewDetail(detail, color = detailColor)
        }
    }
}

@Composable
private fun PagesPreview(state: PlacesState) {
    val pages = state.pages.orEmpty()
    val single = pages.size == 1
    val rowModifier = if (single) Modifier else Modifier.horizontalScroll(rememberScrollState())
    Row(
        rowModifier.height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
    ) {
        for (row in pages) {
            ConduitSettingsCard(
                if (single) Modifier.fillMaxWidth() else Modifier.width(170.dp).fillMaxHeight(),
                onClick = { state.opening = PlaceOpening(PAGES, page = row) },
            ) {
                Column(Modifier.padding(ConduitSpacing.MD), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XS)) {
                    Icon(PAGES.icon, null, tint = ConduitColors.Accent, modifier = Modifier.size(ConduitSpacing.LG))
                    PreviewTitle(row.page.title)
                    PreviewDetail(row.page.description.orEmpty(), maxLines = if (single) 4 else 2)
                }
            }
        }
    }
}

@Composable
private fun PreviewTitle(title: String, maxLines: Int = 2) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun PreviewDetail(detail: String, maxLines: Int = 2, color: Color = previewTextColor) {
    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = color,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun PlaceHeading(tab: V2Tab, count: Int, hint: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).semantics { heading() }.clickable(role = Role.Button, onClick = onClick)
        .padding(end = ConduitSpacing.MD, top = ConduitSpacing.SM, bottom = ConduitSpacing.SM),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
        Icon(tab.icon, null, tint = ConduitColors.Accent)
        Column(Modifier.weight(1f)) {
            Text(tab.title, style = MaterialTheme.typography.titleMedium, color = ConduitColors.TextPrimary)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
        }
        ConduitCountBadge(count, containerColor = ConduitColors.Accent, maxCount = 99)
        Icon(ConduitIcons.ChevronRight, null, tint = ConduitColors.TextSecondary, modifier = Modifier.size(ConduitSpacing.LG))
    }
}
