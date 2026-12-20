package app.conduit.android.launch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr

/**
 * The agent-built widget provider (#365). Each placement shows one
 * [AgentWidgetRecord]: its title, its blocks (text, list, counter, button,
 * input) and when its bindings last refreshed. Taps go back here as
 * broadcasts: counters update on device, buttons run their action, and the
 * title opens the widget's page in Conduit.
 */
class AgentWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            if (AgentWidgetStore.recordForAppWidget(context, id) == null) AgentWidgetStore.bindUnplaced(context, id)
            manager.updateAppWidget(id, views(context, id))
        }
        AgentWidgetJobService.schedulePeriodic(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) AgentWidgetStore.deleteByAppWidget(context, id)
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
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        AgentWidgetStore.bind(context, appWidgetId, widgetId)
        AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, views(context, appWidgetId))
        AgentWidgetJobService.schedulePeriodic(context)
        AgentWidgetJobService.refreshNow(context, widgetId)
    }

    private fun handleTap(context: Context, intent: Intent) {
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val widgetId = intent.getStringExtra(EXTRA_WIDGET_ID) ?: return
        val blockId = intent.getStringExtra(EXTRA_BLOCK_ID).orEmpty()
        val tap = intent.getStringExtra(EXTRA_TAP) ?: return
        val record = AgentWidgetStore.get(context, widgetId)
        if (record == null) {
            openWidgetPage(context, widgetId)
            return
        }
        when (tap) {
            TAP_TITLE, TAP_INPUT -> openWidgetPage(context, widgetId)
            TAP_REFRESH -> AgentWidgetJobService.refreshNow(context, widgetId)
            TAP_COUNTER_MINUS, TAP_COUNTER_PLUS -> {
                val block = record.spec.blocks.firstOrNull { it.id == blockId } as? AgentWidgetBlock.Counter ?: return
                val delta = if (tap == TAP_COUNTER_PLUS) 1 else -1
                val next = AgentWidgetLogic.applyCounter(block, record.state, delta)
                AgentWidgetStore.updateState(context, widgetId, next)
                refreshRecord(context, widgetId)
            }
            TAP_BUTTON -> {
                val block = record.spec.blocks.firstOrNull { it.id == blockId } as? AgentWidgetBlock.Button ?: return
                when (val action = block.action) {
                    AgentWidgetAction.Refresh -> AgentWidgetJobService.refreshNow(context, widgetId)
                    is AgentWidgetAction.Open -> openUrl(context, action.url)
                    is AgentWidgetAction.Prompt -> {
                        if (action.confirm != null && !AgentWidgetStore.consumeConfirm(context, widgetId, blockId)) {
                            AgentWidgetStore.armConfirm(context, widgetId, blockId)
                            refreshRecord(context, widgetId)
                        } else {
                            AgentWidgetJobService.runPrompt(context, widgetId, blockId, action.prompt)
                        }
                    }
                }
            }
        }
        if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, views(context, appWidgetId))
        }
    }

    companion object {
        const val ACTION_TAP = "app.conduit.android.action.AGENT_WIDGET_TAP"
        const val ACTION_PINNED = "app.conduit.android.action.AGENT_WIDGET_PINNED"
        const val EXTRA_WIDGET_ID = "app.conduit.android.extra.AGENT_WIDGET_ID"
        const val EXTRA_BLOCK_ID = "app.conduit.android.extra.AGENT_WIDGET_BLOCK_ID"
        const val EXTRA_TAP = "app.conduit.android.extra.AGENT_WIDGET_TAP"
        const val TAP_TITLE = "title"
        const val TAP_REFRESH = "refresh"
        const val TAP_BUTTON = "button"
        const val TAP_INPUT = "input"
        const val TAP_COUNTER_MINUS = "counter-"
        const val TAP_COUNTER_PLUS = "counter+"

        /** The RemoteViews for one placement: placeholder when unbound, locked when App Lock is on. */
        fun views(context: Context, appWidgetId: Int): RemoteViews {
            val record = AgentWidgetStore.recordForAppWidget(context, appWidgetId)
            val views = RemoteViews(context.packageName, R.layout.widget_agent)
            if (record == null) {
                views.setTextViewText(R.id.widget_agent_title, tr("Conduit widget"))
                views.removeAllViews(R.id.widget_agent_blocks)
                views.addView(R.id.widget_agent_blocks, emptyRow(context, tr("Ask your agent in chat to make a widget, then pin it.")))
                views.setTextViewText(R.id.widget_agent_footer, "")
                views.setOnClickPendingIntent(R.id.widget_agent_title, openApp(context, 9001))
                return views
            }
            val app = context.applicationContext as? ConduitApp
            val locked = app?.appLock?.locked?.value == true
            views.setTextViewText(R.id.widget_agent_title, record.spec.title)
            views.setOnClickPendingIntent(R.id.widget_agent_title, tap(context, appWidgetId, record.id, "", TAP_TITLE, 100))
            views.removeAllViews(R.id.widget_agent_blocks)
            if (locked) {
                views.addView(R.id.widget_agent_blocks, emptyRow(context, tr("Locked — tap to open Conduit")))
                views.setTextViewText(R.id.widget_agent_footer, "")
                return views
            }
            for (block in record.spec.blocks) {
                views.addView(R.id.widget_agent_blocks, blockView(context, appWidgetId, record, block))
            }
            val updated = AgentWidgetLogic.updatedLabel(record.state.updatedAt)
            val footer = when {
                record.state.error != null -> record.state.error
                updated.isNotEmpty() -> tr("Updated") + " " + updated
                else -> tr("Tap to refresh")
            }
            views.setTextViewText(R.id.widget_agent_footer, footer)
            views.setOnClickPendingIntent(R.id.widget_agent_footer, tap(context, appWidgetId, record.id, "", TAP_REFRESH, 101))
            return views
        }

        private fun blockView(context: Context, appWidgetId: Int, record: AgentWidgetRecord, block: AgentWidgetBlock): RemoteViews =
            when (block) {
                is AgentWidgetBlock.Text -> RemoteViews(context.packageName, R.layout.widget_agent_text).apply {
                    setTextViewText(R.id.agent_text_label, block.label.orEmpty())
                    setViewVisibility(R.id.agent_text_label, if (block.label == null) android.view.View.GONE else android.view.View.VISIBLE)
                    setTextViewText(R.id.agent_text_value, AgentWidgetLogic.textValue(block, record.state).ifBlank { "…" })
                }
                is AgentWidgetBlock.ListBlock -> RemoteViews(context.packageName, R.layout.widget_agent_list).apply {
                    setTextViewText(R.id.agent_list_label, block.label.orEmpty())
                    setViewVisibility(R.id.agent_list_label, if (block.label == null) android.view.View.GONE else android.view.View.VISIBLE)
                    val items = AgentWidgetLogic.listItems(block, record.state)
                    setTextViewText(
                        R.id.agent_list_items,
                        if (items.isEmpty()) "…" else items.joinToString("\n") { "• $it" },
                    )
                }
                is AgentWidgetBlock.Counter -> RemoteViews(context.packageName, R.layout.widget_agent_counter).apply {
                    setTextViewText(R.id.agent_counter_label, block.label)
                    val value = AgentWidgetLogic.counterValue(block, record.state)
                    setTextViewText(R.id.agent_counter_value, block.unit?.let { "$value $it" } ?: value.toString())
                    setOnClickPendingIntent(R.id.agent_counter_minus, tap(context, appWidgetId, record.id, block.id, TAP_COUNTER_MINUS, 200))
                    setOnClickPendingIntent(R.id.agent_counter_plus, tap(context, appWidgetId, record.id, block.id, TAP_COUNTER_PLUS, 201))
                }
                is AgentWidgetBlock.Button -> RemoteViews(context.packageName, R.layout.widget_agent_button).apply {
                    val armed = block.action is AgentWidgetAction.Prompt &&
                        block.action.confirm != null &&
                        AgentWidgetStore.isConfirmArmed(context, record.id, block.id)
                    setTextViewText(
                        R.id.agent_button_label,
                        if (armed) (block.action as AgentWidgetAction.Prompt).confirm ?: block.label else block.label,
                    )
                    setOnClickPendingIntent(R.id.agent_button_label, tap(context, appWidgetId, record.id, block.id, TAP_BUTTON, 300))
                    val result = record.state.values[block.id].orEmpty()
                    setTextViewText(R.id.agent_button_result, result)
                    setViewVisibility(R.id.agent_button_result, if (result.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE)
                }
                is AgentWidgetBlock.Input -> RemoteViews(context.packageName, R.layout.widget_agent_input).apply {
                    setTextViewText(R.id.agent_input_hint, block.placeholder)
                    setOnClickPendingIntent(R.id.agent_input_hint, tap(context, appWidgetId, record.id, block.id, TAP_INPUT, 400))
                }
            }

        private fun emptyRow(context: Context, text: String): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_agent_empty).apply {
                setTextViewText(R.id.agent_empty_text, text)
            }

        private fun tap(
            context: Context,
            appWidgetId: Int,
            widgetId: String,
            blockId: String,
            tap: String,
            requestCode: Int,
        ): PendingIntent {
            val intent = Intent(context, AgentWidgetProvider::class.java).apply {
                action = ACTION_TAP
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                putExtra(EXTRA_WIDGET_ID, widgetId)
                putExtra(EXTRA_BLOCK_ID, blockId)
                putExtra(EXTRA_TAP, tap)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode + appWidgetId * 1000 + blockId.hashCode(),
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

        /** The success callback for `requestPinAppWidget`: binds the new placement to [widgetId]. */
        fun pinCallback(context: Context, widgetId: String): PendingIntent {
            val intent = Intent(context, AgentWidgetProvider::class.java).apply {
                action = ACTION_PINNED
                putExtra(EXTRA_WIDGET_ID, widgetId)
            }
            return PendingIntent.getBroadcast(
                context,
                widgetId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** Redraws every placement of one widget record. */
        fun refreshRecord(context: Context, widgetId: String) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, AgentWidgetProvider::class.java))
            for (id in ids) {
                val record = AgentWidgetStore.recordForAppWidget(context, id) ?: continue
                if (record.id == widgetId) manager.updateAppWidget(id, views(context, id))
            }
        }

        /** Redraws every placement. */
        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, AgentWidgetProvider::class.java))
            for (id in ids) manager.updateAppWidget(id, views(context, id))
        }

        fun openWidgetPage(context: Context, widgetId: String) {
            val uri = Uri.parse("conduit://widget-agent/$widgetId")
            val intent = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { context.startActivity(intent) }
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

/** Holds a `conduit://widget-agent/<id>` link until the nav host is ready. */
object AgentWidgetOpenBus {
    private val _pending = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val pending: kotlinx.coroutines.flow.StateFlow<String?> = _pending

    fun set(widgetId: String) {
        widgetId.trim().takeIf { it.isNotEmpty() }?.let { _pending.value = it }
    }

    fun consume() {
        _pending.value = null
    }
}
