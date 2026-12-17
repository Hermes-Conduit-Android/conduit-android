package app.conduit.android.launch

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/** What a launcher tap asks for (iOS `WidgetLaunchAction`). */
enum class WidgetLaunchAction(val route: String) {
    Open("open"),
    Resume("resume"),
    NewChat("newChat"),
    Talk("talk");

    companion object {
        fun fromRoute(route: String): WidgetLaunchAction? = entries.firstOrNull { it.route == route }
    }
}

/** A dashboard and the profile on it (iOS `WidgetWorkspaceID`). */
data class WidgetWorkspaceId(val dashboardId: String, val profile: String)

enum class WidgetConversationKind(val raw: String) {
    Dashboard("dashboard"),
    Bot("bot");

    companion object {
        fun fromRaw(raw: String): WidgetConversationKind? = entries.firstOrNull { it.raw == raw }
    }
}

/** A saved chat a link resumes (iOS `WidgetConversationReference`). */
data class WidgetConversationReference(
    val kind: WidgetConversationKind,
    val scopeProfile: String,
    val botName: String?,
    val sessionId: String,
    val isUnverified: Boolean,
)

/**
 * A `conduit://widget/v1/<action>?...` link, as the home-screen widget, the
 * app shortcuts and the Quick Settings tile open the app (iOS
 * `WidgetLaunchLink`, Shared/Widgets/WidgetLaunchLink.swift). Same grammar and
 * the same validity rules, so a link is either exactly what iOS would accept
 * or null.
 */
class WidgetLaunchLink private constructor(
    val action: WidgetLaunchAction,
    val workspace: WidgetWorkspaceId?,
    val reference: WidgetConversationReference?,
    val url: String,
) {
    override fun equals(other: Any?) = other is WidgetLaunchLink && other.url == url
    override fun hashCode() = url.hashCode()
    override fun toString() = url

    companion object {
        private const val MAX = 512

        /** The link for `action`, or null when the combination isn't one iOS allows. */
        fun create(
            action: WidgetLaunchAction,
            workspace: WidgetWorkspaceId? = null,
            reference: WidgetConversationReference? = null,
        ): WidgetLaunchLink? {
            if (workspace != null && !isValid(workspace)) return null
            if (reference != null && !isValid(reference)) return null
            when (action) {
                WidgetLaunchAction.Open -> if (reference != null) return null
                WidgetLaunchAction.Resume -> {
                    if (workspace == null || reference == null) return null
                    if (reference.kind == WidgetConversationKind.Dashboard &&
                        reference.scopeProfile != workspace.profile
                    ) return null
                }
                // iOS also needs a workspace here; Android shortcuts and the widget
                // have no workspace snapshot yet, so they open on the dashboard in use.
                WidgetLaunchAction.NewChat, WidgetLaunchAction.Talk ->
                    if (reference != null) return null
            }
            return WidgetLaunchLink(action, workspace, reference, makeUrl(action, workspace, reference))
        }

        /** Parses a link; null for anything that isn't a well-formed widget link. */
        fun parse(uri: String): WidgetLaunchLink? {
            val parsed = try { URI(uri) } catch (e: Exception) { return null }
            if (parsed.scheme?.lowercase() != "conduit" || parsed.host?.lowercase() != "widget") return null
            if (parsed.userInfo != null || parsed.port != -1 || parsed.rawFragment != null) return null
            val path = parsed.rawPath ?: return null
            if (!path.startsWith("/v1/") || path.length <= 4 || path.substring(4).contains('/') || path.contains('%')) return null
            val action = WidgetLaunchAction.fromRoute(path.substring(4)) ?: return null

            val values = LinkedHashMap<String, String>()
            val raw = parsed.rawQuery
            if (!raw.isNullOrEmpty()) {
                for (part in raw.split("&")) {
                    val eq = part.indexOf('=')
                    if (eq < 0) return null
                    val name = part.substring(0, eq)
                    val value = try {
                        URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                    } catch (e: Exception) { return null }
                    if (name !in KNOWN || values.containsKey(name)) return null
                    values[name] = value
                }
            }
            val dashboard = values["dashboard"]
            val profile = values["profile"]
            if ((dashboard == null) != (profile == null)) return null
            val workspace = if (dashboard != null && profile != null) {
                if (!isUuid(dashboard) || profile.isEmpty() || profile.length > MAX) return null
                WidgetWorkspaceId(dashboard, profile)
            } else null

            val hasIdentity = IDENTITY_KEYS.any { values.containsKey(it) }
            val reference = if (hasIdentity) {
                if (workspace == null) return null
                val kind = values["kind"]?.let { WidgetConversationKind.fromRaw(it) } ?: return null
                val scope = values["scope"]?.takeIf { it.isNotEmpty() && it.length <= MAX } ?: return null
                val session = values["session"]?.takeIf { it.isNotEmpty() && it.length <= MAX } ?: return null
                val verified = values["unverified"]?.takeIf { it == "true" || it == "false" } ?: return null
                val bot = values["bot"]
                when (kind) {
                    WidgetConversationKind.Dashboard ->
                        if (bot != null || scope != workspace.profile) return null
                    WidgetConversationKind.Bot ->
                        if (bot.isNullOrEmpty() || bot != scope) return null
                }
                WidgetConversationReference(kind, scope, bot, session, verified == "true")
            } else null
            return create(action, workspace, reference)
        }

        private val KNOWN = setOf("dashboard", "profile", "kind", "scope", "bot", "session", "unverified")
        private val IDENTITY_KEYS = setOf("kind", "scope", "bot", "session", "unverified")

        private fun isUuid(value: String) = try { UUID.fromString(value).toString() == value.lowercase() } catch (e: Exception) { false }

        private fun isValid(workspace: WidgetWorkspaceId) =
            isUuid(workspace.dashboardId) && workspace.profile.isNotEmpty() && workspace.profile.length <= MAX

        private fun isValid(reference: WidgetConversationReference): Boolean {
            if (reference.scopeProfile.isEmpty() || reference.scopeProfile.length > MAX) return false
            if (reference.sessionId.isEmpty() || reference.sessionId.length > MAX) return false
            return when (reference.kind) {
                WidgetConversationKind.Dashboard -> reference.botName == null
                WidgetConversationKind.Bot -> reference.botName == reference.scopeProfile
            }
        }

        private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun makeUrl(
            action: WidgetLaunchAction,
            workspace: WidgetWorkspaceId?,
            reference: WidgetConversationReference?,
        ): String {
            val items = ArrayList<String>()
            if (workspace != null) {
                items += "dashboard=" + enc(workspace.dashboardId.lowercase())
                items += "profile=" + enc(workspace.profile)
            }
            if (reference != null) {
                items += "kind=" + reference.kind.raw
                items += "scope=" + enc(reference.scopeProfile)
                items += "session=" + enc(reference.sessionId)
                items += "unverified=" + if (reference.isUnverified) "true" else "false"
                reference.botName?.let { items += "bot=" + enc(it) }
            }
            val query = if (items.isEmpty()) "" else "?" + items.joinToString("&")
            return "conduit://widget/v1/${action.route}$query"
        }

        /** The unscoped links a shortcut or the widget can always build (iOS's static Open route). */
        val OPEN: WidgetLaunchLink = WidgetLaunchLink(WidgetLaunchAction.Open, null, null, "conduit://widget/v1/open")
        val NEW_CHAT: WidgetLaunchLink = WidgetLaunchLink(WidgetLaunchAction.NewChat, null, null, "conduit://widget/v1/newChat")
        val TALK: WidgetLaunchLink = WidgetLaunchLink(WidgetLaunchAction.Talk, null, null, "conduit://widget/v1/talk")
    }
}
