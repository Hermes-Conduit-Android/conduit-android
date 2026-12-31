package app.conduit.android.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppsSettingsScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = compose.activity.applicationContext

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
    }

    private fun save(id: String) =
        MiniAppStore.createOrUpdate(context, MiniAppParse.parse("""<meta name="conduit-app-id" content="$id"><title>$id</title>""")!!, "dash", "ada")!!

    /** Only an app that has asked for a feature has a switch for it. */
    @Test
    fun aPhoneFeatureIsSwitchedPerApp() {
        save("timer")
        val card = save("card")
        MiniAppStore.setPermission(context, "card", card.instance, MiniAppFeature.BRIGHTNESS, true)
        compose.setContent { ConduitTheme { MiniAppsSettingsScreen(onBack = {}) } }
        val label = "Change the screen brightness"
        compose.waitUntil { compose.onAllNodesWithText("card").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(label))
        val switch = compose.onNodeWithContentDescription("Toggle $label")
        switch.assertIsOn().performClick()
        // The screen reads the saved apps again in the background.
        compose.waitUntil { runCatching { switch.assertIsOff() }.isSuccess }
        assertEquals(mapOf("brightness" to false), MiniAppStore.get(context, "card")!!.permissions)
        assertEquals(emptyMap<String, Boolean>(), MiniAppStore.get(context, "timer")!!.permissions)
    }
}
