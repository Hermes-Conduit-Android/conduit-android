package app.conduit.android.launch

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests for `conduit://bot/<profile>` deep links (matching iOS `ConduitAppLink.bot`). */
class ConduitBotLinkTest {

    @After
    fun tearDown() = BotLinkBus.consume()

    @Test
    fun parsesProfileName() {
        assertEquals(ConduitBotLink("furina"), ConduitBotLink.parse("conduit://bot/furina"))
        assertEquals(ConduitBotLink("research.bot_1-a"), ConduitBotLink.parse("conduit://bot/research.bot_1-a"))
    }

    @Test
    fun schemeAndHostIgnoreCase() {
        assertEquals(ConduitBotLink("nahida"), ConduitBotLink.parse("CONDUIT://Bot/nahida"))
    }

    @Test
    fun acceptsLongestPlainToken() {
        val long = "b".repeat(128)
        assertEquals(ConduitBotLink(long), ConduitBotLink.parse("conduit://bot/$long"))
    }

    @Test
    fun rejectsMalformedOrOtherConduitLinks() {
        listOf(
            "conduit://bot",
            "conduit://bot/",
            "conduit://bot/a/b",
            "conduit://bot/a%20b",
            "conduit://bot/a b",
            "conduit://bot/" + "b".repeat(129),
            "conduit://bot/furina#frag",
            "conduit://user@bot/furina",
            "conduit://bot:8080/furina",
            "https://bot/furina",
            "conduit://session/abc",
            "conduit://connect?url=x",
            "conduit://widget/v1/open",
            "conduit://new",
        ).forEach { assertNull(it, ConduitBotLink.parse(it)) }
    }

    @Test
    fun busSetAndConsume() {
        val link = ConduitBotLink("furina")
        BotLinkBus.set(link)
        assertEquals(PendingLink(link), BotLinkBus.pending.value)
        BotLinkBus.consume()
        assertNull(BotLinkBus.pending.value)
    }
}
