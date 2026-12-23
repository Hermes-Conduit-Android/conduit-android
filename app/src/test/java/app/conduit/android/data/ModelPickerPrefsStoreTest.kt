package app.conduit.android.data

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Device-local model chooser preferences persisted in SharedPreferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ModelPickerPrefsStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs().edit().clear().commit()
    }

    private fun prefs() =
        context.getSharedPreferences(ModelPickerPrefs.PREFS_NAME, Context.MODE_PRIVATE)

    private fun visibility(vararg hidden: String) =
        hidden.fold(ModelVisibility()) { v, provider -> v.setProviderHidden(provider, true) }

    private fun picks(name: String) = ModelQuickPicks(
        pinned = listOf(ModelQuickPick(name, "pinned")),
        recent = listOf(ModelQuickPick(name, "recent")),
    )

    @Test
    fun `visibility and quick picks round trip per dashboard bucket`() {
        val v = ModelVisibility()
            .setProviderHidden("OpenAI", true)
            .setModelHidden("Anthropic", "claude", true)
        val p = picks("openai")

        ModelPickerPrefs.saveVisibility(context, "dash-1", v)
        ModelPickerPrefs.saveQuickPicks(context, "dash-1", p)

        assertEquals(v, ModelPickerPrefs.loadVisibility(context, "dash-1"))
        assertEquals(v, ModelPickerPrefs.loadVisibility(context, "  dash-1  "))
        assertEquals(p, ModelPickerPrefs.loadQuickPicks(context, "dash-1"))
        assertEquals(p, ModelPickerPrefs.loadQuickPicks(context, "  dash-1  "))
    }

    @Test
    fun `two dashboards are isolated`() {
        val v1 = visibility("provider-one")
        val v2 = visibility("provider-two")
        val p1 = picks("one")
        val p2 = picks("two")

        ModelPickerPrefs.saveVisibility(context, "dash-1", v1)
        ModelPickerPrefs.saveQuickPicks(context, "dash-1", p1)
        ModelPickerPrefs.saveVisibility(context, "dash-2", v2)
        ModelPickerPrefs.saveQuickPicks(context, "dash-2", p2)

        assertEquals(v1, ModelPickerPrefs.loadVisibility(context, "dash-1"))
        assertEquals(p1, ModelPickerPrefs.loadQuickPicks(context, "dash-1"))
        assertEquals(v2, ModelPickerPrefs.loadVisibility(context, "dash-2"))
        assertEquals(p2, ModelPickerPrefs.loadQuickPicks(context, "dash-2"))
    }

    @Test
    fun `null dashboard uses the default bucket and is distinct from a named dashboard`() {
        val defaultVisibility = visibility("default-provider")
        val defaultPicks = picks("default")
        val namedVisibility = visibility("named-provider")
        val namedPicks = picks("named")

        ModelPickerPrefs.saveVisibility(context, null, defaultVisibility)
        ModelPickerPrefs.saveQuickPicks(context, null, defaultPicks)
        ModelPickerPrefs.saveVisibility(context, "dash-1", namedVisibility)
        ModelPickerPrefs.saveQuickPicks(context, "dash-1", namedPicks)

        assertEquals(defaultVisibility, ModelPickerPrefs.loadVisibility(context, null))
        assertEquals(defaultVisibility, ModelPickerPrefs.loadVisibility(context, "  "))
        assertEquals(defaultPicks, ModelPickerPrefs.loadQuickPicks(context, null))
        assertEquals(namedVisibility, ModelPickerPrefs.loadVisibility(context, "dash-1"))
        assertEquals(namedPicks, ModelPickerPrefs.loadQuickPicks(context, "dash-1"))
        assertEquals(
            defaultVisibility,
            ModelPickerPrefs.decodeVisibility(
                prefs().getString(ModelPickerPrefs.visibilityKey("default"), null),
            ),
        )
        assertEquals(
            defaultPicks,
            ModelPickerPrefs.decodeQuickPicks(
                prefs().getString(ModelPickerPrefs.quickPicksKey("default"), null),
            ),
        )
    }

    @Test
    fun `forgetDashboard clears only that bucket`() {
        val v1 = visibility("provider-one")
        val v2 = visibility("provider-two")
        val p1 = picks("one")
        val p2 = picks("two")
        val defaultVisibility = visibility("default-provider")
        val defaultPicks = picks("default")

        ModelPickerPrefs.saveVisibility(context, "dash-1", v1)
        ModelPickerPrefs.saveQuickPicks(context, "dash-1", p1)
        ModelPickerPrefs.saveVisibility(context, "dash-2", v2)
        ModelPickerPrefs.saveQuickPicks(context, "dash-2", p2)
        ModelPickerPrefs.saveVisibility(context, null, defaultVisibility)
        ModelPickerPrefs.saveQuickPicks(context, null, defaultPicks)

        ModelPickerPrefs.forgetDashboard(context, "dash-1")

        assertEquals(ModelVisibility(), ModelPickerPrefs.loadVisibility(context, "dash-1"))
        assertEquals(ModelQuickPicks(), ModelPickerPrefs.loadQuickPicks(context, "dash-1"))
        assertEquals(v2, ModelPickerPrefs.loadVisibility(context, "dash-2"))
        assertEquals(p2, ModelPickerPrefs.loadQuickPicks(context, "dash-2"))
        assertEquals(defaultVisibility, ModelPickerPrefs.loadVisibility(context, null))
        assertEquals(defaultPicks, ModelPickerPrefs.loadQuickPicks(context, null))

        ModelPickerPrefs.forgetDashboard(context, null)

        assertEquals(ModelVisibility(), ModelPickerPrefs.loadVisibility(context, null))
        assertEquals(ModelQuickPicks(), ModelPickerPrefs.loadQuickPicks(context, null))
        assertEquals(v2, ModelPickerPrefs.loadVisibility(context, "dash-2"))
        assertEquals(p2, ModelPickerPrefs.loadQuickPicks(context, "dash-2"))
    }

    @Test
    fun `collapsed providers are kept per dashboard and forgotten with it`() {
        ModelPickerPrefs.saveCollapsedProviders(context, "dash-1", setOf("openai"))
        ModelPickerPrefs.saveCollapsedProviders(context, null, setOf("anthropic"))
        assertEquals(setOf("openai"), ModelPickerPrefs.loadCollapsedProviders(context, " dash-1 "))
        assertEquals(emptySet<String>(), ModelPickerPrefs.loadCollapsedProviders(context, "dash-2"))

        ModelPickerPrefs.forgetDashboard(context, "dash-1")
        assertEquals(emptySet<String>(), ModelPickerPrefs.loadCollapsedProviders(context, "dash-1"))
        assertEquals(setOf("anthropic"), ModelPickerPrefs.loadCollapsedProviders(context, null))
    }

    @Test
    fun `corrupt stored JSON falls back to defaults`() {
        prefs().edit()
            .putString(ModelPickerPrefs.visibilityKey("bad"), "{not json")
            .putString(ModelPickerPrefs.quickPicksKey("bad"), "[1,2]")
            .commit()

        assertEquals(ModelVisibility(), ModelPickerPrefs.loadVisibility(context, "bad"))
        assertEquals(ModelQuickPicks(), ModelPickerPrefs.loadQuickPicks(context, "bad"))
    }
}
