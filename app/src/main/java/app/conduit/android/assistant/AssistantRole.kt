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
            if (manager != null && runCatching { manager.isRoleHeld(RoleManager.ROLE_ASSISTANT) }.getOrDefault(false)) {
                return true
            }
        }
        if (runCatching {
                VoiceInteractionService.isActiveService(
                    context,
                    ComponentName(context, ConduitVoiceInteractionService::class.java),
                )
            }.getOrDefault(false)
        ) {
            return true
        }
        // OEMs can report the role differently; the secure setting names our exact package.
        val assistant = runCatching { Settings.Secure.getString(context.contentResolver, "assistant") }.getOrNull()
        return assistant?.substringBefore('/')?.trim()?.equals(context.packageName, ignoreCase = true) == true
    }

    /** Opens Android's assistant settings; tries the system screens in order and ignores package-visibility quirks. */
    fun openSettings(context: Context) {
        val candidates = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            val launchable = Intent(intent)
            if (context !is Activity) launchable.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(launchable) }.isSuccess) return
        }
    }
}
