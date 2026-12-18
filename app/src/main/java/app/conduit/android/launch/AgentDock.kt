package app.conduit.android.launch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.ui.ChatStoredRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

internal const val DOCK_LIMIT = 6

internal data class DockScope(val dashboard: String, val signIn: String, val profile: String)
internal data class DockBot(val id: String, val canonicalChat: String?)
internal data class DockSelection(val scope: DockScope, val token: String, val bots: List<DockBot>)
internal data class DockTap(val widget: Int, val token: String, val slot: Int) {
    fun uri(): Uri = Uri.Builder().scheme("conduit").authority("agent-dock")
        .appendPath(widget.toString()).appendPath(token).appendPath(slot.toString()).build()

    companion object {
        fun parse(uri: Uri): DockTap? {
            if (uri.scheme != "conduit" || uri.authority != "agent-dock" || uri.pathSegments.size != 3) return null
            val (widget, token, slot) = uri.pathSegments
            return DockTap(
                widget.toIntOrNull()?.takeIf { it > 0 } ?: return null,
                token.takeIf { it.length == 36 } ?: return null,
                slot.toIntOrNull()?.takeIf { it in 0 until DOCK_LIMIT } ?: return null,
            )
        }
    }
}

internal fun DockSelection.target(tap: DockTap, current: DockScope?): DockBot? =
    bots.getOrNull(tap.slot).takeIf { scope == current && token == tap.token }

internal fun DockBot.matches(bot: BotProfile): Boolean =
    bot.name == id && !bot.isHiddenByMeta &&
        bot.canonicalSessionId == canonicalChat

/** The last loaded roster and pictures for one scope. Display data only, never authorization. */
internal class DockCache {
    private var scope: DockScope? = null
    private var bots: List<BotProfile>? = null
    private val avatars = android.util.LruCache<String, Bitmap>(24)

    fun bots(current: DockScope?): List<BotProfile>? = bots.takeIf { current != null && current == scope }

    fun clear() {
        scope = null
        bots = null
        avatars.evictAll()
    }

    /** Applies a loaded roster; no scope (locked or signed out) clears. Returns whether anything changed. */
    fun update(current: DockScope?, loaded: List<BotProfile>): Boolean {
        val visible = loaded.filterNot { it.isHiddenByMeta }.takeIf { current != null }
        if (current == scope && visible == bots) return false
        if (current != scope || visible == null) avatars.evictAll()
        val previous = bots.orEmpty().associateBy { it.name }
        scope = current
        bots = visible
        val targets = visible.orEmpty().associateBy { it.name }
        avatars.snapshot().keys.forEach { name ->
            val target = targets[name]
            if (target?.hasAvatar != true || target.canonicalSessionId != previous[name]?.canonicalSessionId) {
                avatars.remove(name)
            }
        }
        return true
    }

    fun wantsAvatar(current: DockScope?, name: String) =
        bots(current)?.any { it.name == name && it.hasAvatar } == true

    fun putAvatar(name: String, bitmap: Bitmap) {
        avatars.put(name, bitmap)
    }

    /** Names in the current roster that have a picture to show but none loaded yet. */
    fun missingPictures(current: DockScope?): List<String> =
        bots(current)?.filter { it.hasAvatar && avatars.get(it.name) == null }?.map { it.name }.orEmpty()

    /** Fills missing pictures of the current roster from [read] (the on-disk picture store). */
    fun hydrate(current: DockScope?, read: (String) -> Bitmap?): Boolean {
        var changed = false
        bots(current)?.forEach { bot ->
            if (bot.hasAvatar && avatars.get(bot.name) == null) {
                read(bot.name)?.let {
                    avatars.put(bot.name, it)
                    changed = true
                }
            }
        }
        return changed
    }

    fun picture(bot: BotProfile): Bitmap? = avatars.get(bot.name).takeIf { bot.hasAvatar }
}

/**
 * Process-local projection of what Conduit has loaded, kept in memory only. It is never
 * authorization: taps revalidate against the server.
 */
internal class AgentDockState(private val app: ConduitApp) {
    private val prefs by lazy { app.getSharedPreferences("agent_dock_sign_in", Context.MODE_PRIVATE) }
    private val changes = MutableStateFlow(0)
    val revision: kotlinx.coroutines.flow.StateFlow<Int> = changes
    private var currentGeneration = app.connection.dockGeneration.get()
    private val cache = DockCache()
    private var refresh: Job? = null
    val taps = MutableStateFlow<DockTap?>(null)

    @Synchronized fun scope(): DockScope? {
        if (currentGeneration != app.connection.dockGeneration.get()) return null
        val credentials = app.connection.activeDockCredentials() ?: return null
        // Match MainActivity/ConduitApp: only the interactive lock blocks. A
        // sign-in completed here (or biometrics enabled while signed in) does not
        // bump needsUnlock, so gating on it deadlocked the dock until cold start.
        if (app.appLock.locked.value) return null
        val dashboard = app.dashboardRegistry.find(credentials.baseUrl)?.id ?: return null
        val signIn = prefs.getString("id", null) ?: return null
        return DockScope(dashboard, signIn, credentials.profile)
    }

    /** Names the check that keeps [scope] or [bots] empty. Shown only in debuggable builds, and holds no account data. */
    @Synchronized fun diagnose(): String {
        val generation = app.connection.dockGeneration.get()
        val credentials = app.connection.activeDockCredentials()
        return when {
            currentGeneration != generation -> "session generation $currentGeneration, expected $generation"
            credentials == null -> "no active sign-in"
            app.appLock.locked.value || app.appLock.needsUnlock(credentials) -> "app lock needs unlocking"
            app.dashboardRegistry.find(credentials.baseUrl) == null -> "dashboard missing from the remembered list"
            !prefs.contains("id") -> "no sign-in id"
            cache.bots(scope()) == null -> "signed in, but no roster received yet"
            else -> "ready, ${cache.bots(scope())?.size} agents"
        }
    }

    @Synchronized fun sessionChanged(reset: Boolean) {
        if (reset || !prefs.contains("id")) {
            prefs.edit().putString("id", UUID.randomUUID().toString()).commit()
        }
        currentGeneration = if (prefs.contains("id")) app.connection.dockGeneration.get() else -1L
        if (reset) taps.value = null
        cache.clear()
        changed()
    }

    private fun storedPicture(name: String) =
        app.botPictureStore.read(name)?.let { decodeDockAvatar(it.bytes) }

    /** Locking drops the roster, so a locked widget shows nothing and unlocking reloads it from Bots. */
    @Synchronized fun lockChanged(locked: Boolean) {
        if (locked) cache.clear()
        changed()
    }

    @Synchronized fun roster(generation: Long, bots: List<BotProfile>?) {
        if (generation != currentGeneration || generation != app.connection.dockGeneration.get()) return
        // A failed or dropped request is not a revocation: keep the last roster. Only a
        // loaded roster, sign-out or account change updates or clears what the widget shows.
        if (bots == null) return
        if (cache.update(scope(), bots)) changed()
        // Pictures Bots already keeps on disk are read off this thread: a fresh copy never reaches onDockAvatar.
        app.appScope.launch(Dispatchers.IO) { hydrateStored(generation) }
    }

    private fun hydrateStored(generation: Long) {
        val names = synchronized(this) { if (generation == currentGeneration) cache.missingPictures(scope()) else return }
        val read = names.associateWith(::storedPicture)
        synchronized(this) {
            if (generation == currentGeneration && cache.hydrate(scope()) { read[it] }) changed()
        }
    }

    fun avatar(generation: Long, name: String, bytes: ByteArray) {
        app.appScope.launch(Dispatchers.IO) {
            val wanted = synchronized(this@AgentDockState) {
                generation == currentGeneration && cache.wantsAvatar(scope(), name) && hasDocks()
            }
            if (!wanted) return@launch
            val picture = decodeDockAvatar(bytes) ?: return@launch
            synchronized(this@AgentDockState) {
                if (generation == currentGeneration && cache.wantsAvatar(scope(), name)) {
                    cache.putAvatar(name, picture)
                    changed()
                }
            }
        }
    }

    private fun hasDocks() = AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, AgentDockWidget::class.java)).isNotEmpty()

    @Synchronized fun bots(): List<BotProfile>? = cache.bots(scope())

    @Synchronized fun picture(bot: BotProfile): Bitmap? = cache.picture(bot)

    fun connected() = app.connection.status.value.connected

    /** Bumps the revision and redraws the docks once the burst of changes settles, off the calling thread. */
    @Synchronized fun changed() {
        changes.value += 1
        refresh?.cancel()
        refresh = app.appScope.launch(Dispatchers.Default) {
            delay(REFRESH_DEBOUNCE_MS)
            AgentDockWidget.refreshAll(app)
        }
    }
}

class AgentDockWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { onAppWidgetOptionsChanged(context, manager, it, manager.getAppWidgetOptions(it)) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        val state = (context.applicationContext as? ConduitApp)?.agentDock
        synchronized(state ?: this) {
            manager.updateAppWidget(id, render(context, id, options))
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        ids.forEach { WidgetSettingsStore.delete(context, it, dock = true) }
    }

    override fun onRestored(context: Context, oldIds: IntArray, newIds: IntArray) {
        WidgetSettingsStore.restore(context, oldIds, newIds, dock = true)
    }

    companion object {
        private fun render(context: Context, id: Int, options: Bundle): RemoteViews {
            val (settings, selection) = WidgetSettingsStore.loadDock(context, id)
            val state = (context.applicationContext as? ConduitApp)?.agentDock
            val (width, height) = widgetSizeDp(context, options)
            val roster = state?.bots()
            val scoped = selection?.takeIf { it.scope == state?.scope() }
            val available = scoped?.bots?.mapIndexedNotNull { slot, target ->
                roster?.singleOrNull(target::matches)?.let { slot to it }
            }.orEmpty()
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val settingsTap = PendingIntent.getActivity(context, 0, setupIntent(context, id, AgentDockConfigActivity::class.java), flags)
            if (available.isEmpty()) {
                val message = when {
                    selection == null || selection.bots.isEmpty() -> tr("Choose agents")
                    state?.scope() == null -> tr("Open Conduit to unlock or sign in")
                    scoped == null -> tr("Agent Dock unavailable for this account")
                    roster == null -> tr("Open Bots to load your agents")
                    state?.connected() != true -> tr("Disconnected")
                    else -> tr("Selected agents are unavailable")
                }
                val activity = if (selection == null || selection.bots.isEmpty()) AgentDockConfigActivity::class.java else MainActivity::class.java
                val messageTap = PendingIntent.getActivity(context, 0, setupIntent(context, id, activity), flags)
                // Locked, signed out or reconnecting: the lock glyph says it is Conduit's choice, not a broken widget.
                val locked = selection != null && selection.bots.isNotEmpty() && state?.scope() == null
                return buildDock(context, settings, width, height, emptyList(), message, null, settingsTap, messageTap, locked)
            }
            val tiles = dockTiles(settings.showPrivateContent, available) { state?.picture(it) }
            val taps = { slot: Int -> pending(context, DockTap(id, checkNotNull(scoped).token, slot)) }
            return buildDock(context, settings, width, height, tiles, null, taps, settingsTap, null)
        }

        private fun setupIntent(context: Context, id: Int, activity: Class<*>) = Intent(context, activity)
            .setData(Uri.Builder().scheme("conduit").authority("dock-setup").appendPath(id.toString()).build())
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)

        internal fun pending(context: Context, tap: DockTap): PendingIntent =
            PendingIntent.getActivity(context, 0, Intent(Intent.ACTION_VIEW, tap.uri(), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, AgentDockWidget::class.java))
            AgentDockWidget().onUpdate(context, manager, ids)
        }

        fun refresh(context: Context, id: Int) {
            val manager = AppWidgetManager.getInstance(context)
            AgentDockWidget().onUpdate(context, manager, intArrayOf(id))
        }
    }
}

/** Taps can revalidate against the server. Widget rendering and configuration only read local state. */
internal suspend fun resolveDockTap(
    app: ConduitApp,
    connection: app.conduit.android.ui.ConduitConnection,
    tap: DockTap,
): String? {
    val generation = app.connection.dockGeneration.get()
    fun target(): DockBot? {
        if (app.connection.dockGeneration.get() != generation ||
            !WidgetSettingsStore.owns(app, tap.widget, AgentDockWidget::class.java)) return null
        return WidgetSettingsStore.loadDock(app, tap.widget).second?.target(tap, app.agentDock.scope())
    }
    val selected = target() ?: return null
    kotlinx.coroutines.withTimeoutOrNull(12_000L) {
        app.connection.status.first { it.connected }
    } ?: return null
    if (target() != selected) return null
    return try {
        val bot = connection.botRoster()?.bots?.singleOrNull(selected::matches) ?: return null
        // The server roster just verified this tap; only re-check the local
        // cache when it actually has a roster (cold start may still be empty).
        fun stillAuthorized() = target() == selected &&
            (app.agentDock.bots()?.let { cachedMatches(selected, bot, it) } ?: true)
        if (!stillAuthorized()) return null
        val rows = connection.findBotChatSession(bot.name) ?: return null
        val id = dockChat(bot, rows) ?: return null
        ChatStoredRoute.build(id, bot.name).takeIf { stillAuthorized() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/** Decodes a stored picture at no more than 128px a side, or null when it is not an image. */
internal fun decodeDockAvatar(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 128) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

/** Up to two capital letters from the first words of [name]. */
internal fun dockInitials(name: String): String =
    name.split(Regex("[\\s_-]+")).filter { it.isNotEmpty() }.take(2)
        .joinToString("") { it.first().uppercase() }.ifEmpty { "?" }

/** A monogram square for an agent without a picture; the widget's frame masks it. */
internal fun initialsAvatar(name: String, background: Int = 0xFF6B7280.toInt(), foreground: Int = Color.WHITE, size: Int = 96): Bitmap {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(background)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = foreground
        textSize = size * 0.4f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText(dockInitials(name), size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2f, paint)
    return bitmap
}

/** One agent as the dock draws it: its label and picture, or a placeholder when private content is off. */
internal class DockTile(val slot: Int, val label: String, val picture: Bitmap?, val initials: String)

/** Tiles for [bots] (slot to agent). Names and pictures appear only when [showPrivate] is on. */
internal fun dockTiles(showPrivate: Boolean, bots: List<Pair<Int, BotProfile>>, picture: (BotProfile) -> Bitmap?) =
    bots.map { (slot, bot) ->
        DockTile(slot, dockLabel(showPrivate, bot, slot), if (showPrivate) picture(bot) else null,
            if (showPrivate) dockInitials(bot.displayLabel) else (slot + 1).toString())
    }

/** Sample tiles for a preview before any agent is chosen. They name nobody. */
internal fun sampleTiles(count: Int) =
    List(count) { DockTile(it, trf("Agent %s", (it + 1).toString()), null, (it + 1).toString()) }

/**
 * Builds the dock for a given size. The widget and the configuration preview
 * both call this, so the preview is the same drawing. [taps] and the two
 * pending intents are null in the preview, which is not interactive.
 */
internal fun buildDock(
    context: Context,
    settings: WidgetSettings,
    widthDp: Int,
    heightDp: Int,
    tiles: List<DockTile>,
    message: String?,
    taps: ((Int) -> PendingIntent)?,
    settingsTap: PendingIntent?,
    messageTap: PendingIntent?,
    locked: Boolean = false,
): RemoteViews {
    val palette = widgetPalette(context, settings)
    val fontScale = context.resources.configuration.fontScale
    val plan = planDock(settings, widthDp, heightDp, tiles.size, forceHeader = message != null, fontScale = fontScale)
    val density = context.resources.displayMetrics.density
    // Names are sp, so the system scales them; this keeps them inside the slot the plan reserved.
    val nameScale = minOf(fontScale, MAX_LABEL_SCALE) / fontScale
    val views = RemoteViews(context.packageName, R.layout.widget_agent_dock)
    val pad = WIDGET_PADDING_DP.toFloat()
    val cells = if (message != null) emptyList() else List(plan.shown) { i ->
        val left = pad + i % plan.columns * plan.cellW
        val top = plan.areaTop + i / plan.columns * plan.cellH
        RectF(left, top, left + plan.cellW, top + plan.cellH)
    }
    val spec = WidgetArt.PanelSpec(cells, if (plan.header) plan.areaTop.toFloat() else null)
    views.setImageViewBitmap(R.id.dock_bg, WidgetArt.panel(palette, settings, plan.widthDp, plan.heightDp,
        WidgetArt.panelScale(density, plan.widthDp, plan.heightDp), spec))
    views.setViewVisibility(R.id.dock_header, if (plan.header) View.VISIBLE else View.GONE)
    views.setThemedText(R.id.dock_title, false, tr("Agent Dock"), palette.text, 15f)
    views.setInt(R.id.dock_settings, "setColorFilter", palette.accent)
    settingsTap?.let { views.setOnClickPendingIntent(R.id.dock_settings, it) }
    views.setViewVisibility(R.id.dock_rows, if (message == null) View.VISIBLE else View.GONE)
    views.removeAllViews(R.id.dock_rows)
    views.setViewVisibility(R.id.dock_message, View.GONE)
    if (message != null) {
        views.setViewVisibility(R.id.dock_message, View.VISIBLE)
        views.setViewVisibility(R.id.dock_message_icon, if (locked) View.VISIBLE else View.GONE)
        views.setInt(R.id.dock_message_icon, "setColorFilter", palette.accent)
        views.setThemedText(R.id.dock_message_text, false, message, palette.text, 14f)
        messageTap?.let { views.setOnClickPendingIntent(R.id.dock_message, it) }
        return views
    }
    val list = plan.layout == WidgetLayout.LIST
    val canvasH = if (list) plan.cellH else plan.cellH - if (plan.names) plan.labelDp else 0
    val canvasW = if (list) plan.cellH else plan.cellW
    val scale = WidgetArt.tileScale(density, canvasW, canvasH)
    tiles.take(plan.shown).chunked(plan.columns).forEach { group ->
        val row = RemoteViews(context.packageName, R.layout.widget_agent_dock_row)
        group.forEach { tile ->
            val view = RemoteViews(context.packageName, if (list) R.layout.widget_agent_dock_list_tile else R.layout.widget_agent_dock_tile)
            val photo = tile.picture ?: initialsAvatar(tile.initials, palette.surface, palette.accent, PLACEHOLDER_PX)
            view.setImageViewBitmap(R.id.dock_avatar, WidgetArt.avatar(palette, settings, photo, canvasW, canvasH, plan.avatarDp.toFloat(), scale))
            val hidden = if (list) View.INVISIBLE else View.GONE
            val labelSp = if (list) 15f else (plan.avatarDp * 0.2f).coerceIn(10f, 14f) * nameScale
            view.setThemedText(R.id.dock_label, false, tile.label, palette.text, labelSp,
                if (plan.names) View.VISIBLE else hidden)
            if (list) view.setInt(R.id.dock_chat, "setColorFilter", palette.accent)
            view.setContentDescription(R.id.dock_tile, tile.label)
            taps?.let { view.setOnClickPendingIntent(R.id.dock_tile, it(tile.slot)) }
            row.addView(R.id.dock_row, view)
        }
        repeat(plan.columns - group.size) { row.addView(R.id.dock_row, RemoteViews(context.packageName, R.layout.widget_agent_dock_spacer)) }
        views.addView(R.id.dock_rows, row)
    }
    return views
}

private const val PLACEHOLDER_PX = 128
private const val REFRESH_DEBOUNCE_MS = 250L

/** Names follow only the widget's privacy choice; app lock and biometrics guard chats, not this label. */
internal fun dockLabel(showPrivate: Boolean, bot: BotProfile, slot: Int) =
    if (showPrivate) bot.displayLabel else trf("Agent %s", (slot + 1).toString())

/** The cache can only agree with the fresh roster; it never grants access on its own. */
internal fun cachedMatches(selected: DockBot, fresh: BotProfile, cached: List<BotProfile>?) =
    cached?.any { selected.matches(it) && it.canonicalSessionId == fresh.canonicalSessionId } == true

internal fun dockChat(bot: BotProfile, rows: List<BotChatLookupRow>): String? {
    val canonical = bot.canonicalSessionId?.takeIf { it.isNotBlank() } ?: return null
    return rows.singleOrNull { row ->
        row.isCanonicalTitle() && (canonical == row.id || canonical == row.resolvedId)
    }?.resumeTargetId
}
