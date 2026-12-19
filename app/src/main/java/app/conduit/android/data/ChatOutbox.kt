package app.conduit.android.data

import android.content.Context
import app.conduit.android.location.SharingStorage
import java.io.File
import kotlinx.serialization.Serializable

/** Persistence backend for the encrypted chat outbox (EncryptedSharedPreferences on Android; map in tests). */
interface OutboxStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** File-backed outbox storage for legacy callers and file-based unit tests. */
internal class FileOutboxStorage(private val file: File) : OutboxStorage {
    override fun get(key: String): String? = if (file.exists()) runCatching { file.readText() }.getOrNull() else null
    override fun put(key: String, value: String) { ChatCache.writeAtomically(file, value) }
    override fun remove(key: String) { runCatching { file.delete() } }
}

/** Encrypted preferences file for the chat outbox; recovers cleanly on keystore loss. */
class AndroidOutboxStorage(context: Context) : OutboxStorage {
    private val prefs by lazy { SharingStorage(context.applicationContext, PREFS_NAME) }
    override fun get(key: String): String? = prefs.get(key)
    override fun put(key: String, value: String) = prefs.put(key, value)
    override fun remove(key: String) = prefs.remove(key)

    companion object {
        const val PREFS_NAME = "conduit_chat_outbox"
    }
}

/** Lifecycle state of a persisted outbox entry. */
@Serializable
enum class OutboxStatus { Pending, Sending, Failed }

/** Normalizes a dashboard base URL for scope comparisons; blank means signed out. */
fun normalizeDashboardScope(url: String?): String =
    url?.trim()?.trimEnd('/')?.lowercase().orEmpty()
