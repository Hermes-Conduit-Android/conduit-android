package app.conduit.android.ui

import app.conduit.android.ui.theme.V2Tab
import app.conduit.android.ui.theme.V2Tab.*
import app.conduit.android.ui.theme.withPlacesMoved
import org.junit.Assert.assertEquals
import org.junit.Test

class PlacesOrderTest {
    @Test fun startingOrderAndDamagedValuesKeepTheUsualSlots() {
        val standard = listOf(PULSE, ARTIFACTS, INBOX, PAGES)
        assertEquals(standard, V2Tab.optional.withPlacesMoved(emptyList()))
        assertEquals(standard, V2Tab.optional.withPlacesMoved(listOf("unknown", "bots", "")))
        assertEquals(
            listOf(PAGES, ARTIFACTS, INBOX, PULSE),
            V2Tab.optional.withPlacesMoved(listOf("pages", "pages", "missing", "chats", " pulse ")),
        )
    }

    @Test fun unavailableSectionsStayInTheirChosenSlots() {
        val previous = listOf(INBOX, PAGES, PULSE, ARTIFACTS)
        assertEquals(listOf(ARTIFACTS, PAGES, PULSE, INBOX), previous.withPlacesMoved(listOf("artifacts", "inbox")))
    }

    @Test fun neighbouringEmptySectionsShareACardInTheChosenOrder() {
        val order = V2Tab.optional.withPlacesMoved(listOf("pages", "inbox", "pulse", "artifacts"))
        assertEquals(listOf(listOf(PAGES), listOf(INBOX, PULSE), listOf(ARTIFACTS)), placeGroups(order, setOf(PAGES, ARTIFACTS)))
        assertEquals(listOf(listOf(PAGES, INBOX), listOf(PULSE), listOf(ARTIFACTS)), placeGroups(order, setOf(PULSE)))
    }
}
