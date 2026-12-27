package app.conduit.android.data

import android.app.Application
import app.conduit.android.FakeAesSpi
import app.conduit.android.FakeKeyStoreSpi
import java.io.File
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The saved chats' key: wrapped by the Keystore on disk, the same after a restart, and gone when forgotten. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeystoreChatKeyTest {
    @get:Rule val folder = TemporaryFolder()
    private val file by lazy { File(folder.root, KeystoreChatKey.FILE_NAME) }
    private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Before fun addKeystore() {
        removeKeystore()
        Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "Keys in memory") {
            init { put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name); put("KeyGenerator.AES", FakeAesSpi::class.java.name) }
        })
    }

    @Test
    fun `the key is the same after a restart and never on disk as it is`() {
        val key = KeystoreChatKey(file).get()!!.encoded
        assertEquals(32, key.size)
        assertArrayEquals(key, KeystoreChatKey(file).get()!!.encoded)
        assertFalse(String(key, Charsets.ISO_8859_1) in file.readText(Charsets.ISO_8859_1))
    }

    @Test
    fun `a keystore that doesn't answer keeps the old key for later`() {
        val key = KeystoreChatKey(file).get()!!.encoded
        val wrapped = file.readBytes()
        removeKeystore()
        assertNull(KeystoreChatKey(file).get())
        assertArrayEquals(wrapped, file.readBytes())
        addKeystore()
        assertArrayEquals(key, KeystoreChatKey(file).get()!!.encoded)
    }

    @Test
    fun `a key the keystore lost is replaced, so chats can be saved again`() {
        val key = KeystoreChatKey(file).get()!!.encoded
        keystore().deleteEntry("conduit_chat_cache")
        val next = KeystoreChatKey(file).get()
        assertNotNull(next)
        assertFalse(key.contentEquals(next!!.encoded))
        assertArrayEquals(next.encoded, KeystoreChatKey(file).get()!!.encoded)
    }

    @Test
    fun `forgetting it leaves nothing behind`() {
        val chatKey = KeystoreChatKey(file)
        val key = chatKey.get()!!.encoded
        chatKey.forget()
        assertFalse(file.exists())
        assertFalse(keystore().containsAlias("conduit_chat_cache"))
        assertFalse(key.contentEquals(chatKey.get()!!.encoded))
    }

    companion object {
        @JvmStatic @BeforeClass @AfterClass fun removeKeystore() { Security.removeProvider("AndroidKeyStore") }
    }
}
