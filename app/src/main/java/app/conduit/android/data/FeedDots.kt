package app.conduit.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which of a feed's unread reports light the Inbox dot. */
enum class FeedDot(val wire: String) {
    ALL("all"), WARNING("warning"), CRITICAL("critical"), NEVER("never");

    val title: String
        get() = when (this) {
            ALL -> tr("All reports")
            WARNING -> tr("Warning and critical")
            CRITICAL -> tr("Critical only")
            NEVER -> tr("Never")
        }

    companion object {
        fun of(wire: String?): FeedDot? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The phone's choices for plugins that don't yet keep the setting.
 * Each is kept under its dashboard, profile and feed ([FeedsState.dotKey]).
 */
object FeedDots {
    private const val PREFS_NAME = "conduit_device"
    private const val KEY_PREFIX = "conduit.feedDot."

    private val _criticalOnly = MutableStateFlow<Set<String>>(emptySet())

    /** Keys with a local Critical only choice. */
    val criticalOnly: StateFlow<Set<String>> = _criticalOnly.asStateFlow()

    /** Read the saved choices once, when the app starts. */
    fun init(context: Context) {
        _criticalOnly.value = prefs(context).all.mapNotNull { (key, value) ->
            key.removePrefix(KEY_PREFIX).takeIf { key.startsWith(KEY_PREFIX) && value == FeedDot.CRITICAL.wire }
        }.toSet()
    }

    /** [dot] null forgets the choice, for a feed that is gone. */
    @Synchronized
    fun choose(context: Context, key: String, dot: FeedDot?) {
        _criticalOnly.value = if (dot == FeedDot.CRITICAL) _criticalOnly.value + key else _criticalOnly.value - key
        prefs(context).edit { if (dot == null) remove(KEY_PREFIX + key) else putString(KEY_PREFIX + key, dot.wire) }
    }

    fun hasChoice(context: Context, key: String): Boolean = prefs(context).contains(KEY_PREFIX + key)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
