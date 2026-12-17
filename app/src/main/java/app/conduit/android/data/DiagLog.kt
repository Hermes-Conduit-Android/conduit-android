package app.conduit.android.data

import android.content.Context
import android.os.Build
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One explicit, already-redacted app event kept for Settings > Diagnostics. */
data class DiagEntry(val at: Long, val tag: String, val message: String)

/**
 * Ring buffer of explicit, redacted app events (Settings > Diagnostics).
 * An allow-list of events, never a mirror of Logcat: every message goes
 * through [redact] before it is stored.
 */
object DiagLog {
    const val CAPACITY = 500

    private val buffer = ArrayDeque<DiagEntry>()
    private val _entries = MutableStateFlow<List<DiagEntry>>(emptyList())
    val entries: StateFlow<List<DiagEntry>> = _entries.asStateFlow()

    private val isoTime: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    private val URL_CREDENTIALS = Regex("""([A-Za-z][A-Za-z0-9+.-]*://)[^/\s@]+:[^/\s@]+@""")
    private val URL_QUERY = Regex("""([A-Za-z][A-Za-z0-9+.-]*://[^\s?#]+)\?[^\s#]*""")
    private val AUTH_HEADER = Regex("""(?i)\b(authorization\s*:\s*(?:bearer\s+)?)\S+""")
    private val BEARER = Regex("""(?i)\b(bearer\s+)\S+""")
    private val SECRET_VALUE = Regex("""(?i)\b(token|password|secret)(\s*=\s*)\S+""")
    private val BASE64_RUN = Regex("""[A-Za-z0-9_-]{100,}""")

    fun record(tag: String, message: String) {
        synchronized(buffer) {
            buffer.addLast(DiagEntry(System.currentTimeMillis(), tag, redact(message)))
            while (buffer.size > CAPACITY) buffer.removeFirst()
            _entries.value = buffer.toList()
        }
    }

    fun record(tag: String, throwable: Throwable) {
        record(tag, throwable.stackTraceToString())
    }

    fun markRunning(running: Boolean) {
        record("turn", "host running=$running")
    }

    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    /** Header (app build, device, locale) and one line per recorded event. */
    fun snapshotText(context: Context): String {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        @Suppress("DEPRECATION")
        val versionCode = info?.let { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode else it.versionCode.toLong() }
        val header = buildString {
            appendLine("Hermes Conduit diagnostics")
            appendLine("version ${info?.versionName.orEmpty()} (${versionCode ?: 0L})")
            appendLine("android SDK ${Build.VERSION.SDK_INT}")
            appendLine("device ${Build.MODEL}")
            appendLine("locale ${Locale.getDefault().toLanguageTag()}")
        }
        val events = synchronized(buffer) { buffer.toList() }
        if (events.isEmpty()) return header
        return header + "\n" + events.joinToString("\n") { entry ->
            val time = isoTime.format(Instant.ofEpochMilli(entry.at).atZone(ZoneId.systemDefault()))
            "$time ${entry.tag}: ${entry.message}"
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun installCrashHandler(base: Context) = installCrashHandler()

    /** Installs the handler over the current default one, recording before delegating. */
    internal fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            record("crash", throwable)
            if (previous != null) previous.uncaughtException(thread, throwable) else throw throwable
        }
    }

    /** Removes credentials, query strings, secret values and long base64 runs. */
    fun redact(text: String): String {
        var out = URL_CREDENTIALS.replace(text) { it.groupValues[1] }
        out = URL_QUERY.replace(out) { it.groupValues[1] }
        out = AUTH_HEADER.replace(out) { it.groupValues[1] + "[redacted]" }
        out = BEARER.replace(out) { it.groupValues[1] + "[redacted]" }
        out = SECRET_VALUE.replace(out) { it.groupValues[1] + it.groupValues[2] + "[redacted]" }
        return BASE64_RUN.replace(out) { "[redacted ${it.value.length} chars]" }
    }
}

/** Coarse size bucket for a staged attachment, never its name or bytes. */
internal fun attachmentSizeClass(bytes: Long?): String = when {
    bytes == null -> "unknown"
    bytes < 1024L * 1024L -> "<1MB"
    bytes < 8L * 1024L * 1024L -> "<8MB"
    else -> ">=8MB"
}
