package app.conduit.android.ui

import app.conduit.android.data.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One quick action offered over a share draft. */
data class ShareAction(val id: String, val label: String, val prompt: String)

/** The quick actions offered after a share lands in a new chat's composer. */
object ShareActions {
    /** The three actions, labels and prompts localized through tr(). */
    fun all(): List<ShareAction> = listOf(
        ShareAction("chat", tr("Chat about it"), tr("Let's talk about this:")),
        ShareAction("sort", tr("Sort it out"), tr("Help me sort this out:")),
        ShareAction("remember", tr("Remember it"), tr("Please remember this:")),
    )

    /** Prefixes [current] with [action]'s prompt once, keeping the user's own words. */
    fun apply(current: String, action: ShareAction): String {
        val trimmed = current.trim()
        return when {
            trimmed.isEmpty() -> action.prompt
            trimmed.startsWith(action.prompt) -> trimmed
            else -> action.prompt + "\n\n" + trimmed
        }
    }
}

/** Whether the share action row is offered in the open chat's composer. */
object ShareActionsBus {
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    fun show() { _visible.value = true }
    fun hide() { _visible.value = false }
}
