package app.conduit.android.launch

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.conduit.android.R
import app.conduit.android.data.tr

/**
 * The launcher's long-press shortcuts: New Chat and Talk, the Android
 * counterpart of iOS' App Shortcuts (`NewChatIntent`, `StartVoiceConversationIntent`,
 * Conduit/Intents). Published at start-up, with the labels in the app language.
 * Not ported: Send to Hermes, Log to Hermes, Call a bot, Ask about the screen
 * (iOS Siri intents; they need Assistant App Actions). Not compiled; see the PR.
 */
object AppShortcuts {
    private const val ID_NEW_CHAT = "new_chat"
    private const val ID_TALK = "talk"

    fun publish(context: Context) {
        val list = listOf(
            shortcut(context, ID_NEW_CHAT, tr("New Chat"), WidgetLaunchLink.NEW_CHAT),
            shortcut(context, ID_TALK, tr("Talk"), WidgetLaunchLink.TALK),
        )
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, list) }
    }

    private fun shortcut(context: Context, id: String, label: String, link: WidgetLaunchLink): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(LauncherWidget.launchIntent(context, link).setAction(android.content.Intent.ACTION_VIEW))
            .build()
}
