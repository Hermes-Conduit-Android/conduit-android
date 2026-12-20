package app.conduit.android.location

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Location and health state in one encrypted preferences file: the saved places'
 * coordinates, the agreed keys and the sync state stay unreadable on disk, like the
 * sign-ins ([app.conduit.android.data.EncryptedRegistryStorage]). Nothing here is
 * backed up (the manifest turns backup off).
 */
class SharingStorage internal constructor(private val name: String, prefsOverride: SharedPreferences?, context: Context?) {
    constructor(context: Context, name: String = NAME) : this(name, null, context)
    private val prefs: SharedPreferences = prefsOverride ?: open(requireNotNull(context))

    fun get(key: String): String? = prefs.getString(key, null)
    fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    fun putSync(key: String, value: String): Boolean = prefs.edit().putString(key, value).commit()
    fun putAllSync(values: Map<String, String>): Boolean = prefs.edit().apply {
        values.forEach { (k, v) -> putString(k, v) }
    }.commit()
    fun remove(key: String) { prefs.edit().remove(key).apply() }
    fun removeSync(key: String): Boolean = prefs.edit().remove(key).commit()

    fun getJson(key: String): JsonElement? = get(key)?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
    fun putJson(key: String, value: JsonElement) = put(key, value.toString())

    private fun open(context: Context): SharedPreferences {
        fun create() = EncryptedSharedPreferences.create(
            context,
            name,
            MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        ).also { it.all }
        return try {
            create()
        } catch (e: Exception) {
            // A keystore that lost its key can't open the file: start it over (the host agrees a new key).
            context.deleteSharedPreferences(name)
            create()
        }
    }

    companion object {
        private const val NAME = "conduit_sharing"
    }
}

/** An agreed key kept in [SharingStorage] under [slot] (`location.key` or `health.key`). */
class StoredSealedKey(private val storage: SharingStorage, private val slot: String) : SealedKeyStore {
    override fun load(): SealingScheme.SessionKey? {
        val obj = storage.getJson(slot) as? JsonObject ?: return null
        val kid = obj.string("kid") ?: return null
        val key = obj.string("key")?.let(::decode) ?: return null
        val device = obj.string("deviceId") ?: return null
        val extras = (obj["extras"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let(::decode)?.let { k to it } }?.toMap().orEmpty()
        return SealingScheme.SessionKey(kid, key, device, extras)
    }

    override fun save(key: SealingScheme.SessionKey): Boolean = try {
        storage.putJson(
            slot,
            JsonObject(
                mapOf(
                    "kid" to JsonPrimitive(key.kid),
                    "key" to JsonPrimitive(encode(key.key)),
                    "deviceId" to JsonPrimitive(key.deviceId),
                    "extras" to JsonObject(key.extras.mapValues { JsonPrimitive(encode(it.value)) }),
                ),
            ),
        )
        true
    } catch (e: Exception) {
        false
    }

    override fun clear() = storage.remove(slot)

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(text: String): ByteArray? = runCatching { Base64.decode(text, Base64.NO_WRAP) }.getOrNull()
}
