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
 * lifecycle: a runtime app is reused while the stored config is unchanged,
 * deleted and replaced when the stored config changes, and a baked-in
 * default app is never replaced. Values are synthetic fakes, as in
 * [FirebaseRuntimeConfigTest].
 *
 * [FirebaseRuntime] keeps process-wide state with no reset seam, so each
 * test clears it by reflection (and the Firebase registry with
 * [FirebaseApp.clearInstancesForTest]) to start from a fresh-process
 * state even when Robolectric reuses this sandbox across test classes.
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
        FirebaseApp.clearInstancesForTest()
        val type = FirebaseRuntime::class.java
        type.getDeclaredField("bakedDefaultPresent").apply { isAccessible = true }
            .set(FirebaseRuntime, null)
        type.getDeclaredField("activeRuntimeConfig").apply { isAccessible = true }
            .set(FirebaseRuntime, null)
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
        val first = FirebaseRuntime.ensureInitialized(context, configA)
        val second = FirebaseRuntime.ensureInitialized(context, configA)

        assertNotNull(first)
        assertSame(first, second)
        assertOptionsMatch(configA, first!!.options)
        assertEquals(1, FirebaseApp.getApps(context).size)
    }

    @Test
    fun `a changed config replaces the runtime app`() {
        val appA = FirebaseRuntime.ensureInitialized(context, configA)
        val appB = FirebaseRuntime.ensureInitialized(context, configB)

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
        val appA = FirebaseRuntime.ensureInitialized(context, configA)

        // Clearing deletes the runtime app and fails closed to null;
        // saving a different config then initializes afresh.
        assertNull(FirebaseRuntime.ensureInitialized(context, null))
        assertTrue(FirebaseApp.getApps(context).isEmpty())

        val appB = FirebaseRuntime.ensureInitialized(context, configB)
        assertNotNull(appB)
        assertNotSame(appA, appB)
        assertOptionsMatch(configB, appB!!.options)
    }

    @Test
    fun `a baked-in default app is never replaced by a runtime config`() {
        val bakedConfig = FirebaseRuntimeConfig(
            apiKey = "baked-api-key-for-tests",
            projectId = "baked-project-11111",
            gcmSenderId = "111111111111",
            applicationId = "1:111111111111:android:bakedapp0123456789",
            storageBucket = "baked-project-11111.appspot.com",
        )
        // Standing in for a google-services.json baked into the build: a
        // default app that exists before FirebaseRuntime ever initializes one.
        val baked = FirebaseApp.initializeApp(
            context.applicationContext,
            bakedConfig.toFirebaseOptions(),
        )

        assertSame(baked, FirebaseRuntime.ensureInitialized(context, configA))
        assertSame(baked, FirebaseRuntime.ensureInitialized(context, null))
        assertOptionsMatch(bakedConfig, baked.options)
    }
}
