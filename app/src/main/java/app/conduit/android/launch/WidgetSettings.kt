package app.conduit.android.launch

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ThemePreference
import org.json.JSONArray
import org.json.JSONObject

/** How one widget is coloured: like the app's theme, or always light or dark. */
enum class WidgetAppearance(val key: String) {
    FOLLOW_APP("follow"),
    LIGHT("light"),
    DARK("dark");

    val title: String get() = when (this) {
        FOLLOW_APP -> tr("Follow app")
        LIGHT -> tr("Light")
        DARK -> tr("Dark")
    }

    companion object {
        fun fromKey(key: String?): WidgetAppearance = entries.firstOrNull { it.key == key } ?: FOLLOW_APP
    }
}

/**
 * The choices for one placed widget. Defaults are the safe ones: no private
 * content, and Material You following the app, which is what widgets saved
 * before themes existed looked like. [forTheme] gives a theme its own
 * defaults. [appearance] only matters to Material You; the other themes are
 * fixed palettes. A null [accent] means the theme's own accent.
 */
data class WidgetSettings(
    val appearance: WidgetAppearance = WidgetAppearance.FOLLOW_APP,
    val showPrivateContent: Boolean = false,
    val theme: WidgetTheme = WidgetTheme.MATERIAL_YOU,
    val layout: WidgetLayout = WidgetLayout.AUTO,
    val accent: Int? = null,
    val opacity: Int = 100,
    val avatarSize: AvatarSize = AvatarSize.AUTO,
    val avatarShape: AvatarShape = AvatarShape.CIRCLE,
    val showHeader: Boolean = true,
    val showNames: Boolean = true,
    val showBorder: Boolean = true,
) {
    /** The same widget with every look setting back at [theme]'s defaults. */
    fun forTheme(theme: WidgetTheme) = WidgetSettings(
        appearance = appearance,
        showPrivateContent = showPrivateContent,
        theme = theme,
        opacity = theme.defaultOpacity,
        avatarShape = theme.defaultShape,
    )

    /** Whether the widget draws dark, given the app's theme pick and whether the device is dark. */
    fun isDark(app: ThemePreference, systemDark: Boolean): Boolean = when (appearance) {
        WidgetAppearance.DARK -> true
        WidgetAppearance.LIGHT -> false
        WidgetAppearance.FOLLOW_APP -> when (app) {
            ThemePreference.DARK -> true
            ThemePreference.LIGHT -> false
            ThemePreference.SYSTEM -> systemDark
        }
    }
}

/**
 * Local, versioned settings per provider and widget ID. The dock stores
 * opaque sign-in bindings alongside the selection. Missing, damaged or
 * newer values read as defaults.
 */
object WidgetSettingsStore {
    private const val PREFS_NAME = "conduit_widget_settings"
    private const val VERSION = 2

    fun load(context: Context, id: Int): WidgetSettings =
        read(context, id) ?: WidgetSettings()

    /** Whether this widget was ever saved; a freshly added one starts from the new-widget look instead. */
    fun isSaved(context: Context, id: Int, dock: Boolean = false) = readJson(context, id, dock) != null

    private fun readJson(context: Context, id: Int, dock: Boolean = false): JSONObject? = runCatching {
        val value = prefs(context).getString(key(id, dock), null) ?: return null
        JSONObject(value).takeIf { it.getInt("v") in 1..VERSION }
    }.getOrNull()

    /** Version 1 had no look settings, so every field below falls back to its default. */
    private fun JSONObject.settings() = WidgetSettings(
        appearance = WidgetAppearance.fromKey(optString("appearance")),
        showPrivateContent = opt("private") == true,
        theme = WidgetTheme.fromKey(optString("theme")),
        layout = WidgetLayout.fromKey(optString("layout")),
        accent = if (has("accent")) optInt("accent") else null,
        opacity = optInt("opacity", 100).coerceIn(MIN_OPACITY, 100),
        avatarSize = AvatarSize.fromKey(optString("avatarSize")),
        avatarShape = AvatarShape.fromKey(optString("avatarShape")),
        showHeader = optBoolean("header", true),
        showNames = optBoolean("names", true),
        showBorder = optBoolean("border", true),
    )

    private fun read(context: Context, id: Int) = readJson(context, id)?.settings()

    /** Restores settings saved by [encode], e.g. across a rotation of the configuration screen. */
    internal fun decode(value: String): WidgetSettings? =
        runCatching { JSONObject(value).settings() }.getOrNull()

    internal fun encode(settings: WidgetSettings): String = JSONObject()
        .put("v", VERSION)
        .put("appearance", settings.appearance.key)
        .put("private", settings.showPrivateContent)
        .put("theme", settings.theme.key)
        .put("layout", settings.layout.key)
        .apply { settings.accent?.let { put("accent", it) } }
        .put("opacity", settings.opacity)
        .put("avatarSize", settings.avatarSize.key)
        .put("avatarShape", settings.avatarShape.key)
        .put("header", settings.showHeader)
        .put("names", settings.showNames)
        .put("border", settings.showBorder)
        .toString()

    internal fun loadDock(context: Context, id: Int): Pair<WidgetSettings, DockSelection?> {
        val json = readJson(context, id, dock = true) ?: return WidgetSettings() to null
        val selection = runCatching {
            val dock = json.getJSONObject("dock")
            val bots = dock.getJSONArray("bots")
            DockSelection(
                DockScope(dock.getString("dashboard"), dock.getString("signIn"), dock.getString("profile")),
                dock.getString("token"),
                (0 until minOf(bots.length(), DOCK_LIMIT)).map { index ->
                    val row = bots.getJSONObject(index)
                    DockBot(row.getString("id"), row.optString("chat").ifBlank { null })
                },
            )
        }.getOrNull()
        return json.settings() to selection
    }

    internal fun saveDock(context: Context, id: Int, settings: WidgetSettings, dock: DockSelection?): Boolean {
        if (!owns(context, id, AgentDockWidget::class.java)) return false
        val json = JSONObject(encode(settings))
        if (dock != null) {
            json.put("dock", JSONObject()
                .put("dashboard", dock.scope.dashboard)
                .put("signIn", dock.scope.signIn)
                .put("profile", dock.scope.profile)
                .put("token", dock.token)
                .put("bots", JSONArray(dock.bots.map { JSONObject().put("id", it.id).put("chat", it.canonicalChat) })))
        }
        return prefs(context).edit().putString(key(id, dock = true), json.toString()).commit()
    }

    /** Saves synchronously so the caller can redraw and return at once. */
    fun save(context: Context, id: Int, settings: WidgetSettings): Boolean =
        owns(context, id) && prefs(context).edit().putString(key(id), encode(settings)).commit()

    fun delete(context: Context, id: Int, dock: Boolean = false) {
        prefs(context).edit().remove(key(id, dock)).apply()
    }

    /** Read all sources before writing, since old and new id ranges may overlap. */
    fun restore(context: Context, oldIds: IntArray, newIds: IntArray, dock: Boolean = false) {
        if (oldIds.size != newIds.size) return
        val sources = oldIds.map { readJson(context, it, dock)?.settings() }
        val edit = prefs(context).edit()
        oldIds.forEach { edit.remove(key(it, dock)) }
        newIds.forEachIndexed { index, id ->
            val settings = sources[index]
            if (settings == null) edit.remove(key(id, dock))
            else edit.putString(key(id, dock), encode(settings.copy(showPrivateContent = false)))
        }
        edit.apply()
    }

    fun owns(context: Context, id: Int, provider: Class<*> = LauncherWidget::class.java): Boolean = id > 0 &&
        AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider ==
        ComponentName(context, provider)

    private fun key(id: Int, dock: Boolean = false) = if (dock) "dock.$id" else "widget.$id"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
