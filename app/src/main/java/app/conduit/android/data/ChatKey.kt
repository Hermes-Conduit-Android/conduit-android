package app.conduit.android.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The key the saved chats are sealed with. */
interface ChatKey {
    /** Null while the phone's keystore can't give it: nothing is saved then, rather than saved readable. */
    fun get(): SecretKey?

    /** Drops the key with what it sealed; the next [get] makes a new one. */
    fun forget()
}

/**
 * A random AES-256 key, kept in [file] wrapped by a key that never leaves the Android Keystore. The
 * Keystore's own key would need a call to its service for every chat, which is too slow to search with.
 *
 * It has a Keystore entry of its own: the one the encrypted preferences share is deleted when the
 * saved sign-ins have to start over, and the chats must outlive that.
 */
class KeystoreChatKey(private val file: File) : ChatKey {
    private var key: SecretKey? = null

    @Synchronized
    override fun get(): SecretKey? =
        // Any other failure can be the keystore's for a moment: a new key now would lose every chat.
        key ?: runCatching { kept() ?: made() }.getOrNull()?.also { key = it }

    @Synchronized
    override fun forget() {
        key = null
        file.delete()
        runCatching { keystore().deleteEntry(ALIAS) }
    }

    /** Null when there is none, or none that can ever be opened again. */
    private fun kept(): SecretKey? {
        if (!file.isFile) return null
        val wrapped = file.readBytes()
        if (wrapped.size <= NONCE_BYTES) return null
        val wrapper = keystore().getKey(ALIAS, null) as? SecretKey ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, wrapper, GCMParameterSpec(TAG_BITS, wrapped, 0, NONCE_BYTES))
            SecretKeySpec(cipher.doFinal(wrapped, NONCE_BYTES, wrapped.size - NONCE_BYTES), "AES")
        } catch (e: AEADBadTagException) {
            null
        } catch (e: KeyPermanentlyInvalidatedException) {
            null
        }
    }

    private fun made(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BYTES * 8)
                .build(),
        )
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
        val bytes = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        val wrapped = cipher.iv + cipher.doFinal(bytes)
        // On disk before anything is sealed with it, or a restart would leave chats nothing can open.
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(wrapped)
            out.fd.sync()
        }
        check(temp.renameTo(file))
        return SecretKeySpec(bytes, "AES")
    }

    private fun keystore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    companion object {
        const val FILE_NAME = "chat-cache.key"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "conduit_chat_cache"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
    }
}
