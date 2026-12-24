package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.FeedLooks
import app.conduit.android.data.FeedOrder
import app.conduit.android.data.FeedRow
import app.conduit.android.data.FeedSections
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing

/**
 * Puts the Inbox in the reader's order: pinned feeds, folders, the feeds inside a folder and the
 * feeds in none, each with Move up and Move down. [sections] is the list as the Inbox shows it.
 * Muted feeds aren't here; they stay at the bottom.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReorderFeedsSheet(
    sections: FeedSections,
    looks: FeedLooks,
    order: FeedOrder,
    onOrder: (FeedOrder) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        ReorderFeedsContent(sections, looks, order, onOrder)
    }
}

/** What the sheet holds, apart so a test can draw it without the sheet's window. */
@Composable
internal fun ReorderFeedsContent(
    sections: FeedSections,
    looks: FeedLooks,
    order: FeedOrder,
    onOrder: (FeedOrder) -> Unit,
) {
    val view = LocalView.current
    // The folder being arranged, by its name in lower case; null is the top level.
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val folder = sections.groups.firstOrNull { it.first.lowercase() == opened }
    fun put(next: FeedOrder) {
        Haptics.selection(view)
        onOrder(next)
    }

    BackHandler(enabled = folder != null) { opened = null }
    // The top level keeps its place while a folder is open, and a folder opens at its top.
    val top = rememberScrollState()
    val within = key(opened) { rememberScrollState() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(if (folder == null) top else within)
            .padding(bottom = 24.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (folder != null) {
                ConduitCapsuleIconButton(Icons.AutoMirrored.Rounded.ArrowBack, tr("Back"), { opened = null })
            }
            Text(
                folder?.first ?: tr("Reorder"),
                color = ConduitColors.TextPrimary,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
        }

        if (folder != null) {
            FeedCard(folder.second, looks) { shown -> put(order.insideMoved(folder.first.lowercase(), shown)) }
            return@Column
        }

        if (sections.pinned.isNotEmpty()) {
            ConduitSectionHeader(tr("Pinned"))
            FeedCard(sections.pinned, looks) { put(order.pinnedMoved(it)) }
        }
        if (sections.groups.isNotEmpty()) {
            ConduitSectionHeader(tr("Folders"))
            val names = sections.groups.map { it.first.lowercase() }
            ListCard {
                sections.groups.forEachIndexed { index, (name, _) ->
                    key(names[index]) {
                        if (index > 0) ConduitHairlineDivider()
                        ReorderRow(
                            name = name,
                            index = index,
                            keys = names,
                            onMoved = { put(order.foldersMoved(it)) },
                            modifier = Modifier.testTag("reorder.folder.${names[index]}"),
                            onOpen = { opened = names[index] },
                            mark = { Icon(Icons.Rounded.Folder, null, Modifier.size(32.dp).padding(6.dp), tint = ConduitColors.TextSecondary) },
                        )
                    }
                }
            }
        }
        if (sections.loose.isNotEmpty()) {
            ConduitSectionHeader(tr("Feeds"))
            FeedCard(sections.loose, looks) { put(order.insideMoved(FeedOrder.LOOSE, it)) }
        }
        if (!order.isAutomatic) {
            TextButton(
                onClick = { put(FeedOrder()) },
                modifier = Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 8.dp),
            ) { Text(tr("Reset to automatic order"), color = ConduitColors.Accent) }
        }
    }
}

@Composable
private fun ListCard(content: @Composable () -> Unit) {
    ConduitSettingsCard(Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal)) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
private fun FeedCard(rows: List<FeedRow>, looks: FeedLooks, onMoved: (List<String>) -> Unit) {
    val keys = rows.map { it.key }
    ListCard {
        rows.forEachIndexed { index, row ->
            key(row.key) {
                if (index > 0) ConduitHairlineDivider()
                ReorderRow(
                    name = row.feed.name,
                    // Two profiles may each have a "Backups": say whose, as the Inbox does.
                    detail = row.source.label,
                    index = index,
                    keys = keys,
                    onMoved = onMoved,
                    modifier = Modifier.testTag("reorder.feed.${row.key}"),
                    mark = { FeedMarkCircle(looks.of(row.feed), size = 32.dp) },
                )
            }
        }
    }
}

/** One entry of a list: its mark and name, then Move up and Move down, as Reorder pinned chats has them. */
@Composable
private fun ReorderRow(
    name: String,
    index: Int,
    keys: List<String>,
    onMoved: (List<String>) -> Unit,
    mark: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    onOpen: (() -> Unit)? = null,
) {
    fun swapped(to: Int) = keys.toMutableList().apply { add(to, removeAt(index)) }
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 56.dp)
                .then(if (onOpen == null) Modifier else Modifier.clickable(onClickLabel = tr("Open"), onClick = onOpen))
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            mark()
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = ConduitColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
                }
            }
            if (onOpen != null) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = ConduitColors.TextSecondary)
            }
        }
        val spoken = listOfNotNull(name, detail).joinToString(", ")
        MoveArrow(up = true, label = "${tr("Move up")}: $spoken", enabled = index > 0) { onMoved(swapped(index - 1)) }
        MoveArrow(up = false, label = "${tr("Move down")}: $spoken", enabled = index < keys.lastIndex) { onMoved(swapped(index + 1)) }
    }
}

@Composable
private fun MoveArrow(up: Boolean, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.semantics { contentDescription = label }) {
        Icon(
            ConduitIcons.ArrowUp,
            contentDescription = null,
            tint = if (enabled) ConduitColors.TextPrimary else ConduitColors.TextTertiary,
            modifier = Modifier.size(20.dp).rotate(if (up) 0f else 180f),
        )
    }
}
