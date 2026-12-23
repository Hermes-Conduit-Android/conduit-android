package app.conduit.android.computer

import android.app.Application
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

/** Conduit for desktop, offered once from Chats: the plugin's `/link-status`, the three-day wait and the one-time rule. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DesktopOfferTest {
    private val offer = DesktopOffer(RuntimeEnvironment.getApplication())

    private fun host(status: String) = DashboardRequest { method, path, _, _, _ ->
        assertEquals("GET /api/plugins/conduit_push/link-status", "$method $path")
        Json.parseToJsonElement(status).jsonObject
    }

    private fun clients(seenAt: String, open: Int) =
        host("""{"ok":true,"clients":{"ios":{"seen_at":5.0,"open_sockets":1},"desktop":{"seen_at":$seenAt,"open_sockets":$open}}}""")

    private fun useOnThreeDays() = (1..3).forEach { offer.noteDayUsed(LocalDate.of(2026, 11, it)) }

    @Test
    fun `the host says whether the desktop has used it`() = runBlocking {
        assertEquals(false, DesktopOffer.desktopSeen(clients("null", 0)))
        assertEquals(true, DesktopOffer.desktopSeen(clients("1800000000.0", 0)))
        assertEquals(true, DesktopOffer.desktopSeen(clients("null", 2)))
        // A plugin before 0.207, a failed read, and no dashboard at all.
        assertNull(DesktopOffer.desktopSeen(host("""{"ok":true}""")))
        assertNull(DesktopOffer.desktopSeen(DashboardRequest { _, _, _, _, _ -> error("404") }))
        assertNull(DesktopOffer.desktopSeen(null))
    }

    @Test
    fun `days count once each, up to three`() {
        val days = listOf(1, 1, 3, 9, 10).map { offer.noteDayUsed(LocalDate.of(2026, 11, it)) }
        assertEquals(listOf(1, 1, 2, 3, 3), days)
    }

    @Test
    fun `it is offered after three days where nothing says the person has it`() = runBlocking {
        assertFalse(offer.shouldOffer(clients("null", 0)))
        useOnThreeDays()
        assertTrue(offer.shouldOffer(clients("null", 0)))
        assertFalse(offer.shouldOffer(clients("1.0", 0)))
        assertFalse(offer.shouldOffer(null))
    }

    @Test
    fun `sharing, closing or pairing ends the offer for good`() = runBlocking {
        useOnThreeDays()
        offer.retire()
        assertFalse(DesktopOffer(RuntimeEnvironment.getApplication()).shouldOffer(clients("null", 0)))
    }
}
