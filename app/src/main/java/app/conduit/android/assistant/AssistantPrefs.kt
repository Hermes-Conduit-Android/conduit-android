package app.conduit.android.assistant

import android.content.Context

/** How the default-assistant overlay opens: voice first or with the keyboard up. */
enum class AssistantStart(val key: String, val title: String) {
    Voice("voice", "Voice"), Keyboard("keyboard", "Keyboard");
    companion object { fun of(key: String?): AssistantStart = entries.firstOrNull { it.key == key } ?: Voice }
}

/** Where the assistant's conversation goes by default. */
enum class AssistantConversationTarget(val key: String, val title: String) {
    NewChat("new", "New chat"), BotChat("bot", "Bot Chat");
    companion object { fun of(key: String?): AssistantConversationTarget = entries.firstOrNull { it.key == key } ?: NewChat }
}

/** Device-local choices for Conduit as Android's default digital assistant. */
class AssistantPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_assistant", Context.MODE_PRIVATE)

    var startWith: AssistantStart
        get() = AssistantStart.of(prefs.getString("startWith", null))
        set(value) = prefs.edit().putString("startWith", value.key).apply()

    var conversationTarget: AssistantConversationTarget
        get() = AssistantConversationTarget.of(prefs.getString("conversationTarget", null))
        set(value) = prefs.edit().putString("conversationTarget", value.key).apply()

    var conversationProfile: String?
        get() = prefs.getString("conversationProfile", null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = prefs.edit()
            .apply { if (value.isNullOrBlank()) remove("conversationProfile") else putString("conversationProfile", value.trim()) }
            .apply()

    var speakTypedReplies: Boolean
        get() = prefs.getBoolean("speakTypedReplies", false)
        set(value) = prefs.edit().putBoolean("speakTypedReplies", value).apply()

    var offerScreenContext: Boolean
        get() = prefs.getBoolean("offerScreenContext", false)
        set(value) = prefs.edit().putBoolean("offerScreenContext", value).apply()

    var allowOnLockScreen: Boolean
        get() = prefs.getBoolean("allowOnLockScreen", false)
        set(value) = prefs.edit().putBoolean("allowOnLockScreen", value).apply()

    /** Lock-screen use stays off whenever biometric App Lock is enabled. */
    fun lockScreenAllowed(appLockEnabled: Boolean): Boolean = allowOnLockScreen && !appLockEnabled
}
