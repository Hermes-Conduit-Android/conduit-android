package app.conduit.android.launch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetOp
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.AgentWidgetTheme
import app.conduit.android.data.ResolvedWidgetTheme
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Agent-built home-screen widget provider (#365). Renders themed RemoteViews
 * with interactive blocks (rows, metrics, clocks, checklists, progress bars,
 * sparklines, status dots, toggles, counters, buttons, quick input, and
 * programmable vector canvases with tap grids).
 */
class AgentWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            if (AgentWidgetStore.recordForAppWidget(context, id) == null) AgentWidgetStore.bindUnplaced(context, id)
            manager.updateAppWidget(id, views(context, id))
        }
        AgentWidgetJobService.schedulePeriodic(context)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) {
        manager.updateAppWidget(appWidgetId, views(context, appWidgetId))
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            AgentWidgetStore.recordForAppWidget(context, id)?.let { AgentWidgetTicker.stop(it.id) }
            AgentWidgetStore.unbindAppWidget(context, id)
        }
        AgentWidgetJobService.schedulePeriodic(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_TAP -> handleTap(context, intent)
            ACTION_PINNED -> handlePinned(context, intent)
        }
    }

    private fun handlePinned(context: Context, intent: Intent) {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val widgetId = intent.getStringExtra(EXTRA_WIDGET_ID) ?: return
        val nonce = intent.getStringExtra(EXTRA_NONCE) ?: return
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        if (AgentWidgetStore.get(context, widgetId)?.nonce != nonce) return
        AgentWidgetStore.bind(context, appWidgetId, widgetId, nonce)
        refreshAll(context)
        AgentWidgetJobService.schedulePeriodic(context)
        AgentWidgetJobService.refreshNow(context, widgetId, nonce)
    }

    private fun handleTap(context: Context, intent: Intent) {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val widgetId = intent.getStringExtra(EXTRA_WIDGET_ID) ?: return
        val blockId = intent.getStringExtra(EXTRA_BLOCK_ID).orEmpty()
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        val tap = intent.getStringExtra(EXTRA_TAP) ?: return
        if (isLocked(context)) {
            runCatching { context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return
        }
        val record = AgentWidgetStore.get(context, widgetId) ?: return openWidgetPage(context, widgetId)
        if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID &&
            AgentWidgetStore.recordForAppWidget(context, appWidgetId)?.id != widgetId
        ) {
            AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, views(context, appWidgetId))
            return
        }
        when (tap) {
            TAP_TITLE -> openWidgetPage(context, widgetId)
            TAP_REFRESH -> AgentWidgetJobService.refreshNow(context, record.id, record.nonce)
            TAP_CANVAS -> (record.spec.findBlock(blockId) as? AgentWidgetBlock.CanvasBlock)?.onTap?.let {
                dispatchLocalEvent(context, record, it)
            }
            TAP_CANVAS_CELL -> {
                val grid = (record.spec.findBlock(blockId) as? AgentWidgetBlock.CanvasBlock)?.tapGrid ?: return
                val parts = itemId.split(",")
                val cx = parts.getOrNull(0)?.toIntOrNull() ?: 0
                val cy = parts.getOrNull(1)?.toIntOrNull() ?: 0
                dispatchLocalEvent(
                    context, record, grid.event,
                    locals = mapOf("tap_x" to JsonPrimitive(cx), "tap_y" to JsonPrimitive(cy), "tap_index" to JsonPrimitive(cy * grid.cols + cx)),
                )
            }
            TAP_INPUT -> {
                val block = record.spec.findBlock(blockId) as? AgentWidgetBlock.Input
                if (block != null && (!block.prompt.isNullOrBlank() || block.targetBlock != null)) {
                    AgentWidgetInputActivity.launch(context, widgetId, blockId, AgentWidgetInputActivity.MODE_PROMPT)
                } else openWidgetPage(context, widgetId)
            }
            TAP_COUNTER_MINUS, TAP_COUNTER_PLUS -> stepCounter(context, record, blockId, if (tap == TAP_COUNTER_PLUS) 1 else -1)
            TAP_CHECK_TOGGLE -> toggleChecklistItem(context, record, blockId, itemId)
            TAP_CHECK_ADD -> if ((record.spec.findBlock(blockId) as? AgentWidgetBlock.Checklist)?.editable == true) {
                AgentWidgetInputActivity.launch(context, widgetId, blockId, AgentWidgetInputActivity.MODE_CHECKLIST_ADD)
            }
            TAP_TOGGLE -> flipToggle(context, record, blockId, appWidgetId)
            TAP_BUTTON -> {
                val block = record.spec.findBlock(blockId) as? AgentWidgetBlock.Button ?: return
                when (val action = block.action) {
                    AgentWidgetAction.Refresh -> AgentWidgetJobService.refreshNow(context, record.id, record.nonce)
                    is AgentWidgetAction.Open -> runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(action.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    is AgentWidgetAction.Event -> dispatchLocalEvent(context, record, action.event, action.ops)
                    is AgentWidgetAction.Html -> AgentWidgetWebActivity.launch(context, widgetId, blockId)
                    is AgentWidgetAction.InputPrompt -> AgentWidgetInputActivity.launch(context, widgetId, blockId, AgentWidgetInputActivity.MODE_PROMPT)
                    is AgentWidgetAction.Prompt -> {
                        val key = AgentWidgetStore.confirmKey(appWidgetId, widgetId, blockId, action)
                        if (action.confirm != null && !AgentWidgetStore.consumeConfirm(context, key)) {
                            AgentWidgetStore.armConfirm(context, key)
                            refreshRecord(context, widgetId)
                        } else AgentWidgetJobService.runPrompt(context, record, blockId, action)
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_TAP = "app.conduit.android.action.AGENT_WIDGET_TAP"
        const val ACTION_PINNED = "app.conduit.android.action.AGENT_WIDGET_PINNED"
        const val EXTRA_WIDGET_ID = "app.conduit.android.extra.AGENT_WIDGET_ID"
        const val EXTRA_BLOCK_ID = "app.conduit.android.extra.AGENT_WIDGET_BLOCK_ID"
        const val EXTRA_ITEM_ID = "app.conduit.android.extra.AGENT_WIDGET_ITEM_ID"
        const val EXTRA_TAP = "app.conduit.android.extra.AGENT_WIDGET_TAP"
        const val EXTRA_NONCE = "app.conduit.android.extra.AGENT_WIDGET_NONCE"
        const val TAP_TITLE = "title"
        const val TAP_REFRESH = "refresh"
        const val TAP_BUTTON = "button"
        const val TAP_INPUT = "input"
        const val TAP_COUNTER_MINUS = "counter-"
        const val TAP_COUNTER_PLUS = "counter+"
        const val TAP_CHECK_TOGGLE = "check_toggle"
        const val TAP_CHECK_ADD = "check_add"
        const val TAP_TOGGLE = "toggle"
        const val TAP_CANVAS = "canvas"
        const val TAP_CANVAS_CELL = "canvas_cell"

        /** Shared interactive mutation helpers used by both home-screen taps and the widget detail screen. */
        fun dispatchLocalEvent(
            context: Context,
            record: AgentWidgetRecord,
            event: String? = null,
            ops: List<AgentWidgetOp> = emptyList(),
            locals: Map<String, JsonElement> = emptyMap(),
        ) {
            var start = false; var stop = false
            AgentWidgetStore.updateState(context, record.id, record.nonce) { st ->
                val (next, res) = AgentWidgetLogic.runEvent(record.spec, st, event, ops, locals)
                start = res.startTick; stop = res.stopTick
                next
            }
            AgentWidgetTicker.touch(record.id)
            if (start) AgentWidgetTicker.start(context, record.id) else if (stop) AgentWidgetTicker.stop(record.id)
            refreshRecord(context, record.id)
        }

        fun toggleChecklistItem(context: Context, record: AgentWidgetRecord, blockId: String, itemId: String) {
            val block = record.spec.findBlock(blockId) as? AgentWidgetBlock.Checklist ?: return
            val before = AgentWidgetLogic.checklistItems(block, record.state).firstOrNull { it.id == itemId }
            val updated = AgentWidgetStore.updateState(context, record.id, record.nonce) {
                AgentWidgetLogic.toggleChecklistItem(block, it, itemId)
            }
            refreshRecord(context, record.id)
            if (updated != null && !block.syncPrompt.isNullOrBlank() && before != null) {
                AgentWidgetJobService.runStateSync(context, updated, block.id, "${if (before.done) "Unchecked" else "Checked"}: ${before.text}")
            }
        }

        fun stepCounter(context: Context, record: AgentWidgetRecord, blockId: String, delta: Int) {
            val block = record.spec.findBlock(blockId) as? AgentWidgetBlock.Counter ?: return
            val updated = AgentWidgetStore.updateState(context, record.id, record.nonce) {
                AgentWidgetLogic.applyCounter(block, it, delta)
            }
            refreshRecord(context, record.id)
            if (updated != null && !block.onChangePrompt.isNullOrBlank()) {
                val value = AgentWidgetLogic.counterValue(block, updated.state)
                AgentWidgetJobService.runStateSync(context, updated, block.id, "Counter ${block.label} is now $value")
            }
        }

        fun flipToggle(context: Context, record: AgentWidgetRecord, blockId: String, appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID) {
            val block = record.spec.findBlock(blockId) as? AgentWidgetBlock.Toggle ?: return
            val nextChecked = !AgentWidgetLogic.toggleValue(block, record.state)
            val prompt = if (nextChecked) block.onPrompt else block.offPrompt
            if (prompt != null && block.confirm != null) {
                val key = AgentWidgetStore.confirmKey(appWidgetId, record.id, blockId, prompt, block.confirm)
                if (!AgentWidgetStore.consumeConfirm(context, key)) {
                    AgentWidgetStore.armConfirm(context, key)
                    refreshRecord(context, record.id)
                    return
                }
            }
            val updated = AgentWidgetStore.updateState(context, record.id, record.nonce) { AgentWidgetLogic.applyToggle(block, it) }
            refreshRecord(context, record.id)
            if (updated != null && !prompt.isNullOrBlank()) {
                AgentWidgetJobService.runPromptKeyed(context, updated, blockId, AgentWidgetLogic.actionKey(prompt, block.confirm))
            }
        }

        fun views(context: Context, appWidgetId: Int): RemoteViews {
            val density = context.resources.displayMetrics.density.coerceIn(1f, 3f)
            val opts = runCatching { AppWidgetManager.getInstance(context).getAppWidgetOptions(appWidgetId) }.getOrNull()
            val widthDp = opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 240)?.takeIf { it > 40 } ?: 240
            val heightDp = opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 160)?.takeIf { it > 40 } ?: 160

            val record = AgentWidgetStore.recordForAppWidget(context, appWidgetId)
            if (record == null) {
                return placeholderViews(context, tr("Ask your agent in chat to make a widget, then pin it."), widthDp, heightDp, density)
            }
            if (isLocked(context)) {
                return placeholderViews(context, tr("Locked — tap to open Conduit"), widthDp, heightDp, density)
            }

            val views = RemoteViews(context.packageName, R.layout.widget_agent)
            val theme = AgentWidgetTheme.resolve(record.spec.style)
            val padPx = (theme.paddingDp * density).roundToInt()
            views.setImageViewBitmap(R.id.widget_agent_bg, AgentWidgetDraw.backgroundBitmap(theme, widthDp, heightDp, density))
            views.setViewPadding(R.id.widget_agent_content, padPx, padPx, padPx, padPx)
            views.removeAllViews(R.id.widget_agent_blocks)

            views.setStyled(R.id.widget_agent_title, AgentWidgetLogic.interpolate(record.spec.title, record.spec, record.state), theme.textColor, theme.font, "bold")
            views.setViewVisibility(R.id.widget_agent_title, if (theme.showHeader) View.VISIBLE else View.GONE)
            views.setOnClickPendingIntent(R.id.widget_agent_title, tap(context, appWidgetId, record.id, "", TAP_TITLE))

            for (block in record.spec.blocks) {
                if (!AgentWidgetLogic.isVisible(block, record.spec, record.state)) continue
                views.addView(R.id.widget_agent_blocks, blockView(context, appWidgetId, record, block, theme, density, widthDp))
            }

            val updated = AgentWidgetLogic.updatedLabel(record.state.updatedAt)
            val footer = record.state.error ?: if (updated.isNotEmpty()) tr("Updated") + " " + updated else tr("Tap to refresh")
            views.setStyled(R.id.widget_agent_footer, footer, theme.mutedColor, theme.font)
            views.setViewVisibility(R.id.widget_agent_footer, if (theme.showFooter || record.state.error != null) View.VISIBLE else View.GONE)
            views.setOnClickPendingIntent(R.id.widget_agent_footer, tap(context, appWidgetId, record.id, "", TAP_REFRESH))
            return views
        }

        private fun placeholderViews(context: Context, message: String, widthDp: Int, heightDp: Int, density: Float): RemoteViews {
            val theme = AgentWidgetTheme.resolve(null)
            val open = openApp(context, 9001)
            return RemoteViews(context.packageName, R.layout.widget_agent).apply {
                setImageViewBitmap(R.id.widget_agent_bg, AgentWidgetDraw.backgroundBitmap(theme, widthDp, heightDp, density))
                setStyled(R.id.widget_agent_title, tr("Conduit widget"), theme.textColor, theme.font, "bold")
                setViewVisibility(R.id.widget_agent_title, View.VISIBLE)
                removeAllViews(R.id.widget_agent_blocks)
                addView(R.id.widget_agent_blocks, emptyRow(context, message, theme).apply { setOnClickPendingIntent(R.id.agent_empty_text, open) })
                setViewVisibility(R.id.widget_agent_footer, View.GONE)
                setOnClickPendingIntent(R.id.widget_agent_title, open)
                setOnClickPendingIntent(R.id.widget_agent_root, open)
            }
        }

        private fun blockView(
            context: Context, appWidgetId: Int, record: AgentWidgetRecord, block: AgentWidgetBlock,
            theme: ResolvedWidgetTheme, density: Float, widthDp: Int,
        ): RemoteViews = when (block) {
            is AgentWidgetBlock.Row -> RemoteViews(context.packageName, R.layout.widget_agent_row).apply {
                val visible = block.children.filter { AgentWidgetLogic.isVisible(it, record.spec, record.state) }
                val cellW = (widthDp / visible.size.coerceAtLeast(1)).coerceAtLeast(60)
                for (child in visible) {
                    val cell = RemoteViews(context.packageName, R.layout.widget_agent_row_cell)
                    cell.addView(R.id.agent_row_cell, blockView(context, appWidgetId, record, child, theme, density, cellW))
                    addView(R.id.agent_row_container, cell)
                }
            }
            is AgentWidgetBlock.Text -> RemoteViews(context.packageName, R.layout.widget_agent_text).apply {
                val font = block.font ?: theme.font
                setLabel(R.id.agent_text_label, block.label?.let { AgentWidgetLogic.interpolate(it, record.spec, record.state) }, theme.mutedColor, font, block.align)
                val value = AgentWidgetLogic.textValue(block, record.spec, record.state).ifBlank { "…" }
                setStyled(R.id.agent_text_value, value, AgentWidgetTheme.parseColor(block.color) ?: theme.textColor, font, block.weight, AgentWidgetTheme.textSizeSp(block.size, 14f), block.align)
                block.maxLines?.let { setInt(R.id.agent_text_value, "setMaxLines", it) }
            }
            is AgentWidgetBlock.Metric -> RemoteViews(context.packageName, R.layout.widget_agent_metric).apply {
                setLabel(R.id.agent_metric_label, block.label?.let { AgentWidgetLogic.interpolate(it, record.spec, record.state) }, theme.mutedColor, theme.font, block.align)
                val value = AgentWidgetLogic.metricValue(block, record.spec, record.state).ifBlank { "—" }
                setStyled(R.id.agent_metric_value, value, AgentWidgetTheme.parseColor(block.color) ?: theme.textColor, theme.font, "bold", AgentWidgetTheme.textSizeSp(block.size, 26f), block.align)
                setLabel(R.id.agent_metric_subvalue, AgentWidgetLogic.metricSubvalue(block, record.spec, record.state), theme.mutedColor, theme.font, block.align)
            }
            is AgentWidgetBlock.Clock -> RemoteViews(context.packageName, R.layout.widget_agent_clock).apply {
                setCharSequence(R.id.agent_clock, "setFormat12Hour", block.format)
                setCharSequence(R.id.agent_clock, "setFormat24Hour", block.format)
                block.timezone?.let { setString(R.id.agent_clock, "setTimeZone", it) }
                setTextColor(R.id.agent_clock, AgentWidgetTheme.parseColor(block.color) ?: theme.textColor)
                setTextViewTextSize(R.id.agent_clock, TypedValue.COMPLEX_UNIT_SP, AgentWidgetTheme.textSizeSp(block.size, 28f))
                setInt(R.id.agent_clock, "setGravity", AgentWidgetDraw.gravityOf(block.align))
            }
            is AgentWidgetBlock.ListBlock -> RemoteViews(context.packageName, R.layout.widget_agent_list).apply {
                setLabel(R.id.agent_list_label, block.label, theme.mutedColor, theme.font)
                val items = AgentWidgetLogic.listItems(block, record.state)
                val rendered = if (items.isEmpty()) "…" else items.joinToString("\n") { if (block.bullet) "• $it" else it }
                setStyled(R.id.agent_list_items, rendered, theme.textColor, theme.font)
            }
            is AgentWidgetBlock.Checklist -> RemoteViews(context.packageName, R.layout.widget_agent_checklist).apply {
                setViewVisibility(R.id.agent_checklist_header, if (block.label != null || block.editable) View.VISIBLE else View.GONE)
                setStyled(R.id.agent_checklist_label, block.label.orEmpty(), theme.mutedColor, theme.font)
                setViewVisibility(R.id.agent_checklist_add_wrap, if (block.editable) View.VISIBLE else View.GONE)
                if (block.editable) {
                    setImageViewBitmap(R.id.agent_checklist_add_bg, AgentWidgetDraw.pillBitmap(theme.surfaceColor, theme.borderColor, 0.75f, 11f, 26, 22, density))
                    setTextColor(R.id.agent_checklist_add, theme.textColor)
                    setOnClickPendingIntent(R.id.agent_checklist_add_wrap, tap(context, appWidgetId, record.id, block.id, TAP_CHECK_ADD))
                }
                val items = AgentWidgetLogic.checklistItems(block, record.state)
                removeAllViews(R.id.agent_checklist_items)
                if (items.isEmpty()) addView(R.id.agent_checklist_items, emptyRow(context, tr("No items yet"), theme))
                else for (item in items) {
                    addView(R.id.agent_checklist_items, RemoteViews(context.packageName, R.layout.widget_agent_checklist_item).apply {
                        setImageViewBitmap(R.id.agent_checklist_item_box, AgentWidgetDraw.checkboxBitmap(item.done, theme.accentColor, theme.mutedColor, 16, density))
                        setTextViewText(R.id.agent_checklist_item_text, AgentWidgetDraw.styledText(item.text, theme.font, strikethrough = item.done))
                        setTextColor(R.id.agent_checklist_item_text, if (item.done) theme.mutedColor else theme.textColor)
                        setContentDescription(R.id.agent_checklist_item_row, trf("%s, %s", item.text, if (item.done) tr("Completed") else tr("Not completed")))
                        setOnClickPendingIntent(R.id.agent_checklist_item_row, tap(context, appWidgetId, record.id, block.id, TAP_CHECK_TOGGLE, item.id))
                    })
                }
            }
            is AgentWidgetBlock.Progress -> RemoteViews(context.packageName, R.layout.widget_agent_progress).apply {
                val frac = if (block.max > 0f) AgentWidgetLogic.progressValue(block, record.state) / block.max else 0f
                setStyled(R.id.agent_progress_label, block.label.orEmpty(), theme.mutedColor, theme.font)
                setStyled(R.id.agent_progress_value, AgentWidgetLogic.progressDisplay(block, record.state), theme.textColor, theme.font, "bold")
                setImageViewBitmap(R.id.agent_progress_bar, AgentWidgetDraw.progressBitmap(frac, AgentWidgetTheme.parseColor(block.color) ?: theme.accentColor, theme.surfaceColor, widthDp, 8, density))
            }
            is AgentWidgetBlock.Status -> RemoteViews(context.packageName, R.layout.widget_agent_status).apply {
                val status = AgentWidgetLogic.statusValue(block, record.state)
                val levelLabel = AgentWidgetTheme.statusLabel(status.level)
                setImageViewBitmap(R.id.agent_status_dot, AgentWidgetDraw.statusDotBitmap(AgentWidgetTheme.statusColor(status.level, theme), 10, density))
                setContentDescription(R.id.agent_status_dot, levelLabel)
                setStyled(R.id.agent_status_label, block.label, theme.textColor, theme.font, "bold")
                setLabel(R.id.agent_status_detail, status.detail.takeIf { it.isNotBlank() } ?: levelLabel, theme.mutedColor, theme.font)
            }
            is AgentWidgetBlock.Sparkline -> RemoteViews(context.packageName, R.layout.widget_agent_sparkline).apply {
                setLabel(R.id.agent_sparkline_label, block.label, theme.mutedColor, theme.font)
                val vals = AgentWidgetLogic.sparklineValues(block, record.state)
                setImageViewBitmap(R.id.agent_sparkline_chart, AgentWidgetDraw.sparklineBitmap(vals, AgentWidgetTheme.parseColor(block.color) ?: theme.accentColor, theme.surfaceColor, widthDp, 34, density))
                setContentDescription(R.id.agent_sparkline_chart, AgentWidgetLogic.sparklineDescription(block.label, vals))
            }
            is AgentWidgetBlock.CanvasBlock -> RemoteViews(context.packageName, R.layout.widget_agent_canvas).apply {
                setImageViewBitmap(R.id.agent_canvas_image, AgentWidgetDraw.renderCanvas(block, AgentWidgetLogic.resolvedVars(record.spec, record.state), theme, density))
                setContentDescription(
                    R.id.agent_canvas_image,
                    if (block.onTap != null && block.tapGrid == null) trf("%s — tap to interact", record.spec.title) else record.spec.title,
                )
                removeAllViews(R.id.agent_canvas_grid)
                val grid = block.tapGrid
                if (grid != null) {
                    setViewVisibility(R.id.agent_canvas_grid, View.VISIBLE)
                    for (r in 0 until grid.rows) {
                        val rowView = RemoteViews(context.packageName, R.layout.widget_agent_grid_row)
                        for (c in 0 until grid.cols) {
                            rowView.addView(R.id.agent_grid_row, RemoteViews(context.packageName, R.layout.widget_agent_grid_cell).apply {
                                setContentDescription(R.id.agent_grid_cell, trf("Row %s, column %s", r + 1, c + 1))
                                setOnClickPendingIntent(R.id.agent_grid_cell, tap(context, appWidgetId, record.id, block.id, TAP_CANVAS_CELL, "$c,$r"))
                            })
                        }
                        addView(R.id.agent_canvas_grid, rowView)
                    }
                } else {
                    setViewVisibility(R.id.agent_canvas_grid, View.GONE)
                    if (block.onTap != null) setOnClickPendingIntent(R.id.agent_canvas_image, tap(context, appWidgetId, record.id, block.id, TAP_CANVAS))
                }
            }
            is AgentWidgetBlock.Toggle -> RemoteViews(context.packageName, R.layout.widget_agent_toggle).apply {
                val checked = AgentWidgetLogic.toggleValue(block, record.state)
                val nextPrompt = if (!checked) block.onPrompt else block.offPrompt
                val armed = nextPrompt != null && block.confirm != null &&
                    AgentWidgetStore.isConfirmArmed(context, AgentWidgetStore.confirmKey(appWidgetId, record.id, block.id, nextPrompt, block.confirm))
                setStyled(R.id.agent_toggle_label, if (armed) block.confirm else block.label, theme.textColor, theme.font)
                val fill = if (checked) theme.accentColor else theme.surfaceColor
                setImageViewBitmap(R.id.agent_toggle_bg, AgentWidgetDraw.pillBitmap(fill, theme.borderColor, if (checked) 0f else 0.75f, 14f, 52, 28, density))
                setStyled(R.id.agent_toggle_state, if (checked) tr("ON") else tr("OFF"), if (checked) AgentWidgetTheme.contrastOn(theme.accentColor) else theme.mutedColor, theme.font, "bold")
                setOnClickPendingIntent(R.id.agent_toggle_row, tap(context, appWidgetId, record.id, block.id, TAP_TOGGLE))
            }
            is AgentWidgetBlock.Counter -> RemoteViews(context.packageName, R.layout.widget_agent_counter).apply {
                setStyled(R.id.agent_counter_label, block.label, theme.textColor, theme.font)
                val v = AgentWidgetLogic.counterValue(block, record.state)
                setStyled(R.id.agent_counter_value, block.unit?.let { "$v $it" } ?: v.toString(), theme.textColor, theme.font, "bold")
                val btnBg = AgentWidgetDraw.pillBitmap(theme.surfaceColor, theme.borderColor, 0.75f, 17f, 34, 34, density)
                setImageViewBitmap(R.id.agent_counter_minus_bg, btnBg); setImageViewBitmap(R.id.agent_counter_plus_bg, btnBg)
                setTextColor(R.id.agent_counter_minus, theme.textColor); setTextColor(R.id.agent_counter_plus, theme.textColor)
                setOnClickPendingIntent(R.id.agent_counter_minus, tap(context, appWidgetId, record.id, block.id, TAP_COUNTER_MINUS))
                setOnClickPendingIntent(R.id.agent_counter_plus, tap(context, appWidgetId, record.id, block.id, TAP_COUNTER_PLUS))
            }
            is AgentWidgetBlock.Button -> RemoteViews(context.packageName, R.layout.widget_agent_button).apply {
                val promptAct = block.action as? AgentWidgetAction.Prompt
                val armed = promptAct?.confirm != null && AgentWidgetStore.isConfirmArmed(context, AgentWidgetStore.confirmKey(appWidgetId, record.id, block.id, promptAct))
                val c = AgentWidgetTheme.parseColor(block.color)
                val (bgFill, bgBorder, borderW, fg) = when (block.style?.lowercase()) {
                    "filled", "primary" -> { val fill = c ?: theme.accentColor; Quad(fill, 0, 0f, AgentWidgetTheme.contrastOn(fill)) }
                    "outline" -> { val stroke = c ?: theme.accentColor; Quad(0, stroke, 1.25f, stroke) }
                    "ghost" -> Quad(0, 0, 0f, c ?: theme.accentColor)
                    else -> Quad(c?.let { AgentWidgetTheme.withAlpha(it, 0.25f) } ?: theme.surfaceColor, c ?: theme.borderColor, 0.75f, c ?: theme.textColor)
                }
                setImageViewBitmap(R.id.agent_button_bg, AgentWidgetDraw.pillBitmap(bgFill, bgBorder, borderW, 18f, widthDp, 38, density))
                val label = if (armed) promptAct.confirm else AgentWidgetLogic.interpolate(block.label, record.spec, record.state)
                setStyled(R.id.agent_button_label, label, fg, theme.font, "bold")
                setOnClickPendingIntent(R.id.agent_button_label, tap(context, appWidgetId, record.id, block.id, TAP_BUTTON))
                setLabel(R.id.agent_button_result, (AgentWidgetLogic.buttonResult(block.id, record.state) ?: tr("Didn't finish — check the chat")).takeIf { it.isNotEmpty() }, theme.mutedColor, theme.font)
            }
            is AgentWidgetBlock.Input -> RemoteViews(context.packageName, R.layout.widget_agent_input).apply {
                setImageViewBitmap(R.id.agent_input_bg, AgentWidgetDraw.pillBitmap(theme.surfaceColor, theme.borderColor, 0.75f, 16f, widthDp, 38, density))
                setStyled(R.id.agent_input_hint, block.placeholder, theme.mutedColor, theme.font)
                setOnClickPendingIntent(R.id.agent_input_hint, tap(context, appWidgetId, record.id, block.id, TAP_INPUT))
                setLabel(R.id.agent_input_result, (AgentWidgetLogic.buttonResult(block.id, record.state) ?: tr("Didn't finish — check the chat")).takeIf { it.isNotEmpty() }, theme.textColor, theme.font)
            }
            is AgentWidgetBlock.Divider -> RemoteViews(context.packageName, R.layout.widget_agent_divider).apply {
                val col = if (((theme.borderColor ushr 24) and 0xFF) > 0) theme.borderColor else AgentWidgetTheme.withAlpha(theme.mutedColor, 0.25f)
                setImageViewBitmap(R.id.agent_divider_line, AgentWidgetDraw.solidBitmap(col))
            }
            is AgentWidgetBlock.Spacer -> RemoteViews(context.packageName, R.layout.widget_agent_spacer).apply {
                setViewPadding(R.id.agent_spacer, 0, (block.heightDp * density).roundToInt(), 0, 0)
            }
        }

        private data class Quad(val fill: Int, val border: Int, val borderW: Float, val fg: Int)

        private fun RemoteViews.setStyled(id: Int, text: String, color: Int, font: String, weight: String? = null, sizeSp: Float? = null, align: String? = null) {
            setTextViewText(id, AgentWidgetDraw.styledText(text, font, weight))
            setTextColor(id, color)
            sizeSp?.let { setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, it) }
            align?.let { setInt(id, "setGravity", AgentWidgetDraw.gravityOf(it)) }
        }

        private fun RemoteViews.setLabel(id: Int, text: String?, color: Int, font: String, align: String? = null) {
            setViewVisibility(id, if (text.isNullOrBlank()) View.GONE else View.VISIBLE)
            if (!text.isNullOrBlank()) setStyled(id, text, color, font, align = align)
        }

        private fun emptyRow(context: Context, text: String, theme: ResolvedWidgetTheme) =
            RemoteViews(context.packageName, R.layout.widget_agent_empty).apply { setStyled(R.id.agent_empty_text, text, theme.mutedColor, theme.font) }

        private fun tap(context: Context, appWidgetId: Int, widgetId: String, blockId: String, tap: String, itemId: String = ""): PendingIntent {
            val intent = Intent(context, AgentWidgetProvider::class.java).apply {
                action = ACTION_TAP
                data = Uri.Builder().scheme("conduit-widget-tap").authority(appWidgetId.toString())
                    .appendPath(widgetId).appendPath(blockId.ifEmpty { "-" }).appendPath(tap).appendPath(itemId.ifEmpty { "-" }).build()
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                putExtra(EXTRA_WIDGET_ID, widgetId); putExtra(EXTRA_BLOCK_ID, blockId)
                putExtra(EXTRA_ITEM_ID, itemId); putExtra(EXTRA_TAP, tap)
            }
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        private fun openApp(context: Context, requestCode: Int) = PendingIntent.getActivity(
            context, requestCode,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun pinCallback(context: Context, widgetId: String, nonce: String): PendingIntent {
            val intent = Intent(context, AgentWidgetProvider::class.java).apply {
                action = ACTION_PINNED
                data = Uri.Builder().scheme("conduit-widget-pin").authority(widgetId).appendPath(nonce).build()
                putExtra(EXTRA_WIDGET_ID, widgetId); putExtra(EXTRA_NONCE, nonce)
            }
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
        }

        fun isLocked(context: Context): Boolean = (context.applicationContext as? ConduitApp)?.appLock?.locked?.value == true

        fun refreshRecord(context: Context, widgetId: String) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, AgentWidgetProvider::class.java))) {
                if (AgentWidgetStore.recordForAppWidget(context, id)?.id == widgetId) manager.updateAppWidget(id, views(context, id))
            }
        }

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, AgentWidgetProvider::class.java))) {
                manager.updateAppWidget(id, views(context, id))
            }
        }

        fun openWidgetPage(context: Context, widgetId: String) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("conduit://widget-agent/$widgetId"), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { context.startActivity(intent) }
        }

        fun requestPin(context: Context, record: AgentWidgetRecord): Boolean {
            val manager = AppWidgetManager.getInstance(context)
            val provider = ComponentName(context, AgentWidgetProvider::class.java)
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.isRequestPinAppWidgetSupported && run {
                AgentWidgetStore.setPendingPin(context, record.id)
                manager.requestPinAppWidget(provider, null, pinCallback(context, record.id, record.nonce))
            }
        }

        fun parseWidgetPageLink(uri: String): String? {
            val p = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
            if (!p.scheme.equals("conduit", true) || !p.host.equals("widget-agent", true) || p.query != null || p.fragment != null) return null
            val path = p.path?.takeIf { it.startsWith("/") && it.indexOf('/', 1) < 0 } ?: return null
            return path.substring(1).takeIf(app.conduit.android.data.AgentWidgetParse::isSafeId)
        }
    }
}

object AgentWidgetOpenBus {
    private val _pending = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val pending: kotlinx.coroutines.flow.StateFlow<String?> = _pending
    fun set(widgetId: String) { widgetId.trim().takeIf { it.isNotEmpty() }?.let { _pending.value = it } }
    fun consume() { _pending.value = null }
}
