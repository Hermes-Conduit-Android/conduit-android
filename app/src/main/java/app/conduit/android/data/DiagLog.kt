package app.conduit.android.data

import android.content.Context
import android.os.Build
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One explicit, already-redacted app event kept for Settings > Diagnostics. */
data class DiagEntry(val at: Long, val tag: String, val message: String)

/** Host-turn read-outs for the active (or most recently opened) chat. */
data class DiagChatStatus(val hostRunning: Boolean? = null, val lastHostEventAt: Long? = null)

/**
 * Ring buffer of explicit, redacted app events (Settings > Diagnostics).
 * An allow-list of events, never a mirror of Logcat: every message goes
 * through [redact] before it is stored.
 */
object DiagLog {
    const val CAPACITY = 500
    private const val MAX_CRASH_CHARS = 16_384

    private val buffer = ArrayDeque<DiagEntry>()
    private val _entries = MutableStateFlow<List<DiagEntry>>(emptyList())
    val entries: StateFlow<List<DiagEntry>> = _entries.asStateFlow()

    private val _chatStatus = MutableStateFlow(DiagChatStatus())
    val chatStatus: StateFlow<DiagChatStatus> = _chatStatus.asStateFlow()

    private var chatOwner: Any? = null
    private val handlingCrash = AtomicBoolean(false)

    @Volatile internal var crashFile: File? = null

    private val isoTime: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    private val URL_CREDENTIALS = Regex("""(?<![A-Za-z0-9+./-])([A-Za-z][A-Za-z0-9+.-]{0,31}+://)[^/\s@?#]++@""")
    private val URL_QUERY = Regex("""(?<![A-Za-z0-9+./-])([A-Za-z][A-Za-z0-9+.-]{0,31}+://[^\s?#]++)[?#][^\s]*+""")
    private val AUTH_HEADER = Regex("""(?i)\b(authorization\s*:\s*(?:(?:bearer|basic|token)\s+)?)\S+""")
    private val BEARER = Regex("""(?i)\b(bearer\s+)\S+""")
    private val SECRET_VALUE = Regex("""(?i)(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]{0,32}(?:token|password|secret|api[_-]?key)["']?\s*+[:=]\s*+["']?)[^\s,"'&;}\])]++""")
    private val DATA_URI_BASE64 = Regex("""(?i)(data:[^;,\s]{0,64}+(?:;(?!base64,)[^;,\s]{1,64}+){0,4}+;base64,)[A-Za-z0-9+/=_-]++""")
    private val JWT = Regex("""eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}""")
    private val BASE64_RUN = Regex("""[A-Za-z0-9+/=_-]{100,}""")

    fun record(tag: String, message: String) {
        val entry = DiagEntry(System.currentTimeMillis(), tag, redact(message))
        synchronized(buffer) { appendLocked(entry) }
    }

    fun record(tag: String, throwable: Throwable) = record(tag, throwable.stackTraceToString())

    /** Resets per-chat read-outs when a different chat opens, or on sign-out/dashboard switch. */
    fun beginChat(owner: Any? = null) = synchronized(buffer) {
        chatOwner = owner
        _chatStatus.value = DiagChatStatus()
    }

    /** Restores a returning chat as the active owner of the Diagnostics read-outs. */
    fun restoreChat(owner: Any, hostRunning: Boolean?, lastHostEventAt: Long?) = synchronized(buffer) {
        chatOwner = owner
        _chatStatus.value = DiagChatStatus(hostRunning = hostRunning, lastHostEventAt = lastHostEventAt)
    }

    /** Updates the host's reported running flag and logs state changes. */
    fun markRunning(running: Boolean, owner: Any? = null) = synchronized(buffer) {
        if (owner != null && chatOwner !== owner) return@synchronized
        if (_chatStatus.value.hostRunning == running) return@synchronized
        _chatStatus.value = _chatStatus.value.copy(hostRunning = running)
        appendLocked(DiagEntry(System.currentTimeMillis(), "turn", "host running=$running"))
    }

    /** Notes when the host last sent a stream event for the active chat, without filling the ring. */
    fun noteHostEvent(at: Long = System.currentTimeMillis(), owner: Any? = null) = synchronized(buffer) {
        if (owner != null && chatOwner !== owner) return@synchronized
        _chatStatus.value = _chatStatus.value.copy(lastHostEventAt = at)
    }

    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _entries.value = emptyList()
            chatOwner = null
            _chatStatus.value = DiagChatStatus()
        }
        runCatching { crashFile?.delete() }
    }

    /** Header (app build, device, locale, open-chat read-outs) and one line per recorded event. */
    fun snapshotText(context: Context): String {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        @Suppress("DEPRECATION")
        val versionCode = info?.let { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode else it.versionCode.toLong() }
        val appHeader = buildString {
            appendLine("Hermes Conduit diagnostics")
            appendLine("version ${info?.versionName.orEmpty()} (${versionCode ?: 0L})")
            appendLine("android SDK ${Build.VERSION.SDK_INT}")
            appendLine("device ${Build.MODEL}")
            appendLine("locale ${Locale.getDefault().toLanguageTag()}")
        }
        return formatSnapshot(appHeader)
    }

    internal fun formatSnapshot(appHeader: String, now: Long = System.currentTimeMillis()): String {
        val (status, events) = synchronized(buffer) { _chatStatus.value to buffer.toList() }
        val running = when (status.hostRunning) { true -> "yes"; false -> "no"; null -> "unknown" }
        val lastEvent = status.lastHostEventAt?.let { "${((now - it).coerceAtLeast(0L) / 1000L)}s ago" } ?: "none"
        val header = "${appHeader}host running: $running\nlast host event: $lastEvent\n"
        if (events.isEmpty()) return header
        return header + "\n" + events.joinToString("\n") { entry ->
            val time = isoTime.format(Instant.ofEpochMilli(entry.at).atZone(ZoneId.systemDefault()))
            "$time ${entry.tag}: ${entry.message}"
        }
    }

    fun installCrashHandler(base: Context) =
        installCrashHandler(File(base.filesDir, "diagnostics/last-crash.log"))

    /**
     * Loads any persisted crash from the previous run, then installs the handler
     * over the current default one so fatal crashes persist before delegating.
     */
    internal fun installCrashHandler(crashStore: File? = null) {
        crashFile = crashStore
        loadPersistedCrash(crashStore)
        val current = Thread.getDefaultUncaughtExceptionHandler()
        val previous = if (current is CrashHandler) current.previous else current
        Thread.setDefaultUncaughtExceptionHandler(CrashHandler(previous))
    }

    private class CrashHandler(val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            if (handlingCrash.compareAndSet(false, true)) {
                try {
                    val bounded = throwable.stackTraceToString().take(MAX_CRASH_CHARS * 2)
                    val entry = DiagEntry(System.currentTimeMillis(), "crash", redact(bounded).take(MAX_CRASH_CHARS))
                    synchronized(buffer) { appendLocked(entry) }
                    crashFile?.let { file ->
                        file.parentFile?.mkdirs()
                        file.writeText("${entry.at}\n${entry.message}")
                    }
                } catch (_: Throwable) {
                    // Never block the previous handler from terminating the crashed process.
                } finally {
                    handlingCrash.set(false)
                }
            }
            if (previous != null) previous.uncaughtException(thread, throwable) else throw throwable
        }
    }

    private fun appendLocked(entry: DiagEntry) {
        buffer.addLast(entry)
        while (buffer.size > CAPACITY) buffer.removeFirst()
        _entries.value = buffer.toList()
    }

    private fun loadPersistedCrash(file: File?) {
        if (file == null || !file.isFile) return
        val raw = runCatching {
            file.bufferedReader().use { reader ->
                val buf = CharArray(MAX_CRASH_CHARS + 64)
                val n = reader.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val parts = raw.split('\n', limit = 2)
        val at = parts[0].trim().toLongOrNull()
        val body = (if (at != null) parts.getOrElse(1) { "" } else raw).takeIf { it.isNotBlank() } ?: return
        val entry = DiagEntry(at ?: file.lastModified(), "crash", redact(body).take(MAX_CRASH_CHARS))
        synchronized(buffer) { if (buffer.none { it == entry }) appendLocked(entry) }
    }

    /** Removes credentials, query strings, secret values, JWTs and long base64 runs. */
    fun redact(text: String): String {
        var out = URL_CREDENTIALS.replace(text) { it.groupValues[1] }
        out = URL_QUERY.replace(out) { it.groupValues[1] }
        out = AUTH_HEADER.replace(out) { it.groupValues[1] + "[redacted]" }
        out = BEARER.replace(out) { it.groupValues[1] + "[redacted]" }
        out = SECRET_VALUE.replace(out) { it.groupValues[1] + "[redacted]" }
        out = DATA_URI_BASE64.replace(out) { it.groupValues[1] + "[redacted]" }
        out = JWT.replace(out, "[redacted jwt]")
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
