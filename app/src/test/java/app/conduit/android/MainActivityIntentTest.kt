package app.conduit.android

import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import app.conduit.android.launch.*
import app.conduit.android.push.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MainActivityIntentTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun restoredState() = Bundle().apply { putBoolean("restored", true) }
    private fun launch(intent: Intent) = Robolectric.buildActivity(MainActivity::class.java, intent)

    private fun pulseIntent(type: String = "pulse.noticed", flags: Int = 0) =
        Intent(context, MainActivity::class.java).apply {
            addFlags(flags)
            putExtra(PushNotifier.EXTRA_NOTIFICATION_ID, 42)
            putPushTapExtras(PushTap(NotificationActions.SURFACE_SESSION_ID, profile = "default", type = type))
        }

    private fun viewIntent(uri: String, flags: Int = 0) =
        Intent(Intent.ACTION_VIEW, Uri.parse(uri), context, MainActivity::class.java).addFlags(flags)

    @Before
    @After
    fun clearBuses() {
        PushTapBus.consume(); SessionLinkBus.consume(); WidgetLaunchBus.consume(); CallBotBus.consume()
    }

    @Test
    fun `pulse notification tap does not replay on rotation or recreation`() {
        val controller = launch(pulseIntent()).setup()
        assertEquals("pulse.noticed", PushTapBus.pending.value?.type)
        assertEquals(NotificationActions.SURFACE_SESSION_ID, PushTapBus.pending.value?.sessionId)
        assertFalse(controller.get().intent.hasExtra(PushNotifier.EXTRA_SESSION_ID))
        assertFalse(controller.get().intent.hasExtra(PushNotifier.EXTRA_TYPE))
        assertFalse(controller.get().intent.hasExtra(PushNotifier.EXTRA_NOTIFICATION_ID))

        PushTapBus.consume()
        val landscape = Configuration(controller.get().resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        controller.configurationChange(landscape)
        assertNull(PushTapBus.pending.value)

        // Even with an unstripped intent copy alongside savedInstanceState, recreation skips handleIntent.
        launch(pulseIntent()).create(restoredState())
        assertNull(PushTapBus.pending.value)
    }

    @Test
    fun `relaunch from Recents ignores stale notification tap and deep link`() {
        launch(pulseIntent(flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).create()
        assertNull(PushTapBus.pending.value)

        launch(viewIntent("conduit://session/s-1?profile=default", Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).create()
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun `onNewIntent delivers fresh notification tap and does not replay on recreation`() {
        val controller = launch(Intent(context, MainActivity::class.java)).create()
        controller.newIntent(pulseIntent("pulse.brief"))
        assertEquals("pulse.brief", PushTapBus.pending.value?.type)
        assertFalse(controller.get().intent.hasExtra(PushNotifier.EXTRA_SESSION_ID))

        PushTapBus.consume()
        launch(controller.get().intent).create(restoredState())
        assertNull(PushTapBus.pending.value)
    }

    @Test
    fun `deep link URI clears after handling and does not replay on recreation`() {
        val controller = launch(viewIntent(WidgetLaunchLink.NEW_CHAT.url)).create()
        assertEquals(WidgetLaunchAction.NewChat, WidgetLaunchBus.pending.value?.action)
        assertNull(controller.get().intent.data)

        WidgetLaunchBus.consume()
        launch(viewIntent(WidgetLaunchLink.NEW_CHAT.url)).create(restoredState())
        assertNull(WidgetLaunchBus.pending.value)
    }

    @Test
    fun `call bot deep link still resolves before URI is cleared`() {
        val controller = launch(viewIntent("conduit://widget/v1/call?profile=mira")).create()
        assertEquals("mira", CallBotBus.pending.value?.profile)
        assertNull(controller.get().intent.data)
    }
}
