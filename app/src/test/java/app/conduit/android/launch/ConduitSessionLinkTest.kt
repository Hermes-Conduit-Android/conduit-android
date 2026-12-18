package app.conduit.android.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Ports iOS `ConduitExternalLinkTests` for `session`, plus the conduit_push `_link` format (#167). */
class ConduitSessionLinkTest {

    private val id = "20261009_160855_d213a4"

    @Test
    fun parsesIdAndProfile() {
        assertEquals(ConduitSessionLink(id, null), ConduitSessionLink.parse("conduit://session/$id"))
        assertEquals(ConduitSessionLink(id, "nahida"), ConduitSessionLink.parse("conduit://session/$id?profile=nahida"))
    }

    @Test
    fun newChatLinkParsesOptionalProfileAndRejectsInvalidTokens() {
        assertEquals(ConduitNewLink(null), ConduitNewLink.parse("conduit://new"))
        assertEquals(ConduitNewLink("work"), ConduitNewLink.parse("conduit://new?profile=work"))
        assertEquals(ConduitNewLink(null), ConduitNewLink.parse("conduit://new?profile="))
        assertNull(ConduitNewLink.parse("conduit://new?profile=a%20b"))
        assertNull(ConduitNewLink.parse("conduit://new/extra?profile=work"))
        assertNull(ConduitNewLink.parse("conduit://other?profile=work"))
    }

    @Test
    fun schemeAndHostIgnoreCase() {
        assertEquals(ConduitSessionLink(id, null), ConduitSessionLink.parse("CONDUIT://Session/$id"))
    }

    @Test
    fun rejectsWhatIosRejects() {
        listOf(
            "conduit://session/",
            "conduit://session",
            "conduit://session/a/b",
            "conduit://other/abc",
            "https://session/abc",
            "conduit://session/a%20b",
            "conduit://session/a%0Ab",
            "conduit://session/" + "a".repeat(129),
        ).forEach { assertNull(it, ConduitSessionLink.parse(it)) }
    }

    @Test
    fun acceptsTheLongestPlainToken() {
        val long = "a".repeat(128)
        assertEquals(ConduitSessionLink(long, null), ConduitSessionLink.parse("conduit://session/$long"))
    }

    @Test
    fun anUnencodedSpaceIsNullNotAThrow() {
        assertNull(ConduitSessionLink.parse("conduit://session/a b"))
        assertNull(ConduitSessionLink.parse("conduit://session/$id?profile=a b"))
        assertNull(ConduitSessionLink.parse("conduit://session/$id?profile=%zz"))
    }

    @Test
    fun profileRules() {
        assertEquals(ConduitSessionLink(id, null), ConduitSessionLink.parse("conduit://session/$id?profile="))
        assertNull(ConduitSessionLink.parse("conduit://session/$id?profile=a%20b"))
        assertEquals(
            ConduitSessionLink(id, "first"),
            ConduitSessionLink.parse("conduit://session/$id?profile=&profile=first&profile=second"),
        )
    }

    @Test
    fun dashboardPreservedAndUnknownKeysIgnored() {
        val dash = "0e5c2c1a-6f2b-4b8e-9d1a-3c4b5d6e7f80"
        assertEquals(
            ConduitSessionLink(id, "bot", dashboard = dash),
            ConduitSessionLink.parse(
                "conduit://session/$id?dashboard=$dash&profile=bot&x=1",
            ),
        )
        assertEquals(
            ConduitSessionLink(id, null, dashboard = "first-dash"),
            ConduitSessionLink.parse(
                "conduit://session/$id?dashboard=&dashboard=first-dash&dashboard=second-dash",
            ),
        )
        assertNull(ConduitSessionLink.parse("conduit://session/$id?dashboard=a%20b"))
    }

    @Test
    fun readsThePluginLinkFormat() {
        // `quote(session_id, safe='')` encodes a `:` as %3A; the parser decodes it back.
        assertEquals(
            ConduitSessionLink("cron:$id", "bot"),
            ConduitSessionLink.parse("conduit://session/cron%3A$id?profile=bot"),
        )
    }

    @Test
    fun theOtherConduitHostsAreNotSessionLinks() {
        assertNull(ConduitSessionLink.parse("conduit://connect?url=x"))
        assertNull(ConduitSessionLink.parse("conduit://widget/v1/open"))
        assertNull(ConduitSessionLink.parse("conduit://new"))
    }
}
