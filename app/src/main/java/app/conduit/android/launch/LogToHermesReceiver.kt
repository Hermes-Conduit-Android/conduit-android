package app.conduit.android.launch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.conduit.android.ConduitApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Receives `app.conduit.android.action.LOG_TO_HERMES`: seals one automation event
 * to the plugin's inbox without opening UI or a chat, failing closed without a
 * signed-in dashboard and reporting outcomes on ordered broadcasts.
 */
class LogToHermesReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val event = parseEvent(intent)
        val pending = goAsync()
        val ordered = isOrderedBroadcast
        val app = context.applicationContext as? ConduitApp
        if (app == null) {
            finish(pending, ordered, RESULT_ERROR, ShortcutLogError.NotReachable.message.orEmpty())
            return
        }
        val deadline = System.currentTimeMillis() + ShortcutInboxController.RUN_TIME_MS
        app.appScope.launch {
            var code = RESULT_ERROR
            var data = ""
            try {
                when (val outcome = app.shortcutInbox.logShortcutEvent(event, deadline)) {
                    is ShortcutLogOutcome.Logged -> {
                        code = RESULT_LOGGED
                        data = "logged:${outcome.sent}"
                    }
                    ShortcutLogOutcome.SkippedCode -> {
                        code = RESULT_SKIPPED_CODE
                        data = "skipped_code"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                data = e.message.orEmpty()
            } finally {
                finish(pending, ordered, code, data)
            }
        }
    }

    private fun finish(pending: PendingResult?, ordered: Boolean, code: Int, data: String) {
        if (pending == null) return
        if (ordered) {
            pending.setResultCode(code)
            pending.setResultData(data)
        }
        pending.finish()
    }

    companion object {
        const val ACTION = "app.conduit.android.action.LOG_TO_HERMES"
        const val RESULT_LOGGED = 1
        const val RESULT_SKIPPED_CODE = 2
        const val RESULT_ERROR = 3

        fun parseEvent(intent: Intent, now: Long = System.currentTimeMillis()): ShortcutEvent = ShortcutEvent(
            kind = ShortcutEvent.Kind.fromWire(stringExtra(intent, "extra_kind", "kind")),
            atEpochMs = timeExtra(intent, now, "extra_at", "at"),
            source = stringExtra(intent, "extra_source", "source"),
            title = stringExtra(intent, "extra_title", "extra_subject", Intent.EXTRA_SUBJECT, Intent.EXTRA_TITLE),
            text = stringExtra(intent, "extra_details", "extra_text", Intent.EXTRA_TEXT),
            amount = stringExtra(intent, "extra_amount", "amount"),
        )

        private fun stringExtra(intent: Intent, vararg keys: String): String? =
            runCatching {
                keys.firstNotNullOfOrNull { intent.getCharSequenceExtra(it)?.toString()?.takeIf(String::isNotBlank) }
            }.getOrNull()

        @Suppress("DEPRECATION")
        private fun timeExtra(intent: Intent, now: Long, vararg keys: String): Long =
            runCatching {
                keys.firstNotNullOfOrNull { key ->
                    when (val value = intent.extras?.get(key)) {
                        is Long -> value
                        is Int -> value.toLong()
                        is String -> value.trim().takeIf(String::isNotEmpty)?.let { it.toLongOrNull() ?: parseIsoTime(it) }
                        else -> null
                    }
                }
            }.getOrNull() ?: now
    }
}
