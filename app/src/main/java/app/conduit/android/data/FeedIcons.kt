package app.conduit.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.text.BreakIterator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a feed's mark can show. [words] suggest it from the feed's name or folder; [LETTER] is for the rest. */
enum class FeedIcon(vararg val words: String) {
    LETTER,
    MONEY("transaction", "finance", "bank", "payment", "card", "money", "spending", "expense", "budget", "bill", "invoice"),
    CODE("github", "gitlab", "git", "repo", "repository", "code", "build", "deploy", "release", "ci"),
    HOME("home", "house", "assistant", "door", "light", "heating", "boiler"),
    SERVER("server", "nas", "host", "disk", "uptime", "docker", "network"),
    BACKUP("backup", "snapshot", "archive"),
    SECURITY("security", "alarm", "camera", "lock"),
    DELIVERY("delivery", "deliverie", "parcel", "package", "shipping", "courier"),
    CALENDAR("calendar", "event", "reminder"),
    MAIL("mail", "email", "newsletter"),
    NEWS("news", "rss", "article", "blog"),
    CHART("market", "stock", "analytic", "metric", "sale", "crypto"),
    HEALTH("health", "fitness", "workout", "sleep"),
    WEATHER("weather", "rain", "forecast"),
    CAR("car", "vehicle", "tesla", "charging"),
    SHOPPING("shopping", "shop", "deal", "price"),
    SENSOR("sensor", "temperature", "iot", "automation"),
    TRAVEL("travel", "trip", "flight", "holiday", "vacation", "itinerary");

    val title: String
        get() = when (this) {
            LETTER -> tr("Letter")
            MONEY -> tr("Money")
            CODE -> tr("Code")
            HOME -> tr("Home")
            SERVER -> tr("Server")
            BACKUP -> tr("Backup")
            SECURITY -> tr("Security")
            DELIVERY -> tr("Delivery")
            CALENDAR -> tr("Calendar")
            MAIL -> tr("Mail")
            NEWS -> tr("News")
            CHART -> tr("Chart")
            HEALTH -> tr("Health")
            WEATHER -> tr("Weather")
            CAR -> tr("Car")
            SHOPPING -> tr("Shopping")
            SENSOR -> tr("Sensor")
            TRAVEL -> tr("Travel")
        }

    companion object {
        private val WORD = Regex("""[\p{L}\p{N}]+""")

        /** The last word that says something decides ("Home server" is a server), the name before its folder. */
        fun suggested(name: String, group: String): FeedIcon = listOf(name, group).firstNotNullOfOrNull { text ->
            WORD.findAll(text.lowercase()).map { it.value }.toList().asReversed().firstNotNullOfOrNull { word ->
                entries.firstOrNull { word in it.words || word.removeSuffix("s") in it.words }
            }
        } ?: LETTER
    }
}

/** How a feed is told apart in a list over several. [shade] picks one of [FeedLooks.SHADES] colours. */
data class FeedLook(val icon: FeedIcon, val letter: String, val shade: Int)

/** Every feed's look: the icon [chosen] here or suggested, and a colour no other feed has while they last. */
class FeedLooks(rows: List<FeedRow>, private val chosen: Map<String, FeedIcon>) {
    private val groups = rows.associate { it.feed.id to it.feed.group }
    private val shades = buildMap {
        rows.map { it.feed.id }.distinct().sorted().forEach { id ->
            val wanted = shadeOf(id)
            put(id, (0 until SHADES).map { (wanted + it) % SHADES }.firstOrNull { it !in values } ?: wanted)
        }
    }

    fun of(feed: Feed): FeedLook = of(feed.id, feed.name)

    fun of(feedId: String, name: String): FeedLook = FeedLook(
        icon = chosen[feedId] ?: FeedIcon.suggested(name, groups[feedId].orEmpty()),
        letter = firstCharacter(name),
        shade = shades[feedId] ?: shadeOf(feedId),
    )

    companion object {
        const val SHADES = 8

        private fun shadeOf(id: String): Int = Math.floorMod(id.hashCode(), SHADES)

        /** The first character as a reader sees it, so an emoji stays whole. */
        private fun firstCharacter(name: String): String {
            val text = name.trim()
            val end = BreakIterator.getCharacterInstance().apply { setText(text) }.next()
            return if (end == BreakIterator.DONE) "?" else text.substring(0, end).uppercase()
        }
    }
}

/**
 * Icons picked for feeds, kept on this phone: the notifier has no field for one. Same
 * `conduit_device` preferences as [CronPins] and the other device-only choices.
 */
object FeedIcons {
    private const val PREFS_NAME = "conduit_device"
    private const val KEY_PREFIX = "conduit.feedIcon."

    private val _chosen = MutableStateFlow<Map<String, FeedIcon>>(emptyMap())

    /** Feed id to its icon, for the feeds given one here. */
    val chosen: StateFlow<Map<String, FeedIcon>> = _chosen.asStateFlow()

    /** Read the saved choices once, when the app starts. */
    fun init(context: Context) {
        _chosen.value = prefs(context).all.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_PREFIX)) return@mapNotNull null
            FeedIcon.entries.firstOrNull { it.name == value }?.let { key.removePrefix(KEY_PREFIX) to it }
        }.toMap()
    }

    /** [icon] null goes back to the suggested one. */
    fun choose(context: Context, feedId: String, icon: FeedIcon?) {
        _chosen.value = if (icon == null) _chosen.value - feedId else _chosen.value + (feedId to icon)
        prefs(context).edit { if (icon == null) remove(KEY_PREFIX + feedId) else putString(KEY_PREFIX + feedId, icon.name) }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
