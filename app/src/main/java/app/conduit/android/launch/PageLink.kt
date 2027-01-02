package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.pm.ShortcutInfoCompat
import app.conduit.android.MainActivity
import app.conduit.android.data.PagesApi
import app.conduit.android.ui.theme.ConduitColors
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/**
 * A `conduit://page/<id>?dashboard=<id>&profile=<name>` link: the home-screen
 * shortcut for a Live Page. The dashboard and profile belong in it because a
 * dashboard's profiles each keep their own pages, so the same id can name a
 * different page on another profile or dashboard. Anything other than exactly
 * this shape is refused, and opening it does only what a tap does: shows the
 * newest version in Conduit, behind the sign-in and App Lock.
 */
class PageLink private constructor(
    val page: String,
    val dashboard: String,
    val profile: String,
    /** The link text, as the shortcut carries it. */
    val url: String,
) {
    fun uri(): Uri = Uri.parse(url)

    override fun equals(other: Any?) = other is PageLink && other.url == url
    override fun hashCode() = url.hashCode()
    override fun toString(): String = url

    companion object {
        private const val HOST = "page"

        /** A profile name as long as a widget's (iOS `WidgetWorkspaceID`). */
        private const val MAX_PROFILE = 512

        /** The link for [page] on [dashboard] as [profile], or null when any part isn't valid. */
        fun create(page: String, dashboard: String, profile: String): PageLink? {
            if (!PagesApi.isPageId(page)) return null
            if (!isUuid(dashboard)) return null
            if (profile.isEmpty() || profile.length > MAX_PROFILE) return null
            val dashboardId = dashboard.lowercase()
            return PageLink(
                page,
                dashboardId,
                profile,
                "conduit://$HOST/$page?dashboard=$dashboardId&profile=${enc(profile)}",
            )
        }

        /** Parses a link; null for anything that isn't exactly a well-formed page link. */
        fun parse(uri: String?): PageLink? {
            if (uri == null) return null
            val parsed = try { URI(uri) } catch (e: Exception) { return null }
            if (parsed.scheme?.lowercase() != "conduit" || parsed.host?.lowercase() != HOST) return null
            if (parsed.userInfo != null || parsed.port != -1 || parsed.rawFragment != null) return null
            val path = parsed.rawPath ?: return null
            if (!path.startsWith("/") || path.length <= 1 || path.substring(1).contains('/') || path.contains('%')) return null

            val values = LinkedHashMap<String, String>()
            val raw = parsed.rawQuery
            if (!raw.isNullOrEmpty()) {
                for (part in raw.split("&")) {
                    val eq = part.indexOf('=')
                    if (eq < 0) return null
                    val name = part.substring(0, eq)
                    val value = try {
                        URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                    } catch (e: Exception) {
                        return null
                    }
                    if (name !in KNOWN || values.containsKey(name)) return null
                    values[name] = value
                }
            }
            val dashboard = values["dashboard"] ?: return null
            val profile = values["profile"] ?: return null
            return create(path.substring(1), dashboard, profile)
        }

        private val KNOWN = setOf("dashboard", "profile")

        private fun isUuid(value: String) = try { UUID.fromString(value).toString() == value.lowercase() } catch (e: Exception) { false }

        private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}

/**
 * The home-screen shortcut for a Live Page: its first letter on the accent
 * colour (pages carry no icon or colour of their own), named after the page,
 * opening `MainActivity` with the page's [PageLink].
 */
object PageShortcuts {
    private const val PREFIX = "live-page:"

    /** One shortcut per page, dashboard and profile: the same page id can exist on each. */
    fun id(link: PageLink): String = PREFIX + link.dashboard + ":" + link.profile + ":" + link.page

    /** The pinned shortcut for [link], named [title] (the page's newest title when it opens). */
    fun shortcut(context: Context, link: PageLink, title: String): ShortcutInfoCompat {
        val name = title.trim().ifEmpty { link.page }
        return LauncherShortcuts.shortcut(
            context,
            id(link),
            name.take(LauncherShortcuts.SHORT_LABEL_MAX),
            name.take(LauncherShortcuts.LONG_LABEL_MAX),
            icon(name),
            Intent(Intent.ACTION_VIEW, link.uri(), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    /** Asks the launcher to place the page's icon; false when it can't. */
    fun pin(context: Context, link: PageLink, title: String): Boolean =
        LauncherShortcuts.pin(context, shortcut(context, link, title))

    /** Redraws the icon already on the home screen when the page's title changed. */
    fun refresh(context: Context, link: PageLink, title: String) {
        LauncherShortcuts.refresh(context, shortcut(context, link, title))
    }

    private fun icon(title: String) =
        LauncherShortcuts.icon(ConduitColors.Accent.toArgb(), title.trim().take(1).uppercase())
}
