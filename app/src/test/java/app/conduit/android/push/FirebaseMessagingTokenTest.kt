package app.conduit.android.push

import android.app.Application
import android.content.Context
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [FirebaseMessagingToken.isAvailable] is a pure predicate over the
 * baked-in config and the stored runtime config: resolving the
 * transport asks it on construction paths (even with notifications off
 * or the transport set to DIRECT), so it must not initialize Firebase
 * the way asking for a token does. Without a baked-in config (no
 * `google-services.json`), availability follows the stored config
 * alone. Values are synthetic fakes, as in [FirebaseRuntimeConfigTest].
 *
 * `@Config(sdk = [35], application = Application::class)` as in
 * [FirebaseRuntimeOptionsTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirebaseMessagingTokenTest {

    private val context: Context
        get() = contextWithBakedFirebase(null)

    private val fakeConfig = FirebaseRuntimeConfig(
        apiKey = "fake-api-key-for-tests",
        projectId = "fake-project-12345",
        gcmSenderId = "123456789012",
        applicationId = "1:123456789012:android:fakeapp0123456789",
        storageBucket = "fake-project-12345.appspot.com",
    )

    @Test
    fun `isAvailable follows the stored config without initializing Firebase`() {
        val token = FirebaseMessagingToken(context) { fakeConfig }

        assertTrue(token.isAvailable())
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }

    @Test
    fun `isAvailable is false with no stored config and no baked-in app`() {
        val token = FirebaseMessagingToken(context) { null }

        assertFalse(token.isAvailable())
    }

    @Test
    fun `isAvailable follows a baked-in config without initializing Firebase`() {
        val token = FirebaseMessagingToken(contextWithBakedFirebase(fakeConfig)) { null }

        assertTrue(token.isAvailable())
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }

    @Test
    fun `isAvailable treats a throwing config provider as no config`() {
        val token = FirebaseMessagingToken(context) { throw RuntimeException("store unavailable") }

        assertFalse(token.isAvailable())
    }

    @Test
    fun `unreadable stored settings fail the token instead of using the baked-in config`() {
        val unreadable = RuntimeException("store unavailable")
        val token = FirebaseMessagingToken(contextWithBakedFirebase(fakeConfig)) { throw unreadable }

        val error = assertThrows(PushException::class.java) { runBlocking { token.token() } }

        assertSame(unreadable, error.cause)
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }
}
