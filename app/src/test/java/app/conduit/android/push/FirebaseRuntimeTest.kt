package app.conduit.android.push

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.Resources
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.provider.FirebaseInitProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * This app's context in a build with [baked] as its `google-services.json`
 * (the string resources the google-services plugin writes), or with none,
 * whatever this checkout was really built with.
 */
@Suppress("DEPRECATION")
internal fun contextWithBakedFirebase(baked: FirebaseRuntimeConfig?): Context {
    val app = RuntimeEnvironment.getApplication()
    val strings = baked?.run {
        listOf(
            "google_app_id" to applicationId,
            "google_api_key" to apiKey,
            "gcm_defaultSenderId" to gcmSenderId,
            "project_id" to projectId,
            "google_storage_bucket" to storageBucket.orEmpty(),
        )
    }.orEmpty()
    val resources = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
        override fun getIdentifier(name: String, defType: String?, defPackage: String?): Int =
            strings.indexOfFirst { it.first == name } + 1

        override fun getString(id: Int): String = strings[id - 1].second
    }
    return object : ContextWrapper(app) {
        override fun getResources(): Resources = resources
    }
}

/**
 * [FirebaseRuntime.ensureInitialized] owns the default [FirebaseApp]'s
 * lifecycle: an app is reused while the config it runs on is unchanged and
 * replaced when it changes, and a stored config wins over a baked-in one.
 * Values are synthetic fakes, as in [FirebaseRuntimeConfigTest].
 *
 * Each test clears the Firebase registry to start from a fresh-process
 * state even when Robolectric reuses this sandbox across test classes.
 *
 * `@Config(sdk = [35], application = Application::class)` as in
 * [FirebaseRuntimeOptionsTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FirebaseRuntimeTest {

    private val context: Context
        get() = contextWithBakedFirebase(null)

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

    private fun resetFirebaseState() = FirebaseApp.clearInstancesForTest()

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
    fun `a stored config wins over a baked-in one and clearing it goes back`() {
        val bakedConfig = FirebaseRuntimeConfig(
            apiKey = "baked-api-key-for-tests",
            projectId = "baked-project-11111",
            gcmSenderId = "111111111111",
            applicationId = "1:111111111111:android:bakedapp0123456789",
            storageBucket = "baked-project-11111.appspot.com",
        )
        val context = contextWithBakedFirebase(bakedConfig)

        val baked = FirebaseRuntime.ensureInitialized(context, null)
        assertOptionsMatch(bakedConfig, baked!!.options)
        assertSame(baked, FirebaseRuntime.ensureInitialized(context, null))

        val own = FirebaseRuntime.ensureInitialized(context, configA)
        assertOptionsMatch(configA, own!!.options)
        assertSame(own, FirebaseApp.getApps(context).single())

        // A config that could never work is no reason to lose the baked one.
        for (stored in listOf(null, configA.copy(apiKey = ""))) {
            assertOptionsMatch(bakedConfig, FirebaseRuntime.ensureInitialized(context, stored)!!.options)
            assertEquals(1, FirebaseApp.getApps(context).size)
        }
    }

    @Test
    fun `Firebase does not start from the baked-in config by itself`() {
        // FirebaseInitProvider would run before the stored config is read.
        val providers = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS).providers.orEmpty().map { it.name }
        assertTrue(providers.isNotEmpty())
        assertFalse(FirebaseInitProvider::class.java.name in providers)
    }
}
