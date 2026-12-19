package app.conduit.android.data

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProviderSummaryStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val sample = listOf(
        ProviderCatalog.ProviderSummary(
            id = "openai",
            name = "OpenAI",
            status = "SHARED_KEY",
            keyState = "SHARED",
            savedVars = listOf("OPENAI_API_KEY"),
            heldVars = listOf("HERMES_API_KEY"),
            borrowedOnly = false,
            keysInUse = 2,
            signInsInUse = 1,
            signupUrl = "https://openai.com",
            accountFlow = "DEVICE_CODE",
            accountSignedIn = true,
        ),
    )

    @Before
    fun clearPrefs() {
        context.getSharedPreferences(ProviderSummaryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun saveLoadRoundTrip() {
        ProviderSummaryStore.save(context, "dash-1", "work", sample)
        assertEquals(sample, ProviderSummaryStore.load(context, "dash-1", "work"))
    }

    @Test
    fun dashboardsAreIsolated() {
        val other = listOf(ProviderCatalog.ProviderSummary(id = "anthropic", name = "Anthropic", status = "CONFIGURED"))
        ProviderSummaryStore.save(context, "dash-1", "default", sample)
        ProviderSummaryStore.save(context, "dash-2", "default", other)
        assertEquals(sample, ProviderSummaryStore.load(context, "dash-1", "default"))
        assertEquals(other, ProviderSummaryStore.load(context, "dash-2", "default"))
    }

    @Test
    fun profilesAreIsolated() {
        val other = listOf(ProviderCatalog.ProviderSummary(id = "anthropic", name = "Anthropic", status = "CONFIGURED"))
        ProviderSummaryStore.save(context, "dash-1", "work", sample)
        ProviderSummaryStore.save(context, "dash-1", "personal", other)
        assertEquals(sample, ProviderSummaryStore.load(context, "dash-1", "work"))
        assertEquals(other, ProviderSummaryStore.load(context, "dash-1", "personal"))
    }

    @Test
    fun nullAndBlankDashboardAndProfileUseDefaultBucket() {
        assertEquals("default", ProviderSummaryStore.bucket(null))
        assertEquals("default", ProviderSummaryStore.bucket("  "))
        assertEquals("summary_7:default:default", ProviderSummaryStore.key("default", " "))
        ProviderSummaryStore.save(context, null, "  ", sample)
        assertEquals(sample, ProviderSummaryStore.load(context, " ", "default"))
    }

    @Test
    fun forgetDashboardRemovesOnlyItsKeys() {
        ProviderSummaryStore.save(context, "dash-1", "default", sample)
        ProviderSummaryStore.save(context, "dash-1", "work", sample)
        ProviderSummaryStore.save(context, "dash-2", "default", sample)

        ProviderSummaryStore.forgetDashboard(context, "dash-1")

        assertTrue(ProviderSummaryStore.load(context, "dash-1", "default").isEmpty())
        assertTrue(ProviderSummaryStore.load(context, "dash-1", "work").isEmpty())
        assertEquals(sample, ProviderSummaryStore.load(context, "dash-2", "default"))
    }

    @Test
    fun dashboardBucketsWithUnderscoresDoNotCollide() {
        val other = listOf(ProviderCatalog.ProviderSummary(id = "anthropic", name = "Anthropic", status = "CONFIGURED"))
        ProviderSummaryStore.save(context, "foo", "default", sample)
        ProviderSummaryStore.save(context, "foo_bar", "default", other)

        ProviderSummaryStore.forgetDashboard(context, "foo")

        assertTrue(ProviderSummaryStore.load(context, "foo", "default").isEmpty())
        assertEquals(other, ProviderSummaryStore.load(context, "foo_bar", "default"))
    }

    @Test
    fun decodeGarbageOrNonArrayIsEmpty() {
        assertTrue(ProviderSummaryStore.decode(null).isEmpty())
        assertTrue(ProviderSummaryStore.decode("").isEmpty())
        assertTrue(ProviderSummaryStore.decode("not json").isEmpty())
        assertTrue(ProviderSummaryStore.decode("{\"id\":\"openai\"}").isEmpty())
    }
}
