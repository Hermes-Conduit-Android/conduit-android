package app.conduit.android.launch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.widget.RemoteViews
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr

/**
 * The home-screen launcher widget: open Conduit, start a new chat, or talk
 * (iOS ConduitWidgets `NativeLauncherWidget`, small/medium). Taps open
 * `conduit://widget/v1/...` links that [WidgetLaunchBus] hands to AppNav.
 */
class LauncherWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            onAppWidgetOptionsChanged(context, manager, id, manager.getAppWidgetOptions(id))
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val (width, height) = widgetSizeDp(context, newOptions)
        manager.updateAppWidget(appWidgetId, build(context, width, height, WidgetSettingsStore.load(context, appWidgetId)))
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) WidgetSettingsStore.delete(context, id)
    }

    /** The launcher restored widgets under new ids (after a backup or a launcher change). */
    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        WidgetSettingsStore.restore(context, oldWidgetIds, newWidgetIds)
    }

    companion object {
        /**
         * Builds the widget for a size in dp. The configuration preview calls this
         * with [interactive] off, so it draws exactly what the home screen does.
         */
        internal fun build(context: Context, widthDp: Int, heightDp: Int, settings: WidgetSettings, interactive: Boolean = true): RemoteViews {
            val plan = planLauncher(widthDp, heightDp)
            val palette = widgetPalette(context, settings)
            val density = context.resources.displayMetrics.density
            val mono = settings.theme == WidgetTheme.TERMINAL
            val rtl = context.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            val views = RemoteViews(context.packageName, if (plan.expanded) R.layout.widget_launcher else R.layout.widget_launcher_compact)
            views.setImageViewBitmap(R.id.widget_bg, WidgetArt.panel(palette, settings, plan.widthDp, plan.heightDp,
                WidgetArt.panelScale(density, plan.widthDp, plan.heightDp), WidgetArt.PanelSpec(buttons = plan.buttons().map { if (rtl) mirrored(it, plan.widthDp) else it })))
            val mark = plan.markDp.toFloat()
            val markArt = WidgetArt.avatar(palette, settings, appIcon(context), mark, mark, mark, WidgetArt.tileScale(density, mark, mark))
            val openLabel = tr("Open Conduit")
            views.setImageViewBitmap(if (plan.expanded) R.id.widget_mark else R.id.widget_open, markArt)
            views.setContentDescription(R.id.widget_open, openLabel)
            val voice = if (settings.theme == WidgetTheme.TERMINAL) palette.accent else palette.text
            if (plan.expanded) {
                val size = if (settings.theme == WidgetTheme.MATERIAL_YOU) 18f else 15f
                views.setThemedText(R.id.widget_title, mono, settings.theme.heading(openLabel), voice, size)
            }
            // Monospace brackets are wide, so the terminal's actions are set smaller to fit unclipped.
            val actionSize = (if (plan.expanded) 14f else 13f) - if (mono) 2f else 0f
            views.setThemedText(R.id.widget_new_chat_text, mono, settings.theme.action(tr("New Chat")), voice, actionSize)
            views.setThemedText(R.id.widget_talk_text, mono, settings.theme.action(tr("Talk")), voice, actionSize)
            // The visible text is hidden from accessibility, so the tap targets carry the spoken labels.
            views.setContentDescription(R.id.widget_new_chat, tr("New Chat"))
            views.setContentDescription(R.id.widget_talk, tr("Talk"))
            if (interactive) {
                views.setOnClickPendingIntent(R.id.widget_open, tap(context, WidgetLaunchLink.OPEN, 1))
                views.setOnClickPendingIntent(R.id.widget_new_chat, tap(context, WidgetLaunchLink.NEW_CHAT, 2))
                views.setOnClickPendingIntent(R.id.widget_talk, tap(context, WidgetLaunchLink.TALK, 3))
            }
            return views
        }

        private fun mirrored(r: RectF, widthDp: Int) = RectF(widthDp - r.right, r.top, widthDp - r.left, r.bottom)

        /** The app icon as a plain picture, for the theme's frame to mask. */
        private fun appIcon(context: Context): Bitmap {
            val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
            context.getDrawable(R.mipmap.ic_launcher)?.apply {
                setBounds(0, 0, ICON_PX, ICON_PX)
                draw(Canvas(bitmap))
            }
            return bitmap
        }

        private const val ICON_PX = 128

        /** Redraws one widget, e.g. after its settings were saved. */
        fun refresh(context: Context, id: Int) {
            val manager = AppWidgetManager.getInstance(context)
            LauncherWidget().onAppWidgetOptionsChanged(context, manager, id, manager.getAppWidgetOptions(id))
        }

        /** An intent that opens the app on [link]; also what the shortcuts use. */
        fun launchIntent(context: Context, link: WidgetLaunchLink): Intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(link.url), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private fun tap(context: Context, link: WidgetLaunchLink, code: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                code,
                launchIntent(context, link),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        /** Redraws every placed widget, e.g. after the app language changes. */
        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, LauncherWidget::class.java))
            LauncherWidget().onUpdate(context, manager, ids)
        }
    }
}
