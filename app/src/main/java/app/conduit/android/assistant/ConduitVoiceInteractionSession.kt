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
    private val app get() = context.applicationContext as? ConduitApp

    override fun onPrepareShow(args: Bundle?, showFlags: Int) { super.onPrepareShow(args, showFlags); setUiEnabled(false) }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        handler.removeCallbacks(finishRunnable)
        finished = false
        val app = app ?: return
        val sessionToken = UUID.randomUUID().toString()
        token = sessionToken
        val expectAssist = showFlags and SHOW_WITH_ASSIST != 0
        val expectScreenshot = showFlags and SHOW_WITH_SCREENSHOT != 0
        app.assistantContext.beginSession(sessionToken, expectAssist, expectScreenshot)
        val intent = Intent(context, AssistantActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            putExtra(AssistantActivity.EXTRA_TOKEN, sessionToken)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startAssistantActivity(intent) }.onFailure { app.assistantContext.clear(); finishOnce() }
        if (expectAssist || expectScreenshot) handler.postDelayed(finishRunnable, SESSION_TIMEOUT_MS)
        else handler.post(finishRunnable)
    }

    override fun onHandleAssist(state: AssistState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (state.count <= 1 || state.isFocused)) {
            deliverAssist(state.assistStructure, state.assistContent?.webUri?.toString())
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) =
        deliverAssist(structure, content?.webUri?.toString())

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        deliver({ it.screenshotDone }) { store, id -> store.deliverScreenshot(id, screenshot) }
    }

    override fun onLockscreenShown() { app?.assistantContext?.requestLockscreenShown() }

    override fun onDestroy() { handler.removeCallbacks(finishRunnable); super.onDestroy() }

    private fun deliverAssist(structure: AssistStructure?, webUri: String?) {
        val context = app ?: return
        deliver({ it.assistDone }) { store, id -> store.deliverAssist(id, extractScreenContext(context, structure, webUri)) }
    }

    private fun deliver(alreadyDone: (AssistantContextSnapshot) -> Boolean, send: (AssistantContextStore, String) -> Boolean) {
        if (finished) return
        val store = app?.assistantContext ?: return
        val id = token ?: return
        val current = store.forToken(id) ?: return
        if (alreadyDone(current)) return
        send(store, id)
        if (store.isComplete(id)) finishOnce()
    }

    private fun finishOnce() {
        if (finished) return
        finished = true; handler.removeCallbacks(finishRunnable)
        runCatching { finish() }
    }

    companion object { const val SESSION_TIMEOUT_MS = 1_500L }
}
