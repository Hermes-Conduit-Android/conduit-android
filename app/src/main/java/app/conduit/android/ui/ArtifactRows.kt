package app.conduit.android.ui

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.ArtifactItem
import app.conduit.android.data.ArtifactKind
import app.conduit.android.data.ArtifactSource
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import coil3.ImageLoader
import coil3.compose.AsyncImage
import android.text.format.DateFormat
import java.util.Date

/** A day's heading, its pictures' grid, then its rows (iOS `section`). */
@Composable
internal fun ArtifactDaySection(
    title: String,
    items: List<ArtifactItem>,
    chatIsOpen: Boolean,
    imageLoader: ImageLoader,
    busyId: String?,
    onOpen: (ArtifactItem) -> Unit,
    onSave: (ArtifactItem) -> Unit,
    onShare: (ArtifactItem) -> Unit,
    onCopy: (ArtifactItem) -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            text = title,
            color = ConduitColors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
        )
        val visual = items.filter { it.isVisual }
        if (visual.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (row in visual.chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (item in row) {
                            Box(modifier = Modifier.weight(1f)) {
                                ArtifactTile(
                                    item = item,
                                    imageLoader = imageLoader,
                                    busy = busyId == item.id,
                                    onOpen = { onOpen(item) },
                                    onSave = { onSave(item) },
                                    onShare = { onShare(item) },
                                    onCopy = { onCopy(item) },
                                )
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (item in items.filter { !it.isVisual }) {
                ArtifactRow(
                    item = item,
                    detail = artifactDetail(context, item, chatIsOpen),
                    busy = busyId == item.id,
                    onOpen = { onOpen(item) },
                    onSave = { onSave(item) },
                    onShare = { onShare(item) },
                    onCopy = { onCopy(item) },
                )
            }
        }
    }
}

/** A picture's or video's square tile (iOS `tile` + `ArtifactThumbnail`). */
@Composable
internal fun ArtifactTile(
    item: ArtifactItem,
    imageLoader: ImageLoader,
    busy: Boolean,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val model = item.openPath ?: item.url
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(14.dp))
            .background(ConduitColors.overlay(0.08f))
            .border(1.dp, ConduitColors.overlay(0.08f), RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onOpen, onLongClick = { menuOpen = true }),
    ) {
        if (model != null && item.kind == ArtifactKind.Image) {
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                imageLoader = imageLoader,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                if (item.kind == ArtifactKind.Video) ConduitIcons.PlayCircleFill else ConduitIcons.DocText,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.align(Alignment.Center).size(26.dp),
            )
        }
        if (item.kind != ArtifactKind.Image || model == null) {
            Text(
                text = item.name,
                color = ConduitColors.TextPrimary.copy(alpha = 0.85f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(7.dp),
            )
        }
        if (!item.canOpen) {
            Text(
                text = tr("Missing"),
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center).size(20.dp),
                color = ConduitColors.Accent,
                strokeWidth = 2.dp,
            )
        }
        ArtifactMenu(
            item = item,
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            onOpen = onOpen,
            onSave = onSave,
            onShare = onShare,
            onCopy = onCopy,
        )
    }
}

/** A file row: its kind's glyph, name and details, and its menu (iOS `row`). */
@Composable
internal fun ArtifactRow(
    item: ArtifactItem,
    detail: String,
    busy: Boolean,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .background(ConduitColors.overlay(0.055f), RoundedCornerShape(16.dp))
                .border(1.dp, ConduitColors.overlay(0.08f), RoundedCornerShape(16.dp))
                .combinedClickable(onClick = onOpen, onLongClick = { menuOpen = true })
                .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(artifactTint(item.kind).copy(alpha = 0.16f), RoundedCornerShape(11.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    artifactIcon(item.kind),
                    contentDescription = null,
                    tint = artifactTint(item.kind),
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    color = ConduitColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = detail,
                    color = ConduitColors.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(16.dp).size(16.dp),
                    color = ConduitColors.TextSecondary,
                    strokeWidth = 1.5.dp,
                )
            } else {
                Box(
                    modifier = Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { menuOpen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        ConduitIcons.Ellipsis,
                        contentDescription = tr("More"),
                        tint = ConduitColors.TextSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        ArtifactMenu(
            item = item,
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            onOpen = onOpen,
            onSave = onSave,
            onShare = onShare,
            onCopy = onCopy,
        )
    }
}

/** An artifact's menu, as iOS' context menu gives it. */
@Composable
internal fun ArtifactMenu(
    item: ArtifactItem,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    ConduitDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text(tr("Open")) },
            onClick = { onDismiss(); onOpen() },
        )
        if (item.path != null) {
            DropdownMenuItem(
                text = { Text(tr("Save to Files")) },
                onClick = { onDismiss(); onSave() },
            )
        }
        if (item.url != null) {
            DropdownMenuItem(
                text = { Text(tr("Share")) },
                onClick = { onDismiss(); onShare() },
            )
            DropdownMenuItem(
                text = { Text(tr("Copy Link")) },
                onClick = { onDismiss(); onCopy() },
            )
        } else if (item.path != null) {
            DropdownMenuItem(
                text = { Text(tr("Copy Path")) },
                onClick = { onDismiss(); onCopy() },
            )
        }
    }
}

private fun artifactDetail(context: Context, item: ArtifactItem, chatIsOpen: Boolean): String {
    val parts = ArrayList<String>()
    parts += item.kind.title
    if (item.source == ArtifactSource.Attached) parts += tr("You sent")
    if (!item.exists) {
        parts += tr("No longer on the host")
    } else if (item.kind != ArtifactKind.Link) {
        item.size?.let { parts += Formatter.formatShortFileSize(context, it) }
    }
    if (item.kind == ArtifactKind.Link) item.host?.let { parts += it }
    if (chatIsOpen) {
        parts += DateFormat.getTimeFormat(context).format(Date((item.date * 1000).toLong()))
    } else {
        item.sessionTitle.takeIf { it.isNotBlank() }?.let { parts += it }
    }
    return parts.joinToString(" · ")
}

private fun artifactIcon(kind: ArtifactKind): androidx.compose.ui.graphics.vector.ImageVector = when (kind) {
    ArtifactKind.Image -> ConduitIcons.Grid
    ArtifactKind.Video -> ConduitIcons.PlayCircleFill
    ArtifactKind.Audio -> ConduitIcons.Waveform
    ArtifactKind.Page -> ConduitIcons.Grid
    ArtifactKind.Document, ArtifactKind.File -> ConduitIcons.DocText
    ArtifactKind.Link -> ConduitIcons.Link
}

@Composable
private fun artifactTint(kind: ArtifactKind): Color = when (kind) {
    ArtifactKind.Page -> ConduitColors.Accent
    ArtifactKind.Document, ArtifactKind.File -> Color(0xFFF2574D)
    ArtifactKind.Audio -> Color(0xFF4D9BF2)
    ArtifactKind.Image, ArtifactKind.Video -> Color(0xFF9B7CF2)
    ArtifactKind.Link -> ConduitColors.TextSecondary
}
