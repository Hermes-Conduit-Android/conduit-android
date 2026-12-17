package app.conduit.android.phone

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.location.LocationIds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

sealed class PhoneShortcutError(message: String) : Exception(message) {
    /** Conduit wasn't on screen; no answer is recorded so the card returns on next exchange. */
    class NotOnScreen : PhoneShortcutError(tr("Open Conduit to run this automation."))
    class CouldNotOpen : PhoneShortcutError(tr("That automation couldn't be opened."))
    class Failed(val detail: String?) : PhoneShortcutError(
        if (detail.isNullOrBlank()) tr("The shortcut stopped with an error.")
        else trf("The shortcut stopped with an error: %s", detail),
    )
    class Cancelled : PhoneShortcutError(tr("The shortcut was cancelled."))
    class NoAnswer : PhoneShortcutError(tr("The automation didn't report a result in time."))
}

/** Runs allowlisted Android automations (callback URI templates, fire-and-forget URIs, or package-scoped broadcasts). */
class AndroidShortcutRunner(
    private val context: Context? = null,
    private val isForeground: () -> Boolean,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val selfPackageName: String? = context?.packageName,
    private val launchUri: (String, String?) -> Boolean = { uri, pkg -> defaultLaunchUri(context, uri, pkg) },
    private val sendBroadcastIntent: (String, String?, String?) -> Boolean = { action, pkg, input ->
        defaultSendBroadcast(context, action, pkg, input)
    },
) : PhoneShortcutRunning {

    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Result<String?>>>()
    override val canRun: Boolean get() = isForeground()

    override suspend fun run(shortcut: PhoneShortcut, input: String?): String? {
        if (!canRun) throw PhoneShortcutError.NotOnScreen()
        val target = shortcut.targetValue.trim().takeIf { it.isNotEmpty() } ?: throw PhoneShortcutError.CouldNotOpen()
        if (shortcut.targetType == PhoneShortcutTargetType.BROADCAST_INTENT) {
            val pkg = shortcut.packageName?.trim()?.takeIf { it.isNotEmpty() } ?: throw PhoneShortcutError.CouldNotOpen()
            if (selfPackageName != null && pkg.equals(selfPackageName, ignoreCase = true)) {
                throw PhoneShortcutError.CouldNotOpen()
            }
            if (!sendBroadcastIntent(target, pkg, input)) throw PhoneShortcutError.CouldNotOpen()
            return null
        }
        if (!PhoneShortcut.hasAllowedUriScheme(target)) throw PhoneShortcutError.CouldNotOpen()
        val token = if (shortcut.targetType == PhoneShortcutTargetType.URI_CALLBACK) LocationIds.hex(16) else null
        val resolved = resolveTemplate(target, input, token)
        if (!PhoneShortcut.hasAllowedUriScheme(resolved)) throw PhoneShortcutError.CouldNotOpen()
        if (token == null || !shortcut.expectsCallback) {
            if (!launchUri(resolved, shortcut.packageName)) throw PhoneShortcutError.CouldNotOpen()
            return null
        }
        val deferred = CompletableDeferred<Result<String?>>()
        waiting[token] = deferred
        return try {
            if (!launchUri(resolved, shortcut.packageName)) throw PhoneShortcutError.CouldNotOpen()
            (withTimeoutOrNull(timeoutMs) { deferred.await() } ?: throw PhoneShortcutError.NoAnswer()).getOrThrow()
        } finally {
            waiting.remove(token)
        }
    }

    /** Handles `conduit://shortcut-result/{done|cancelled|failed}?token=...&result=...&errorMessage=...`. */
    fun handleCallback(uriString: String): Boolean {
        val parsed = parseCallback(uriString) ?: return false
        val deferred = waiting.remove(parsed.token) ?: return true
        deferred.complete(
            when (parsed.status) {
                CallbackStatus.DONE -> Result.success(parsed.result)
                CallbackStatus.CANCELLED -> Result.failure(PhoneShortcutError.Cancelled())
                CallbackStatus.FAILED -> Result.failure(PhoneShortcutError.Failed(parsed.errorMessage))
            },
        )
        return true
    }

    enum class CallbackStatus { DONE, CANCELLED, FAILED }
    data class ParsedCallback(val token: String, val status: CallbackStatus, val result: String? = null, val errorMessage: String? = null)

    companion object {
        const val TIMEOUT_MS = 10L * 60L * 1000L
        const val RESULT_SCHEME = "conduit"
        const val RESULT_HOST = "shortcut-result"

        fun callbackUrl(outcome: String, token: String): String = "$RESULT_SCHEME://$RESULT_HOST/$outcome?token=$token"

        fun resolveTemplate(template: String, input: String?, token: String?): String {
            var resolved = template.replace("{input}", encode(input.orEmpty()))
            if (token != null) {
                resolved = resolved
                    .replace("{token}", encode(token))
                    .replace("{callback_done}", encode(callbackUrl("done", token)))
                    .replace("{callback_cancel}", encode(callbackUrl("cancelled", token)))
                    .replace("{callback_error}", encode(callbackUrl("failed", token)))
            }
            return resolved
        }

        fun parseCallback(uriString: String): ParsedCallback? {
            val schemeEnd = uriString.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = uriString.substring(0, schemeEnd)
            if (!RESULT_SCHEME.equals(scheme, true)) return null
            val afterScheme = uriString.substring(schemeEnd + 3)
            val queryIdx = afterScheme.indexOf('?')
            val authorityAndPath = if (queryIdx >= 0) afterScheme.substring(0, queryIdx) else afterScheme
            val rawQuery = if (queryIdx >= 0) afterScheme.substring(queryIdx + 1) else null
            val slashIdx = authorityAndPath.indexOf('/')
            val host = if (slashIdx >= 0) authorityAndPath.substring(0, slashIdx) else authorityAndPath
            if (!RESULT_HOST.equals(host, true)) return null
            val path = if (slashIdx >= 0) authorityAndPath.substring(slashIdx + 1).trim('/').lowercase(Locale.ROOT) else ""
            val params = parseQuery(rawQuery)
            val token = params["token"]?.takeIf { it.isNotEmpty() } ?: return null
            val status = when (path) {
                "done" -> CallbackStatus.DONE
                "cancelled" -> CallbackStatus.CANCELLED
                else -> CallbackStatus.FAILED
            }
            return ParsedCallback(token, status, params["result"], params["errorMessage"])
        }

        private fun parseQuery(raw: String?): Map<String, String> = buildMap {
            if (raw.isNullOrEmpty()) return@buildMap
            for (pair in raw.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = decode(if (eq >= 0) pair.substring(0, eq) else pair)
                if (k.isNotEmpty()) putIfAbsent(k, if (eq >= 0) decode(pair.substring(eq + 1)) else "")
            }
        }

        private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        private fun decode(v: String): String = runCatching { URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v)

        private fun defaultLaunchUri(context: Context?, uriString: String, packageName: String?): Boolean =
            context != null && runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, uriString.toUri()).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (!packageName.isNullOrBlank()) setPackage(packageName)
                    },
                )
                true
            }.getOrDefault(false)

        private fun defaultSendBroadcast(context: Context?, action: String, packageName: String?, input: String?): Boolean {
            val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (context == null || pkg.equals(context.packageName, ignoreCase = true)) return false
            return runCatching {
                context.sendBroadcast(Intent(action).apply { setPackage(pkg); input?.let { putExtra(Intent.EXTRA_TEXT, it) } })
                true
            }.getOrDefault(false)
        }
    }
}
