package app.conduit.android.proto

import app.conduit.android.data.BotChatGateway
import app.conduit.android.data.BotChatOpener
import app.conduit.android.net.RpcError
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotsParseTest {

    private fun roster(text: String) = BotRosterParse.roster(Json.parseToJsonElement(text))

    @Test
    fun `a profiles envelope reads as bots with their ui_meta`() {
        val snapshot = roster(
            """
            {"bot_mode_protocol": true, "profiles": [
              {"name": "default", "display_name": "Hermes", "is_default": true, "has_avatar": true,
               "canonical_session": {"id": "s1", "resolved_id": "s1b", "last_active": 100, "preview": "hi"},
               "last_session": {"last_active": 50},
               "ui_meta": {"hermes-bots": {"pinned": true, "color": "#112233", "sectionId": "sec-1", "sectionName": "Home"}}},
              {"name": "curie", "display_name": "curie", "ui_meta": {"hermes-bots": {"title": "Curie Lab", "hidden": true, "face": 4}}},
              {"name": "  "},
              {"display_name": "nameless"}
            ]}
            """.trimIndent(),
        )!!
        assertTrue(snapshot.supportsBotProtocol)
        assertEquals(listOf("default", "curie"), snapshot.bots.map { it.name })
        val main = snapshot.bots[0]
        assertTrue(main.isPinned)
        assertTrue(main.hasAvatar)
        assertTrue(main.isDefault)
        assertEquals("#112233", main.shownColor)
        assertEquals(BotCategoryTag("sec-1", "Home"), main.category)
        assertEquals("s1", main.canonicalSessionId)
        assertEquals("s1b", main.canonicalSession?.resolvedId)
        assertEquals(100.0, main.lastActivity!!, 0.0)
        assertEquals("Hermes", main.displayLabel)
        val curie = snapshot.bots[1]
        assertTrue(curie.isHiddenByMeta)
        assertEquals("Curie Lab", curie.displayLabel)
        assertEquals(4, curie.starterFace)
    }

    @Test
    fun `not a profiles envelope reads as a failure, never as no bots`() {
        assertNull(roster("""{"sessions": []}"""))
        assertNull(roster("[]"))
        assertEquals(0, roster("""{"profiles": []}""")!!.bots.size)
    }

    @Test
    fun `a display name that is only the id shows the id capitalized`() {
        val bot = BotProfile(name = "atlas", displayName = "atlas")
        assertEquals("Atlas", bot.displayLabel)
    }

    @Test
    fun `bots without a face get the first free ones, the main bot first`() {
        val bots = listOf(
            BotProfile(name = "zed"),
            BotProfile(name = "default", isDefault = true),
            BotProfile(name = "amy"),
            BotProfile(name = "held", starterFace = 0),
        )
        val faces = StarterFaces.assign(bots).associate { it.name to it.starterFace }
        assertEquals(0, faces["held"])
        assertEquals(1, faces["default"])
        assertEquals(2, faces["amy"])
        assertEquals(3, faces["zed"])
    }

    @Test
    fun `faces past the twelve keep varying`() {
        assertEquals(12, StarterFaces.set.size)
        assertEquals("#", StarterFaces.face(12).hex.take(1))
        assertFalse(StarterFaces.face(12) == StarterFaces.face(13))
    }

    @Test
    fun `display order puts pinned first, then newest activity, then name`() {
        val ordered = BotProfile.displayOrder(
            listOf(
                BotProfile(name = "b", lastActive = 5.0),
                BotProfile(name = "a", lastActive = 5.0),
                BotProfile(name = "new", lastActive = 9.0),
                BotProfile(name = "pin", isPinned = true, lastActive = 1.0),
            ),
        )
        assertEquals(listOf("pin", "new", "a", "b"), ordered.map { it.name })
    }

    private fun rows(text: String) = BotChatLookupParse.rows(Json.parseToJsonElement(text))

    @Test
    fun `one malformed lookup row fails the whole lookup`() {
        assertNull(rows("""{"sessions": [{"id": "a"}, {"title": "no id"}]}"""))
        assertNull(rows("""{"nothing": 1}"""))
        assertEquals(1, rows("""{"sessions": [{"id": "a", "title": "Bot Chat"}]}""")!!.size)
    }

    @Test
    fun `the canonical title is judged by the root title when there is one`() {
        assertTrue(BotChatLookupRow("a", title = "Bot Chat").isCanonicalTitle())
        assertFalse(BotChatLookupRow("a", title = "Bot Chat", rootTitle = "Something").isCanonicalTitle())
        assertTrue(BotChatLookupRow("a", title = "renamed", rootTitle = "Bot Chat").isCanonicalTitle())
        assertEquals("tip", BotChatLookupRow("a", resolvedId = "tip").resumeTargetId)
    }

    @Test
    fun `resolve opens the confirmed row, breaking a tie with the roster`() {
        val rows = listOf(
            BotChatLookupRow("a", title = "Bot Chat"),
            BotChatLookupRow("b", resolvedId = "b-tip", title = "Bot Chat"),
        )
        val pinned = BotChatResolver.resolve(rows, "b").getOrThrow()
        assertEquals(BotChatResolution.OpenExisting("b", "b-tip"), pinned)
        val first = BotChatResolver.resolve(rows, null).getOrThrow()
        assertEquals(BotChatResolution.OpenExisting("a", "a"), first)
    }

    @Test
    fun `an empty lookup creates only when the roster has no canonical chat`() {
        assertEquals(BotChatResolution.Create, BotChatResolver.resolve(emptyList(), null).getOrThrow())
        assertTrue(BotChatResolver.resolve(emptyList(), "s1").exceptionOrNull() is BotChatUnconfirmedAbsence)
    }

    @Test
    fun `a title collision is spotted by code or message`() {
        assertTrue(BotChatResolver.isTitleCollision(RpcError(4022, "x", null)))
        assertTrue(BotChatResolver.isTitleCollision(RpcError(1, "Title already in use", null)))
        assertFalse(BotChatResolver.isTitleCollision(RpcError(1, "boom", null)))
    }

    // --- the opener ---

    private class Gateway(
        val finds: ArrayDeque<List<BotChatLookupRow>?>,
        val created: () -> String? = { null },
    ) : BotChatGateway {
        var creates = 0
        override suspend fun find(profile: String) = finds.removeFirst()
        override suspend fun create(profile: String): String? {
            creates++
            return created()
        }
    }

    @Test
    fun `the opener opens an existing chat without creating`() = runTest {
        val gateway = Gateway(ArrayDeque(listOf(listOf(BotChatLookupRow("a", title = "Bot Chat")))))
        val result = BotChatOpener(gateway).open(BotProfile(name = "x"))
        assertEquals("a", result.getOrThrow())
        assertEquals(0, gateway.creates)
    }

    @Test
    fun `the opener creates when absence is confirmed and opens the stored id`() = runTest {
        val gateway = Gateway(ArrayDeque(listOf(emptyList())), created = { "stored-1" })
        assertEquals("stored-1", BotChatOpener(gateway).open(BotProfile(name = "x")).getOrThrow())
        assertEquals(1, gateway.creates)
    }

    @Test
    fun `the opener never creates on an unconfirmed absence or a failed lookup`() = runTest {
        val unconfirmed = Gateway(ArrayDeque(listOf(emptyList())))
        val bot = BotProfile(name = "x", canonicalSession = BotCanonicalSession("s1", null, null, null))
        assertTrue(BotChatOpener(unconfirmed).open(bot).isFailure)
        assertEquals(0, unconfirmed.creates)
        val failed = Gateway(ArrayDeque(listOf(null)))
        assertTrue(BotChatOpener(failed).open(BotProfile(name = "x")).isFailure)
        assertEquals(0, failed.creates)
    }

    @Test
    fun `a call that times out is a failed open, not a cancelled one`() = runTest {
        val slow = object : BotChatGateway {
            var findAnswers = false
            override suspend fun find(profile: String): List<BotChatLookupRow>? =
                if (findAnswers) emptyList() else withTimeout(1) { awaitCancellation() }
            override suspend fun create(profile: String): String? = withTimeout(1) { awaitCancellation() }
        }
        assertTrue(BotChatOpener(slow).open(BotProfile(name = "x")).isFailure)
        slow.findAnswers = true
        assertTrue(BotChatOpener(slow).open(BotProfile(name = "x")).isFailure)
    }

    @Test
    fun `a title collision adopts the winner instead of forking`() = runTest {
        val gateway = Gateway(
            ArrayDeque(listOf(emptyList(), listOf(BotChatLookupRow("win", resolvedId = "win-tip", title = "Bot Chat")))),
            created = { throw RpcError(4022, "title already in use", null) },
        )
        assertEquals("win-tip", BotChatOpener(gateway).open(BotProfile(name = "x")).getOrThrow())
    }

    @Test
    fun `a create that names no stored id is found by its title`() = runTest {
        val gateway = Gateway(
            ArrayDeque(listOf(emptyList(), listOf(BotChatLookupRow("made", title = "Bot Chat")))),
            created = { null },
        )
        assertEquals("made", BotChatOpener(gateway).open(BotProfile(name = "x")).getOrThrow())
    }

}
