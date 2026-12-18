package app.conduit.android.assistant

import android.app.Application
import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantRoleTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After
    fun reset() {
        runCatching { Settings.Secure.putString(app.contentResolver, "assistant", null) }
    }

    @Test
    fun `openSettings starts system assistant settings`() {
        AssistantRole.openSettings(app)
        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun `secure assistant setting is a fallback for held check`() {
        Settings.Secure.putString(
            app.contentResolver,
            "assistant",
            "${app.packageName}/${ConduitVoiceInteractionService::class.java.name}",
        )
        assertTrue(AssistantRole.isHeld(app))
    }
}
