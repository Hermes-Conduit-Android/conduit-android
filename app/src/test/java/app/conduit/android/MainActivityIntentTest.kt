package app.conduit.android

import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import app.conduit.android.computer.ComputerLink
import app.conduit.android.computer.ComputerLinkBus
import app.conduit.android.computer.computerCode
import app.conduit.android.launch.*
import app.conduit.android.push.*
import app.conduit.android.ui.ConnectLinkBus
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
        PushTapBus.consume(); SessionLinkBus.consume(); WidgetLaunchBus.consume(); CallBotBus.consume(); PageLinkBus.consume()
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
    fun `a computer's code opens Conduit and nothing else reads it`() {
        for (kind in listOf("pair" to ComputerLink.Kind.Pair, "signin" to ComputerLink.Kind.SignIn)) {
            val code = computerCode(kind.first)
            val resolved = context.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse(code)).setPackage(context.packageName), 0)
            assertEquals(MainActivity::class.java.name, resolved.single().activityInfo.name)

            launch(viewIntent(code)).create()
            assertEquals(kind.second, ComputerLinkBus.pending.value?.kind)
            assertNull(ConnectLinkBus.pending.value)
            assertNull(SessionLinkBus.pending.value)
            assertNull(WidgetLaunchBus.pending.value)
            ComputerLinkBus.consume()
        }
        // A code Conduit can't read opens nothing.
        launch(viewIntent("conduit://pair?v=1")).create()
        assertNull(ComputerLinkBus.pending.value)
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

    @Test
    fun `a page shortcut opens its page link and a made-up one opens nothing`() {
        val dashboard = "5e3e8b6c-2a1f-4a36-9c0a-8a52f1b1d5c2"
        val link = PageLink.create("habit-1a2b3c", dashboard, "ada")!!
        val controller = launch(viewIntent(link.url)).create()
        assertEquals(link, PageLinkBus.pending.value?.link)
        // The shortcut's link is read once, never kept on the intent for a rotation or a relaunch.
        assertNull(controller.get().intent.data)
        // A second tap of the same icon is a new request, so the open page reads the newest version again.
        val first = PageLinkBus.pending.value
        launch(viewIntent(link.url)).create()
        assertNotSame(first, PageLinkBus.pending.value)
        assertEquals(link, PageLinkBus.pending.value?.link)
        PageLinkBus.consume()
        launch(viewIntent(link.url, Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).create()
        assertNull(PageLinkBus.pending.value)

        // A link with anything else in it (another route, a version, a second dashboard) is ignored.
        for (uri in listOf(
            "conduit://page/habit-1a2b3c?dashboard=$dashboard&profile=ada&version=1",
            "conduit://page/habit-1a2b3c?dashboard=$dashboard",
            "conduit://page/habit-1a2b3c?dashboard=not-a-uuid&profile=ada",
            "conduit://session/habit-1a2b3c?dashboard=$dashboard&profile=ada",
        )) {
            launch(viewIntent(uri)).create()
            assertNull(uri, PageLinkBus.pending.value)
        }
    }
}
