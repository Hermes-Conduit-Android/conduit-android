package app.conduit.android.data

import app.conduit.android.net.AuthMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Use biometrics in Settings reaches the saved sign-in at once (the lock and the Agent Dock follow it). */
class ConnectionBiometricTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val store = InMemoryCredentialStore()
    private val conn = Connection(store, OkHttpClient(), scope, delays = { 10L })
    private val guarded = Credentials("https://a.example", AuthMode.Token("t"), requireBiometric = true)

    @After fun tearDown() = scope.cancel()

    @Test fun turningItOffAndOnUpdatesTheSavedSignIn() {
        store.save(guarded)
        conn.updateRequireBiometric(false)
        assertEquals(false, store.load()!!.requireBiometric)
        conn.updateRequireBiometric(true)
        assertEquals(true, store.load()!!.requireBiometric)
    }

    @Test fun otherSavedFieldsAreKept() {
        store.save(guarded.copy(cfClientId = "id", cfClientSecret = "secret"))
        conn.updateRequireBiometric(false)
        val saved = store.load()!!
        assertEquals("https://a.example", saved.baseUrl)
        assertEquals("id", saved.cfClientId)
        assertEquals("secret", saved.cfClientSecret)
    }

    @Test fun withNothingSavedItDoesNothing() {
        conn.updateRequireBiometric(true)
        assertNull(store.load())
    }
}
