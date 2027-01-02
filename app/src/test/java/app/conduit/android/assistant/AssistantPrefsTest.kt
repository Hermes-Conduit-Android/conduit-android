package app.conduit.android.assistant

import android.app.Application
import org.junit.Assert.*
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

    @Before fun clear() { app.getSharedPreferences("conduit_assistant", 0).edit().clear().commit() }

    @Test fun `defaults match the privacy and conversation policy`() {
        val prefs = AssistantPrefs(app)
        assertEquals(AssistantStart.Voice, prefs.startWith); assertEquals(AssistantConversationTarget.NewChat, prefs.conversationTarget)
        assertNull(prefs.conversationProfile); assertFalse(prefs.speakTypedReplies); assertFalse(prefs.offerScreenContext); assertFalse(prefs.allowOnLockScreen); assertFalse(prefs.bubble)
    }

    @Test fun `round trips every choice across instances`() {
        AssistantPrefs(app).apply {
            startWith = AssistantStart.Keyboard; conversationTarget = AssistantConversationTarget.BotChat
            conversationProfile = "  Nova  "; speakTypedReplies = true; offerScreenContext = true; allowOnLockScreen = true
        }
        val reloaded = AssistantPrefs(app)
        assertEquals(AssistantStart.Keyboard, reloaded.startWith); assertEquals(AssistantConversationTarget.BotChat, reloaded.conversationTarget)
        assertEquals("Nova", reloaded.conversationProfile); assertTrue(reloaded.speakTypedReplies); assertTrue(reloaded.offerScreenContext); assertTrue(reloaded.allowOnLockScreen)
        reloaded.conversationProfile = "   "
        assertNull(AssistantPrefs(app).conversationProfile)
    }

    @Test fun `the bubble remembers where it was left`() {
        AssistantPrefs(app).apply { bubble = true; bubbleOnLeft = true; bubbleHeight = 0.25f }
        val reloaded = AssistantPrefs(app)
        assertTrue(reloaded.bubble); assertTrue(reloaded.bubbleOnLeft); assertEquals(0.25f, reloaded.bubbleHeight, 0f)
        reloaded.bubbleHeight = 3f; assertEquals(1f, reloaded.bubbleHeight, 0f)
    }

    @Test fun `lock screen stays disabled while App Lock is enabled`() {
        val prefs = AssistantPrefs(app)
        prefs.allowOnLockScreen = true
        assertTrue(prefs.lockScreenAllowed(appLockEnabled = false)); assertFalse(prefs.lockScreenAllowed(appLockEnabled = true))
        prefs.allowOnLockScreen = false
        assertFalse(prefs.lockScreenAllowed(appLockEnabled = false))
    }
}
