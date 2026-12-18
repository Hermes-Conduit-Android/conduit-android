package app.conduit.android.assistant

import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.voice.VoiceInteractionService

/** Android's system-level screen text and screenshot toggles under Digital assistant settings. */
data class AssistantSystemScreenAccess(
    val textEnabled: Boolean? = null,
    val screenshotEnabled: Boolean? = null,
) {
    val anyDisabled: Boolean get() = textEnabled == false || screenshotEnabled == false
    val allDisabled: Boolean get() = textEnabled == false && screenshotEnabled == false
}

/** Checks and opens Android's default digital-assistant selection. */
object AssistantRole {
    /**
     * Reads Android's system assistant screen-context toggles (`assist_structure_enabled` and
     * `assist_screenshot_enabled`). Null fields mean unset or unreadable on this build.
     */
    fun systemScreenAccess(context: Context): AssistantSystemScreenAccess {
        val resolver = context.contentResolver
        fun readFlag(key: String): Boolean? = runCatching {
            when (Settings.Secure.getInt(resolver, key, -1)) {
                0 -> false
                1 -> true
                else -> null
            }
        }.getOrNull()
        return AssistantSystemScreenAccess(
            textEnabled = readFlag("assist_structure_enabled"),
            screenshotEnabled = readFlag("assist_screenshot_enabled"),
        )
    }

    fun isHeld(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val manager = context.getSystemService(RoleManager::class.java)
            if (manager != null) return runCatching { manager.isRoleHeld(RoleManager.ROLE_ASSISTANT) }.getOrDefault(false)
        }
        return runCatching { VoiceInteractionService.isActiveService(context, ComponentName(context, ConduitVoiceInteractionService::class.java)) }.getOrDefault(false)
    }

    /** The system role-request dialog intent on API 29+, or null when unavailable. */
    fun roleRequestIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val manager = context.getSystemService(RoleManager::class.java) ?: return null
        return runCatching {
            if (manager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) manager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT) else null
        }.getOrNull()
    }

    private fun Intent.resolves(context: Context): Boolean =
        runCatching { resolveActivity(context.packageManager) != null }.getOrDefault(false)

    /** Voice-input settings, falling back to Default apps when that screen is absent. */
    fun settingsIntent(context: Context): Intent {
        val voice = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        return if (voice.resolves(context)) voice else Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
    }

    /** "Open assistant settings": Voice input settings, falling back to Default apps. */
    fun openSettings(context: Context) = launch(context, settingsIntent(context), null)

    private fun launch(context: Context, intent: Intent, fallback: Intent?) {
        fun start(target: Intent) {
            val launchable = Intent(target)
            if (context !is Activity) launchable.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchable)
        }
        runCatching { start(intent) }.onFailure { if (fallback != null) runCatching { start(fallback) } }
    }
}
