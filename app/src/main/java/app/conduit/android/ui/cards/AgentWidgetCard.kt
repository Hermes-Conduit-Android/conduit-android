package app.conduit.android.ui.cards

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.SizeF
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.conduit.android.ConduitApp
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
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
import app.conduit.android.ui.theme.ConduitSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    fun place(saved: AgentWidgetRecord) {
        if (saved.appWidgetId != null) {
            // Already on the home screen: redraw it in place, no second placement.
            AgentWidgetJobService.schedulePeriodic(context)
            AgentWidgetProvider.refreshRecord(context, saved.id)
            AgentWidgetJobService.refreshNow(context, saved.id)
            return
        }
        val manager = AppWidgetManager.getInstance(context)
        val provider = ComponentName(context, AgentWidgetProvider::class.java)
        pinRequested = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.isRequestPinAppWidgetSupported &&
            run {
                AgentWidgetStore.setPendingPin(context, saved.id)
                manager.requestPinAppWidget(provider, null, AgentWidgetProvider.pinCallback(context, saved.id, saved.nonce))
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
                Text(tr("Only the first 12 blocks are shown"), color = ConduitColors.TextSecondary, fontSize = 12.sp)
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
                    label = if (record != null) tr("Update widget") else tr("Add to home screen"),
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
                        label = tr("Open"),
                        primary = false,
                        modifier = Modifier.weight(1f),
                        onClick = { AgentWidgetProvider.openWidgetPage(context, record.id) },
                    )
                }
            }
            val note = when {
                record?.appWidgetId != null && record.spec.tap != null -> tr("On your home screen. Tap Open here to edit it.")
                record?.appWidgetId != null -> tr("On your home screen. Tap it there to edit it.")
                pinRequested -> tr("Finish placing it on your home screen.")
                else -> null
            }
            if (note != null) {
                Text(text = note, color = ConduitColors.TextSecondary, fontSize = 12.sp)
            }
        }
    }
}

private val LocalColors = compositionLocalOf<AgentWidgetColors?> { null }
private val mainText @Composable get() = LocalColors.current?.let { Color(it.text) } ?: ConduitColors.TextPrimary
private val noteText @Composable get() = LocalColors.current?.let { Color(it.secondary) } ?: ConduitColors.TextSecondary
private val accent @Composable get() = LocalColors.current?.let { Color(it.accent) } ?: ConduitColors.Accent

@Composable
internal fun AgentWidgetBlocks(record: AgentWidgetRecord) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth.value
        val spec = record.spec
        val name = spec.pictureName(record.state.data ?: spec.data, width >= AgentWidgetProvider.WIDE)
        if (spec.usesLayout || name != null || spec.colors.isNotEmpty()) {
            androidx.compose.runtime.key(record, name) { PicturePreview(record, width, name) }
        } else PreviewBlocks(spec, record.state)
    }
}

@Composable
private fun PicturePreview(record: AgentWidgetRecord, width: Float, name: String?) {
    val spec = record.spec
    val context = LocalContext.current
    val frames = remember(record) { AgentWidgetPictures.frames(record, record.shown) }
    val names = frames.values.mapTo(mutableSetOf()) { it.name } + listOfNotNull(name)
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
    val colors = AgentWidgetColors.palette(context, spec.colors, bitmap != null)
    val frame = Modifier.fillMaxWidth().onSizeChanged { height = it.height }
    if (spec.usesLayout) {
        AndroidView(factory = { android.widget.FrameLayout(it) }, modifier = frame) { host ->
            host.removeAllViews()
            val views = AgentWidgetProvider.preview(host.context, record, width, bitmap, icons)
            host.addView(views.apply(host.context, host))
        }
    } else Box(frame.clip(RoundedCornerShape(22.dp))
        .background(colors?.let { Color(it.background) } ?: colorResource(R.color.widget_agent_surface))) {
        bitmap?.let {
            Image(it.asImageBitmap(), null, Modifier.matchParentSize(), alignment = Alignment.TopCenter, contentScale = ContentScale.FillWidth)
        }
        CompositionLocalProvider(LocalColors provides colors) {
            Box(Modifier.padding(14.dp)) { PreviewBlocks(spec, record.state) }
        }
    }
    if (names.isNotEmpty() && sources != null && sources!!.size < names.size) {
        val failed = attempt > 0
        if (failed) Text(tr("Couldn't load picture"))
        androidx.compose.material3.TextButton(onClick = { attempt++ }) {
            Text(if (failed) tr("Try again") else tr("Preview picture"))
        }
    }
}

@Composable
private fun PreviewBlocks(spec: AgentWidgetSpec, state: AgentWidgetState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in AgentWidgetLogic.filled(spec, state.data ?: spec.data, state).blocks) {
            when (block) {
                is AgentWidgetBlock.Text -> PreviewText(block.label, AgentWidgetLogic.textValue(block, state).ifBlank { "…" }, block.headline)
                is AgentWidgetBlock.ListBlock -> PreviewText(block.label, AgentWidgetLogic.listText(block, state).ifBlank { "…" })
                is AgentWidgetBlock.Repeat -> if (block.headline) {
                    Column {
                        PreviewText(null, block.text, true)
                        PreviewNote(block.caption)
                        Row(horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                            block.buttons.forEach { PreviewButton(it, Modifier.weight(1f)) }
                        }
                    }
                } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.weight(2f)) {
                        PreviewText(null, block.text, item = true)
                        PreviewNote(block.caption)
                    }
                    block.buttons.forEach { PreviewButton(it, Modifier.weight(1f)) }
                }
                is AgentWidgetBlock.Stat -> PreviewStat(block)
                is AgentWidgetBlock.Progress -> PreviewProgress(block)
                is AgentWidgetBlock.Chart -> PreviewChart(block)
                is AgentWidgetBlock.Counter -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = block.label,
                        color = mainText,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    val value = AgentWidgetLogic.counterValue(block, state)
                    Text(
                        text = block.unit?.let { "$value $it" } ?: value.toString(),
                        color = mainText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                is AgentWidgetBlock.Button -> PreviewButton(
                    block, Modifier.fillMaxWidth(), standalone = block.action !is AgentWidgetAction.Page,
                )
                is AgentWidgetBlock.Input -> Text(
                    text = block.placeholder,
                    color = LocalColors.current?.let { Color(it.ink(it.button)) } ?: noteText,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(LocalColors.current?.let { Color(it.button) } ?: ConduitColors.CardFill)
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                )
            }
        }
        if (spec.chat) {
            val colors = LocalColors.current
            val fill = colors?.let { Color(it.button) } ?: colorResource(R.color.widget_agent_fill)
            val icon = colors?.let { Color(it.ink(it.button)) } ?: colorResource(R.color.widget_agent_text)
            Image(painterResource(R.drawable.widget_agent_chat), tr("Open Bot Chat"),
                Modifier.align(Alignment.End).size(48.dp).background(fill, CircleShape).padding(12.dp),
                colorFilter = ColorFilter.tint(icon))
        }
    }
}

@Composable
private fun PreviewButton(button: AgentWidgetBlock.Button, modifier: Modifier, standalone: Boolean = false) {
    val colors = LocalColors.current ?: if (button.primary) AgentWidgetColors(LocalContext.current, emptyMap()) else null
    val fill = colors?.let { if (button.primary) it.accent else it.button }
    val plain = standalone && colors == null
    Text(
        button.label,
        color = if (colors != null && fill != null) Color(colors.ink(fill)) else if (plain) accent else mainText,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = if (plain) TextAlign.Start else TextAlign.Center,
        modifier = modifier.clip(RoundedCornerShape(12.dp))
            .background(fill?.let { Color(it) } ?: ConduitColors.CardFill)
            .padding(vertical = 10.dp, horizontal = if (plain) 12.dp else 4.dp),
    )
}

@Composable
private fun PreviewText(label: String?, value: String, headline: Boolean = false, item: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        PreviewNote(label)
        Text(value, color = mainText, fontSize = if (headline) 21.sp else 14.sp,
            fontFamily = if (headline) FontFamily.Serif else null,
            maxLines = if (headline || item) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
    }
}

/** A label or caption, or nothing. */
@Composable
private fun PreviewNote(text: String?, modifier: Modifier = Modifier, align: TextAlign? = null) {
    if (text != null) Text(text, modifier, color = noteText, fontSize = 11.sp, textAlign = align)
}

@Composable
private fun PreviewStat(block: AgentWidgetBlock.Stat) {
    Column {
        PreviewNote(block.label)
        Row {
            Text(
                text = block.value.ifEmpty { "…" },
                color = mainText,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
            )
            block.unit?.let {
                Text(it, Modifier.alignByBaseline().padding(start = 4.dp), color = noteText, fontSize = 14.sp)
            }
            AgentWidgetLogic.delta(block)?.let { delta ->
                Text(
                    text = delta.text,
                    color = if (LocalColors.current != null) mainText else when (delta.good) {
                        null -> noteText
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
            Text(AgentWidgetLogic.percent(block), color = mainText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        val shape = RoundedCornerShape(4.dp)
        Box(Modifier.fillMaxWidth().height(8.dp).clip(shape).background(LocalColors.current?.let { Color(it.button) } ?: ConduitColors.CardFill)) {
            val filled = (AgentWidgetLogic.fraction(block) ?: 0.0).toFloat()
            Box(Modifier.fillMaxWidth(filled).fillMaxHeight().clip(shape).background(accent))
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
        val color = accent.toArgb()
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
            .clip(shape)
            .background(if (primary) ConduitColors.Accent else ConduitColors.CardFill)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        textAlign = TextAlign.Center,
    )
}
