package app.conduit.android.launch

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.data.trf

/**
 * Launcher long-press shortcuts: New Chat and Talk (iOS `NewChatIntent`,
 * `StartVoiceConversationIntent`), plus bounded per-profile Talk shortcuts
 * while the active dashboard's profiles are loaded (labels + ids only, never
 * message contents). Siri-only intents are not ported.
 */
object AppShortcuts {
    private const val ID_NEW_CHAT = "new_chat"
    private const val ID_TALK = "talk"
    private const val ID_PROFILE_PREFIX = "talk_"
    private const val MAX_PROFILE_SHORTCUTS = 8
    private const val MAX_PROFILE_SLUG = 40
    private val UNSAFE_ID_CHARS = Regex("[^A-Za-z0-9_-]")

    @Synchronized
    fun publish(
        context: Context,
        profiles: List<String> = emptyList(),
        dashboardId: String? = null,
        displayLabel: (String) -> String = { it },
        maxCount: Int? = null,
    ) {
        val base = listOf(
            shortcut(context, ID_NEW_CHAT, tr("New Chat"), WidgetLaunchLink.NEW_CHAT),
            shortcut(context, ID_TALK, tr("Talk"), WidgetLaunchLink.TALK),
        )
        val cleanDashboard = dashboardId?.trim().orEmpty()
        val extras = if (cleanDashboard.isEmpty()) emptyList() else {
            val cap = maxCount
                ?: runCatching { ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) }.getOrNull()?.takeIf { it > 0 }
                ?: (base.size + MAX_PROFILE_SHORTCUTS)
            profiles.asSequence().map(String::trim).filter(String::isNotEmpty).distinct()
                .mapNotNull { profile ->
                    val link = WidgetLaunchLink.create(WidgetLaunchAction.Talk, WidgetWorkspaceId(cleanDashboard, profile))
                        ?: return@mapNotNull null
                    shortcut(context, profileShortcutId(profile), trf("Talk with %s", displayLabel(profile).trim().ifEmpty { profile }), link)
                }
                .distinctBy { it.id }
                .take((cap - base.size).coerceIn(0, MAX_PROFILE_SHORTCUTS))
                .toList()
        }
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, base + extras) }
    }

    internal fun profileShortcutId(profile: String): String {
        val clean = profile.trim()
        val safe = clean.replace(UNSAFE_ID_CHARS, "_").trim('_')
        val hash = Integer.toHexString(clean.hashCode())
        return when {
            safe.isEmpty() -> "${ID_PROFILE_PREFIX}profile_$hash"
            safe == clean && safe.length <= MAX_PROFILE_SLUG -> "$ID_PROFILE_PREFIX$safe"
            else -> "$ID_PROFILE_PREFIX${safe.take(MAX_PROFILE_SLUG)}_$hash"
        }
    }

    private fun shortcut(context: Context, id: String, label: String, link: WidgetLaunchLink): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(LauncherWidget.launchIntent(context, link).setAction(android.content.Intent.ACTION_VIEW))
            .build()
}
