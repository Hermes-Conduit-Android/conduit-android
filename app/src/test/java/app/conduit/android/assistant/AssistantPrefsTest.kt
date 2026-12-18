package app.conduit.android.assistant

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantPrefsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun clear() = app.getSharedPreferences("conduit_assistant", 0).edit().clear().commit().let { }

    @Test
    fun `defaults match the privacy and conversation policy`() {
        val prefs = AssistantPrefs(app)
        assertEquals(AssistantStart.Voice, prefs.startWith)
        assertEquals(AssistantConversationTarget.NewChat, prefs.conversationTarget)
        assertNull(prefs.conversationProfile)
        assertFalse(prefs.speakTypedReplies)
        assertFalse(prefs.offerScreenContext)
        assertFalse(prefs.allowOnLockScreen)
    }

    @Test
    fun `round trips every choice across instances`() {
        val prefs = AssistantPrefs(app)
        prefs.startWith = AssistantStart.Keyboard
        prefs.conversationTarget = AssistantConversationTarget.BotChat
        prefs.conversationProfile = "  Nova  "
        prefs.speakTypedReplies = true
        prefs.offerScreenContext = true
        prefs.allowOnLockScreen = true
        val reloaded = AssistantPrefs(app)
        assertEquals(AssistantStart.Keyboard, reloaded.startWith)
        assertEquals(AssistantConversationTarget.BotChat, reloaded.conversationTarget)
        assertEquals("Nova", reloaded.conversationProfile)
        assertTrue(reloaded.speakTypedReplies)
        assertTrue(reloaded.offerScreenContext)
        assertTrue(reloaded.allowOnLockScreen)
        reloaded.conversationProfile = "   "
        assertNull(AssistantPrefs(app).conversationProfile)
    }

    @Test
    fun `lock screen stays disabled while App Lock is enabled`() {
        val prefs = AssistantPrefs(app)
        prefs.allowOnLockScreen = true
        assertTrue(prefs.lockScreenAllowed(appLockEnabled = false))
        assertFalse(prefs.lockScreenAllowed(appLockEnabled = true))
        prefs.allowOnLockScreen = false
        assertFalse(prefs.lockScreenAllowed(appLockEnabled = false))
    }
}
