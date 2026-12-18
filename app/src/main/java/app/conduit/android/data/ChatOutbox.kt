package app.conduit.android.data

import android.content.Context
import app.conduit.android.location.SharingStorage
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.io.File
import kotlinx.serialization.Serializable

/** Persistence backend for the encrypted chat outbox (EncryptedSharedPreferences on Android; map in tests). */
interface OutboxStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** In-memory outbox storage for JVM unit tests. */
class InMemoryOutboxStorage : OutboxStorage {
    private val values = mutableMapOf<String, String>()
    @Synchronized override fun get(key: String): String? = values[key]
    @Synchronized override fun put(key: String, value: String) { values[key] = value }
    @Synchronized override fun remove(key: String) { values.remove(key) }
}

/** File-backed outbox storage retained for legacy callers and file-based unit tests. */
internal class FileOutboxStorage(private val file: File) : OutboxStorage {
    override fun get(key: String): String? = if (file.exists()) runCatching { file.readText() }.getOrNull() else null
    override fun put(key: String, value: String) { ChatCache.writeAtomically(file, value) }
    override fun remove(key: String) { runCatching { file.delete() } }
}

/** Encrypted preferences file for the chat outbox; recovers cleanly on keystore loss. */
class AndroidOutboxStorage(context: Context) : OutboxStorage {
    private val appContext = context.applicationContext
    private val prefs by lazy { SharingStorage(appContext, PREFS_NAME) }
    override fun get(key: String): String? = prefs.get(key)
    override fun put(key: String, value: String) = prefs.put(key, value)
    override fun remove(key: String) = prefs.remove(key)

    companion object {
        const val PREFS_NAME = "conduit_chat_outbox"
    }
}

/** Lifecycle state of a persisted outbox entry. */
@Serializable
enum class OutboxStatus {
    Pending,
    Sending,
    Failed,
}

/** Normalizes a dashboard base URL for scope comparisons; blank means signed out. */
fun normalizeDashboardScope(url: String?): String =
    url?.trim()?.trimEnd('/')?.lowercase().orEmpty()

/**
 * Matches held message texts against resumed user rows in order, counting
 * repeats so each stored row reconciles at most one held entry.
 */
fun <T> matchArrivedMessages(
    items: List<T>,
    messages: List<ChatMessage>,
    textOf: (T) -> String,
): List<T> {
    if (items.isEmpty()) return emptyList()
    val counts = mutableMapOf<String, Int>()
    messages.filter { it.role == Role.User }.forEach { message ->
        val text = message.text.trim()
        counts[text] = (counts[text] ?: 0) + 1
    }
    val arrived = mutableListOf<T>()
    items.forEach { item ->
        val text = textOf(item).trim()
        val left = counts[text] ?: 0
        if (left > 0) {
            counts[text] = left - 1
            arrived += item
        }
    }
    return arrived
}

object ChatOutboxConstants {
    const val STORAGE_KEY = "entries"
    const val LEGACY_FILE_NAME = "held-sends.json"
    const val MAX_ENTRIES = 200
    const val MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
}
