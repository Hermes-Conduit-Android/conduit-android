package app.conduit.android.ui.cards

import android.appwidget.AppWidgetManager
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetOp
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStatusValue
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.AgentWidgetTheme
import app.conduit.android.data.ResolvedWidgetTheme
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.AgentWidgetDraw
import app.conduit.android.launch.AgentWidgetJobService
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.ui.permissions
import app.conduit.android.ui.theme.ConduitColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Chat card for an agent-built widget (#365): WYSIWYG preview, permissions, and one-tap Pin/Update. */
@Composable
fun AgentWidgetCard(spec: AgentWidgetSpec, cardKey: String? = null, dashboardId: String? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val activeDashboard = dashboardId ?: app?.dashboardRegistry?.activeId().orEmpty()
    val profile = app?.connection?.savedCredentials()?.profile ?: app?.credentialStore?.load()?.profile ?: "default"
    val recordKey = cardKey?.let { "$activeDashboard|$profile|$it" }
    var savedId by rememberSaveable(spec, recordKey) {
        mutableStateOf(recordKey?.let { AgentWidgetStore.cardRecordId(context, it) } ?: spec.id)
    }
    var pinRequested by remember(spec) { mutableStateOf(false) }
    val revision by AgentWidgetStore.revision.collectAsState()
    val record = remember(savedId, revision, activeDashboard) {
        (savedId?.let { AgentWidgetStore.get(context, it) } ?: AgentWidgetStore.findBySpec(context, spec, activeDashboard))
            ?.takeIf { it.dashboardId.equals(activeDashboard, ignoreCase = true) }
    }
    CardFrame(title = spec.title, source = null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val previewRecord = record?.let { it.copy(state = AgentWidgetLogic.carryState(it.spec, spec, it.state)) }
            if (spec.style != null) {
                AgentWidgetPreviewSurface(spec, previewRecord, showHeaderInCard = false)
            } else {
                val cardTheme = ResolvedWidgetTheme(
                    backgroundColor = 0,
                    textColor = ConduitColors.TextPrimary.toArgb(),
                    mutedColor = ConduitColors.TextSecondary.toArgb(),
                    accentColor = ConduitColors.Accent.toArgb(),
                    surfaceColor = ConduitColors.CardFill.toArgb(),
                    borderColor = ConduitColors.CardStroke.toArgb(),
                )
                AgentWidgetBlocks(spec, previewRecord, theme = cardTheme)
            }

            Text(tr("What this widget does:"), color = ConduitColors.TextSecondary, fontSize = 11.sp)
            for (line in permissions(spec)) Text("• $line", color = ConduitColors.TextSecondary, fontSize = 12.sp)

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                WidgetCardButton(if (record != null) tr("Update widget") else tr("Add to home screen"), primary = true, Modifier.weight(1f)) {
                    if (activeDashboard.isBlank()) {
                        Toast.makeText(context, tr("Sign in to a dashboard first"), Toast.LENGTH_LONG).show()
                        return@WidgetCardButton
                    }
                    val saved = AgentWidgetStore.createOrUpdate(context, spec, activeDashboard, profile, existingId = record?.id)
                    savedId = saved.id
                    recordKey?.let { AgentWidgetStore.rememberCardRecordId(context, it, saved.id) }
                    if (saved.appWidgetId != null) {
                        AgentWidgetProvider.refreshRecord(context, saved.id)
                        AgentWidgetJobService.refreshNow(context, saved.id, saved.nonce)
                        return@WidgetCardButton
                    }
                    pinRequested = AgentWidgetProvider.requestPin(context, saved)
                    if (!pinRequested) Toast.makeText(context, tr("Pin the Conduit widget from your launcher"), Toast.LENGTH_LONG).show()
                }
                if (record != null) {
                    Spacer(Modifier.width(8.dp))
                    WidgetCardButton(tr("Open"), primary = false, Modifier.weight(1f)) { AgentWidgetProvider.openWidgetPage(context, record.id) }
                }
            }
            val note = when {
                record?.appWidgetId != null -> tr("On your home screen. Manage anytime in Settings > Agent widgets.")
                pinRequested -> tr("Finish placing it on your home screen.")
                else -> null
            }
            note?.let { Text(it, color = ConduitColors.TextSecondary, fontSize = 12.sp) }
        }
    }
}

/** Optional interactive callbacks passed from [app.conduit.android.ui.AgentWidgetScreen] to test-play previews. */
internal data class WidgetPreviewCallbacks(
    val onToggleChecklist: ((String, String) -> Unit)? = null,
    val onStepCounter: ((String, Int) -> Unit)? = null,
    val onFlipToggle: ((String) -> Unit)? = null,
    val onRunEvent: ((String?, List<AgentWidgetOp>, Map<String, JsonElement>) -> Unit)? = null,
    val onLaunchHtml: ((String) -> Unit)? = null,
)

@Composable
internal fun AgentWidgetPreviewSurface(
    spec: AgentWidgetSpec,
    record: AgentWidgetRecord?,
    modifier: Modifier = Modifier,
    showHeaderInCard: Boolean = true,
    callbacks: WidgetPreviewCallbacks = WidgetPreviewCallbacks(),
) {
    val theme = remember(spec.style) { AgentWidgetTheme.resolve(spec.style) }
    val shape = RoundedCornerShape(theme.cornerRadiusDp.dp)
    val needsBackdrop = theme.isTransparentBackground || ((theme.backgroundColor ushr 24) and 0xFF) < 220

    val inner: @Composable () -> Unit = {
        val bgMod = when {
            theme.gradientColors.size >= 2 -> {
                val colors = theme.gradientColors.map(::Color)
                val rad = Math.toRadians(theme.gradientAngle.toDouble())
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                Modifier.drawBehind {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val dx = cosA * cx
                    val dy = sinA * cy
                    drawRect(Brush.linearGradient(colors, start = Offset(cx - dx, cy - dy), end = Offset(cx + dx, cy + dy)))
                }
            }
            !theme.isTransparentBackground -> Modifier.background(Color(theme.backgroundColor), shape)
            else -> Modifier
        }
        val borderMod = if (theme.borderWidthDp > 0f && ((theme.borderColor ushr 24) and 0xFF) > 0) {
            Modifier.border(theme.borderWidthDp.dp, Color(theme.borderColor), shape)
        } else Modifier

        Column(
            Modifier.fillMaxWidth().clip(shape).then(bgMod).then(borderMod).padding(theme.paddingDp.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showHeaderInCard && theme.showHeader) {
                Text(
                    AgentWidgetLogic.interpolate(spec.title, spec, record?.state ?: AgentWidgetState()),
                    style = widgetTextStyle(theme, 15f, FontWeight.Bold, Color(theme.textColor)),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            AgentWidgetBlocks(spec, record, theme, callbacks)
            if (theme.showFooter) {
                val updated = record?.state?.updatedAt?.let { AgentWidgetLogic.updatedLabel(it) }.orEmpty()
                val footer = record?.state?.error ?: if (updated.isNotEmpty()) tr("Updated") + " " + updated else tr("Tap to refresh")
                Text(footer, style = widgetTextStyle(theme, 11f, FontWeight.Normal, Color(theme.mutedColor)), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    if (needsBackdrop) {
        Box(
            modifier.fillMaxWidth().clip(RoundedCornerShape((theme.cornerRadiusDp + 6).coerceAtMost(28).dp))
                .background(Brush.linearGradient(listOf(Color(0xFF1A2238), Color(0xFF28203E), Color(0xFF182A34))))
                .padding(10.dp),
        ) { inner() }
    } else {
        Box(modifier.fillMaxWidth()) { inner() }
    }
}

@Composable
internal fun AgentWidgetBlocks(
    spec: AgentWidgetSpec,
    record: AgentWidgetRecord?,
    theme: ResolvedWidgetTheme = AgentWidgetTheme.resolve(spec.style),
    callbacks: WidgetPreviewCallbacks = WidgetPreviewCallbacks(),
) {
    val state = record?.state ?: AgentWidgetState()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in spec.blocks) {
            if (AgentWidgetLogic.isVisible(block, spec, state)) WidgetBlockPreview(spec, block, state, record?.id, theme, callbacks)
        }
    }
}

@Composable
private fun WidgetBlockPreview(
    spec: AgentWidgetSpec,
    block: AgentWidgetBlock,
    state: AgentWidgetState,
    recordId: String?,
    theme: ResolvedWidgetTheme,
    cb: WidgetPreviewCallbacks,
) {
    val textColor = Color(theme.textColor)
    val mutedColor = Color(theme.mutedColor)
    val accentColor = Color(theme.accentColor)
    val surfaceColor = Color(theme.surfaceColor)
    val density = LocalDensity.current.density

    when (block) {
        is AgentWidgetBlock.Row -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            for (child in block.children) {
                if (AgentWidgetLogic.isVisible(child, spec, state)) Box(Modifier.weight(1f)) { WidgetBlockPreview(spec, child, state, recordId, theme, cb) }
            }
        }
        is AgentWidgetBlock.Text -> {
            val align = textAlignOf(block.align)
            val color = block.color?.let(AgentWidgetTheme::parseColor)?.let(::Color) ?: textColor
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                block.label?.let {
                    Text(AgentWidgetLogic.interpolate(it, spec, state), style = widgetTextStyle(theme, 10f, FontWeight.Normal, mutedColor, block.font), textAlign = align, modifier = Modifier.fillMaxWidth())
                }
                Text(
                    AgentWidgetLogic.textValue(block, spec, state).ifBlank { "…" },
                    style = widgetTextStyle(theme, AgentWidgetTheme.textSizeSp(block.size, 14f), fontWeightOf(block.weight), color, block.font)
                        .copy(fontStyle = if (block.weight.equals("italic", true)) FontStyle.Italic else FontStyle.Normal),
                    textAlign = align, maxLines = block.maxLines ?: 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        is AgentWidgetBlock.Metric -> {
            val align = textAlignOf(block.align)
            val color = block.color?.let(AgentWidgetTheme::parseColor)?.let(::Color) ?: textColor
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                block.label?.let { Text(AgentWidgetLogic.interpolate(it, spec, state), style = widgetTextStyle(theme, 11f, FontWeight.Normal, mutedColor), textAlign = align, modifier = Modifier.fillMaxWidth()) }
                Text(AgentWidgetLogic.metricValue(block, spec, state).ifBlank { "—" }, style = widgetTextStyle(theme, AgentWidgetTheme.textSizeSp(block.size, 26f), FontWeight.Bold, color), textAlign = align, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                AgentWidgetLogic.metricSubvalue(block, spec, state)?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = widgetTextStyle(theme, 12f, FontWeight.Normal, mutedColor), textAlign = align, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        is AgentWidgetBlock.Clock -> {
            val locale = LocalLocale.current.platformLocale
            val zone = remember(block.timezone) { block.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault() }
            val formatter = remember(block.format, locale) {
                runCatching { DateTimeFormatter.ofPattern(block.format, locale) }.getOrNull()
            }
            val fallback = remember(locale) { DateTimeFormatter.ofPattern("HH:mm", locale) }
            val perSecond = remember(block.format) { block.format.contains('s') || block.format.contains('S') }
            val nowMillis by produceState(System.currentTimeMillis(), block.format, block.timezone) {
                while (true) {
                    val now = System.currentTimeMillis()
                    value = now
                    val waitMs = if (perSecond) 1_000L - (now % 1_000L) else 60_000L - (now % 60_000L)
                    delay(waitMs.coerceAtLeast(100L))
                }
            }
            val formatted = formatClockInstant(formatter, fallback, nowMillis, zone)
            Text(
                formatted,
                style = widgetTextStyle(theme, AgentWidgetTheme.textSizeSp(block.size, 28f), fontWeightOf(block.weight), block.color?.let(AgentWidgetTheme::parseColor)?.let(::Color) ?: textColor, block.font),
                textAlign = textAlignOf(block.align), modifier = Modifier.fillMaxWidth(),
            )
        }
        is AgentWidgetBlock.ListBlock -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            block.label?.let { Text(it, style = widgetTextStyle(theme, 10f, FontWeight.Normal, mutedColor)) }
            val items = AgentWidgetLogic.listItems(block, state)
            Text(items.joinToString("\n") { if (block.bullet) "• $it" else it }.ifBlank { "…" }, style = widgetTextStyle(theme, 13f, FontWeight.Normal, textColor))
        }
        is AgentWidgetBlock.Checklist -> {
            val items = AgentWidgetLogic.checklistItems(block, state)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (block.label != null || block.editable) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(block.label.orEmpty(), style = widgetTextStyle(theme, 11f, FontWeight.Medium, mutedColor), modifier = Modifier.weight(1f))
                        if (block.editable) Box(Modifier.size(24.dp, 20.dp).clip(RoundedCornerShape(10.dp)).background(surfaceColor), Alignment.Center) {
                            Text("+", style = widgetTextStyle(theme, 13f, FontWeight.Bold, textColor))
                        }
                    }
                }
                if (items.isEmpty()) Text(tr("No items yet"), style = widgetTextStyle(theme, 12f, FontWeight.Normal, mutedColor))
                else for (item in items) {
                    val stateDesc = if (item.done) tr("Completed") else tr("Not completed")
                    val rowMod = if (cb.onToggleChecklist != null) {
                        Modifier.fillMaxWidth().toggleable(value = item.done, role = Role.Checkbox) { cb.onToggleChecklist.invoke(block.id, item.id) }
                    } else {
                        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { stateDescription = stateDesc }
                    }
                    Row(
                        rowMod.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val boxBmp = remember(item.done, theme.accentColor, theme.mutedColor, density) {
                            AgentWidgetDraw.checkboxBitmap(item.done, theme.accentColor, theme.mutedColor, 16, density)
                        }
                        Image(boxBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(
                            item.text,
                            style = widgetTextStyle(theme, 13f, FontWeight.Normal, if (item.done) mutedColor else textColor)
                                .copy(textDecoration = if (item.done) TextDecoration.LineThrough else TextDecoration.None),
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        is AgentWidgetBlock.Progress -> {
            val frac = if (block.max > 0f) AgentWidgetLogic.progressValue(block, state) / block.max else 0f
            val fill = AgentWidgetTheme.parseColor(block.color) ?: theme.accentColor
            val barBmp = remember(frac, fill, theme.surfaceColor, density) { AgentWidgetDraw.progressBitmap(frac, fill, theme.surfaceColor, 220, 8, density) }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(block.label.orEmpty(), style = widgetTextStyle(theme, 11f, FontWeight.Normal, mutedColor), modifier = Modifier.weight(1f))
                    Text(AgentWidgetLogic.progressDisplay(block, state), style = widgetTextStyle(theme, 12f, FontWeight.Bold, textColor))
                }
                Image(barBmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxWidth().height(8.dp))
            }
        }
        is AgentWidgetBlock.Status -> {
            val status = state.statuses[block.id] ?: AgentWidgetStatusValue(block.level, block.detail.orEmpty())
            val levelLabel = AgentWidgetTheme.statusLabel(status.level)
            val detailText = status.detail.takeIf { it.isNotBlank() } ?: levelLabel
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(
                    Modifier.size(9.dp).clip(CircleShape)
                        .background(Color(AgentWidgetTheme.statusColor(status.level, theme)))
                        .semantics { contentDescription = levelLabel },
                )
                Text(block.label, style = widgetTextStyle(theme, 13f, FontWeight.SemiBold, textColor), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detailText, style = widgetTextStyle(theme, 12f, FontWeight.Normal, mutedColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        is AgentWidgetBlock.Sparkline -> {
            val vals = AgentWidgetLogic.sparklineValues(block, state)
            val barCol = AgentWidgetTheme.parseColor(block.color) ?: theme.accentColor
            val bmp = remember(vals, barCol, theme.surfaceColor, density) { AgentWidgetDraw.sparklineBitmap(vals, barCol, theme.surfaceColor, 220, 34, density) }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                block.label?.let { Text(it, style = widgetTextStyle(theme, 10f, FontWeight.Normal, mutedColor)) }
                Image(bmp.asImageBitmap(), contentDescription = AgentWidgetLogic.sparklineDescription(block.label, vals), contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxWidth().height(32.dp))
            }
        }
        is AgentWidgetBlock.CanvasBlock -> {
            val vars = AgentWidgetLogic.resolvedVars(spec, state)
            val bmp = remember(block, vars, theme, density) { AgentWidgetDraw.renderCanvas(block, vars, theme, density) }
            val shape = RoundedCornerShape(block.cornerRadius.dp)
            val canvasDesc = if (block.onTap != null && block.tapGrid == null) trf("%s — tap to interact", spec.title) else spec.title
            Box(
                Modifier.fillMaxWidth().aspectRatio((block.width.toFloat() / block.height.toFloat()).coerceIn(0.6f, 4f)).clip(shape)
                    .then(
                        if (block.tapGrid == null && block.onTap != null && cb.onRunEvent != null) {
                            Modifier.clickable(onClickLabel = tr("Interact")) { cb.onRunEvent.invoke(block.onTap, emptyList(), emptyMap()) }
                        } else Modifier,
                    ),
            ) {
                Image(bmp.asImageBitmap(), contentDescription = canvasDesc, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
                val grid = block.tapGrid
                if (grid != null && cb.onRunEvent != null) {
                    Column(Modifier.fillMaxSize()) {
                        for (r in 0 until grid.rows) Row(Modifier.fillMaxWidth().weight(1f)) {
                            for (c in 0 until grid.cols) {
                                val cellLabel = trf("Row %s, column %s", r + 1, c + 1)
                                Box(
                                    Modifier.fillMaxHeight().weight(1f)
                                        .semantics { contentDescription = cellLabel; role = Role.Button }
                                        .clickable(onClickLabel = cellLabel) {
                                            cb.onRunEvent.invoke(grid.event, emptyList(), mapOf("tap_x" to JsonPrimitive(c), "tap_y" to JsonPrimitive(r), "tap_index" to JsonPrimitive(r * grid.cols + c)))
                                        },
                                )
                            }
                        }
                    }
                }
            }
        }
        is AgentWidgetBlock.Toggle -> {
            val context = LocalContext.current
            val checked = AgentWidgetLogic.toggleValue(block, state)
            val nextPrompt = if (!checked) block.onPrompt else block.offPrompt
            val confirmKey = if (cb.onFlipToggle != null && recordId != null && nextPrompt != null && block.confirm != null) {
                AgentWidgetStore.confirmKey(AppWidgetManager.INVALID_APPWIDGET_ID, recordId, block.id, nextPrompt, block.confirm)
            } else null
            var confirmTick by remember(confirmKey) { mutableIntStateOf(0) }
            val armed = confirmKey != null && AgentWidgetStore.isConfirmArmed(context, confirmKey) && confirmTick >= 0
            LaunchedEffect(confirmKey, armed) {
                if (armed) {
                    delay(AgentWidgetLogic.CONFIRM_WINDOW_MS)
                    confirmTick++
                }
            }
            Row(Modifier.fillMaxWidth().then(if (cb.onFlipToggle != null) Modifier.clickable { cb.onFlipToggle.invoke(block.id) } else Modifier), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (armed && block.confirm != null) block.confirm else block.label,
                    style = widgetTextStyle(theme, 14f, if (armed) FontWeight.Medium else FontWeight.Normal, textColor),
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.clip(RoundedCornerShape(14.dp)).background(if (checked) accentColor else surfaceColor).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Text(if (checked) tr("ON") else tr("OFF"), style = widgetTextStyle(theme, 11f, FontWeight.Bold, if (checked) Color(AgentWidgetTheme.contrastOn(theme.accentColor)) else mutedColor))
                }
            }
        }
        is AgentWidgetBlock.Counter -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(block.label, style = widgetTextStyle(theme, 14f, FontWeight.Normal, textColor), modifier = Modifier.weight(1f))
            val v = AgentWidgetLogic.counterValue(block, state)
            Text(block.unit?.let { "$v $it" } ?: v.toString(), style = widgetTextStyle(theme, 14f, FontWeight.SemiBold, textColor))
            if (cb.onStepCounter != null) {
                for ((glyph, delta) in listOf("−" to -1, "+" to 1)) {
                    Box(Modifier.size(28.dp).clip(CircleShape).background(surfaceColor).clickable { cb.onStepCounter.invoke(block.id, delta) }, Alignment.Center) {
                        Text(glyph, color = textColor, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        is AgentWidgetBlock.Button -> {
            val c = block.color?.let(AgentWidgetTheme::parseColor)
            val shape = RoundedCornerShape(14.dp)
            val (bg, fg, stroke) = when (block.style?.lowercase(Locale.US)) {
                "filled", "primary" -> { val fill = c ?: theme.accentColor; Triple(Color(fill), Color(AgentWidgetTheme.contrastOn(fill)), null) }
                "outline" -> { val col = Color(c ?: theme.accentColor); Triple(Color.Transparent, col, col) }
                "ghost" -> Triple(Color.Transparent, Color(c ?: theme.accentColor), null)
                else -> Triple(c?.let { Color(AgentWidgetTheme.withAlpha(it, 0.25f)) } ?: surfaceColor, Color(c ?: theme.textColor), null)
            }
            val clickMod = when (val act = block.action) {
                is AgentWidgetAction.Event -> if (cb.onRunEvent != null) Modifier.clickable { cb.onRunEvent.invoke(act.event, act.ops, emptyMap()) } else Modifier
                is AgentWidgetAction.Html -> if (cb.onLaunchHtml != null) Modifier.clickable { cb.onLaunchHtml.invoke(block.id) } else Modifier
                else -> Modifier
            }
            Text(
                AgentWidgetLogic.interpolate(block.label, spec, state),
                style = widgetTextStyle(theme, 13f, FontWeight.SemiBold, fg),
                textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clip(shape).background(bg).then(if (stroke != null) Modifier.border(1.dp, stroke, shape) else Modifier).then(clickMod).padding(vertical = 9.dp, horizontal = 12.dp),
            )
        }
        is AgentWidgetBlock.Input -> Text(
            block.placeholder, style = widgetTextStyle(theme, 13f, FontWeight.Normal, mutedColor), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(surfaceColor).padding(vertical = 9.dp, horizontal = 12.dp),
        )
        is AgentWidgetBlock.Divider -> Box(
            Modifier.fillMaxWidth().height(1.dp).background(if (((theme.borderColor ushr 24) and 0xFF) > 0) Color(theme.borderColor) else mutedColor.copy(alpha = 0.25f)),
        )
        is AgentWidgetBlock.Spacer -> Spacer(Modifier.height(block.heightDp.dp))
    }
}

internal fun formatClockInstant(
    formatter: DateTimeFormatter?,
    fallback: DateTimeFormatter,
    nowMillis: Long,
    zone: ZoneId,
): String {
    val zoned = Instant.ofEpochMilli(nowMillis).atZone(zone)
    return formatter?.let { runCatching { it.format(zoned) }.getOrNull() } ?: fallback.format(zoned)
}

private fun widgetTextStyle(theme: ResolvedWidgetTheme, sizeSp: Float, weight: FontWeight, color: Color, fontOverride: String? = null) = TextStyle(
    color = color, fontSize = sizeSp.sp, fontWeight = weight,
    fontFamily = when (fontOverride ?: theme.font) {
        AgentWidgetTheme.FONT_MONO -> FontFamily.Monospace; AgentWidgetTheme.FONT_SERIF -> FontFamily.Serif; else -> FontFamily.SansSerif
    },
    shadow = if (theme.textShadow) Shadow(Color.Black.copy(alpha = 0.45f), Offset(0f, 1f), 4f) else null,
)

private fun textAlignOf(align: String?) = when (align?.trim()?.lowercase(Locale.US)) {
    "center" -> TextAlign.Center; "end", "right" -> TextAlign.End; else -> TextAlign.Start
}

private fun fontWeightOf(weight: String?) = when (weight?.trim()?.lowercase(Locale.US)) {
    "bold" -> FontWeight.Bold; "medium" -> FontWeight.Medium; else -> FontWeight.Normal
}

@Composable
private fun WidgetCardButton(label: String, primary: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Text(
        label, color = if (primary) ConduitColors.OnAccent else ConduitColors.TextPrimary,
        fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
        modifier = modifier.clip(shape).background(if (primary) ConduitColors.Accent else ConduitColors.CardFill).clickable(onClick = onClick).padding(vertical = 12.dp),
    )
}
