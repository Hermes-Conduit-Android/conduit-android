package app.conduit.android.push

import android.app.Application
import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [FirebaseRuntime.ensureInitialized] owns the default [FirebaseApp]'s
 * lifecycle: a stored runtime config is reused while unchanged, replaced
 * when changed, overrides a baked-in config when set, and falls back to the
 * baked-in config when cleared. Values are synthetic fakes, as in
 * [FirebaseRuntimeConfigTest].
 *
 * No-baked-config tests pass `bakedConfig = null` explicitly so they remain
 * deterministic even when a local `app/google-services.json` is on disk.
 *
 * `@Config(sdk = [35], application = Application::class)` as in
 * [FirebaseRuntimeOptionsTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirebaseRuntimeTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val configA = FirebaseRuntimeConfig(
        apiKey = "fake-api-key-for-tests",
        projectId = "fake-project-12345",
        gcmSenderId = "123456789012",
        applicationId = "1:123456789012:android:fakeapp0123456789",
        storageBucket = "fake-project-12345.appspot.com",
    )

    private val configB = FirebaseRuntimeConfig(
        apiKey = "fake-api-key-for-tests-b",
        projectId = "fake-project-67890",
        gcmSenderId = "987654321098",
        applicationId = "1:987654321098:android:fakeappb012345678",
        storageBucket = "fake-project-67890.appspot.com",
    )

    @Before
    fun setUp() = resetFirebaseState()

    @After
    fun tearDown() = resetFirebaseState()

    private fun resetFirebaseState() {
        FirebaseRuntime.ensureInitialized(context, storedConfig = null, bakedConfig = null)
        FirebaseApp.clearInstancesForTest()
    }

    private fun assertOptionsMatch(config: FirebaseRuntimeConfig, options: FirebaseOptions) {
        val normalized = config.normalized()
        assertEquals(normalized.apiKey, options.apiKey)
        assertEquals(normalized.projectId, options.projectId)
        assertEquals(normalized.gcmSenderId, options.gcmSenderId)
        assertEquals(normalized.applicationId, options.applicationId)
        assertEquals(normalized.storageBucket, options.storageBucket)
    }

    @Test
    fun `the same config re-ensured returns the same app`() {
        val first = FirebaseRuntime.ensureInitialized(context, configA, bakedConfig = null)
        val second = FirebaseRuntime.ensureInitialized(context, configA, bakedConfig = null)

        assertNotNull(first)
        assertSame(first, second)
        assertOptionsMatch(configA, first!!.options)
        assertEquals(1, FirebaseApp.getApps(context).size)
    }

    @Test
    fun `a changed config replaces the runtime app`() {
        val appA = FirebaseRuntime.ensureInitialized(context, configA, bakedConfig = null)
        val appB = FirebaseRuntime.ensureInitialized(context, configB, bakedConfig = null)

        assertNotNull(appA)
        assertNotNull(appB)
        assertNotSame(appA, appB)
        assertOptionsMatch(configB, appB!!.options)
        val apps = FirebaseApp.getApps(context)
        assertEquals(1, apps.size)
        assertEquals(FirebaseApp.DEFAULT_APP_NAME, apps.first().name)
        assertSame(appB, apps.first())
    }

    @Test
    fun `clearing then saving a new config reinitializes from the new config`() {
        val appA = FirebaseRuntime.ensureInitialized(context, configA, bakedConfig = null)

        // Clearing deletes the runtime app and fails closed to null;
        // saving a different config then initializes afresh.
        assertNull(FirebaseRuntime.ensureInitialized(context, null, bakedConfig = null))
        assertTrue(FirebaseApp.getApps(context).isEmpty())

        val appB = FirebaseRuntime.ensureInitialized(context, configB, bakedConfig = null)
        assertNotNull(appB)
        assertNotSame(appA, appB)
        assertOptionsMatch(configB, appB!!.options)
    }

    @Test
    fun `a runtime config overrides a baked-in config and clearing reverts to baked`() {
        val bakedConfig = FirebaseRuntimeConfig(
            apiKey = "baked-api-key-for-tests",
            projectId = "baked-project-11111",
            gcmSenderId = "111111111111",
            applicationId = "1:111111111111:android:bakedapp0123456789",
            storageBucket = "baked-project-11111.appspot.com",
        )

        val baked = FirebaseRuntime.ensureInitialized(context, storedConfig = null, bakedConfig = bakedConfig)
        assertNotNull(baked)
        assertOptionsMatch(bakedConfig, baked!!.options)
        assertSame(baked, FirebaseRuntime.ensureInitialized(context, storedConfig = null, bakedConfig = bakedConfig))

        val overridden = FirebaseRuntime.ensureInitialized(context, storedConfig = configA, bakedConfig = bakedConfig)
        assertNotNull(overridden)
        assertNotSame(baked, overridden)
        assertOptionsMatch(configA, overridden!!.options)
        assertEquals(1, FirebaseApp.getApps(context).size)

        val reverted = FirebaseRuntime.ensureInitialized(context, storedConfig = null, bakedConfig = bakedConfig)
        assertNotNull(reverted)
        assertNotSame(overridden, reverted)
        assertOptionsMatch(bakedConfig, reverted!!.options)
        assertEquals(1, FirebaseApp.getApps(context).size)
    }

    @Test
    fun `an externally initialized default app is deleted when no effective config exists`() {
        FirebaseApp.initializeApp(context.applicationContext, configA.toFirebaseOptions())
        assertEquals(1, FirebaseApp.getApps(context).size)

        assertNull(FirebaseRuntime.ensureInitialized(context, storedConfig = null, bakedConfig = null))
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }
}
