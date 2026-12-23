package app.conduit.android.phone

import android.app.Application
import android.security.keystore.KeyGenParameterSpec
import app.conduit.android.location.LocationBinding
import app.conduit.android.push.DashboardRequest
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Phone sync talks only to the dashboard it was turned on for, whichever one is signed in when a request goes out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PhoneSyncBindingTest {
    private val home = LocationBinding("dash-1", "default", "home.local")
    private val hosts = mapOf("dash-1" to FakePhoneHost(), "dash-2" to FakePhoneHost())
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var signedIn = "dash-1"

    /** The user switches to the other dashboard right after this request. */
    private var switchAfter: String? = null

    private val controller by lazy {
        PhoneSyncController(
            context = RuntimeEnvironment.getApplication(), scope = scope,
            bindHost = { id ->
                if (id != signedIn) null else DashboardRequest { method, path, _, query, body ->
                    calls += "$id ${path.substringAfterLast('/')}"
                    hosts.getValue(id).call.call(method, path, query, body).also {
                        if (switchAfter?.let(path::endsWith) == true) signedIn = "dash-2"
                    }
                }
            },
            destination = { home.copy(dashboardId = signedIn) }, deviceName = "Phone",
        ).apply { engine.savePreferences(PhoneSyncPreferences(destination = home, status = true)) }
    }

    @Before fun setUp() { Security.addProvider(MemoryKeyStoreProvider()) }

    @After fun tearDown() {
        scope.cancel()
        Security.removeProvider(MemoryKeyStoreProvider.NAME)
    }

    private fun assertOtherHostUntouched() = assertEquals(emptyList<String>(), calls.filter { it.startsWith("dash-2") })

    @Test fun `a pass caught by a dashboard switch stops, and goes on once its dashboard is back`() = runBlocking {
        switchAfter = "/key"
        assertEquals(PhoneSyncOutcome.Unfinished, controller.runSync(PhoneSyncReason.MANUAL))
        assertTrue("dash-1 key" in calls)
        controller.runSync(PhoneSyncReason.MANUAL)
        assertOtherHostUntouched()
        assertTrue(hosts.getValue("dash-1").batches.isEmpty())

        switchAfter = null
        signedIn = "dash-1"
        assertEquals(PhoneSyncOutcome.Synced, controller.runSync(PhoneSyncReason.MANUAL))
        assertEquals(1, hosts.getValue("dash-1").batches.size)
    }

    @Test fun `deleting from a host that isn't signed in waits for it`() = runBlocking {
        assertEquals(PhoneSyncOutcome.Synced, controller.runSync(PhoneSyncReason.MANUAL))
        signedIn = "dash-2"
        val turnedOff = CompletableDeferred<Boolean>()
        controller.turnOff(deleteFromHost = true) { turnedOff.complete(it) }
        assertFalse("not deleted yet", turnedOff.await())
        controller.finishPendingDeletions()
        assertOtherHostUntouched()
        assertFalse(hosts.getValue("dash-1").wiped)

        signedIn = "dash-1"
        controller.finishPendingDeletions()
        assertTrue(hosts.getValue("dash-1").wiped)
        assertOtherHostUntouched()
    }
}

/** Android's keystore, which Robolectric doesn't have, as far as `SharingStorage` uses it. */
private class MemoryKeyStoreProvider : Provider(NAME, 1.0, "keys in memory") {
    init {
        stored.clear()
        put("KeyStore.$NAME", Store::class.java.name)
        put("KeyGenerator.AES", Generator::class.java.name)
    }

    class Generator : KeyGeneratorSpi() {
        private lateinit var alias: String
        override fun engineInit(random: SecureRandom?) = Unit
        override fun engineInit(keysize: Int, random: SecureRandom?) = Unit
        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) { alias = (params as KeyGenParameterSpec).keystoreAlias }
        override fun engineGenerateKey(): SecretKey = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES").also { stored[alias] = it }
    }

    class Store : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? = stored[alias]
        override fun engineContainsAlias(alias: String) = alias in stored
        override fun engineIsKeyEntry(alias: String) = alias in stored
        override fun engineDeleteEntry(alias: String) { stored.remove(alias) }
        override fun engineAliases() = Collections.enumeration(stored.keys)
        override fun engineSize() = stored.size
        override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) = Unit
        override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) = Unit
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) { stored[alias] = key }
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCreationDate(alias: String?) = Date()
    }

    companion object {
        const val NAME = "AndroidKeyStore"
        private val stored: MutableMap<String, Key> = ConcurrentHashMap()
    }
}
