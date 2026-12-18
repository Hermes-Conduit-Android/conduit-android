package app.conduit.android.assistant

import android.app.Application
import android.content.Intent
import android.os.Looper
import app.conduit.android.data.AppStrings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantActivityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store = AssistantContextStore()

    @Before
    fun setUp() {
        AppStrings.resolver = null
        AssistantActivityTestHooks.reset()
        AssistantActivityTestHooks.keyguardLocked = false
        AssistantActivityTestHooks.contextStore = store
    }

    @After
    fun tearDown() {
        AssistantActivityTestHooks.reset()
        AppStrings.resolver = null
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun screenContext(token: String, text: String = "Private screen text") {
        store.beginSession(token, expectAssist = false, expectScreenshot = false)
        assertTrue(store.deliverAssist(token, AssistantScreenContext(appLabel = "Notes", url = null, text = text, truncated = false)))
    }

    private fun withActivity(token: String, block: (AssistantActivity) -> Unit) {
        val intent = Intent(app, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST).putExtra(AssistantActivity.EXTRA_TOKEN, token)
        val controller = Robolectric.buildActivity(AssistantActivity::class.java, intent).setup()
        idle()
        try {
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun signedOutShowsSignedOutStateWithoutStartingAConversation() {
        AssistantActivityTestHooks.signedIn = false
        AssistantActivityTestHooks.locked = false
        screenContext("token-signed-out")
        withActivity("token-signed-out") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            assertNull(activity.session)
            assertNull(activity.errorMessage)
            // Screen context remains in RAM only until dismiss.
            assertEquals("Private screen text", store.forToken("token-signed-out")?.screen?.text)
            activity.closeOverlay()
            idle()
            assertNull(store.current())
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun appLockGateBlocksConversationAndScreenContextUntilUnlocked() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = true
        AssistantActivityTestHooks.appLockEnabled = true
        AssistantActivityTestHooks.biometric = { _, _ -> false }
        screenContext("token-locked")
        withActivity("token-locked") { activity ->
            assertEquals(AssistantGate.Locked, activity.gate)
            assertNull(activity.session)
            assertEquals("Private screen text", store.forToken("token-locked")?.screen?.text)
            activity.unlock()
            idle()
            assertEquals(AssistantGate.Locked, activity.gate)
            assertFalse(activity.unlocking)
            assertNull(activity.session)
            assertNotNull(store.forToken("token-locked")?.screen)
        }
    }

    @Test
    fun dismissClearsTheContextStoreImmediately() {
        AssistantActivityTestHooks.signedIn = true
        AssistantActivityTestHooks.locked = true
        screenContext("token-dismiss")
        withActivity("token-dismiss") { activity ->
            assertEquals(AssistantGate.Locked, activity.gate)
            assertNotNull(store.current())
            activity.closeOverlay()
            assertNull(store.current())
            assertTrue(activity.isFinishing)
        }
        assertNull(store.current())
    }

    @Test
    fun screenOffDismissesUnpermittedOverlayAndClearsStore() {
        AssistantActivityTestHooks.signedIn = false
        AssistantActivityTestHooks.locked = false
        screenContext("token-screen-off")
        withActivity("token-screen-off") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            idle()
            assertTrue(activity.isFinishing)
            assertNull(store.current())
        }
    }

    @Test
    fun lockscreenShownDismissesOverlayAndClearsStore() {
        AssistantActivityTestHooks.signedIn = false
        AssistantActivityTestHooks.locked = false
        screenContext("token-lock-shown")
        withActivity("token-lock-shown") { activity ->
            assertEquals(AssistantGate.SignedOut, activity.gate)
            store.requestLockscreenShown()
            idle()
            assertTrue(activity.isFinishing)
            assertNull(store.current())
        }
    }
}
