package app.conduit.android.launch

import app.conduit.android.data.Credentials
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatIndexTest {
    private val dashboardId = "3f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e"
    private val context = ChatIndexContext(dashboardId, "Home", "default")

    private fun session(
        id: String,
        title: String,
        profile: String? = null,
        archived: Boolean = false,
        source: String? = null,
        preview: String? = null,
        lastMessagePreview: String? = null,
    ) = SessionSummary(
        id = id,
        title = title,
        preview = preview,
        updatedAt = 1.0,
        profile = profile,
        archived = archived,
        source = source,
        lastMessagePreview = lastMessagePreview,
    )

    private fun bot(
        name: String,
        title: String? = null,
        canonicalId: String? = null,
        preview: String? = "SECRET_BOT_PREVIEW",
    ) = BotProfile(
        name = name,
        botTitle = title,
        canonicalSession = canonicalId?.let {
            BotCanonicalSession(id = it, resolvedId = null, lastActive = 1.0, preview = preview)
        },
    )

    @Test
    fun shortcutIdsAreStableAndDeterministic() {
        val id = ChatIndex.shortcutId(dashboardId, WidgetConversationKind.Dashboard, "default", "s1")
        assertEquals(id, ChatIndex.shortcutId(dashboardId, WidgetConversationKind.Dashboard, "default", "s1"))
        assertTrue(id.matches(Regex("^chat_[0-9a-f]{16}$")))
        assertNotEquals(id, ChatIndex.shortcutId("other", WidgetConversationKind.Dashboard, "default", "s1"))
        assertNotEquals(id, ChatIndex.shortcutId(dashboardId, WidgetConversationKind.Bot, "default", "s1"))
        assertNotEquals(id, ChatIndex.shortcutId(dashboardId, WidgetConversationKind.Dashboard, "bot", "s1"))
        assertNotEquals(id, ChatIndex.shortcutId(dashboardId, WidgetConversationKind.Dashboard, "default", "s2"))
    }

    @Test
    fun aBotKeepsItsIdWhenItsBotChatMovesToAnotherSession() {
        fun id(session: String?, on: ChatIndexContext = context) =
            ChatIndex.build(on, bots = listOf(bot("hermes", canonicalId = session))).single().id
        assertEquals(id("first"), id("after-compression"))
        assertEquals(id("first"), id(null))
        // A notification and the launcher list describe the bot the same way, an unnamed main bot too.
        assertEquals(
            ChatIndex.build(context, bots = listOf(bot("default", canonicalId = "first"))).single(),
            ChatIndex.botEntry(context, "default", "Hermes", "first"),
        )
        assertTrue(id("first").matches(Regex("^bot_[0-9a-f]{16}_[0-9a-f]{16}$")))
        assertNotEquals(id("first"), id("first", context.copy(dashboardId = "other")))
        assertEquals(id("first"), ChatIndex.botShortcutId(dashboardId.uppercase(), "Hermes"))
    }

    @Test
    fun pinnedRecentAndBotsAreDedupedAndBlankArchivedCronRowsExcluded() {
        val rows = listOf(
            session("p1", "Pinned one", preview = "SECRET_PREVIEW", lastMessagePreview = "SECRET_LAST"),
            session("r1", "Recent one"),
            session("r1", "Recent one duplicate"),
            session("archived", "Archived chat", archived = true),
            session("cron", "Scheduled run", source = "cron"),
            session("blank", "   "),
            session("", "No id"),
            session("blank-preview", " \n ", preview = "SECRET_PREVIEW"),
        )
        val bots = listOf(
            bot("hermes", title = "Hermes", canonicalId = "bot-session"),
            bot("helper"),
            bot("   "),
        )
        val entries = ChatIndex.build(context, rows, listOf("p1", "missing"), bots, limit = 20)

        assertEquals(4, entries.size)
        assertEquals(listOf("Pinned one", "Recent one", "Hermes", "Helper"), entries.map { it.shortLabel })
        assertEquals(4, entries.map { it.id }.toSet().size)
        assertTrue(entries.none { it.sessionId == "archived" || it.sessionId == "cron" })
        assertTrue(entries.none { it.shortLabel.isBlank() })
    }

    @Test
    fun capRespectsLimitKeepingPinnedAndRecentFirst() {
        val rows = (1..5).map { session("s$it", "Chat $it") }
        val withoutBots = ChatIndex.build(context, rows, listOf("s4"), emptyList(), limit = 3)
        assertEquals(listOf("Chat 4", "Chat 1", "Chat 2"), withoutBots.map { it.shortLabel })

        val withBot = ChatIndex.build(context, rows, listOf("s4"), listOf(bot("hermes")), limit = 3)
        assertEquals(listOf("Chat 4", "Chat 1", "Hermes"), withBot.map { it.shortLabel })
    }

    @Test
    fun botsReserveSlotsSoHighChatVolumeDoesNotCrowdThemOut() {
        val rows = (1..12).map { session("s$it", "Chat $it") }
        val bots = listOf(
            BotProfile(name = "hidden", botTitle = "Hidden", isHiddenByMeta = true, isPinned = true),
            BotProfile(name = "quiet", botTitle = "Quiet", lastActive = 1.0),
            BotProfile(name = "active", botTitle = "Active", lastActive = 10.0),
            BotProfile(name = "pinned", botTitle = "Pinned Bot", isPinned = true, lastActive = 2.0),
        )

        val capped = ChatIndex.build(context, rows, listOf("s11", "s12"), bots, limit = 10)
        assertEquals(10, capped.size)
        assertEquals(8, capped.count { it.kind == WidgetConversationKind.Dashboard })
        assertEquals(listOf("Pinned Bot", "Active"), capped.filter { it.kind == WidgetConversationKind.Bot }.map { it.shortLabel })
        assertEquals(listOf("Chat 11", "Chat 12"), capped.take(2).map { it.shortLabel })

        // Hidden bots do not steal slots from sessions when fewer eligible bots exist than reserved.
        val oneEligibleBot = ChatIndex.build(
            context,
            rows,
            emptyList(),
            listOf(
                BotProfile(name = "hidden", botTitle = "Hidden", isHiddenByMeta = true),
                bot("hermes", title = "Hermes"),
            ),
            limit = 10,
        )
        assertEquals(10, oneEligibleBot.size)
        assertEquals(9, oneEligibleBot.count { it.kind == WidgetConversationKind.Dashboard })
        assertEquals(listOf("Hermes"), oneEligibleBot.filter { it.kind == WidgetConversationKind.Bot }.map { it.shortLabel })

        // Unused session slots spill over to bots.
        val fewSessions = ChatIndex.build(context, rows.take(2), emptyList(), bots, limit = 10)
        assertEquals(5, fewSessions.size)
        assertEquals(listOf("Chat 1", "Chat 2", "Pinned Bot", "Active", "Quiet"), fewSessions.map { it.shortLabel })

        // A 1-slot cap keeps the top chat when chats exist, or the top bot when none do.
        assertEquals(listOf("Chat 1"), ChatIndex.build(context, rows, emptyList(), bots, limit = 1).map { it.shortLabel })
        assertEquals(listOf("Pinned Bot"), ChatIndex.build(context, emptyList(), emptyList(), bots, limit = 1).map { it.shortLabel })
    }

    @Test
    fun contextForSkipsBiometricLockedAndSignedOutSignIns() {
        val creds = Credentials(
            baseUrl = "https://hermes.example",
            profile = "work",
            mode = AuthMode.Token("tok"),
            requireBiometric = false,
        )
        val entry = SavedDashboardEntry(id = dashboardId, baseUrl = "https://hermes.example", name = "Home")

        assertNull(ChatIndex.contextFor(null, entry))
        assertNull(ChatIndex.contextFor(creds.copy(requireBiometric = true), entry))
        assertTrue(
            ChatIndex.build(
                ChatIndex.contextFor(creds.copy(requireBiometric = true), entry),
                sessions = listOf(session("s1", "Private Chat")),
                bots = listOf(bot("hermes")),
            ).isEmpty(),
        )
        assertEquals(ChatIndexContext(dashboardId, "Home", "work"), ChatIndex.contextFor(creds, entry))
        assertEquals(
            ChatIndexContext("https://hermes.example", "hermes.example", "work"),
            ChatIndex.contextFor(creds, null),
        )
    }

    @Test
    fun privacyInvariantNeverCarriesMessagePreviews() {
        val secrets = listOf("SECRET_PREVIEW", "SECRET_LAST", "SECRET_BOT_PREVIEW")
        val entries = ChatIndex.build(
            context = context,
            sessions = listOf(
                session("s1", "Planning", preview = secrets[0], lastMessagePreview = secrets[1]),
            ),
            bots = listOf(bot("hermes", title = "Hermes", canonicalId = "bot-s1", preview = secrets[2])),
        )
        assertEquals(2, entries.size)
        for (entry in entries) {
            val fields = listOf(entry.shortLabel, entry.longLabel, entry.capabilityValue, entry.uri)
            for (field in fields) {
                for (secret in secrets) assertFalse(field, field.contains(secret))
            }
        }
    }

    @Test
    fun dashboardAndBotUrisParseThroughMainActivityParsers() {
        val uuidEntries = ChatIndex.build(
            context = context,
            sessions = listOf(session("sess-one", "Dashboard chat")),
            bots = listOf(
                bot("hermes", title = "Hermes", canonicalId = "bot-session"),
                bot("helper"),
            ),
        )
        assertEquals(3, uuidEntries.size)
        val dashboardEntry = uuidEntries.first { it.kind == WidgetConversationKind.Dashboard }
        val dashboardWidget = WidgetLaunchLink.parse(dashboardEntry.uri)
        assertNotNull(dashboardWidget)
        assertEquals(WidgetLaunchAction.Resume, dashboardWidget!!.action)
        assertEquals("sess-one", dashboardWidget.reference?.sessionId)
        assertEquals(dashboardId, dashboardWidget.workspace?.dashboardId)

        val hermes = uuidEntries.first { it.profile == "hermes" }
        val botWidget = WidgetLaunchLink.parse(hermes.uri)
        assertNotNull(botWidget)
        assertEquals(WidgetConversationKind.Bot, botWidget!!.reference?.kind)
        assertEquals("hermes", botWidget.reference?.scopeProfile)
        assertEquals("bot-session", botWidget.reference?.sessionId)

        val helper = uuidEntries.first { it.profile == "helper" }
        assertEquals("helper", ConduitBotLink.parse(helper.uri)?.profile)
        assertNull(WidgetLaunchLink.parse(helper.uri))

        val dashEntries = ChatIndex.build(
            context = ChatIndexContext("dash-host.example", "Laptop", "default"),
            sessions = listOf(session("sess-one", "Dashboard chat")),
            bots = listOf(bot("hermes", title = "Hermes", canonicalId = "bot-session")),
        )
        assertEquals(2, dashEntries.size)
        val sessionLink = ConduitSessionLink.parse(
            dashEntries.first { it.kind == WidgetConversationKind.Dashboard }.uri,
        )
        assertNotNull(sessionLink)
        assertEquals("sess-one", sessionLink!!.sessionId)
        assertEquals("default", sessionLink.profile)
        assertEquals("dash-host.example", sessionLink.dashboard)
        val botLink = ConduitBotLink.parse(dashEntries.first { it.kind == WidgetConversationKind.Bot }.uri)
        assertNotNull(botLink)
        assertEquals("hermes", botLink!!.profile)
    }

    @Test
    fun everyGeneratedUriParsesThroughAtLeastOneParser() {
        val entries = listOf(
            context,
            ChatIndexContext("not-a-uuid", "Laptop", "default"),
        ).flatMap { ctx ->
            ChatIndex.build(
                ctx,
                sessions = listOf(
                    session("cron:2026", "Colon id"),
                    session("bad/id", "Slash id"),
                    session("ok", "Normal"),
                ),
                bots = listOf(bot("hermes"), bot("bad/name")),
            )
        }
        assertTrue(entries.isNotEmpty())
        for (entry in entries) {
            val parsed = WidgetLaunchLink.parse(entry.uri) ?: ConduitSessionLink.parse(entry.uri) ?: ConduitBotLink.parse(entry.uri)
            assertNotNull("unparsable ${entry.uri}", parsed)
        }
    }

    @Test
    fun hiddenBotsAreExcludedAndPinnedAndActiveBotsRankFirst() {
        val bots = listOf(
            BotProfile(name = "hidden", botTitle = "Hidden", isHiddenByMeta = true, isPinned = true),
            BotProfile(name = "idle", botTitle = "Idle", lastActive = 1.0),
            BotProfile(name = "recent", botTitle = "Recent", lastActive = 10.0),
            BotProfile(name = "pinned", botTitle = "Pinned", isPinned = true, lastActive = 2.0),
        )
        val entries = ChatIndex.build(context, bots = bots, limit = 2)
        assertEquals(listOf("Pinned", "Recent"), entries.map { it.shortLabel })
        assertTrue(ChatIndex.build(context, bots = bots, limit = 10).none { it.profile == "hidden" })
    }

    @Test
    fun unsafeSessionIdsAreExcludedAndUnsafeBotCanonicalFallsBackToBotLink() {
        val badRows = listOf(
            session("bad/id", "Slash"),
            session("bad?id", "Query"),
            session("bad#id", "Hash"),
            session("bad%20id", "Percent"),
            session("has space", "Space"),
            session("..", "DotDot"),
            session("safe:id_1.2-3", "Safe"),
        )
        val entries = ChatIndex.build(
            context = context,
            sessions = badRows,
            bots = listOf(bot("hermes", title = "Hermes", canonicalId = "bad/canonical")),
        )
        assertEquals(2, entries.size)
        val dash = entries.first { it.kind == WidgetConversationKind.Dashboard }
        assertEquals("safe:id_1.2-3", dash.sessionId)
        val hermes = entries.first { it.kind == WidgetConversationKind.Bot }
        assertEquals("hermes", ConduitBotLink.parse(hermes.uri)?.profile)
    }

    @Test
    fun crossProfileDashboardSessionRoundTripsThroughWidgetLink() {
        val entries = ChatIndex.build(
            context = context,
            sessions = listOf(session("sess-work", "Work chat", profile = "work")),
        )
        assertEquals(1, entries.size)
        val parsed = WidgetLaunchLink.parse(entries.single().uri)
        assertNotNull(parsed)
        assertEquals("work", parsed!!.workspace?.profile)
        assertEquals("work", parsed.reference?.scopeProfile)
        assertEquals("sess-work", parsed.reference?.sessionId)
    }
}
