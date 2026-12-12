package app.conduit.android.ui

import app.conduit.android.launch.ConduitSessionLink
import app.conduit.android.launch.SessionLinkBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionLinkRouteTest {

    private val id = "20261009_160855_d213a4"

    @After
    fun tearDown() = SessionLinkBus.consume()

    @Test
    fun routeIsTheStoredChatRoute() {
        assertEquals(ChatStoredRoute.build(id), sessionLinkRoute(ConduitSessionLink(id, null), onScreenStored = null))
        assertEquals(
            ChatStoredRoute.build(id, "bot"),
            sessionLinkRoute(ConduitSessionLink(id, "bot"), onScreenStored = "20261009_150000_bot000"),
        )
    }

    @Test
    fun noRouteWhenThatChatIsOnScreen() {
        assertNull(sessionLinkRoute(ConduitSessionLink(id, "bot"), onScreenStored = id))
    }

    @Test
    fun busSetAndConsume() {
        val link = ConduitSessionLink(id, "bot")
        SessionLinkBus.set(link)
        assertEquals(link, SessionLinkBus.pending.value)
        SessionLinkBus.consume()
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun openNavigatesAndConsumes() {
        SessionLinkBus.set(ConduitSessionLink(id, "bot"))
        val opened = mutableListOf<String>()
        openSessionLink(onScreenStored = null) { opened += it }
        assertEquals(listOf(ChatStoredRoute.build(id, "bot")), opened)
        assertNull(SessionLinkBus.pending.value)
    }

    @Test
    fun openConsumesEvenWhenTheChatIsAlreadyOnScreen() {
        SessionLinkBus.set(ConduitSessionLink(id, "bot"))
        val opened = mutableListOf<String>()
        openSessionLink(onScreenStored = id) { opened += it }
        assertEquals(emptyList<String>(), opened)
        assertNull(SessionLinkBus.pending.value)
    }
}
