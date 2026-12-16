package app.conduit.android.push

import android.app.Application
import android.content.Context
import com.google.firebase.FirebaseApp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [FirebaseMessagingToken.isAvailable] is a pure predicate over the
 * baked-in config and the stored runtime config: resolving the
 * transport asks it on construction paths (even with notifications off
 * or the transport set to DIRECT), so it must not initialize Firebase
 * the way asking for a token does. The first three tests pass
 * `bakedConfigProvider = { null }` so they are deterministic even when a
 * local `app/google-services.json` exists on disk. Values are synthetic
 * fakes, as in [FirebaseRuntimeConfigTest].
 *
 * `@Config(sdk = [35], application = Application::class)` as in
 * [FirebaseRuntimeOptionsTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirebaseMessagingTokenTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val bakedFakeConfig = FirebaseRuntimeConfig(
        apiKey = "fake-baked-api-key",
        projectId = "fake-baked-project",
        gcmSenderId = "111111111111",
        applicationId = "1:111111111111:android:fakebaked012345",
    )

    private val fakeConfig = FirebaseRuntimeConfig(
        apiKey = "fake-api-key-for-tests",
        projectId = "fake-project-12345",
        gcmSenderId = "123456789012",
        applicationId = "1:123456789012:android:fakeapp0123456789",
        storageBucket = "fake-project-12345.appspot.com",
    )

    @Test
    fun `isAvailable follows the stored config without initializing Firebase`() {
        val token = FirebaseMessagingToken(
            context = context,
            bakedConfigProvider = { null },
            runtimeConfigProvider = { fakeConfig },
        )

        assertFalse(token.hasBakedConfig())
        assertTrue(token.isAvailable())
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }

    @Test
    fun `isAvailable is false with no stored config and no baked-in app`() {
        val token = FirebaseMessagingToken(
            context = context,
            bakedConfigProvider = { null },
            runtimeConfigProvider = { null },
        )

        assertFalse(token.hasBakedConfig())
        assertFalse(token.isAvailable())
    }

    @Test
    fun `isAvailable treats a throwing config provider as no config`() {
        val token = FirebaseMessagingToken(
            context = context,
            bakedConfigProvider = { null },
            runtimeConfigProvider = { throw RuntimeException("store unavailable") },
        )

        assertFalse(token.isAvailable())
    }

    @Test
    fun `hasBakedConfig and isAvailable are true for a valid baked config without initializing Firebase`() {
        val token = FirebaseMessagingToken(
            context = context,
            bakedConfigProvider = { bakedFakeConfig },
            runtimeConfigProvider = { null },
        )

        assertTrue(token.hasBakedConfig())
        assertTrue(token.isAvailable())
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }
}
