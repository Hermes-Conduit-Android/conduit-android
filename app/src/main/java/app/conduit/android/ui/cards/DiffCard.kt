package app.conduit.android.ui.cards

import app.conduit.android.data.trf
import app.conduit.android.data.tr
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.conduit.android.proto.CardDiff
import app.conduit.android.proto.CardDiffFile
import app.conduit.android.proto.CardDiffHunk
import app.conduit.android.proto.CardDiffKind
import app.conduit.android.proto.CardDiffLine
import app.conduit.android.proto.CardDiffStatus
import app.conduit.android.proto.DiffCard
import app.conduit.android.ui.ConduitIcons
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import java.text.NumberFormat
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/*
 * How the diff card looks (iOS `Conduit/Cards/RichDiffCardViews.swift`). In
 * the chat the card is drawn from what it carries, so it holds one height
 * from its first frame: a summary, then one small file's first lines, or a
 * row per file. A tap opens the sheet, where every file folds open to
 * numbered lines with the changed words picked out.
 *
 * The host read of a longer diff (iOS `RichDiffLoader`,
 * `RichDiffCard.swift:231-281`) is not part of this slice: a card that only
 * lists its files has no lines to unfold yet.
 */

/** What the chat shows before "Show all": a single file's lines, or a row per file (`RichDiffCardViews.swift:21-24`). */
private const val ShownLines = 20
private const val ShownFiles = 6

/** Past this many lines a file starts folded, when there are others (`RichDiffCardViews.swift:441-442`). */
private const val FoldedLines = 400

/** iOS' `.green` and `.red`, the same values the chart palette already uses (`InfoCardViews.kt:233, 236`). */
private val DiffGreen = Color(0xFF30D158)
private val DiffRed = Color(0xFFFF453A)

// MARK: - The card (`RichDiffCard`, RichDiffCardViews.swift:18-100)

@Composable
fun DiffCardView(card: DiffCard) {
    val diff = card.diff
    var opened by remember(card.id) { mutableStateOf<Int?>(null) }
    var sheetOpen by remember(card.id) { mutableStateOf(false) }
    fun open(file: Int?) {
        opened = file
        sheetOpen = true
    }
    CardFrame(title = card.title, source = card.source) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DiffSummary(diff)
            val single = diff.files.singleOrNull()
            if (single != null && single.hunks.isNotEmpty()) {
                SingleFile(single, onOpen = ::open)
            } else {
                FileRows(diff, onOpen = ::open)
            }
        }
    }
    if (sheetOpen) {
        DiffSheet(card = card, diff = diff, focus = opened, onClose = { sheetOpen = false })
    }
}

@Composable
private fun SingleFile(file: CardDiffFile, onOpen: (Int?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DiffFileRow(
            file = file,
            opens = true,
            modifier = Modifier.clickable(onClickLabel = tr("Opens the changes")) { onOpen(file.id) },
        )
        DiffLinesPreview(file)
        if (file.lineCount > ShownLines) {
            Text(
                text = trf("Show all %s lines", file.lineCount),
                color = ConduitColors.Accent,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onOpen(file.id) },
            )
        }
    }
}

@Composable
private fun FileRows(diff: CardDiff, onOpen: (Int?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        diff.files.take(ShownFiles).forEach { file ->
            if (diff.opensWhole) {
                DiffFileRow(
                    file = file,
                    opens = true,
                    modifier = Modifier.clickable(onClickLabel = tr("Opens the changes")) { onOpen(file.id) },
                )
            } else {
                DiffFileRow(file = file, opens = false)
            }
        }
        val moreCount = diff.fileCount - minOf(diff.files.size, ShownFiles)
        if (moreCount > 0) {
            val more = trf("%s more files", moreCount)
            if (diff.opensWhole) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 36.dp)
                        .clickable { onOpen(if (diff.files.size > ShownFiles) ShownFiles else null) },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(text = more, color = ConduitColors.Accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Text(text = more, color = ConduitColors.TextSecondary, fontSize = 15.sp)
            }
        }
    }
}

// MARK: - The summary (`RichDiffSummary`, RichDiffCardViews.swift:108-153)

@Composable
internal fun DiffSummary(diff: CardDiff) {
    val blocks = diffBlocks(diff.added, diff.removed)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = trf("%s files changed", diff.fileCount),
            color = ConduitColors.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        DiffCounts(added = diff.added, removed = diff.removed)
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            repeat(5) { index ->
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(blockColor(index, blocks)),
                )
            }
        }
    }
}

/** Green blocks for the share added, red for removed, grey past them (`RichDiffCardViews.swift:131-152`). */
internal fun diffBlocks(added: Int, removed: Int): Pair<Int, Int> {
    val total = added + removed
    if (total <= 0) return 0 to 0
    var green = (added.toDouble() / total * 5).roundToInt()
    var red = 5 - green
    if (added > 0 && green == 0) {
        green = 1
        red = 4
    }
    if (removed > 0 && red == 0) {
        red = 1
        green = 4
    }
    // A small change doesn't fill the bar.
    if (total < 5) {
        green = minOf(green, added)
        red = minOf(red, removed)
    }
    return green to red
}

private fun blockColor(index: Int, blocks: Pair<Int, Int>): Color {
    val (added, removed) = blocks
    if (index < added) return DiffGreen
    if (index < added + removed) return DiffRed
    return ConduitColors.TextPrimary.copy(alpha = 0.15f)
}

/** "+12 −4", green and red (`RichDiffCounts`, RichDiffCardViews.swift:155-173). */
@Composable
internal fun DiffCounts(added: Int, removed: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = trf("%s lines added, %s lines removed", added, removed)
        },
    ) {
        Text(
            text = "+${formattedNumber(added)}",
            color = DiffGreen,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = "\u2212${formattedNumber(removed)}",
            color = DiffRed,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

private fun formattedNumber(value: Int): String = NumberFormat.getInstance().format(value)

// MARK: - A file's row (`RichDiffFileRow`, RichDiffCardViews.swift:175-256)

@Composable
internal fun DiffFileRow(file: CardDiffFile, opens: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = fileIcon(file),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = fileTint(file),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = file.name,
                color = ConduitColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            fileDetail(file)?.let {
                Text(
                    text = it,
                    color = ConduitColors.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }
        statusName(file)?.let {
            Text(text = it, color = fileTint(file), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
        if (!file.binary) DiffCounts(added = file.added, removed = file.removed)
        if (opens) {
            Icon(
                imageVector = ConduitIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = ConduitColors.TextTertiary,
            )
        }
    }
}

/** The folder, or where a renamed file came from (`RichDiffCardViews.swift:221-226`). */
private fun fileDetail(file: CardDiffFile): String? =
    if (file.status == CardDiffStatus.Renamed && file.oldPath != null) "\u2190 ${file.oldPath}" else file.folder

private fun fileIcon(file: CardDiffFile) = when {
    file.binary -> ConduitIcons.DocFill
    file.status == CardDiffStatus.Added -> ConduitIcons.PlusSquare
    file.status == CardDiffStatus.Deleted -> ConduitIcons.MinusSquare
    file.status == CardDiffStatus.Renamed -> ConduitIcons.ArrowRightSquare
    else -> ConduitIcons.Compose
}

private fun fileTint(file: CardDiffFile): Color = when {
    file.status == CardDiffStatus.Added -> DiffGreen
    file.status == CardDiffStatus.Deleted -> DiffRed
    file.status == CardDiffStatus.Renamed -> ConduitColors.Accent
    else -> ConduitColors.TextSecondary
}

private fun statusName(file: CardDiffFile): String? = when {
    file.binary -> tr("Binary")
    file.status == CardDiffStatus.Added -> tr("New")
    file.status == CardDiffStatus.Deleted -> tr("Deleted")
    file.status == CardDiffStatus.Renamed -> tr("Renamed")
    else -> null
}

// MARK: - A single file's preview (`RichDiffLinesPreview`, RichDiffCardViews.swift:258-272)

@Composable
private fun DiffLinesPreview(file: CardDiffFile) {
    val digits = diffDigits(file)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, ConduitColors.TextPrimary.copy(alpha = 0.08f), RoundedCornerShape(10.dp)),
    ) {
        diffRows(file, limit = ShownLines).forEach { row ->
            DiffRowView(row = row, digits = digits, wraps = true)
        }
    }
}

// MARK: - Rows (`RichDiffRow`, RichDiffCardViews.swift:276-303)

/** One row of a file's changes: a hunk's bar, a line, or the unchanged lines between two hunks. */
internal sealed interface DiffRow {
    data class Hunk(val hunk: CardDiffHunk) : DiffRow
    data class Line(val line: CardDiffLine) : DiffRow
    data class Unchanged(val count: Int) : DiffRow
}

/** A file's rows in order, the first `limit` lines at most. */
internal fun diffRows(file: CardDiffFile, limit: Int = Int.MAX_VALUE): List<DiffRow> {
    val rows = mutableListOf<DiffRow>()
    var left = limit
    for ((index, hunk) in file.hunks.withIndex()) {
        if (left <= 0) break
        rows += DiffRow.Hunk(hunk)
        hunk.lines.take(left).forEach { rows += DiffRow.Line(it) }
        left -= minOf(left, hunk.lines.size)
        if (left > 0) file.unchangedAfter(index)?.let { rows += DiffRow.Unchanged(it) }
    }
    return rows
}

/** How many digits the file's largest line number has, so its numbers line up. */
internal fun diffDigits(file: CardDiffFile): Int {
    val largest = file.hunks
        .flatMap { it.lines }
        .maxOfOrNull { maxOf(it.old ?: 0, it.new ?: 0) } ?: 0
    return maxOf(largest.toString().length, 2)
}

@Composable
private fun DiffRowView(row: DiffRow, digits: Int, wraps: Boolean) {
    when (row) {
        is DiffRow.Hunk -> {
            Text(
                text = row.hunk.header,
                color = ConduitColors.TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ConduitColors.Accent.copy(alpha = 0.08f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        is DiffRow.Line -> DiffLineView(line = row.line, digits = digits, wraps = wraps)
        is DiffRow.Unchanged -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ConduitColors.TextPrimary.copy(alpha = 0.04f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = ConduitIcons.Ellipsis,
                    contentDescription = null,
                    modifier = Modifier.size(11.dp),
                    tint = ConduitColors.TextSecondary,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = trf("%s unchanged lines", row.count),
                    color = ConduitColors.TextSecondary,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

// MARK: - A line (`RichDiffLineView`, RichDiffCardViews.swift:340-427)

@Composable
private fun DiffLineView(line: CardDiffLine, digits: Int, wraps: Boolean) {
    val clipboard = LocalClipboardManager.current
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(lineBackground(line.kind))
                .pointerInput(line) { detectTapGestures(onLongPress = { menu = true }) }
                .padding(vertical = 1.dp)
                .clearAndSetSemantics { contentDescription = "${kindName(line.kind)}, ${line.text}" },
            verticalAlignment = Alignment.Top,
        ) {
            LineNumber(value = line.old, digits = digits)
            LineNumber(value = line.new, digits = digits)
            Text(
                text = sign(line.kind),
                color = signColor(line.kind),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                modifier = Modifier.width(14.dp),
            )
            Text(
                text = highlighted(line),
                color = ConduitColors.TextPrimary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = if (wraps) Int.MAX_VALUE else 1,
                softWrap = wraps,
                modifier = Modifier
                    .then(if (wraps) Modifier.weight(1f) else Modifier)
                    .padding(end = 8.dp),
            )
        }
        ConduitDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(tr("Copy Line")) },
                leadingIcon = { Icon(ConduitIcons.Copy, contentDescription = null) },
                onClick = {
                    clipboard.setText(AnnotatedString(line.text))
                    menu = false
                },
            )
        }
    }
}

/** A line's number in a column as wide as the file's largest (`RichDiffCardViews.swift:374-383`). */
@Composable
private fun LineNumber(value: Int?, digits: Int) {
    Box(
        modifier = Modifier.padding(start = 6.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        // A template of the widest number holds the column's width.
        Text(
            text = "8".repeat(digits),
            color = Color.Transparent,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Text(
            text = value?.toString() ?: "",
            color = ConduitColors.TextTertiary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
    }
}

private fun sign(kind: CardDiffKind): String = when (kind) {
    CardDiffKind.Added -> "+"
    CardDiffKind.Removed -> "\u2212"
    CardDiffKind.Context -> " "
}

private fun signColor(kind: CardDiffKind): Color = when (kind) {
    CardDiffKind.Added -> DiffGreen
    CardDiffKind.Removed -> DiffRed
    CardDiffKind.Context -> ConduitColors.TextSecondary
}

private fun lineBackground(kind: CardDiffKind): Color = when (kind) {
    CardDiffKind.Added -> DiffGreen.copy(alpha = 0.13f)
    CardDiffKind.Removed -> DiffRed.copy(alpha = 0.13f)
    CardDiffKind.Context -> Color.Transparent
}

private fun kindName(kind: CardDiffKind): String = when (kind) {
    CardDiffKind.Added -> tr("Added")
    CardDiffKind.Removed -> tr("Removed")
    CardDiffKind.Context -> tr("Unchanged")
}

/**
 * The line, with the part it changed picked out behind it
 * (`RichDiffCardViews.swift:417-426`). iOS colors the code itself by its
 * language; this slice draws the lines plain.
 */
private fun highlighted(line: CardDiffLine): AnnotatedString {
    val changed = line.changed ?: return AnnotatedString(line.text)
    val count = line.text.codePointCount(0, line.text.length)
    if (changed.first < 0 || changed.last >= count) return AnnotatedString(line.text)
    val start = line.text.offsetByCodePoints(0, changed.first)
    val end = line.text.offsetByCodePoints(0, changed.last + 1)
    val background = if (line.kind == CardDiffKind.Added) {
        DiffGreen.copy(alpha = 0.3f)
    } else {
        DiffRed.copy(alpha = 0.3f)
    }
    return buildAnnotatedString {
        append(line.text)
        addStyle(SpanStyle(background = background), start, end)
    }
}

// MARK: - The sheet (`RichDiffSheet`, RichDiffCardViews.swift:429-653)

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun DiffSheet(card: DiffCard, diff: CardDiff, focus: Int?, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var wraps by remember { mutableStateOf(true) }
    var folded by remember(diff, focus) { mutableStateOf(foldedDefaults(diff, focus)) }
    var menuOpen by remember { mutableStateOf(false) }

    LaunchedEffect(focus) {
        // Laid out first, then moved to the file tapped (`RichDiffCardViews.swift:638-641`).
        if (focus != null && focus > 0) listState.scrollToItem(sheetIndex(diff.files, folded, focus))
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(color = ConduitColors.Background, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                CenterAlignedTopAppBar(
                    title = {
                        Text(
                            text = card.title ?: tr("Changes"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    actions = {
                        TextButton(onClick = onClose) { Text(tr("Done")) }
                        Box {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(
                                    imageVector = ConduitIcons.EllipsisCircle,
                                    contentDescription = tr("More"),
                                )
                            }
                            ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(tr("Wrap Lines")) },
                                    leadingIcon = { Icon(ConduitIcons.TextWordSpacing, contentDescription = null) },
                                    trailingIcon = {
                                        if (wraps) Icon(ConduitIcons.CheckCircle, contentDescription = null)
                                    },
                                    onClick = {
                                        wraps = !wraps
                                        menuOpen = false
                                    },
                                )
                                if (diff.files.size > 1) {
                                    Text(
                                        text = tr("Files"),
                                        color = ConduitColors.TextSecondary,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                    )
                                    diff.files.forEach { file ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(file.path, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            },
                                            onClick = {
                                                folded = folded - file.id
                                                menuOpen = false
                                                scope.launch {
                                                    listState.animateScrollToItem(
                                                        sheetIndex(diff.files, folded, file.id),
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = ConduitColors.Background,
                        titleContentColor = ConduitColors.TextPrimary,
                        actionIconContentColor = ConduitColors.TextPrimary,
                    ),
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).navigationBarsPadding(),
                ) {
                    item(key = "summary") {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DiffSummary(diff)
                            card.source?.let { CardSourceLine(it) }
                        }
                    }
                    diff.files.forEach { file ->
                        stickyHeader(key = "file-${file.id}") {
                            DiffFileHeader(
                                file = file,
                                folded = folded.contains(file.id),
                                onToggle = {
                                    folded = if (folded.contains(file.id)) {
                                        folded - file.id
                                    } else {
                                        folded + file.id
                                    }
                                },
                                onCopyChanges = { clipboard.setText(AnnotatedString(file.patch)) },
                                onCopyPath = { clipboard.setText(AnnotatedString(file.path)) },
                            )
                        }
                        if (!folded.contains(file.id)) {
                            item(key = "body-${file.id}") {
                                FileBody(file = file, wraps = wraps)
                            }
                        }
                    }
                    if (diff.moreFiles > 0) {
                        item(key = "more") {
                            Text(
                                text = trf("%s more files", diff.moreFiles),
                                color = ConduitColors.TextSecondary,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffFileHeader(
    file: CardDiffFile,
    folded: Boolean,
    onToggle: () -> Unit,
    onCopyChanges: () -> Unit,
    onCopyPath: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(ConduitColors.Surface)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onToggle)
                .semantics {
                    heading()
                    stateDescription = if (folded) tr("Collapsed") else tr("Expanded")
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (folded) ConduitIcons.ChevronRight else ConduitIcons.ChevronDown,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = ConduitColors.TextSecondary,
            )
            DiffFileRow(file = file, opens = false, modifier = Modifier.weight(1f))
        }
        if (file.hunks.isNotEmpty()) {
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(
                        imageVector = ConduitIcons.Ellipsis,
                        contentDescription = tr("More"),
                        tint = ConduitColors.TextSecondary,
                    )
                }
                ConduitDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(tr("Copy Changes")) },
                        leadingIcon = { Icon(ConduitIcons.Copy, contentDescription = null) },
                        onClick = {
                            onCopyChanges()
                            menu = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(tr("Copy Path")) },
                        leadingIcon = { Icon(ConduitIcons.Folder, contentDescription = null) },
                        onClick = {
                            onCopyPath()
                            menu = false
                        },
                    )
                }
            }
        }
    }
}

/** A file's lines, wrapped or one long line (`RichDiffCardViews.swift:601-615`). */
@Composable
private fun FileBody(file: CardDiffFile, wraps: Boolean) {
    if (file.binary) {
        DiffNote(tr("A binary file: no lines to show."))
        return
    }
    if (file.hunks.isEmpty()) {
        DiffNote(tr("No lines changed."))
        return
    }
    val digits = diffDigits(file)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (wraps) Modifier else Modifier.horizontalScroll(rememberScrollState())),
    ) {
        diffRows(file).forEach { row ->
            DiffRowView(row = row, digits = digits, wraps = wraps)
        }
        if (file.cut) DiffNote(tr("Its other changes aren't shown."))
    }
}

@Composable
private fun DiffNote(text: String) {
    Text(
        text = text,
        color = ConduitColors.TextSecondary,
        fontSize = 13.sp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** Long, deleted and binary files start folded when there are others, except the one tapped (`RichDiffCardViews.swift:625-636`). */
private fun foldedDefaults(diff: CardDiff, focus: Int?): Set<Int> {
    if (diff.files.size <= 1) return emptySet()
    return diff.files
        .filter { file ->
            file.id != focus &&
                (file.binary || file.status == CardDiffStatus.Deleted || file.lineCount > FoldedLines)
        }
        .map { it.id }
        .toSet()
}

/** The LazyColumn item a file's header sits at, for a jump from the Files menu. */
private fun sheetIndex(files: List<CardDiffFile>, folded: Set<Int>, fileId: Int): Int {
    var index = 1
    for (file in files) {
        if (file.id == fileId) return index
        index += 1 + if (folded.contains(file.id)) 0 else 1
    }
    return 0
}
