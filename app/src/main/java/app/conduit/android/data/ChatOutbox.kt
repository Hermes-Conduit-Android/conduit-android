package app.conduit.android.data

import android.content.Context
import app.conduit.android.location.SharingStorage
import java.io.File
import kotlinx.serialization.Serializable

/** Persistence backend for the encrypted chat outbox (EncryptedSharedPreferences on Android; map in tests). */
interface OutboxStorage {
    fun get(key: String): String?
    fun putSync(key: String, value: String): Boolean
    fun putAllSync(values: Map<String, String>): Boolean = values.all { (k, v) -> putSync(k, v) }
    fun removeSync(key: String): Boolean
}

/** File-backed outbox storage for legacy callers and file-based unit tests. */
internal class FileOutboxStorage(private val file: File) : OutboxStorage {
    override fun get(key: String): String? =
        if (key == app.conduit.android.ui.HeldSends.STORAGE_KEY && file.exists()) runCatching { file.readText() }.getOrNull() else null
    override fun putSync(key: String, value: String): Boolean =
        if (key == app.conduit.android.ui.HeldSends.STORAGE_KEY) runCatching { ChatCache.writeAtomically(file, value) }.getOrDefault(false) else true
    override fun removeSync(key: String): Boolean =
        if (key == app.conduit.android.ui.HeldSends.STORAGE_KEY) runCatching { !file.exists() || file.delete() }.getOrDefault(false) else true
}

/** Encrypted preferences file for the chat outbox; recovers cleanly on keystore loss. */
class AndroidOutboxStorage(context: Context, name: String = PREFS_NAME) : OutboxStorage {
    private val prefs by lazy { SharingStorage(context.applicationContext, name) }
    override fun get(key: String): String? = prefs.get(key)
    override fun putSync(key: String, value: String): Boolean = prefs.putSync(key, value)
    override fun putAllSync(values: Map<String, String>): Boolean = prefs.putAllSync(values)
    override fun removeSync(key: String): Boolean = prefs.removeSync(key)

    companion object {
        const val PREFS_NAME = "conduit_chat_outbox"

        /** Calls waiting to be saved, and which chats have calls. */
        const val VOICE_CALLS_PREFS_NAME = "conduit_voice_calls"
    }
}

/** Lifecycle state of a persisted outbox entry. */
@Serializable
enum class OutboxStatus { Pending, Sending, Failed }

/** Normalizes a dashboard base URL for scope comparisons; blank means signed out. */
fun normalizeDashboardScope(url: String?): String =
    url?.trim()?.trimEnd('/')?.lowercase().orEmpty()

/** Normalizes a profile name for outbox matching; blank/null maps to `"default"`. */
fun normalizeProfileScope(profile: String?): String =
    profile?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "default"
