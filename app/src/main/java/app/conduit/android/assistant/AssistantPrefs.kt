package app.conduit.android.assistant

import android.content.Context

/** How the default-assistant overlay opens: voice first or with the keyboard up. */
enum class AssistantStart(val key: String, val title: String) {
    Voice("voice", "Voice"), Keyboard("keyboard", "Keyboard");
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Voice }
}

/** Where the assistant's conversation goes by default. */
enum class AssistantConversationTarget(val key: String, val title: String) {
    NewChat("new", "New chat"), BotChat("bot", "Bot Chat");
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: NewChat }
}

/** Device-local choices for Conduit as Android's default digital assistant. */
class AssistantPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_assistant", Context.MODE_PRIVATE)
    private fun bool(key: String) = prefs.getBoolean(key, false)
    private fun setBool(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    var startWith: AssistantStart
        get() = AssistantStart.of(prefs.getString("startWith", null))
        set(value) = prefs.edit().putString("startWith", value.key).apply()

    var conversationTarget: AssistantConversationTarget
        get() = AssistantConversationTarget.of(prefs.getString("conversationTarget", null))
        set(value) = prefs.edit().putString("conversationTarget", value.key).apply()

    var conversationProfile: String?
        get() = prefs.getString("conversationProfile", null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = prefs.edit().apply {
            if (value.isNullOrBlank()) remove("conversationProfile") else putString("conversationProfile", value.trim())
        }.apply()

    var speakTypedReplies: Boolean get() = bool("speakTypedReplies"); set(v) = setBool("speakTypedReplies", v)
    var offerScreenContext: Boolean get() = bool("offerScreenContext"); set(v) = setBool("offerScreenContext", v)
    var allowOnLockScreen: Boolean get() = bool("allowOnLockScreen"); set(v) = setBool("allowOnLockScreen", v)

    /** The floating bubble while the assistant is minimized; it also needs Android's "Display over other apps". */
    var bubble: Boolean get() = bool("bubble"); set(v) = setBool("bubble", v)
    /** Where the bubble was left: which side, and how far down, from 0 to 1. */
    var bubbleOnLeft: Boolean get() = bool("bubbleOnLeft"); set(v) = setBool("bubbleOnLeft", v)
    var bubbleHeight: Float
        get() = prefs.getFloat("bubbleHeight", 0.5f).coerceIn(0f, 1f)
        set(value) = prefs.edit().putFloat("bubbleHeight", value.coerceIn(0f, 1f)).apply()

    /** Lock-screen use stays off whenever biometric App Lock is enabled. */
    fun lockScreenAllowed(appLockEnabled: Boolean): Boolean = allowOnLockScreen && !appLockEnabled
}
