package app.conduit.android.push

import android.app.Application
import app.conduit.android.FakeAesSpi
import app.conduit.android.FakeKeyStoreSpi
import java.security.Provider
import java.security.Security
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EncryptedPushStoreTest {

    /** Four cursors a bot: replies, waits, calls and feeds. A lost one skips what came while the app was closed. */
    @Test
    fun `every bot of a large roster keeps its cursors and names after a restart`() {
        val bots = (1..200).map { "bot-$it" }
        val cursors = bots.flatMap { bot -> listOf("", "wait:", "ring:", "feeds:").map { "$it$bot" } }.associateWith { 100.0 }
        val names = bots.associateWith { "Name of $it" }
        EncryptedPushStore(RuntimeEnvironment.getApplication()).apply {
            directReplyCursors = cursors
            directKnownProfiles = bots
            directProfileNames = names
        }

        val restarted = EncryptedPushStore(RuntimeEnvironment.getApplication())
        assertEquals(cursors, restarted.directReplyCursors)
        assertEquals(bots, restarted.directKnownProfiles)
        assertEquals(names, restarted.directProfileNames)
    }

    companion object {
        @JvmStatic @BeforeClass fun addKeystore() {
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "Keys in memory") {
                init { put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name); put("KeyGenerator.AES", FakeAesSpi::class.java.name) }
            })
        }
        @JvmStatic @AfterClass fun removeKeystore() { Security.removeProvider("AndroidKeyStore") }
    }
}
