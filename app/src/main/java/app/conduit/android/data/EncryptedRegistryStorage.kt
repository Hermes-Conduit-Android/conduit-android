package app.conduit.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * The saved dashboards' JSON (with each one's sign-in) in its own
 * EncryptedSharedPreferences file: nothing readable on disk, like
 * [EncryptedCredentialStore]. The extra headers
 * ([app.conduit.android.net.CustomHeaderStore]) are a second [fileName].
 */
class EncryptedRegistryStorage(context: Context, fileName: String = "conduit_dashboards") : RegistryStorage {
    private val prefs: SharedPreferences = openOrReset(
        open = {
            EncryptedSharedPreferences.create(
                context,
                fileName,
                MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            ).also { it.all }
        },
        reset = { context.deleteSharedPreferences(fileName) },
    )

    override fun read(): String? = prefs.getString(KEY, null)

    override fun write(json: String) {
        prefs.edit().putString(KEY, json).apply()
    }

    private companion object {
        const val KEY = "registry"
    }
}
