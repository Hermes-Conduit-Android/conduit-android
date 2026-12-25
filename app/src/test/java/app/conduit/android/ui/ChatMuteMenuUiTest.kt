package app.conduit.android.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatMutes
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatMuteMenuUiTest {
    @get:Rule val compose = createComposeRule()

    private val picked = mutableListOf<ChatMutes.Duration?>()

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    private fun show(mute: ChatMutes.Mute?) = compose.setContent {
        MaterialTheme { Column { ChatMuteMenuItems(mute) { picked += it } } }
    }

    @Test fun `the durations open in place and each one mutes`() {
        show(null)
        compose.onNodeWithText("For 1 Hour").assertDoesNotExist()
        compose.onNodeWithText("Mute Notifications").performClick()
        listOf("For 15 Minutes", "For 1 Hour", "For 1 Day", "Until I Unmute").forEach {
            compose.onNodeWithText(it).performClick()
        }
        assertEquals(ChatMutes.Duration.entries.toList(), picked)
    }

    @Test fun `a muted chat offers only Unmute`() {
        show(ChatMutes.Mute(setOf("a"), until = null))
        compose.onNodeWithText("Mute Notifications").assertDoesNotExist()
        compose.onNodeWithText("Unmute Notifications").performClick()
        assertEquals(listOf(null), picked)
    }

    @Test fun `a timed mute says when it ends`() {
        val until = System.currentTimeMillis() + 60_000
        show(ChatMutes.Mute(setOf("a"), until))
        val time = sessionTime(ApplicationProvider.getApplicationContext(), until / 1000.0)
        compose.onNodeWithText("Unmute (Muted Until $time)").assertExists()
    }
}
