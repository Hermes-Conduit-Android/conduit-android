package app.conduit.android.launch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import app.conduit.android.ConduitApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives `app.conduit.android.action.LOG_TO_HERMES`: authenticates the per-install
 * broadcast token (on by default), seals and queues one automation event without opening
 * UI or a chat, returns a fixed result enum immediately after enqueue, and triggers
 * asynchronous delivery on [ConduitApp.appScope].
 */
class LogToHermesReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val senderPackage = callerPackage()
        val pending = goAsync()
        val ordered = isOrderedBroadcast
        val app = context.applicationContext as? ConduitApp
        if (app == null) {
            finish(pending, ordered, BroadcastResult.ERROR)
            return
        }
        app.appScope.launch(Dispatchers.IO) {
            var result = BroadcastResult.ERROR
            try {
                result = processIntent(app.shortcutInbox, intent, senderPackage)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                result = BroadcastResult.ERROR
            } finally {
                finish(pending, ordered, result)
            }
            if (result == BroadcastResult.QUEUED) {
                app.appScope.launch { app.shortcutInbox.drainShortcutInbox() }
            }
        }
    }

    private fun callerPackage(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { sentFromPackage }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)
        } else {
            null
        }

    private fun finish(pending: PendingResult?, ordered: Boolean, result: BroadcastResult) {
        if (pending == null) return
        if (ordered) {
            pending.setResultCode(result.code)
            pending.setResultData(result.wire)
        }
        pending.finish()
    }

    /** Fixed ordered-broadcast outcome enum: never leaks counts, host details, or exception text. */
    enum class BroadcastResult(val code: Int, val wire: String) {
        LOGGED(RESULT_LOGGED, "logged"),
        SKIPPED_CODE(RESULT_SKIPPED_CODE, "skipped_code"),
        ERROR(RESULT_ERROR, "error"),
        QUEUED(RESULT_QUEUED, "queued"),
    }

    companion object {
        const val ACTION = "app.conduit.android.action.LOG_TO_HERMES"
        const val EXTRA_TOKEN = "extra_token"
        const val RESULT_LOGGED = 1
        const val RESULT_SKIPPED_CODE = 2
        const val RESULT_ERROR = 3
        const val RESULT_QUEUED = 4

        internal suspend fun processIntent(
            controller: ShortcutInboxController,
            intent: Intent,
            sentFromPackage: String? = null,
            now: Long = System.currentTimeMillis(),
        ): BroadcastResult {
            val token = stringExtra(intent, EXTRA_TOKEN, "token")
            if (!controller.broadcastAuth.isAuthorized(token)) return BroadcastResult.ERROR
            val event = parseEvent(intent, now = now, sentFromPackage = sentFromPackage)
            val deadline = now + ShortcutInboxController.RECEIVER_TIMEOUT_MS
            return try {
                outcomeToResult(controller.enqueueShortcutEvent(event, deadline))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                BroadcastResult.ERROR
            }
        }

        internal fun outcomeToResult(outcome: ShortcutLogOutcome): BroadcastResult = when (outcome) {
            is ShortcutLogOutcome.Logged -> BroadcastResult.LOGGED
            ShortcutLogOutcome.Queued -> BroadcastResult.QUEUED
            ShortcutLogOutcome.SkippedCode -> BroadcastResult.SKIPPED_CODE
        }

        fun parseEvent(
            intent: Intent,
            now: Long = System.currentTimeMillis(),
            sentFromPackage: String? = null,
        ): ShortcutEvent {
            val declaredSource = stringExtra(intent, "extra_source", "source")
            val title = stringExtra(intent, "extra_title", "extra_subject", Intent.EXTRA_SUBJECT, Intent.EXTRA_TITLE)
            val text = stringExtra(intent, "extra_details", "extra_text", Intent.EXTRA_TEXT)
            val amount = stringExtra(intent, "extra_amount", "amount")
            val hasPayload = declaredSource != null || title != null || text != null || amount != null
            return ShortcutEvent(
                kind = ShortcutEvent.Kind.fromWire(stringExtra(intent, "extra_kind", "kind")),
                atEpochMs = timeExtra(intent, now, "extra_at", "at"),
                source = if (hasPayload) formatSource(declaredSource, sentFromPackage) else null,
                title = title,
                text = text,
                amount = amount,
            )
        }

        /**
         * Caller-supplied source is untrusted: label it at the prefix so truncation at
         * [ShortcutEvent.MAX_SOURCE] cannot strip the unverified marker, and prefer
         * Android 14+'s OS-verified [sentFromPackage] when available.
         */
        private fun formatSource(declared: String?, sentFromPackage: String?): String? {
            val verified = sentFromPackage?.trim()?.takeIf(String::isNotEmpty)
            val claimed = declared?.trim()?.takeIf(String::isNotEmpty)
            return when {
                verified != null && claimed != null -> "$verified (unverified: $claimed)"
                verified != null -> verified
                claimed != null -> "unverified: $claimed"
                else -> null
            }
        }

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
