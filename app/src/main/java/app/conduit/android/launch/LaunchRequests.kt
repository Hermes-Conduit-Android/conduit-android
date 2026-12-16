package app.conduit.android.launch

import app.conduit.android.data.Attachment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A share waiting for a chat: its words and the files already staged for upload. */
data class ShareDraft(
    val text: String,
    val attachments: List<Attachment>,
    /** Files left out (over the limit, unreadable, too large), said once in the chat. */
    val problems: List<String> = emptyList(),
)

/** The share the app was opened with, until a new chat takes it (iOS `ShareDraftInbox`, one at a time). */
object ShareDraftBus {
    private val _pending = MutableStateFlow<ShareDraft?>(null)
    val pending: StateFlow<ShareDraft?> = _pending.asStateFlow()

    fun set(draft: ShareDraft) { _pending.value = draft }

    /** Takes the draft once; null when none waits. */
    fun take(): ShareDraft? {
        val draft = _pending.value ?: return null
        _pending.value = null
        return draft
    }
}

/** A tap on the home-screen widget, an app shortcut or a `conduit://widget` link, until AppNav acts on it. */
object WidgetLaunchBus {
    private val _pending = MutableStateFlow<WidgetLaunchLink?>(null)
    val pending: StateFlow<WidgetLaunchLink?> = _pending.asStateFlow()

    fun set(link: WidgetLaunchLink) { _pending.value = link }

    fun consume() { _pending.value = null }
}

/** A `conduit://session` link, from an intent or a tap in a chat, until AppNav opens its chat (#167). */
object SessionLinkBus {
    private val _pending = MutableStateFlow<ConduitSessionLink?>(null)
    val pending: StateFlow<ConduitSessionLink?> = _pending.asStateFlow()

    fun set(link: ConduitSessionLink) { _pending.value = link }

    fun consume() { _pending.value = null }
}

/** A `conduit://bot/<profile>` link, from an intent or a tap in a chat, until AppNav opens its Bot Chat. */
object BotLinkBus {
    private val _pending = MutableStateFlow<ConduitBotLink?>(null)
    val pending: StateFlow<ConduitBotLink?> = _pending.asStateFlow()

    fun set(link: ConduitBotLink) { _pending.value = link }

    fun consume() { _pending.value = null }
}

/** A Call a Bot request until AppNav starts it. */
object CallBotBus {
    private val _pending = MutableStateFlow<CallBotRequest?>(null)
    val pending: StateFlow<CallBotRequest?> = _pending.asStateFlow()
    fun set(request: CallBotRequest) { _pending.value = request }
    fun consume(request: CallBotRequest? = null) {
        if (request == null) _pending.value = null else _pending.compareAndSet(request, null)
    }
}
