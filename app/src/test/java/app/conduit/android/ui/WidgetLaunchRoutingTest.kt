package app.conduit.android.ui

import app.conduit.android.data.Credentials
import app.conduit.android.launch.WidgetConversationKind
import app.conduit.android.launch.WidgetConversationReference
import app.conduit.android.launch.WidgetLaunchAction
import app.conduit.android.launch.WidgetLaunchLink
import app.conduit.android.launch.WidgetWorkspaceId
import app.conduit.android.net.AuthMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetLaunchRoutingTest {
    private val dashA = "11111111-1111-1111-1111-111111111111"
    private val dashB = "22222222-2222-2222-2222-222222222222"

    private fun creds(baseUrl: String, profile: String = "default", biometric: Boolean = false) =
        Credentials(baseUrl = baseUrl, mode = AuthMode.Token("t"), profile = profile, requireBiometric = biometric)

    private fun link(action: WidgetLaunchAction, dashboardId: String? = dashA, profile: String? = "default"): WidgetLaunchLink {
        val ws = if (dashboardId != null && profile != null) WidgetWorkspaceId(dashboardId, profile) else null
        return WidgetLaunchLink.create(action, ws)!!
    }

    private class Harness(
        var activeDashboardId: String? = null,
        val dashboards: MutableMap<String, Credentials> = mutableMapOf(),
    ) {
        var current: Credentials? = activeDashboardId?.let(dashboards::get)
        val events = mutableListOf<String>()
        val unlockRequests = mutableListOf<Credentials>()
        var unlockRequired: (Credentials) -> Boolean = { false }
        var switchDashboardError: Throwable? = null
        var switchProfileError: Throwable? = null

        suspend fun resolve(link: WidgetLaunchLink, route: String?, chatProfile: String? = null): WidgetLaunchOutcome = resolveWidgetLaunch(
            link = link,
            currentRoute = route,
            activeDashboardId = activeDashboardId,
            credentialsForDashboard = dashboards::get,
            currentCredentials = { current },
            needsUnlock = unlockRequired,
            requestUnlock = { unlockRequests += it; events += "requestUnlock:${it.profile}" },
            switchDashboard = { id, c ->
                events += "switchDashboard:$id:${c.profile}"
                switchDashboardError?.let { throw it }
                activeDashboardId = id
                current = c
            },
            switchProfile = { c ->
                events += "switchProfile:${c.profile}"
                switchProfileError?.let { throw it }
                current = c
            },
            saveCredentials = { events += "save:${it.profile}" },
            currentChatProfile = chatProfile,
        )
    }

    private fun harness(
        dashboard: String = dashA,
        profile: String = "default",
        dashboards: Map<String, Credentials> = mapOf(dashA to creds("https://a.example", profile)),
    ) = Harness(dashboard, dashboards.toMutableMap())

    private fun twoDashboards(bBiometric: Boolean = false) = harness(
        dashboards = mapOf(
            dashA to creds("https://a.example"),
            dashB to creds("https://b.example", biometric = bBiometric),
        ),
    )

    @Test
    fun `same dashboard same profile new chat opens new chat without switching`() = runBlocking {
        val h = harness()
        assertEquals(WidgetLaunchOutcome.OpenNewChat(requestVoice = false), h.resolve(link(WidgetLaunchAction.NewChat), "sessions"))
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `same dashboard same profile talk in a chat starts voice in that chat`() = runBlocking {
        val h = harness()
        assertEquals(WidgetLaunchOutcome.VoiceInCurrentChat, h.resolve(link(WidgetLaunchAction.Talk), "chat/stored-1"))
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `scoped talk off a chat opens a new chat with voice for the workspace`() = runBlocking {
        val h = harness()
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = true, voiceProfile = "default", voiceDashboardId = dashA),
            h.resolve(link(WidgetLaunchAction.Talk), "sessions"),
        )
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `same dashboard different profile switches profile and saves credentials`() = runBlocking {
        val h = harness(profile = "default")
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = false),
            h.resolve(link(WidgetLaunchAction.NewChat, profile = "work"), "sessions"),
        )
        assertEquals(listOf("switchProfile:work", "save:work"), h.events)
        assertEquals("work", h.current?.profile)
        assertEquals("https://a.example", h.current?.baseUrl)
    }

    @Test
    fun `switching profile while already on a chat opens a new chat in the target profile`() = runBlocking {
        val h = harness(profile = "default")
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = true, voiceProfile = "work", voiceDashboardId = dashA),
            h.resolve(link(WidgetLaunchAction.Talk, profile = "work"), "chat/stored-1"),
        )
        assertEquals(listOf("switchProfile:work", "save:work"), h.events)
    }

    @Test
    fun `different known dashboard switches dashboard directly with target profile`() = runBlocking {
        val h = twoDashboards()
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = true, voiceProfile = "work", voiceDashboardId = dashB),
            h.resolve(link(WidgetLaunchAction.Talk, dashboardId = dashB, profile = "work"), "chat/stored-1"),
        )
        assertEquals(listOf("switchDashboard:$dashB:work"), h.events)
        assertEquals(dashB, h.activeDashboardId)
        assertEquals("https://b.example", h.current?.baseUrl)
        assertEquals("work", h.current?.profile)
    }

    @Test
    fun `different dashboard with the same profile only switches dashboard`() = runBlocking {
        val h = twoDashboards()
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = false),
            h.resolve(link(WidgetLaunchAction.NewChat, dashboardId = dashB, profile = "default"), "sessions"),
        )
        assertEquals(listOf("switchDashboard:$dashB:default"), h.events)
    }

    @Test
    fun `talk targeting dashboard profile while viewing another profile's chat opens a new chat`() = runBlocking {
        val h = harness(profile = "default")
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = true, voiceProfile = "default", voiceDashboardId = dashA),
            h.resolve(link(WidgetLaunchAction.Talk, profile = "default"), "chat/bot-1?profile=atlas", chatProfile = "atlas"),
        )
        assertTrue(h.events.isEmpty())

        assertEquals(
            WidgetLaunchOutcome.VoiceInCurrentChat,
            h.resolve(link(WidgetLaunchAction.Talk, profile = "default"), "chat/bot-1?profile=default", chatProfile = "default"),
        )
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `unknown dashboard is ignored without switching`() = runBlocking {
        val h = harness()
        assertEquals(WidgetLaunchOutcome.Ignore, h.resolve(link(WidgetLaunchAction.Talk, dashboardId = dashB), "sessions"))
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `missing saved credentials are ignored without switching`() = runBlocking {
        val h = harness().apply { current = null }
        assertEquals(WidgetLaunchOutcome.Ignore, h.resolve(link(WidgetLaunchAction.NewChat), "sessions"))
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `biometric protected dashboard asks for unlock instead of bypassing it`() = runBlocking {
        val h = twoDashboards(bBiometric = true).apply { unlockRequired = { it.requireBiometric } }
        assertEquals(
            WidgetLaunchOutcome.AwaitingUnlock,
            h.resolve(link(WidgetLaunchAction.Talk, dashboardId = dashB, profile = "default"), "chat/stored-1"),
        )
        assertEquals(listOf("requestUnlock:default"), h.events)
        assertEquals(h.dashboards.getValue(dashB), h.unlockRequests.single())
        assertEquals(dashA, h.activeDashboardId)
    }

    @Test
    fun `biometric protected dashboard switches after the app was unlocked`() = runBlocking {
        val h = twoDashboards(bBiometric = true).apply { unlockRequired = { false } }
        assertEquals(
            WidgetLaunchOutcome.OpenNewChat(requestVoice = true, voiceProfile = "default", voiceDashboardId = dashB),
            h.resolve(link(WidgetLaunchAction.Talk, dashboardId = dashB, profile = "default"), "chat/stored-1"),
        )
        assertEquals(listOf("switchDashboard:$dashB:default"), h.events)
    }

    @Test
    fun `unscoped new chat and talk keep the existing behavior`() = runBlocking {
        val h = harness()
        assertEquals(WidgetLaunchOutcome.OpenNewChat(requestVoice = false), h.resolve(WidgetLaunchLink.NEW_CHAT, "sessions"))
        assertEquals(WidgetLaunchOutcome.VoiceInCurrentChat, h.resolve(WidgetLaunchLink.TALK, "chat/stored-1"))
        assertEquals(WidgetLaunchOutcome.VoiceInCurrentChat, h.resolve(WidgetLaunchLink.TALK, "project-chat?cwd=x"))
        assertEquals(WidgetLaunchOutcome.OpenNewChat(requestVoice = true), h.resolve(WidgetLaunchLink.TALK, "sessions"))
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `open and resume keep their existing routing`() = runBlocking {
        val h = harness()
        assertEquals(WidgetLaunchOutcome.Ignore, h.resolve(WidgetLaunchLink.OPEN, "sessions"))
        val ref = WidgetConversationReference(WidgetConversationKind.Dashboard, "default", null, "stored-1", false)
        val resume = WidgetLaunchLink.create(WidgetLaunchAction.Resume, WidgetWorkspaceId(dashA, "default"), ref)!!
        assertEquals(WidgetLaunchOutcome.OpenStoredChat(ref), h.resolve(resume, "sessions"))
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `switching errors are ignored cleanly`() = runBlocking {
        val h = harness(profile = "default").apply { switchProfileError = RuntimeException("refused") }
        assertEquals(WidgetLaunchOutcome.Ignore, h.resolve(link(WidgetLaunchAction.NewChat, profile = "work"), "sessions"))
        assertEquals(listOf("switchProfile:work"), h.events)

        val h2 = twoDashboards().apply { switchDashboardError = RuntimeException("offline") }
        assertEquals(WidgetLaunchOutcome.Ignore, h2.resolve(link(WidgetLaunchAction.NewChat, dashboardId = dashB), "sessions"))
        assertEquals(listOf("switchDashboard:$dashB:default"), h2.events)
    }

    @Test
    fun `cancellation during switching is rethrown`() = runBlocking {
        val h = harness(profile = "default").apply { switchProfileError = kotlinx.coroutines.CancellationException("cancelled") }
        var caught = false
        try {
            h.resolve(link(WidgetLaunchAction.NewChat, profile = "work"), "sessions")
        } catch (_: kotlinx.coroutines.CancellationException) {
            caught = true
        }
        assertTrue(caught)
    }
}
