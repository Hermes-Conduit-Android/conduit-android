package app.conduit.android.ui.cards

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Build
import android.util.SizeF
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.launch.AgentWidgetChart
import app.conduit.android.launch.AgentWidgetColors
import app.conduit.android.launch.AgentWidgetJobService
import app.conduit.android.launch.AgentWidgetOpenBus
import app.conduit.android.launch.AgentWidgetPictures
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.launch.AgentWidgetRefresh
import app.conduit.android.ui.AgentWidgetHealthDialog
import app.conduit.android.ui.LocalFarDashboard
import app.conduit.android.ui.farAuthorProfile
import app.conduit.android.ui.healthNotice
import app.conduit.android.ui.needsHealthAccess
import app.conduit.android.ui.permissions
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun canPin(context: android.content.Context) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
    AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported

/**
 * The chat card for an agent-built widget (#365): a preview of the spec the
 * agent returned in a ```conduit-widget fence, with "Add to home screen"
 * (Android's pin-widget flow) or "Update widget" when the spec edits an
 * existing one. The card is drawn by the same rules the home-screen widget
 * uses, so what you see here is what gets pinned.
 */
@Composable
fun AgentWidgetCard(spec: AgentWidgetSpec, cardKey: String? = null, dashboardId: String? = null, authorProfile: String? = null) {
    val context = LocalContext.current
    val inApp = LocalActivity.current is MainActivity
    val app = context.applicationContext as? ConduitApp
    val far = LocalFarDashboard.current
    val activeDashboard = dashboardId ?: far?.id ?: app?.dashboardRegistry?.activeId().orEmpty()
    // Another combined dashboard's widget asks the profile whose chat wrote it: the active one belongs to the dashboard on screen.
    val profile = if (far != null) farAuthorProfile(far, authorProfile) else app?.connection?.savedCredentials()?.profile
        ?: app?.credentialStore?.load()?.profile
        ?: "default"
    // The record this card saved (or the same-dashboard widget the spec edits); re-read on every store change.
    // Saveable, and remembered by dashboard, profile, chat, message and segment, so a card re-created
    // after Show less / Show more still finds its record after the widget was edited on its page.
    val recordKey = cardKey?.let { "$activeDashboard|$profile|$it" }
    var savedId by rememberSaveable(spec, recordKey) {
        mutableStateOf(recordKey?.let { AgentWidgetStore.cardRecordId(context, it) } ?: spec.id)
    }
    var pinRequested by remember(spec) { mutableStateOf(false) }
    val revision by AgentWidgetStore.revision.collectAsState()
    val record = remember(savedId, revision, activeDashboard) {
        (savedId?.let { AgentWidgetStore.get(context, it) }
            ?: AgentWidgetStore.findBySpec(context, spec, activeDashboard))
            ?.takeIf { it.dashboardId.equals(activeDashboard, ignoreCase = true) }
    }
    val notice = if (spec.health.isNotEmpty()) healthNotice(context) else null
    val scope = rememberCoroutineScope()
    var access by rememberSaveable(spec) { mutableStateOf(false) }
    fun place(saved: AgentWidgetRecord, another: Boolean = false) {
        if (!another && saved.placements.isNotEmpty()) {
            AgentWidgetJobService.schedulePeriodic(context)
            AgentWidgetProvider.refreshRecord(context, saved.id)
            AgentWidgetJobService.refreshNow(context, saved.id, nonce = saved.nonce)
            return
        }
        val manager = AppWidgetManager.getInstance(context)
        val provider = ComponentName(context, AgentWidgetProvider::class.java)
        pinRequested = canPin(context) &&
            run {
                if (!another) AgentWidgetStore.setPendingPin(context, saved.id)
                manager.requestPinAppWidget(provider, AgentWidgetProvider.pinExtras(context, saved),
                    AgentWidgetProvider.pinCallback(context, saved.id, saved.nonce))
            }
        if (!pinRequested) {
            Toast.makeText(context, tr("Pin the Conduit widget from your launcher"), Toast.LENGTH_LONG).show()
        }
    }
    if (access && record != null) {
        AgentWidgetHealthDialog(record) {
            access = false
            place(record)
        }
    }
    // Preview with only the state that would survive saving this spec for this profile.
    val state = record?.let { AgentWidgetLogic.stateAfterSaving(it, spec, profile) } ?: AgentWidgetState()
    CardFrame(title = AgentWidgetLogic.filled(spec, state.data ?: spec.data).title, source = null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val saved = record?.takeIf { it.profile == profile && it.spec.pictures == spec.pictures }
            AgentWidgetBlocks(saved?.copy(spec = spec, state = state)
                ?: AgentWidgetRecord("", spec, activeDashboard, profile, state = state))
            if (spec.truncated) {
                Text(tr("Only the first 20 blocks are shown"), color = ConduitColors.TextSecondary, fontSize = 12.sp)
            }
            // What saving grants, shown before the user agrees to it.
            Text(text = tr("What this widget does:"), color = ConduitColors.TextSecondary, fontSize = 11.sp)
            for (line in permissions(spec, record?.spec)) {
                Text(text = "• $line", color = ConduitColors.TextSecondary, fontSize = 12.sp)
            }
            if (notice != null) Text(notice, color = ConduitColors.TextSecondary, fontSize = 12.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WidgetCardButton(
                    label = if (record?.placements.isNullOrEmpty()) tr("Add to home screen") else tr("Update widget"),
                    primary = true,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (activeDashboard.isBlank()) {
                            Toast.makeText(context, tr("Sign in to a dashboard first"), Toast.LENGTH_LONG).show()
                            return@WidgetCardButton
                        }
                        val saved = AgentWidgetStore.createOrUpdate(context, spec, activeDashboard, profile, existingId = record?.id)
                        savedId = saved.id
                        recordKey?.let { AgentWidgetStore.rememberCardRecordId(context, it, saved.id) }
                        if (spec.health.isEmpty() || notice != null) place(saved)
                        else if (record == null) access = true
                        else scope.launch {
                            val grants = AgentWidgetRefresh.healthPermissions(context).orEmpty()
                            if (spec.needsHealthAccess(grants)) access = true else place(saved)
                        }
                    },
                )
                if (record != null) {
                    Spacer(Modifier.width(8.dp))
                    WidgetCardButton(
                        label = tr("Edit"),
                        primary = false,
                        modifier = Modifier.weight(0.6f),
                        onClick = {
                            if (inApp) AgentWidgetOpenBus.set(record.id)
                            else AgentWidgetProvider.openWidgetPage(context, record.id)
                        },
                    )
                }
            }
            if (record != null && record.placements.isNotEmpty() && canPin(context)) {
                WidgetCardButton(tr("Add another"), primary = false, modifier = Modifier.fillMaxWidth()) {
                    place(record, another = true)
                }
            }
            val note = when {
                record != null && record.placements.isNotEmpty() -> tr("On your home screen. Tap Edit to change it.")
                pinRequested -> tr("Finish placing it on your home screen.")
                else -> null
            }
            if (note != null) {
                Text(text = note, color = ConduitColors.TextSecondary, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun AgentWidgetBlocks(record: AgentWidgetRecord) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth.value
        val spec = record.spec
        if (spec.usesLauncherPreview) {
            val name = spec.pictureName(record.state.data ?: spec.data, width >= AgentWidgetProvider.WIDE)
            androidx.compose.runtime.key(record, name) { PicturePreview(record, width, name) }
        } else PreviewBlocks(spec, record.state)
    }
}

@Composable
private fun PicturePreview(record: AgentWidgetRecord, width: Float, name: String?) {
    val spec = record.spec
    val context = LocalContext.current
    val frames = remember(record) { AgentWidgetPictures.frames(record, record.shown) }
    // Every icon, so the request never depends on a health total.
    val names = spec.layout.values.mapNotNullTo(mutableSetOf()) { it.icon?.picture } + listOfNotNull(name)
    var attempt by remember(record, names) { mutableStateOf(0) }
    var height by remember(width) { mutableStateOf(0) }
    val sources by produceState<Map<String, Bitmap>?>(null, record, names, attempt) {
        value = withContext(Dispatchers.IO) {
            val app = context.applicationContext as? ConduitApp
            names.mapNotNull { key ->
                val saved = if (record.id.isEmpty()) null else AgentWidgetPictures.cached(context, record, key)
                val image = saved ?: if (attempt > 0 && app != null) {
                    AgentWidgetPictures.read(app, record, key)?.let { AgentWidgetPictures.decode(it, record) }
                } else null
                image?.let { key to it }
            }.toMap()
        }
    }
    val density = context.resources.displayMetrics.density
    val icons = remember(sources, frames, density) {
        AgentWidgetPictures.icons(frames, sources.orEmpty(), density, 250_000)
    }
    val source = sources?.get(name)
    val fade = source != null && height * source.width > width * density * source.height
    val bitmap by produceState<Bitmap?>(null, source, width, fade, spec.colors) {
        value = if (source == null) null else withContext(Dispatchers.IO) {
            AgentWidgetPictures.crops(source, listOf(SizeF(width, 0f)), density, 750_000).values.single().also {
                AgentWidgetPictures.shade(it, width, requireNotNull(AgentWidgetColors.palette(context, spec.colors, true)), fade)
            }
        }
    }
    Column {
        AndroidView(
            factory = { android.widget.FrameLayout(it) },
            modifier = Modifier.fillMaxWidth().onSizeChanged { height = it.height },
        ) { host ->
            host.removeAllViews()
            val views = AgentWidgetProvider.preview(host.context, record, width, bitmap, icons)
            host.addView(views.apply(host.context, host))
        }
        if (names.isNotEmpty() && sources != null && sources!!.size < names.size) {
            val failed = attempt > 0
            if (failed) Text(tr("Couldn't load picture"))
            androidx.compose.material3.TextButton(onClick = { attempt++ }) {
                Text(if (failed) tr("Try again") else tr("Preview picture"))
            }
        }
    }
}

@Composable
private fun PreviewBlocks(spec: AgentWidgetSpec, state: AgentWidgetState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in AgentWidgetLogic.filled(spec, state.data ?: spec.data).blocks) {
            when (block) {
                is AgentWidgetBlock.Repeat, is AgentWidgetBlock.Badge, is AgentWidgetBlock.Countdown -> continue
                is AgentWidgetBlock.Text -> PreviewText(block.label, AgentWidgetLogic.textValue(block, state).ifBlank { "…" })
                is AgentWidgetBlock.ListBlock -> PreviewText(block.label, AgentWidgetLogic.listText(block, state).ifBlank { "…" })
                is AgentWidgetBlock.Stat -> PreviewStat(block)
                is AgentWidgetBlock.Progress -> PreviewProgress(block)
                is AgentWidgetBlock.Chart -> PreviewChart(block)
                is AgentWidgetBlock.Counter -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = block.label,
                        color = ConduitColors.TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    val value = AgentWidgetLogic.counterValue(block, state)
                    Text(
                        text = block.unit?.let { "$value $it" } ?: value.toString(),
                        color = ConduitColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                is AgentWidgetBlock.Button -> Text(
                    text = block.label,
                    color = ConduitColors.Accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ConduitColors.CardFill)
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                )
                is AgentWidgetBlock.Input -> Text(
                    text = block.placeholder,
                    color = ConduitColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ConduitColors.CardFill)
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun PreviewText(label: String?, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        PreviewNote(label)
        Text(text = value, color = ConduitColors.TextPrimary, fontSize = 14.sp)
    }
}

/** A label or caption, or nothing. */
@Composable
private fun PreviewNote(text: String?, modifier: Modifier = Modifier, align: TextAlign? = null) {
    if (text != null) Text(text, modifier, color = ConduitColors.TextSecondary, fontSize = 11.sp, textAlign = align)
}

@Composable
private fun PreviewStat(block: AgentWidgetBlock.Stat) {
    Column {
        PreviewNote(block.label)
        Row {
            Text(
                text = block.value.ifEmpty { "…" },
                color = ConduitColors.TextPrimary,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
            )
            block.unit?.let {
                Text(it, Modifier.alignByBaseline().padding(start = 4.dp), color = ConduitColors.TextSecondary, fontSize = 14.sp)
            }
            AgentWidgetLogic.delta(block)?.let { delta ->
                Text(
                    text = delta.text,
                    color = when (delta.good) {
                        null -> ConduitColors.TextSecondary
                        true -> ConduitColors.Success
                        false -> ConduitColors.Destructive
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.alignByBaseline().padding(start = 10.dp).semantics { contentDescription = delta.spoken },
                )
            }
        }
        PreviewNote(block.caption)
    }
}

@Composable
private fun PreviewProgress(block: AgentWidgetBlock.Progress) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PreviewNote(block.label.orEmpty(), Modifier.weight(1f))
            Text(AgentWidgetLogic.percent(block), color = ConduitColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        val shape = RoundedCornerShape(4.dp)
        Box(Modifier.fillMaxWidth().height(8.dp).clip(shape).background(ConduitColors.CardFill)) {
            val filled = (AgentWidgetLogic.fraction(block) ?: 0.0).toFloat()
            Box(Modifier.fillMaxWidth(filled).fillMaxHeight().clip(shape).background(ConduitColors.Accent))
        }
        if (block.startLabel != null || block.caption != null || block.endLabel != null) {
            Row {
                PreviewNote(block.startLabel)
                PreviewNote(block.caption.orEmpty(), Modifier.weight(1f), TextAlign.Center)
                PreviewNote(block.endLabel)
            }
        }
    }
}

@Composable
private fun PreviewChart(block: AgentWidgetBlock.Chart) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        PreviewNote(block.label)
        val color = ConduitColors.Accent.toArgb()
        Canvas(Modifier.fillMaxWidth().height(72.dp).semantics { contentDescription = AgentWidgetLogic.chartDescription(block) }) {
            AgentWidgetChart.draw(drawContext.canvas.nativeCanvas, block, size.width, size.height, density, color)
        }
        PreviewNote(block.caption)
    }
}

@Composable
private fun WidgetCardButton(
    label: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Text(
        text = label,
        color = if (primary) ConduitColors.OnAccent else ConduitColors.TextPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (primary) ConduitColors.Accent else ConduitColors.CardFill)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        textAlign = TextAlign.Center,
    )
}
