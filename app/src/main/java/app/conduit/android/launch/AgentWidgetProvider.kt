package app.conduit.android.launch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.format.DateFormat
import android.text.style.BackgroundColorSpan
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.view.descendants
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.AgentWidgetTap
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * The agent-built widget provider (#365). Each placement shows one
 * [AgentWidgetRecord]: its title, its blocks (numbers, charts, text, lists,
 * counters, buttons, input) and when its bindings last refreshed. Taps go back
 * here as broadcasts: counters update on device, buttons run their action, and
 * other taps open the approved target or the widget settings.
 */
class AgentWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            if (AgentWidgetStore.recordForAppWidget(context, id) == null) AgentWidgetStore.bindUnplaced(context, id)
            publish(context, manager, id)
        }
        AgentWidgetJobService.schedulePeriodic(context)
    }

    /** A resize can select a different file without changing the answer. */
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) {
        publish(context, manager, appWidgetId)
        fetchWidePicture(context, AgentWidgetStore.recordForAppWidget(context, appWidgetId) ?: return)
    }

    private fun fetchWidePicture(context: Context, record: AgentWidgetRecord) {
        val app = context.applicationContext as? ConduitApp ?: return
        if (record.spec.pictureWide != null || record.spec.maxAge?.pictureWide != null) app.appScope.launch {
            if (AgentWidgetPictures.fetch(context, app, record)) refreshRecord(context, record.id)
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) AgentWidgetStore.unbindAppWidget(context, id)
        AgentWidgetJobService.schedulePeriodic(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED -> {
                refreshAll(context)
                AgentWidgetJobService.scheduleRedraw(context, reset = true)
            }
            ACTION_TAP -> handleTap(context, intent)
            ACTION_PINNED -> handlePinned(context, intent)
        }
    }

    private fun handlePinned(context: Context, intent: Intent) {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val widgetId = intent.getStringExtra(EXTRA_WIDGET_ID) ?: return
        val nonce = intent.getStringExtra(EXTRA_NONCE) ?: return
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        // Only the exact record the card asked to pin; a deleted one's late callback binds nothing.
        val record = AgentWidgetStore.bind(context, appWidgetId, widgetId, nonce) ?: return
        refreshRecord(context, widgetId)
        AgentWidgetJobService.schedulePeriodic(context)
        if (record.placements.size > 1) fetchWidePicture(context, record)
        else AgentWidgetJobService.refreshNow(context, widgetId, nonce = nonce)
    }

    private fun handleTap(context: Context, intent: Intent) {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val widgetId = intent.getStringExtra(EXTRA_WIDGET_ID) ?: return
        val blockId = intent.getStringExtra(EXTRA_BLOCK_ID).orEmpty()
        val tap = intent.getStringExtra(EXTRA_TAP) ?: return
        if (isLocked(context)) {
            val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(open) }
            return
        }
        val record = AgentWidgetStore.get(context, widgetId)
        if (record == null) {
            openWidgetPage(context, widgetId)
            return
        }
        // A tap from a placement that has since been given to another record is stale.
        val nonce = intent.getStringExtra(EXTRA_NONCE)
        if (nonce != null && nonce != record.nonce) return
        if (appWidgetId !in record.placements) return
        when (tap) {
            TAP_TITLE, TAP_INPUT -> openWidgetPage(context, widgetId)
            TAP_CHAT, TAP_TARGET -> {
                if (nonce != record.nonce) return
                val target = if (tap == TAP_CHAT) {
                    if (!record.spec.chat) return
                    AgentWidgetTap.Chat
                } else {
                    record.spec.tap?.takeIf { it.key == intent.getStringExtra(AgentWidgetJobService.EXTRA_ACTION_KEY) }
                        ?: return refreshRecord(context, widgetId)
                }
                when (target) {
                    is AgentWidgetTap.Open -> return openUrl(context, target.url)
                    AgentWidgetTap.Chat -> {
                        val link = ConduitBotLink.parse("conduit://bot/${Uri.encode(record.profile)}") ?: return
                        AgentWidgetOpenBus.page.value = null
                        BotLinkBus.set(link.copy(dashboardId = record.dashboardId))
                    }
                    is AgentWidgetTap.Page -> AgentWidgetOpenBus.page.value =
                        WidgetPageRequest(widgetId, appWidgetId, record.nonce, target.page)
                }
                context.startActivity(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            TAP_UNDO -> {
                val action = AgentWidgetLogic.button(record, blockId)?.action as? AgentWidgetAction.Page ?: return
                val token = intent.getStringExtra(AgentWidgetJobService.EXTRA_ACTION_KEY)
                if (nonce != record.nonce || action.undo == null || token != record.undoToken(action)) return
                if (refusedSignedOut(context, record)) return
                AgentWidgetJobService.undo(context, record, action, appWidgetId)
            }
            TAP_REFRESH -> AgentWidgetJobService.refreshNow(context, widgetId, manual = true, nonce = record.nonce)
            TAP_COUNTER_MINUS, TAP_COUNTER_PLUS -> {
                val block = record.spec.blocks.firstOrNull { it.id == blockId } as? AgentWidgetBlock.Counter ?: return
                val delta = if (tap == TAP_COUNTER_PLUS) 1 else -1
                AgentWidgetStore.updateState(context, widgetId) { AgentWidgetLogic.applyCounter(block, it, delta) }
            }
            TAP_BUTTON -> {
                val block = AgentWidgetLogic.button(record, blockId) ?: return refreshRecord(context, widgetId)
                val expected = intent.getStringExtra(AgentWidgetJobService.EXTRA_ACTION_KEY)
                if (block.action is AgentWidgetAction.Page || expected != null) {
                    if (nonce != record.nonce || expected != AgentWidgetLogic.actionKey(block.action)) {
                        return refreshRecord(context, widgetId)
                    }
                }
                if (block.action is AgentWidgetAction.Page && record.state.busy(block.action.key)) return
                when (val action = block.action) {
                    AgentWidgetAction.Refresh -> AgentWidgetJobService.refreshNow(context, widgetId, manual = true, nonce = record.nonce)
                    is AgentWidgetAction.Open -> openUrl(context, action.url)
                    is AgentWidgetAction.Prompt, is AgentWidgetAction.Page -> {
                        if (refusedSignedOut(context, record)) return
                        val key = AgentWidgetStore.confirmKey(appWidgetId, record, blockId, action)
                        if (action.confirm != null && !AgentWidgetStore.consumeConfirm(context, key)) {
                            AgentWidgetStore.armConfirm(context, key)
                        } else {
                            if (action is AgentWidgetAction.Page && ':' in block.id) {
                                val now = android.os.SystemClock.elapsedRealtime()
                                repeatTaps.entries.removeAll { now - it.value !in 0 until 400L }
                                if (repeatTaps.putIfAbsent(record.nonce to appWidgetId, now) != null) return
                            }
                            AgentWidgetJobService.runAction(context, record, block, appWidgetId)
                        }
                    }
                }
            }
        }
        refreshRecord(context, widgetId)
    }

    /** A tap made while signed out isn't kept: the next sign-in can be much later, or another account. */
    private fun refusedSignedOut(context: Context, record: AgentWidgetRecord): Boolean {
        val app = context.applicationContext as? ConduitApp ?: return false
        if (app.dashboardRegistry.entry(record.dashboardId)?.signedIn == true) return false
        AgentWidgetStore.updateState(context, record.id, record.nonce) { it.copy(error = AgentWidgetRefresh.pageAccessError(app, record)) }
        refreshRecord(context, record.id)
        return true
    }

    companion object {
        // A second tap can land on the row that just slid into place.
        private val repeatTaps = mutableMapOf<Pair<String, Int>, Long>()
        const val ACTION_TAP = "app.conduit.android.action.AGENT_WIDGET_TAP"
        const val ACTION_PINNED = "app.conduit.android.action.AGENT_WIDGET_PINNED"
        const val EXTRA_WIDGET_ID = "app.conduit.android.extra.AGENT_WIDGET_ID"
        const val EXTRA_BLOCK_ID = "app.conduit.android.extra.AGENT_WIDGET_BLOCK_ID"
        const val EXTRA_TAP = "app.conduit.android.extra.AGENT_WIDGET_TAP"
        const val EXTRA_NONCE = "app.conduit.android.extra.AGENT_WIDGET_NONCE"
        const val TAP_TITLE = "title"
        private const val TAP_TARGET = "target"
        private const val TAP_CHAT = "chat"
        private const val TAP_UNDO = "undo"
        const val TAP_REFRESH = "refresh"
        const val TAP_BUTTON = "button"
        const val TAP_INPUT = "input"
        const val TAP_COUNTER_MINUS = "counter-"
        const val TAP_COUNTER_PLUS = "counter+"

        /** A chart's height in `widget_agent_chart.xml`, and the widget's side padding in `widget_agent.xml`. */
        private const val CHART_HEIGHT_DP = 72
        private const val PADDING_DP = 14
        private const val DEFAULT_WIDTH_DP = 250
        internal const val WIDE = 560
        internal const val MAX_COLUMNS = 4

        /** The items of a list that always keep their space. The ones after them make room for the blocks below. */
        private const val FIXED_ITEMS = 6

        /**
         * The layout for a list's later items, by how many it is for. Its weight is that number, so of two lists the
         * longer one gives up more; with equal weights a short one runs out and the blocks below are pushed out of view.
         */
        private val LIST_REST = listOf(
            1 to R.layout.widget_agent_list_rest_1,
            3 to R.layout.widget_agent_list_rest_3,
            6 to R.layout.widget_agent_list_rest_6,
            10 to R.layout.widget_agent_list_rest_10,
            14 to R.layout.widget_agent_list_rest_14,
        )

        /** The RemoteViews for one placement: placeholder when unbound, locked when App Lock is on. */
        fun views(context: Context, appWidgetId: Int): RemoteViews {
            val record = AgentWidgetStore.recordForAppWidget(context, appWidgetId)
                ?: return notice(context, tr("Ask your agent in chat to make a widget, then pin it."))
            // Nothing the agent wrote, not even the title, while App Lock is up.
            if (isLocked(context)) return notice(context, tr("Locked — tap to open Conduit"))
            val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(appWidgetId)
            val sizes = placementSizes(options)
            val shown = record.shown(DateFormat.getTimeFormat(context))
            val metrics = context.resources.displayMetrics
            // Leave room for the launcher and for the small progress strips.
            val budget = minOf(1_000_000, metrics.widthPixels * metrics.heightPixels / 2)
            val names = sizes.associateWith { record.background(it) }
            val frames = AgentWidgetPictures.frames(record, shown)
            val needed = names.values.filterNotNull().toSet() + frames.values.map { it.name }
            val sources = needed.mapNotNull { name ->
                AgentWidgetPictures.cached(context, record, name)?.let { name to it }
            }.toMap()
            val backgrounds = sources.filterKeys { it in names.values }
            val charts = shown.blocks.count { it is AgentWidgetBlock.Chart }
            val colors = AgentWidgetColors.palette(context, shown.colors, backgrounds.isNotEmpty())
            val bars = if (colors == null) 0 else shown.blocks.count { it is AgentWidgetBlock.Progress }
            val available = budget - bars * 300 * 8
            val icons = AgentWidgetPictures.icons(frames, sources, metrics.density, available / 4)
            val remaining = available - icons.values.distinct().sumOf { it.width * it.height }
            val chartPixels = remaining / (if (backgrounds.isEmpty()) 1 else 3) / sizes.size / charts.coerceAtLeast(1)
            val allowance = remaining - chartPixels * sizes.size * charts
            val pictures = backgrounds.flatMap { (name, source) ->
                val placements = sizes.filter { names[it] == name }
                AgentWidgetPictures.crops(source, placements, metrics.density, allowance / backgrounds.size).toList()
            }.toMap()
            pictures.entries.distinctBy { it.value }.forEach { (size, bitmap) ->
                val source = sources.getValue(requireNotNull(names[size]))
                AgentWidgetPictures.shade(bitmap, size.width, requireNotNull(colors), size.height * source.width > size.width * source.height)
            }
            fun draw(size: SizeF) = placement(context, appWidgetId, record, shown, size, pictures[size], chartPixels,
                colors?.takeIf { shown.colors.isNotEmpty() || size in pictures }, icons)
            if (sizes.size == 1) return draw(sizes.first())
            return if (Build.VERSION.SDK_INT >= 31) RemoteViews(sizes.associateWith(::draw))
            else RemoteViews(draw(sizes.first()), draw(sizes.last()))
        }

        @Suppress("DEPRECATION")
        internal fun placementSizes(options: Bundle): List<SizeF> {
            if (Build.VERSION.SDK_INT >= 31) {
                val sizes = options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                    .orEmpty().filter { it.width > 0 && it.height > 0 }.distinct().take(4)
                if (sizes.isNotEmpty()) return sizes
            }
            fun dim(key: String) = options.getInt(key).takeIf { it > 0 }?.toFloat()
            val w = dim(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
            val h = dim(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
            val wide = dim(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
            val tall = dim(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
            val portrait = SizeF(w ?: wide ?: DEFAULT_WIDTH_DP.toFloat(), tall ?: h ?: 0f)
            if (portrait.height == 0f) return listOf(portrait)
            return listOf(SizeF(wide ?: portrait.width, h ?: portrait.height), portrait).distinct()
        }

        internal fun preview(
            context: Context, record: AgentWidgetRecord, width: Float, picture: Bitmap?, icons: Map<String, Bitmap>,
        ): RemoteViews =
            placement(context, -1, record, record.shown(DateFormat.getTimeFormat(context)), SizeF(width, 0f), picture, 100_000,
                AgentWidgetColors.palette(context, record.spec.colors, picture != null), icons)

        /** The widget itself, for the launcher's "Add to home screen" dialog. Pictures stay out to keep the request small. */
        internal fun pinExtras(context: Context, record: AgentWidgetRecord): Bundle {
            val shown = record.shown(DateFormat.getTimeFormat(context))
            val charts = shown.blocks.count { it is AgentWidgetBlock.Chart }.coerceAtLeast(1)
            val size = SizeF(DEFAULT_WIDTH_DP.toFloat(), DEFAULT_WIDTH_DP.toFloat())
            val views = placement(context, AppWidgetManager.INVALID_APPWIDGET_ID, record, shown, size, null, 100_000 / charts,
                AgentWidgetColors.palette(context, record.spec.colors, false))
            return Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, views) }
        }

        internal fun placement(
            context: Context, appWidgetId: Int, record: AgentWidgetRecord, shown: AgentWidgetSpec, size: SizeF,
            picture: Bitmap?, chartPixels: Int, colors: AgentWidgetColors?, icons: Map<String, Bitmap> = emptyMap(),
            allowShare: Boolean = true,
        ): RemoteViews {
            val width = size.width.roundToInt().coerceIn(100, 1200)
            val height = size.height.roundToInt()
            val views = RemoteViews(context.packageName, R.layout.widget_agent)
            views.removeAllViews(R.id.widget_agent_blocks)
            views.removeAllViews(R.id.widget_agent_chat_box)
            views.removeAllViews(R.id.widget_agent_top_chat)
            views.setViewVisibility(R.id.widget_agent_status, View.GONE)
            views.setViewVisibility(R.id.widget_agent_bottom, View.VISIBLE)
            val chat = if (shown.chat) RemoteViews(context.packageName, R.layout.widget_agent_chat) else null
            views.setViewVisibility(R.id.widget_agent_fill, if (colors == null) View.GONE else View.VISIBLE)
            if (colors != null) {
                views.setInt(R.id.widget_agent_fill, "setColorFilter", colors.background)
                chat?.let { colors.action(it, R.id.widget_agent_chat) }
                views.setTextColor(R.id.widget_agent_health, colors.text)
                views.setTextColor(R.id.widget_agent_title, colors.text)
            } else {
                views.setColorRes(context, R.id.widget_agent_health, "setTextColor", R.color.widget_agent_text)
                views.setColorRes(context, R.id.widget_agent_title, "setTextColor", R.color.widget_agent_text)
            }
            views.setViewVisibility(R.id.widget_agent_picture, if (picture == null) View.GONE else View.VISIBLE)
            views.setImageViewBitmap(R.id.widget_agent_picture, picture)
            views.setTextViewText(R.id.widget_agent_title, shown.title)
            val target = shown.tap
            val body = if (target == null) tap(context, appWidgetId, record, "", TAP_TITLE)
            else tap(context, appWidgetId, record, "", TAP_TARGET, target.key)
            views.setOnClickPendingIntent(R.id.widget_agent_root, body)
            views.setViewVisibility(R.id.widget_agent_chat_box, if (shown.chat) View.VISIBLE else View.GONE)
            if (chat != null) {
                chat.setContentDescription(R.id.widget_agent_chat, tr("Open Bot Chat"))
                chat.setOnClickPendingIntent(R.id.widget_agent_chat, tap(context, appWidgetId, record, "", TAP_CHAT, TAP_CHAT))
            }
            val denied = record.state.health?.denied == true
            views.setViewVisibility(R.id.widget_agent_health, if (denied) View.VISIBLE else View.GONE)
            if (denied) {
                views.setTextViewText(R.id.widget_agent_health, tr("Allow health access"))
                views.setOnClickPendingIntent(R.id.widget_agent_health, tap(context, appWidgetId, record, "", TAP_TITLE))
            }
            val at = AgentWidgetLogic.footerTime(record)
            val updated = if (at <= 0) "" else {
                val date = java.util.Date(at)
                val time = DateFormat.getTimeFormat(context).format(date)
                if (AgentWidgetLogic.today(at) == AgentWidgetLogic.today()) time
                else DateFormat.getDateFormat(context).format(date) + " " + time
            }
            val footer = when {
                AgentWidgetJobService.isRefreshing(record.id) -> tr("Updating…")
                record.state.error != null -> record.state.error
                shown.blocks.filterIsInstance<AgentWidgetBlock.Button>().any {
                    val started = record.state.saving[(it.action as? AgentWidgetAction.Page)?.key]
                    started != null && System.currentTimeMillis() - started in 0..AgentWidgetLogic.ACTION_STALE_MS
                } -> tr("Saving…")
                record.state.savedUntil > System.currentTimeMillis() -> tr("Saved")
                updated.isNotEmpty() -> tr("Updated") + " " + updated
                else -> tr("Tap to refresh")
            }
            views.setViewVisibility(R.id.widget_agent_footer, if (shown.chat) View.INVISIBLE else View.VISIBLE)
            val fits = addBlocks(context, appWidgetId, record, shown, views, width, height, colors, chartPixels,
                icons, chat, allowShare, footer, picture)
            if (!fits) {
                return placement(context, appWidgetId, record, shown, size, picture, chartPixels, colors, icons, false)
            }
            return views
        }

        private fun AgentWidgetRecord.undoToken(action: AgentWidgetAction.Page): String? =
            state.offer(action)?.let { "$it:${AgentWidgetLogic.actionKey(action)}" }

        private fun buttonPaint(context: Context) = android.text.TextPaint().apply {
            textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 14f,
                context.resources.displayMetrics)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        private fun pillWidth(context: Context, label: String, headline: Boolean = false): Int {
            val density = context.resources.displayMetrics.density
            val word = buttonPaint(context).measureText(label)
            return if (headline) maxOf(72 * density, word + 36 * density).roundToInt()
            else maxOf(48 * density, word + 28 * density).roundToInt()
        }

        internal fun stackButtons(context: Context, width: Int, item: AgentWidgetBlock.Repeat): Boolean {
            val count = item.buttons.size
            if (count == 0) return item.headline
            // Leave room for the item and a 4dp gap before each button.
            val slot = (width - 48) / count - 4
            if (item.headline || slot < 48) return true
            val paint = buttonPaint(context)
            val density = context.resources.displayMetrics.density
            return item.buttons.any { button ->
                button.label.split(' ').any { paint.measureText(it) > maxOf(48, slot - 28) * density }
            }
        }

        private fun addBlocks(
            context: Context, id: Int, record: AgentWidgetRecord, shown: AgentWidgetSpec,
            views: RemoteViews, placementWidth: Int, height: Int, colors: AgentWidgetColors?, chartPixels: Int,
            icons: Map<String, Bitmap>, chat: RemoteViews?, allowShare: Boolean, status: String, picture: Bitmap?,
        ): Boolean {
            val modern = record.spec.usesLayout
            val split = placementWidth >= WIDE && shown.layout.values.any { it.right || it.auto }
            val repeats = record.spec.blocks.any { it is AgentWidgetBlock.Repeat }
            val shortChat = chat != null && height in 1..150
            val compact = shortChat || (repeats || modern) && height in 1..130
            val title = shown.showTitle && !compact && id != -1
            val density = context.resources.displayMetrics.density
            val padding = if (compact) 4 else PADDING_DP
            val inner = placementWidth - 2 * padding
            val columnWidth = if (split) (inner - 24) / 2 else inner
            val side = (padding * density).roundToInt()
            val vertical = when {
                compact -> side / 2
                // Grows no faster than the widget, so a taller one never shows less.
                chat != null && height > 0 -> minOf(side, side / 3 + (maxOf(0, height - 280) * density / 2).roundToInt())
                else -> side
            }
            views.setViewPadding(R.id.widget_agent_content, side, vertical, side, vertical)
            views.setViewVisibility(R.id.widget_agent_title, if (title) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.widget_agent_gap, if (split) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.widget_agent_header_gap, if (split) View.VISIBLE else View.GONE)
            if (modern) {
                views.setTextViewTextSize(R.id.widget_agent_health, android.util.TypedValue.COMPLEX_UNIT_PX,
                    minOf(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 13f,
                        context.resources.displayMetrics), columnWidth * density / 10))
            }
            val parent = if (record.spec.usesLauncherPreview) FrameLayout(context) else null
            fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * density).roundToInt(), View.MeasureSpec.EXACTLY)
            // Measure the same layouts the launcher inflates, including font scaling and the footer.
            var shell: View? = null
            fun room() = if (height > 0) shell?.findViewById<View>(R.id.widget_agent_blocks)?.measuredHeight ?: Int.MAX_VALUE
                else Int.MAX_VALUE

            fun cell(block: AgentWidgetBlock, space: Int, items: Int): RemoteViews {
                val stacked = block is AgentWidgetBlock.Repeat && stackButtons(context, space, block)
                val row = blockView(context, id, record, block, stacked, space, chartPixels, items)
                val icon = icons[block.id]
                colors?.apply(row, block, drawBar = icon == null)
                if (icon != null) {
                    if (block is AgentWidgetBlock.Stat) {
                        row.setTextViewTextSize(R.id.agent_stat_value, android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                    }
                    if (block is AgentWidgetBlock.Progress) row.setViewVisibility(R.id.agent_progress_bar, View.GONE)
                    return RemoteViews(context.packageName, R.layout.widget_agent_icon).apply {
                        setImageViewBitmap(R.id.agent_icon, icon)
                        // Keep room for two lines of words next to each icon in narrow thirds.
                        if (split && columnWidth < 312 && shown.layout[block.id]?.bottom == true) {
                            setInt(R.id.agent_icon, "setMaxWidth", (26 * density).roundToInt())
                        }
                        addView(R.id.agent_icon_copy, row)
                    }
                }
                if (modern) {
                    val touch = (48 * density).roundToInt()
                    when (block) {
                        is AgentWidgetBlock.Button -> if (block.action !is AgentWidgetAction.Page)
                            row.setInt(R.id.agent_button_label, "setMinHeight", touch)
                        is AgentWidgetBlock.Input -> row.setInt(R.id.agent_input_hint, "setMinHeight", touch)
                        is AgentWidgetBlock.Counter -> for (button in listOf(R.id.agent_counter_minus, R.id.agent_counter_plus)) {
                            row.setInt(button, "setWidth", touch)
                            row.setInt(button, "setHeight", touch)
                        }
                        else -> Unit
                    }
                }
                return row
            }

            fun measure(row: RemoteViews, space: Int) = parent?.let {
                row.apply(context, it).apply { measure(exact(space), 0) }
            }

            val groups = groups(record.spec, shown)
            val startOccupied = groups.any {
                val pos = shown.layout[it.first().id]
                pos?.bottom == true && !pos.right && !pos.auto
            }
            fun atEnd(blocks: List<AgentWidgetBlock>): Boolean {
                val pos = shown.layout[blocks.first().id] ?: return false
                return split && (pos.right || pos.auto && (!pos.bottom || startOccupied))
            }
            // Only adjacent multi-block lines in the same part of a column share a grid.
            val grids = mutableMapOf<String, Int>()
            for (part in groups.groupBy {
                val pos = shown.layout[it.first().id]
                atEnd(it) to (pos?.bottom == true)
            }.values) {
                var start = 0
                while (start < part.size) {
                    var end = start
                    while (end < part.size && part[end].size > 1) end++
                    if (end > start + 1) {
                        val run = part.subList(start, end)
                        val count = run.maxOf { it.size }
                        for (row in run) grids[row.first().id] = count
                    }
                    start = end + 1
                }
            }

            var shift = 0
            fun line(
                blocks: List<AgentWidgetBlock>, stacked: Boolean = false, short: Boolean = false,
                sharing: Boolean = false, checkFit: Boolean = false, grid: Int? = grids[blocks.first().id],
                items: Int = FIXED_ITEMS,
            ): List<Line> {
                val half = if (shown.layout[blocks.first().id]?.bottom != true) columnWidth
                    else if (atEnd(blocks)) columnWidth + shift else columnWidth - shift
                val width = if (sharing) half - 56 else half
                // Padding fixes each start edge even on launchers that cannot set layout widths.
                val step = if (grid == null) width.toFloat() / blocks.size else half.toFloat() / grid
                fun fallback(): List<Line> = when {
                    grid != null -> line(blocks, sharing = sharing, checkFit = checkFit, grid = null, items = items)
                    sharing || checkFit -> emptyList()
                    else -> blocks.flatMap { line(listOf(it), stacked = true, items = items) }
                }
                fun requested(block: AgentWidgetBlock, space: Int): Int {
                    val percent = shown.layout[block.id]?.width ?: 100
                    val wanted = space * percent / 100
                    val min = when (block) {
                        is AgentWidgetBlock.Counter -> 128
                        is AgentWidgetBlock.Repeat -> block.buttons.size * 52
                        is AgentWidgetBlock.Button, is AgentWidgetBlock.Input -> 48
                        else -> 0
                    }
                    return if (short || stacked || wanted < min + 4) space else wanted
                }
                val row = if (blocks.size == 1 && requested(blocks.first(), width) == width) cell(blocks.first(), width, items) else {
                    val cells = RemoteViews(context.packageName, R.layout.widget_agent_line)
                    val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
                    for ((i, slot) in slots.withIndex()) {
                        if (i >= blocks.size) {
                            cells.setViewVisibility(slot, View.GONE)
                            continue
                        }
                        val start = (i * step * density).roundToInt()
                        val end = if (i == blocks.lastIndex) width.toFloat() else (i + 1) * step
                        val space = (end - i * step).toInt() - if (blocks.size == 1) 0 else 4
                        if (space <= 0 || (blocks.size > 1 && blocks[i] is AgentWidgetBlock.Counter && space < 128)) {
                            return fallback()
                        }
                        val size = requested(blocks[i], space)
                        val pad = ((width - end + space - size) * density).roundToInt()
                        cells.setViewPadding(slot, if (rtl) pad else start, 0, if (rtl) start else pad, 0)
                        cells.addView(slot, cell(blocks[i], if (blocks.size == 1) size - 4 else size, items))
                    }
                    cells
                }
                if (short) {
                    row.setInt(R.id.agent_repeat_heading, "setMaxLines", 1)
                    row.setInt(R.id.agent_repeat_text, "setMaxLines", 1)
                }
                var child = measure(row, width)
                val text = (child as? ViewGroup)?.descendants?.filterIsInstance<TextView>().orEmpty()
                if ((sharing || checkFit || blocks.size > 1) && text.any { it.cut() }) return fallback()
                if (modern && blocks.size == 1) {
                    val buttons = text.filter { it.id in labels && it.cut() }
                    for (button in buttons) {
                        val widest = button.paint.measureText(button.text.toString())
                        val size = button.textSize * (button.measuredWidth - 2).coerceAtLeast(1) / widest.coerceAtLeast(1f)
                        val floor = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                            11f, context.resources.displayMetrics)
                        if (size < floor) row.setInt(button.id, "setMaxLines", 2)
                        row.setTextViewTextSize(button.id, android.util.TypedValue.COMPLEX_UNIT_PX,
                            minOf(button.textSize, size).coerceAtLeast(floor))
                        child = measure(row, width)
                    }
                }
                val item = blocks.singleOrNull() as? AgentWidgetBlock.Repeat
                if (compact && item?.caption != null && !stackButtons(context, requested(item, width), item) &&
                    (child?.measuredHeight ?: 0) > room()) {
                    row.setTextViewText(R.id.agent_repeat_text, trf("%s · %s", item.text, item.caption))
                    row.setViewVisibility(R.id.agent_repeat_caption, View.GONE)
                    child = measure(row, width)
                }
                fun size(view: View?): Int {
                    val margins = view?.layoutParams as? ViewGroup.MarginLayoutParams
                    return (view?.measuredHeight ?: 0) + (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0)
                }
                // Never offer answers under words that are cut.
                fun clipped() = (child as? ViewGroup)?.descendants?.filterIsInstance<TextView>().orEmpty()
                    .any { it.clipped() && (it.id == R.id.agent_headline || short && it.id in shortTitles) }
                if (item != null && item.buttons.isNotEmpty() && clipped()) {
                    if (short) for (view in shortTitles) row.setInt(view, "setMaxLines", 2)
                    else row.setInt(R.id.agent_headline, "setMaxLines", 3)
                    child = measure(row, width)
                    if (clipped()) return line(listOf(item.copy(buttons = emptyList())), stacked, short, grid = grid)
                }
                val taller = if (item?.buttons.isNullOrEmpty() && child?.findViewById<TextView>(R.id.agent_headline)?.cut() == true) {
                    row.setInt(R.id.agent_headline, "setMaxLines", 3)
                    size(measure(row, width)).also { row.setInt(R.id.agent_headline, "setMaxLines", 2) }
                } else null
                val bottom = shown.layout[blocks.first().id]?.bottom == true
                val most = blocks.maxOf { (it as? AgentWidgetBlock.ListBlock)?.lines(record)?.size ?: 0 }
                return listOf(Line(row, size(child), item, bottom,
                    !bottom && (blocks.first() as? AgentWidgetBlock.Text)?.headline == true, taller, most) {
                    line(blocks, stacked, short, sharing, checkFit, grid, it).singleOrNull()
                })
            }

            val foot = groups.lastOrNull {
                val pos = shown.layout[it.first().id]
                pos?.bottom == true && (!split || atEnd(it))
            }
            // Try the last bottom group with 48dp for chat and an 8dp gap. Never stack it to make room.
            var narrow: Line? = null
            if (allowShare && chat != null && columnWidth > 56 && foot != null && foot.all {
                it is AgentWidgetBlock.Text || it is AgentWidgetBlock.Stat || it is AgentWidgetBlock.Progress
            }) {
                val start = groups.filter { !atEnd(it) && shown.layout[it.first().id]?.bottom == true }
                // Only the feet trade width. Stop before the start has to stack or lose text.
                for (extra in 0..(if (split) columnWidth - 48 else 0) step 8) {
                    shift = extra
                    if (extra > 0 && start.any { line(it, checkFit = true).isEmpty() }) break
                    narrow = line(foot, sharing = true).singleOrNull()
                    if (narrow != null) break
                }
                if (narrow == null) shift = 0
            }
            val shared = if (chat != null && narrow != null) {
                views.setViewVisibility(R.id.widget_agent_bottom, View.GONE)
                chat.setViewVisibility(R.id.agent_chat_line, View.VISIBLE)
                chat.addView(R.id.agent_chat_line, narrow.views)
                Line(chat, maxOf(narrow.height, (48 * density).roundToInt()), null, true, false)
            } else null
            // When two full control rows would crowd the first item, or the shared last line of a wide
            // widget didn't fit, put chat beside the time. The lines above it can then stay.
            val topChat = shared == null && chat != null &&
                (shortChat || split && !allowShare || record.state.health?.denied == true)
            if (shared == null && chat != null) {
                if (topChat) {
                    views.setViewVisibility(R.id.widget_agent_bottom, View.GONE)
                    views.addView(R.id.widget_agent_top_chat, chat)
                } else views.addView(R.id.widget_agent_chat_box, chat)
            }
            val label = if (chat == null) R.id.widget_agent_footer else R.id.widget_agent_status
            val now = System.currentTimeMillis()
            val old = (record.spec.hasBinding || record.spec.maxAge != null) && now >= record.expires(now)
            val backing = if (colors == null) {
                val color = if (old) R.color.widget_agent_old else R.color.widget_agent_time
                views.setColorRes(context, label, "setTextColor", color)
                null
            } else {
                val ink = colors.status(old)
                views.setTextColor(label, ink)
                picture?.let {
                    val x = if (context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) 0.85 else 0.15
                    val sample = it.getPixel((it.width * x).toInt(), minOf(it.height - 1, it.width * 20 / placementWidth))
                    colors.backing(ink, sample)
                }
            }
            fun showStatus(text: String) {
                // A small highlight in the picture can be brighter than the surrounding crop.
                views.setTextViewText(label, if (backing == null) text else SpannableString(text).apply {
                    setSpan(BackgroundColorSpan(backing), 0, length, 0)
                })
                views.setContentDescription(label, if (old) trf("%s, out of date", text) else null)
            }
            val noteWidth = columnWidth + 2 * padding - if (topChat && !split) 56 else 0
            if (chat != null) {
                views.setViewVisibility(label, View.VISIBLE)
                views.setInt(label, "setMaxLines", if (record.state.error == null) 1 else 2)
                views.setInt(label, "setMaxWidth", (noteWidth * density).roundToInt())
                views.setViewPadding(label, side, vertical, side, 0)
            }
            showStatus(status)
            views.setOnClickPendingIntent(label, tap(context, id, record, "", TAP_REFRESH))
            shell = parent?.let { views.apply(context, it) }
            // Reserve only the words. The rest of the 48dp refresh target sits behind the content.
            var topPadding = vertical
            if (shell != null && chat != null) {
                val note = shell.findViewById<TextView>(label)
                note.measure(exact(noteWidth), 0)
                topPadding += note.layout.height + if (compact) 0 else (4 * density).roundToInt()
                if (topChat) topPadding = maxOf(topPadding, (48 * density).roundToInt())
                views.setViewPadding(R.id.widget_agent_content, side, topPadding, side, vertical)
                shell.findViewById<View>(R.id.widget_agent_content).setPadding(side, topPadding, side, vertical)
            }
            if (height > 0) shell?.measure(exact(placementWidth), exact(height))
            // Nothing is measured here, so a long list's later items get a weight that shrinks them when space runs out.
            fun rest(blocks: List<AgentWidgetBlock>): List<Line> {
                val more = (blocks.first() as? AgentWidgetBlock.ListBlock)?.lines(record).orEmpty().drop(FIXED_ITEMS)
                if (parent != null || more.isEmpty()) return emptyList()
                val layout = (LIST_REST.firstOrNull { more.size <= it.first } ?: LIST_REST.last()).second
                val row = RemoteViews(context.packageName, layout)
                row.setTextViewText(R.id.agent_list_rest, more.joinToString("\n"))
                return listOf(Line(row, 0, null, false, false))
            }
            val columns = List(if (split) 2 else 1) { i ->
                groups.filter { atEnd(it) == (i == 1) }
                    .flatMapTo(mutableListOf()) { if (it === foot && shared != null) listOf(shared) else line(it) + rest(it) }
            }
            fun depth(bottom: Boolean) = columns.maxOf { col -> col.filter { it.bottom == bottom }.sumOf { it.height } }
            if (shell != null && depth(true) + depth(false) > room()) {
                views.setViewVisibility(R.id.widget_agent_title, View.GONE)
                shell.findViewById<View>(R.id.widget_agent_title).visibility = View.GONE
                shell.measure(exact(placementWidth), exact(height))
            }
            // The footer can grow when rows are dropped. Only remeasure a headline
            // that needs to give up its caption and use the full width.
            var noAnswers = false
            fun above() = columns.maxOf { col -> col.firstOrNull { it.item != null }?.takeIf { !it.bottom }?.height ?: 0 }
            val fullAbove = above()
            fun fit(): List<List<Line>> {
                // A first item at the foot of one half waits until it fits below the first item of the other at its
                // full height, even while that one is shortened or left out. So neither goes when the widget grows.
                val above = maxOf(fullAbove, above())
                for (column in columns) {
                    val index = column.indexOfFirst { it.item != null }
                    val first = column.getOrNull(index)
                    val item = first?.item
                    fun space() = if (first?.bottom == true) room() - above else room()
                    if (item?.headline == true && first.height > space()) {
                        val small = item.copy(headline = false, caption = null)
                        column[index] = line(listOf(small), short = true).single()
                        if (shell != null && column[index].height > room()) {
                            val top = if (chat == null) 0 else topPadding
                            views.setViewPadding(R.id.widget_agent_content, side, top, side, 0)
                            shell.findViewById<View>(R.id.widget_agent_content).setPadding(side, top, side, 0)
                            shell.measure(exact(placementWidth), exact(height))
                        }
                        val short = column[index]
                        if (item.buttons.isNotEmpty() && (short.item?.buttons.isNullOrEmpty() || short.height > space())) {
                            noAnswers = true
                            column[index] = line(listOf(item.copy(buttons = emptyList()))).single().takeIf { it.height <= space() }
                                ?: line(listOf(small.copy(buttons = emptyList())), short = true).single()
                        }
                    }
                }
                // Reserve the same depth on both sides, after the first item and headline.
                val priority = columns.maxOf { col ->
                    val first = col.firstOrNull { it.item != null }
                    val reserved = first?.height ?: 0
                    val headline = col.firstOrNull { it.headline && it.height <= room() - reserved }
                    (if (first?.bottom == false) reserved else 0) + (headline?.height ?: 0)
                }
                val fitted = columns.map { fitLines(it, room(), modern, if (split) room() - priority else room(), room() - above) }
                if (!split) return fitted
                val depth = fitted.maxOf { col -> col.filter { it.bottom }.sumOf { it.height } }
                return fitted.map { col ->
                    var left = room() - depth
                    col.filter { line ->
                        if (!line.bottom) left -= line.height
                        line.bottom || left >= 0
                    }
                }
            }
            var fitted = fit()
            val dropped = columns.indices.any { i -> columns[i].any { it.item != null && it !in fitted[i] } }
            if (shell != null && (dropped || noAnswers) && record.state.error == null) {
                val missingFirst = columns.indices.any { i ->
                    columns[i].any { it.item != null } && fitted[i].none { it.item != null }
                }
                val hint = if (missingFirst || columnWidth < 220) tr("Make taller for more") else tr("Make the widget taller to see more")
                showStatus(hint)
                shell.findViewById<TextView>(label).text = hint
                shell.measure(exact(placementWidth), exact(height))
                fitted = fit()
            }
            // A headline without buttons that is cut at two lines gets a third if the same rows still fit.
            fun rows(kept: List<List<Line>>) = columns.mapIndexed { i, column -> column.map { it in kept[i] } }
            for (column in columns) for ((i, line) in column.withIndex()) {
                val before = rows(fitted)
                column[i] = line.copy(height = line.taller?.takeIf { it <= room() } ?: continue)
                val after = fit()
                if (rows(after) == before) {
                    line.views.setInt(R.id.agent_headline, "setMaxLines", 3)
                    fitted = after
                } else column[i] = line
            }
            // Then each list shows as many more whole items as the space left over holds.
            for (column in columns) for (i in column.indices) {
                var fits = FIXED_ITEMS
                var most = column[i].items
                while (parent != null && fits < most && fitted.any { column[i] in it }) {
                    val line = column[i]
                    val before = rows(fitted)
                    val items = (fits + most + 1) / 2
                    column[i] = line.withItems(items) ?: line
                    val after = fit()
                    if (column[i] !== line && rows(after) == before) {
                        fits = items
                        fitted = after
                    } else {
                        column[i] = line
                        most = items - 1
                    }
                }
            }
            if (shared != null && (shared !in fitted.last() || shortChat && dropped)) return false
            val flow = parent == null && columns.first().any { it.items > FIXED_ITEMS }
            val target = when {
                split -> RemoteViews(context.packageName, R.layout.widget_agent_split)
                flow -> RemoteViews(context.packageName, R.layout.widget_agent_flow)
                else -> views
            }
            val feet = if (split) RemoteViews(context.packageName, R.layout.widget_agent_feet) else views
            columns.forEachIndexed { i, column ->
                val container = if (flow) R.id.agent_flow else if (!split) R.id.widget_agent_blocks else if (i == 0) R.id.agent_half_0 else R.id.agent_half_1
                val (bottom, top) = column.filter { it in fitted[i] }.partition { it.bottom }
                top.forEach { target.addView(container, it.views) }
                val base = if (!split) container else if (i == 0) R.id.agent_foot_0 else R.id.agent_foot_1
                if (split) {
                    val gap = ((inner - columnWidth + if (i == 0) shift else -shift) * density).roundToInt()
                    val left = (i == 1) != (context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                    feet.setViewPadding(base, if (left) gap else 0, 0, if (left) 0 else gap, 0)
                } else if (bottom.isNotEmpty()) views.addView(container, RemoteViews(context.packageName, R.layout.widget_agent_space))
                bottom.forEach { feet.addView(base, it.views) }
            }
            if (split || flow) views.addView(R.id.widget_agent_blocks, target)
            if (split) views.addView(R.id.widget_agent_blocks, feet)
            return true
        }

        private val slots = listOf(R.id.agent_cell_0, R.id.agent_cell_1, R.id.agent_cell_2, R.id.agent_cell_3)
        private val shortTitles = setOf(R.id.agent_repeat_heading, R.id.agent_repeat_text)
        private val labels = setOf(R.id.agent_repeat_first, R.id.agent_repeat_second, R.id.agent_button_label)
        /**
         * [taller] is the height with a third line, when two would cut a headline without buttons.
         * [items] is how many its longest list has. [withItems] is the same line with that many of them shown.
         */
        private data class Line(val views: RemoteViews, val height: Int, val item: AgentWidgetBlock.Repeat?, val bottom: Boolean,
            val headline: Boolean, val taller: Int? = null, val items: Int = 0, val withItems: (Int) -> Line? = { null })

        private fun AgentWidgetBlock.ListBlock.lines(record: AgentWidgetRecord) = AgentWidgetLogic.listText(this, record.state).lines()

        private fun fitLines(lines: List<Line>, room: Int, modern: Boolean, footRoom: Int, firstFootRoom: Int): List<Line> {
            val first = lines.firstOrNull { it.item != null }
            val fits = first != null && first.height <= if (first.bottom) firstFootRoom else room
            val keep = mutableListOf<Line>()
            var left = room
            if (first != null && fits) {
                keep.add(first)
                left -= first.height
            }
            val candidates = if (first != null && !fits) {
                lines.takeWhile { it !== first }.filterNot { it.bottom }
            } else lines
            val headline = candidates.firstOrNull { it.headline && it.height <= left }?.also {
                keep.add(it)
                left -= it.height
            }
            val (bottom, top) = candidates.partition { it.bottom }
            var foot = footRoom - if (first?.bottom == true) first.height else 0
            for (part in listOf(bottom, top)) for (line in part) {
                if (line === first || line === headline) continue
                if (line.height <= left && (!line.bottom || line.height <= foot)) {
                    if (line.bottom) foot -= line.height
                    keep.add(line)
                    left -= line.height
                } else if (modern || line.item != null) break
            }
            return keep
        }

        private fun TextView.clipped() = layout?.let { l -> (0 until l.lineCount).any { l.getEllipsisCount(it) > 0 } } == true

        private val targets = labels + setOf(R.id.agent_input_hint, R.id.agent_counter_minus, R.id.agent_counter_plus)
        private fun TextView.cut(): Boolean {
            if (visibility == View.GONE || text.isEmpty()) return false
            if (id in targets && measuredWidth < (48 * resources.displayMetrics.density).roundToInt()) return true
            val lines = layout ?: return false
            return (0 until lines.lineCount).any { i ->
                val end = lines.getLineEnd(i)
                val broken = '\u00a0' in text && end in 1 until text.length && text[end - 1] != ' ' && text[end] != ' '
                broken || lines.getEllipsisCount(i) > 0 || (id in labels && end in 1 until text.length &&
                    !text[end - 1].isWhitespace() && !text[end].isWhitespace())
            }
        }

        // Form lines before filtering so a hidden first cell never joins the previous line.
        private fun groups(spec: AgentWidgetSpec, shown: AgentWidgetSpec): List<List<AgentWidgetBlock>> {
            val lines = mutableListOf<MutableList<AgentWidgetBlock>>()
            for (block in spec.blocks) {
                val previous = lines.lastOrNull()
                val pos = spec.layout[block.id]
                if (pos?.beside == true && previous != null && previous.size < MAX_COLUMNS &&
                    previous.first() !is AgentWidgetBlock.Repeat && (spec.layout[previous.first().id]?.right == true) == pos.right &&
                    (spec.layout[previous.first().id]?.auto == true) == pos.auto &&
                    (spec.layout[previous.first().id]?.bottom == true) == pos.bottom
                ) previous.add(block) else lines.add(mutableListOf(block))
            }
            val visible = shown.blocks.groupBy { it.id }
            return lines.flatMap { line ->
                val cells = line.flatMap { visible[it.id].orEmpty() }
                when {
                    cells.isEmpty() -> emptyList()
                    line.first() is AgentWidgetBlock.Repeat -> cells.map { listOf(it) }
                    else -> listOf(cells)
                }
            }
        }

        private fun blockView(
            context: Context, appWidgetId: Int, record: AgentWidgetRecord, block: AgentWidgetBlock,
            stacked: Boolean, width: Int, chartPixels: Int, items: Int,
        ): RemoteViews =
            when (block) {
                is AgentWidgetBlock.Text -> RemoteViews(context.packageName, R.layout.widget_agent_text).apply {
                    setTextOrHide(R.id.agent_text_label, block.label)
                    val value = if (block.headline && block.binding == null) block.value.ifBlank { "…" }
                        else AgentWidgetLogic.textValue(block, record.state).ifBlank { "…" }
                    setTextOrHide(R.id.agent_text_value, value.takeUnless { block.headline || block.quote })
                    setTextOrHide(R.id.agent_text_quote, value.takeIf { block.quote })
                    setTextOrHide(R.id.agent_headline, value.takeIf { block.headline })
                }
                is AgentWidgetBlock.ListBlock -> RemoteViews(context.packageName, R.layout.widget_agent_list).apply {
                    setTextOrHide(R.id.agent_list_label, block.label)
                    val lines = block.lines(record)
                    setTextViewText(R.id.agent_list_items, lines.take(items).joinToString("\n").ifEmpty { "…" })
                    // Items that wrap mustn't lose their ends in the middle of a list that goes on.
                    if (lines.size > FIXED_ITEMS) setInt(R.id.agent_list_items, "setMaxLines", Int.MAX_VALUE)
                }
                is AgentWidgetBlock.Stat -> RemoteViews(context.packageName, R.layout.widget_agent_stat).apply {
                    setTextOrHide(R.id.agent_stat_label, block.label)
                    setTextViewText(R.id.agent_stat_value, block.value.ifEmpty { "…" })
                    setTextOrHide(R.id.agent_stat_unit, block.unit)
                    val delta = AgentWidgetLogic.delta(block)
                    setTextOrHide(R.id.agent_stat_delta, delta?.text)
                    setContentDescription(R.id.agent_stat_delta, delta?.spoken)
                    delta?.good?.let { setColorRes(context, R.id.agent_stat_delta, "setTextColor", if (it) R.color.widget_agent_good else R.color.widget_agent_bad) }
                    setTextOrHide(R.id.agent_stat_caption, block.caption)
                }
                is AgentWidgetBlock.Progress -> RemoteViews(context.packageName, R.layout.widget_agent_progress).apply {
                    setTextViewText(R.id.agent_progress_label, block.label.orEmpty())
                    setTextViewText(R.id.agent_progress_percent, AgentWidgetLogic.percent(block))
                    setProgressBar(R.id.agent_progress_bar, 100, ((AgentWidgetLogic.fraction(block) ?: 0.0) * 100).roundToInt(), false)
                    val ends = listOf(block.startLabel, block.caption, block.endLabel)
                    setViewVisibility(R.id.agent_progress_ends, if (ends.all { it == null }) View.GONE else View.VISIBLE)
                    setTextViewText(R.id.agent_progress_start, block.startLabel.orEmpty())
                    setTextViewText(R.id.agent_progress_caption, block.caption.orEmpty())
                    setTextViewText(R.id.agent_progress_end, block.endLabel.orEmpty())
                }
                is AgentWidgetBlock.Badge -> RemoteViews(context.packageName, R.layout.widget_agent_badge).apply {
                    setTextViewText(R.id.agent_badge, block.text.ifEmpty { "…" })
                    setInt(R.id.agent_badge, "setBackgroundResource", when (block.tone.takeIf { block.text.isNotEmpty() }) {
                        "good" -> R.drawable.widget_agent_badge_good
                        "warn" -> R.drawable.widget_agent_badge_warn
                        "bad" -> R.drawable.widget_agent_badge_bad
                        else -> R.drawable.widget_agent_badge
                    })
                }
                is AgentWidgetBlock.Countdown -> error("Filled in as text")
                is AgentWidgetBlock.Chart -> RemoteViews(context.packageName, R.layout.widget_agent_chart).apply {
                    setTextOrHide(R.id.agent_chart_label, block.label)
                    val density = minOf(context.resources.displayMetrics.density, kotlin.math.sqrt(chartPixels.toFloat() / width / CHART_HEIGHT_DP))
                    setImageViewBitmap(R.id.agent_chart_image, AgentWidgetChart.bitmap(block, width, CHART_HEIGHT_DP, density))
                    setColorRes(context, R.id.agent_chart_image, "setColorFilter", R.color.widget_agent_accent)
                    setContentDescription(R.id.agent_chart_image, AgentWidgetLogic.chartDescription(block))
                    setTextOrHide(R.id.agent_chart_caption, block.caption)
                }
                is AgentWidgetBlock.Counter -> RemoteViews(context.packageName, R.layout.widget_agent_counter).apply {
                    setTextViewText(R.id.agent_counter_label, block.label)
                    val value = AgentWidgetLogic.counterValue(block, record.state)
                    setTextViewText(R.id.agent_counter_value, block.unit?.let { "$value $it" } ?: value.toString())
                    setOnClickPendingIntent(R.id.agent_counter_minus, tap(context, appWidgetId, record, block.id, TAP_COUNTER_MINUS))
                    setOnClickPendingIntent(R.id.agent_counter_plus, tap(context, appWidgetId, record, block.id, TAP_COUNTER_PLUS))
                }
                is AgentWidgetBlock.Repeat -> itemView(context, appWidgetId, record, block.buttons, block, stacked, width)
                is AgentWidgetBlock.Button -> if (block.action is AgentWidgetAction.Page) {
                    itemView(context, appWidgetId, record, listOf(block), null, false, width)
                } else RemoteViews(context.packageName, R.layout.widget_agent_button).apply {
                    setButton(context, appWidgetId, record, R.id.agent_button_label, block, null)
                    val result = AgentWidgetLogic.buttonResult(block.id, record.state) ?: tr("Didn't finish — check the chat")
                    setTextOrHide(R.id.agent_button_result, result)
                }
                is AgentWidgetBlock.Input -> RemoteViews(context.packageName, R.layout.widget_agent_input).apply {
                    setTextViewText(R.id.agent_input_hint, block.placeholder)
                    setOnClickPendingIntent(R.id.agent_input_hint, tap(context, appWidgetId, record, block.id, TAP_INPUT))
                }
            }

        private fun itemView(
            context: Context, id: Int, record: AgentWidgetRecord, buttons: List<AgentWidgetBlock.Button>,
            item: AgentWidgetBlock.Repeat?, stacked: Boolean, width: Int,
        ) = RemoteViews(context.packageName, R.layout.widget_agent_repeat).apply {
            setTextOrHide(R.id.agent_headline, item?.text?.takeIf { item.headline })
            setTextOrHide(R.id.agent_repeat_heading, item?.text?.takeIf { stacked && !item.headline })
            setTextOrHide(R.id.agent_repeat_subtitle, item?.caption?.takeIf { stacked })
            setViewVisibility(R.id.agent_repeat_copy, if (item == null || stacked) View.GONE else View.VISIBLE)
            setTextOrHide(R.id.agent_repeat_text, item?.text)
            setTextOrHide(R.id.agent_repeat_caption, item?.caption)
            listOf(R.id.agent_repeat_first, R.id.agent_repeat_second).forEachIndexed { index, view ->
                val button = buttons.getOrNull(index)
                if (button == null) setViewVisibility(if (index == 0) R.id.agent_repeat_first_box else R.id.agent_repeat_second_box, View.GONE)
                else {
                    val label = setButton(context, id, record, view, button, item?.run {
                        if (text == "…") caption?.takeIf { it.isNotBlank() } ?: tr("Untitled item") else text
                    })
                    val desired = pillWidth(context, label, item?.headline == true)
                    val reserve = if (item == null || stacked) 0 else 52
                    val limit = (width - reserve - 4 * (buttons.size - 1)) / buttons.size
                    setInt(view, "setWidth", minOf(desired, (limit * context.resources.displayMetrics.density).roundToInt()))
                }
            }
        }

        private fun RemoteViews.setButton(
            context: Context, id: Int, record: AgentWidgetRecord, view: Int, button: AgentWidgetBlock.Button, item: String?,
        ): String {
            if (button.primary && record.spec.colors.isEmpty()) {
                if (Build.VERSION.SDK_INT >= 31) {
                    // By name, so the launcher's own widget colours match the rest of the widget.
                    setColorStateList(view, "setBackgroundTintList", R.color.widget_agent_accent)
                    setColor(view, "setTextColor", R.color.widget_agent_surface)
                } else AgentWidgetColors(context, emptyMap()).action(this, view, primary = true)
            }
            val action = button.action
            val undo = (action as? AgentWidgetAction.Page)?.takeIf { it.undo != null }?.let { record.undoToken(it) }
            val label = if (undo != null) tr("Undo") else action.confirm?.takeIf {
                AgentWidgetStore.isConfirmArmed(context, AgentWidgetStore.confirmKey(id, record, button.id, action))
            } ?: button.label
            setTextViewText(view, label)
            if (item != null) setContentDescription(view, trf("%s, %s", label, item))
            val key = if (action is AgentWidgetAction.Page) AgentWidgetLogic.actionKey(action) else null
            val kind = if (undo == null) TAP_BUTTON else TAP_UNDO
            setOnClickPendingIntent(view, tap(context, id, record, button.id, kind, undo ?: key))
            return label
        }

        private fun RemoteViews.setTextOrHide(id: Int, text: String?) {
            setTextViewText(id, text.orEmpty())
            setViewVisibility(id, if (text.isNullOrEmpty()) View.GONE else View.VISIBLE)
        }

        /** From Android 12 the launcher reads the colour itself, so it follows dark mode without a redraw. */
        private fun RemoteViews.setColorRes(context: Context, id: Int, method: String, color: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setColor(id, method, color)
            else setInt(id, method, context.getColor(color))
        }

        /** A widget with nothing of the agent's: just [text], and a tap anywhere opens Conduit. */
        private fun notice(context: Context, text: String): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_agent).apply {
                val row = RemoteViews(context.packageName, R.layout.widget_agent_empty)
                row.setTextViewText(R.id.agent_empty_text, text)
                setViewVisibility(R.id.widget_agent_fill, View.GONE)
                setColorRes(context, R.id.widget_agent_title, "setTextColor", R.color.widget_agent_text)
                setViewVisibility(R.id.widget_agent_picture, View.GONE)
                setImageViewBitmap(R.id.widget_agent_picture, null)
                setViewVisibility(R.id.widget_agent_health, View.GONE)
                setViewVisibility(R.id.widget_agent_chat_box, View.GONE)
                setViewVisibility(R.id.widget_agent_status, View.GONE)
                setViewVisibility(R.id.widget_agent_bottom, View.VISIBLE)
                setViewVisibility(R.id.widget_agent_gap, View.GONE)
                setViewVisibility(R.id.widget_agent_header_gap, View.GONE)
                setViewVisibility(R.id.widget_agent_footer, View.VISIBLE)
                val open = openApp(context, 9001)
                setViewVisibility(R.id.widget_agent_title, View.VISIBLE)
                setTextViewText(R.id.widget_agent_title, tr("Conduit widget"))
                removeAllViews(R.id.widget_agent_top_chat)
                removeAllViews(R.id.widget_agent_blocks)
                addView(R.id.widget_agent_blocks, row)
                setTextViewText(R.id.widget_agent_footer, "")
                setContentDescription(R.id.widget_agent_footer, null)
                setContentDescription(R.id.widget_agent_status, null)
                setOnClickPendingIntent(R.id.widget_agent_root, open)
                setOnClickPendingIntent(R.id.widget_agent_footer, open)
            }

        private fun tap(
            context: Context,
            appWidgetId: Int,
            record: AgentWidgetRecord,
            blockId: String,
            tap: String,
            actionKey: String? = null,
        ): PendingIntent? {
            if (appWidgetId == -1 || appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return null
            val widgetId = record.id
            val intent = Intent(context, AgentWidgetProvider::class.java).apply {
                action = ACTION_TAP
                // The data URI makes each control its own PendingIntent (extras don't count).
                data = Uri.Builder().scheme("conduit-widget-tap").authority(appWidgetId.toString())
                    .appendPath(widgetId).appendPath(blockId.ifEmpty { "-" }).appendPath(tap)
                    .apply { if (actionKey != null) appendPath(record.nonce).appendPath(actionKey) }.build()
                putExtra(EXTRA_NONCE, record.nonce)
                if (actionKey != null) {
                    putExtra(AgentWidgetJobService.EXTRA_ACTION_KEY, actionKey)
                }
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                putExtra(EXTRA_WIDGET_ID, widgetId)
                putExtra(EXTRA_BLOCK_ID, blockId)
                putExtra(EXTRA_TAP, tap)
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun openApp(context: Context, requestCode: Int): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * The success callback for `requestPinAppWidget`: binds the new
         * placement to [widgetId]. It must be mutable, because the launcher
         * fills in the new appWidgetId; the intent is explicit to this
         * receiver, so nothing else can be substituted.
         */
        fun pinCallback(context: Context, widgetId: String, nonce: String): PendingIntent {
            val intent = Intent(context, AgentWidgetProvider::class.java).apply {
                action = ACTION_PINNED
                data = Uri.Builder().scheme("conduit-widget-pin").authority(widgetId).appendPath(nonce).build()
                putExtra(EXTRA_WIDGET_ID, widgetId)
                putExtra(EXTRA_NONCE, nonce)
            }
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
        }

        /** App Lock is up: widgets show nothing the agent wrote and taps only open Conduit. */
        fun isLocked(context: Context): Boolean =
            (context.applicationContext as? ConduitApp)?.appLock?.locked?.value == true

        /** Redraws every placement of one widget record. */
        fun refreshRecord(context: Context, widgetId: String) {
            AgentWidgetJobService.scheduleRedraw(context)
            refreshAll(context, widgetId)
        }

        fun refreshAll(context: Context, widgetId: String? = null) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, AgentWidgetProvider::class.java))) {
                if (widgetId != null && AgentWidgetStore.recordForAppWidget(context, id)?.id != widgetId) continue
                publish(context, manager, id)
            }
        }

        private val publishing = Any()

        /** Reads App Lock and shows the widget in one step, so a redraw begun before the lock can't cover its notice. */
        private fun publish(context: Context, manager: AppWidgetManager, id: Int) {
            val drawn = views(context, id)
            synchronized(publishing) {
                manager.updateAppWidget(id, if (isLocked(context)) notice(context, tr("Locked — tap to open Conduit")) else drawn)
            }
        }

        fun openWidgetPage(context: Context, widgetId: String) {
            AgentWidgetOpenBus.page.value = null
            val uri = Uri.parse("conduit://widget-agent/$widgetId")
            val intent = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { context.startActivity(intent) }.onFailure {
                android.widget.Toast.makeText(context, tr("Couldn't open widget settings"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        private fun openUrl(context: Context, url: String) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }

        /** `conduit://widget-agent/<id>` -> the widget id, or null. */
        fun parseWidgetPageLink(uri: String): String? {
            val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
            if (!parsed.scheme.equals("conduit", ignoreCase = true)) return null
            if (!parsed.host.equals("widget-agent", ignoreCase = true)) return null
            if (parsed.query != null || parsed.fragment != null) return null
            val path = parsed.path ?: return null
            if (!path.startsWith("/") || path.indexOf('/', startIndex = 1) >= 0) return null
            val id = path.substring(1)
            return id.takeIf { app.conduit.android.data.AgentWidgetParse.isSafeId(it) }
        }
    }
}

/** Only the widget receiver submits these requests. No public page URI. */
internal data class WidgetPageRequest(val id: String, val placement: Int, val nonce: String, val page: String) {
    fun record(context: Context) = AgentWidgetStore.get(context, id)?.takeIf {
        placement in it.placements && it.nonce == nonce && it.spec.tap == AgentWidgetTap.Page(page)
    }
}

/** Holds a widget request until the nav host is ready. */
object AgentWidgetOpenBus {
    internal val page = kotlinx.coroutines.flow.MutableStateFlow<WidgetPageRequest?>(null)
    private val _pending = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val pending: kotlinx.coroutines.flow.StateFlow<String?> = _pending

    fun set(widgetId: String) {
        page.value = null
        widgetId.trim().takeIf { it.isNotEmpty() }?.let { _pending.value = it }
    }

    fun consume() {
        _pending.value = null
    }

    /** Drops a page or Bot Chat tap made while signed out. The next sign-in can be much later, or another account. */
    internal fun dropSignedOut(): Boolean {
        val chat = BotLinkBus.pending.value?.dashboardId != null
        val held = chat || page.value != null
        page.value = null
        if (chat) BotLinkBus.consume()
        return held
    }
}
