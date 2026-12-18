package app.conduit.android.assistant

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import app.conduit.android.ConduitApp
import java.util.UUID

/** Headless session: disables its window, starts the overlay, then waits briefly for assist callbacks. */
class ConduitVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val finishRunnable = Runnable { finishOnce() }
    private var token: String? = null
    private var finished = false
    private var receivedFocusedAssist = false
    internal var testStore: AssistantContextStore? = null
    internal var startOverlay: ((Intent) -> Unit)? = null
    private val app get() = context.applicationContext as? ConduitApp
    private val contextStore get() = testStore ?: app?.assistantContext

    override fun onPrepareShow(args: Bundle?, showFlags: Int) { super.onPrepareShow(args, showFlags); setUiEnabled(false) }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        handler.removeCallbacks(finishRunnable)
        finished = false
        receivedFocusedAssist = false
        val store = contextStore ?: return
        val sessionToken = UUID.randomUUID().toString()
        token = sessionToken
        val expectAssist = showFlags and SHOW_WITH_ASSIST != 0
        val expectScreenshot = showFlags and SHOW_WITH_SCREENSHOT != 0
        store.beginSession(sessionToken, expectAssist, expectScreenshot)
        val intent = Intent(context, AssistantActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            putExtra(AssistantActivity.EXTRA_TOKEN, sessionToken)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startOverlay?.invoke(intent) ?: startAssistantActivity(intent) }.onFailure { store.clear(); finishOnce() }
        if (expectAssist || expectScreenshot) handler.postDelayed(finishRunnable, SESSION_TIMEOUT_MS)
        else handler.post(finishRunnable)
    }

    override fun onHandleAssist(state: AssistState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            deliverAssistWindow(
                index = state.index,
                count = state.count,
                isFocused = state.isFocused,
                structure = state.assistStructure,
                webUri = state.assistContent?.webUri?.toString(),
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) =
        deliverAssistWindow(index = 0, count = 1, isFocused = true, structure = structure, webUri = content?.webUri?.toString())

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        deliver({ it.screenshotDone && it.screenshot != null }) { store, id -> store.deliverScreenshot(id, screenshot) }
    }

    override fun onLockscreenShown() { contextStore?.requestLockscreenShown() }

    override fun onDestroy() { handler.removeCallbacks(finishRunnable); super.onDestroy() }

    internal fun deliverAssistWindow(
        index: Int,
        count: Int,
        isFocused: Boolean,
        structure: AssistStructure?,
        webUri: String?,
    ) {
        val extracted = extractScreenContext(context, structure, webUri)
        val hasContent = extracted?.hasContent == true
        val isLast = count <= 1 || index + 1 >= count
        // Keep the focused window's content over unfocused siblings, without dropping
        // the only available content when multi-window/foldable focus is elsewhere.
        if (receivedFocusedAssist && !isFocused) return
        val markDone = isLast || (isFocused && hasContent)
        val delivered = if (hasContent || markDone) {
            deliver({ it.assistDone && it.screen?.hasContent == true }) { store, id ->
                store.deliverAssist(id, extracted, markDone = markDone)
            }
        } else {
            false
        }
        if (delivered && isFocused && hasContent) receivedFocusedAssist = true
    }

    private fun deliver(alreadyDone: (AssistantContextSnapshot) -> Boolean, send: (AssistantContextStore, String) -> Boolean): Boolean {
        if (finished) return false
        val store = contextStore ?: return false
        val id = token ?: return false
        val current = store.forToken(id) ?: return false
        if (alreadyDone(current)) return false
        val ok = send(store, id)
        if (store.isComplete(id)) finishOnce()
        return ok
    }

    private fun finishOnce() {
        if (finished) return
        finished = true; handler.removeCallbacks(finishRunnable)
        runCatching { finish() }
    }

    companion object { const val SESSION_TIMEOUT_MS = 4_000L }
}
