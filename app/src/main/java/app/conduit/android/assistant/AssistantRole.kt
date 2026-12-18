package app.conduit.android.assistant

import android.app.Activity
import android.app.role.RoleManager
import android.content.*
import android.os.Build
import android.provider.Settings
import android.service.voice.VoiceInteractionService

/** Android's system-level screen text and screenshot toggles under Digital assistant settings. */
data class AssistantSystemScreenAccess(val textEnabled: Boolean? = null, val screenshotEnabled: Boolean? = null) {
    val anyDisabled: Boolean get() = textEnabled == false || screenshotEnabled == false
    val allDisabled: Boolean get() = textEnabled == false && screenshotEnabled == false
}

/** Checks and opens Android's default digital-assistant selection. */
object AssistantRole {
    /** Reads `assist_structure_enabled` and `assist_screenshot_enabled`; null means unset or unreadable. */
    fun systemScreenAccess(context: Context): AssistantSystemScreenAccess {
        fun flag(key: String) = runCatching {
            when (Settings.Secure.getInt(context.contentResolver, key, -1)) { 0 -> false; 1 -> true; else -> null }
        }.getOrNull()
        return AssistantSystemScreenAccess(flag("assist_structure_enabled"), flag("assist_screenshot_enabled"))
    }

    fun isHeld(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            runCatching { context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true }.getOrDefault(false)
        ) return true
        if (runCatching { VoiceInteractionService.isActiveService(context, ComponentName(context, ConduitVoiceInteractionService::class.java)) }.getOrDefault(false)) return true
        // OEMs can report the role differently; the secure setting names our exact package.
        val assistant = runCatching { Settings.Secure.getString(context.contentResolver, "assistant") }.getOrNull()
        return assistant?.substringBefore('/')?.trim()?.equals(context.packageName, ignoreCase = true) == true
    }

    /** Opens Android's assistant settings, trying system screens in order. */
    fun openSettings(context: Context) {
        for (action in listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, Settings.ACTION_SETTINGS)) {
            val intent = Intent(action).apply { if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
    }
}
