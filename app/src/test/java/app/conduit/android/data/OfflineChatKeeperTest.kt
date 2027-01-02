package app.conduit.android.data

import app.conduit.android.net.BoundDestinationChangedException
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.health.HealthSyncJobService
import app.conduit.android.launch.AgentWidgetJobService
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary
import app.conduit.android.push.DashboardRequest
import app.conduit.android.push.DirectPushJobService
import app.conduit.android.push.OfflineChatsJobService
import app.conduit.android.push.OutboxDrainJobService
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Keeping chats on the phone that were never opened there. */
@OptIn(ExperimentalCoroutinesApi::class)
class OfflineChatKeeperTest {
    @get:Rule val folder = TemporaryFolder()
    private val home = "https://one.example"
    private val day = 24 * 60 * 60 * 1000L
    private var now = 1_000 * day
    private val root by lazy { File(folder.root, "chat-cache") }
    private var maxChats = ChatCache.MAX_TRANSCRIPTS
    private val key = TestChatKey()
    private val cache by lazy { ChatCache(root, maxTranscripts = maxChats, clock = { now }, key = key) }

    /** A chat as the host keeps it. */
    private class HostChat(val id: String, val daysAgo: Double, val texts: List<String>, val more: String = "")

    private var chats = mutableMapOf<String, List<HostChat>>()
    private val asked = mutableListOf<String>()
    private val pauses = mutableListOf<Long>()
    private var dashboard: String? = home
    private var onWifi = true
    private var before: suspend (path: String) -> Unit = {}

    private val host = DashboardRequest { _, path, profile, query, _ ->
        before(path)
        val asks = query.toMap()
        // Hermes answers for another profile when none is named.
        assertEquals(if (profile == "default") "default" else null, asks["profile"])
        val offset = asks["offset"]!!.toInt()
        val limit = asks["limit"]!!.toInt()
        val own = chats[profile].orEmpty()
        if (path == "/api/profiles/sessions") {
            asked += "list $profile $offset"
            val rows = own.drop(offset).take(limit).joinToString(",") {
                val at = (now - (it.daysAgo * day).toLong()) / 1000
                """{"id":"${it.id}","title":"Title ${it.id}","profile":"$profile","message_count":${it.texts.size},"last_active":$at${it.more}}"""
            }
            json("""{"sessions":[$rows],"total":${own.size}}""")
        } else {
            val id = path.removePrefix("/api/sessions/").removeSuffix("/messages")
            asked += "chat $id"
            val chat = own.firstOrNull { it.id == id } ?: throw DashboardHttpException(404, "gone")
            // Newest page first, each page oldest first, as Hermes sends them.
            val end = (chat.texts.size - offset).coerceAtLeast(0)
            val rows = (maxOf(0, end - limit) until end).joinToString(",") {
                """{"id":${it + 1},"role":"${if (it % 2 == 0) "user" else "assistant"}","content":"${chat.texts[it]}","timestamp":${1_000 + it}}"""
            }
            json("""{"messages":[$rows],"pagination":{"order":"latest"}}""")
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    private fun keeper(scope: TestScope = TestScope()) = OfflineChatKeeper(
        cache = cache,
        scope = scope,
        dashboard = { dashboard },
        requests = { host },
        isOnline = { wifiOnly -> onWifi || !wifiOnly },
        clock = { now },
        pause = { pauses += it },
        dispatcher = Dispatchers.Unconfined,
    )

    private fun turnOn(vararg bots: Pair<String, OfflineBot>, wifiOnly: Boolean = true) =
        cache.setOfflineChats(home, OfflineChats(wifiOnly, bots.toMap()))

    private fun run() = runBlocking { keeper().run() }
    private fun forget() = runBlocking { keeper().forget(home) }
    private fun kept(profile: String = "default") = cache.savedChats(home, profile).map { it.sessionId }.toSet()
    private fun find(query: String, profile: String = "default") = SavedChatSearch.search(cache, listOf(ChatScope(home, profile)), query)!!.hits

    @Test
    fun `nothing is fetched until a bot is turned on`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        assertEquals(OfflineChatKeeper.Outcome.DONE, run())
        assertEquals(emptyList<String>(), asked)
        assertEquals(false, keeper().isOn())
    }

    @Test
    fun `a code in the middle of an old chat never opened here is found without the host`() {
        val texts = List(450) { "message $it" }.toMutableList().also { it[120] = "The made-up door code is 4812" }
        chats["default"] = listOf(HostChat("recent", 0.5, listOf("hi")), HostChat("old", 25.0, texts))
        turnOn("default" to OfflineBot(30))
        assertEquals(OfflineChatKeeper.Outcome.DONE, run())
        dashboard = null

        val hit = find("door code").single()
        assertEquals("old", hit.sessionId)
        assertEquals("Title old", hit.title)
        // Opening the chat draws the same copy, so the message is there to go to.
        val opened = cache.loadTranscript(home, "default", "old")!!.messages
        assertEquals(450, opened.size)
        assertEquals("The made-up door code is 4812", opened.single { it.id == hit.messageId }.text)
        assertEquals(opened.map { it.id }.distinct(), opened.map { it.id })
    }

    @Test
    fun `only the bots turned on, their days and private chats are kept`() {
        chats["default"] = listOf(
            HostChat("mine", 1.0, listOf("hi")),
            HostChat("dm", 1.0, listOf("hi"), ""","source":"telegram","chat_type":"dm""""),
            HostChat("room", 1.0, listOf("hi"), ""","source":"discord","chat_type":"group""""),
            HostChat("thread", 1.0, listOf("hi"), ""","source":"slack","chat_type":"thread""""),
            HostChat("theirBot", 1.0, listOf("hi"), ""","source":"a2a""""),
            HostChat("botRoom", 1.0, listOf("hi"), ""","source":"bot_room""""),
            HostChat("old", 31.0, listOf("hi")),
        )
        chats["atlas"] = listOf(HostChat("other", 1.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals(setOf("mine", "dm"), kept())
        assertEquals(emptySet<String>(), kept("atlas"))
        // Nothing of an excluded chat was even asked for.
        assertEquals(setOf("list default 0", "chat mine", "chat dm"), asked.toSet())

        turnOn("default" to OfflineBot(30, groupChats = true))
        run()
        assertEquals(setOf("mine", "dm", "room", "thread", "theirBot", "botRoom"), kept())
    }

    @Test
    fun `a pinned old chat at the top of the list doesn't end it`() {
        chats["default"] = listOf(HostChat("pinned", 300.0, listOf("hi"), ""","pinned":true""")) +
            List(150) { HostChat("c$it", 1.0, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals(List(150) { "c$it" }.toSet(), kept())
    }

    @Test
    fun `a run cut off goes on where it stopped, and an unchanged chat isn't fetched again`() {
        chats["default"] = List(5) { HostChat("c$it", 1.0 + it, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        before = { if (asked.size == 4) throw IOException("no connection") }
        assertEquals(OfflineChatKeeper.Outcome.TRY_LATER, run())
        assertEquals(setOf("c0", "c1", "c2"), kept())

        before = {}
        asked.clear()
        assertEquals(OfflineChatKeeper.Outcome.DONE, run())
        assertEquals(listOf("list default 0", "chat c3", "chat c4"), asked)

        now += day
        chats["default"] = listOf(HostChat("c0", 0.1, listOf("hi", "again"))) + chats["default"]!!.drop(1).map { HostChat(it.id, it.daysAgo + 1, it.texts) }
        asked.clear()
        run()
        assertEquals(listOf("list default 0", "chat c0"), asked)
        assertEquals(1, find("again").size)
    }

    @Test
    fun `one request at a time, with a rest as long as the host needed`() {
        chats["default"] = List(3) { HostChat("c$it", 1.0, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        var open = 0
        before = {
            assertEquals(1, ++open)
            yield()
            now += 4_000
            open -= 1
        }
        run()
        assertEquals(listOf(4_000L, 4_000L, 4_000L), pauses)
    }

    @Test
    fun `a busy host ends the run, a chat it can't read doesn't`() {
        chats["default"] = List(3) { HostChat("c$it", 1.0, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        before = { if (it.endsWith("/c1/messages")) throw DashboardHttpException(500, "broken") }
        assertEquals(OfflineChatKeeper.Outcome.DONE, run())
        assertEquals(setOf("c0", "c2"), kept())

        cache.dropFetched(home, "default")
        before = { if (it.endsWith("/c1/messages")) throw DashboardHttpException(429, "busy") }
        assertEquals(OfflineChatKeeper.Outcome.TRY_LATER, run())
        assertEquals(setOf("c0"), kept())
    }

    @Test
    fun `mobile data is used only when allowed`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        onWifi = false
        turnOn("default" to OfflineBot(30))
        assertEquals(OfflineChatKeeper.Outcome.TRY_LATER, run())
        assertEquals(emptyList<String>(), asked)

        turnOn("default" to OfflineBot(30), wifiOnly = false)
        assertEquals(OfflineChatKeeper.Outcome.DONE, run())
        assertEquals(setOf("a"), kept())
    }

    @Test
    fun `a chat still being fetched at sign out is not saved after it`() = runTest {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("The made-up door code is 4812")))
        turnOn("default" to OfflineBot(30))
        val asking = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        before = { if (it.endsWith("/messages")) { asking.complete(Unit); answer.await() } }
        val run = async { keeper(this@runTest).run() }
        asking.await()
        cache.wipeAll()
        answer.complete(Unit)
        run.await()
        assertEquals(emptySet<String>(), kept())
        assertEquals(emptyList<File>(), root.walkTopDown().filter { it.isFile }.toList())
    }

    @Test
    fun `switching to another dashboard ends the run`() {
        chats["default"] = List(3) { HostChat("c$it", 1.0, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        before = { if (it.endsWith("/c1/messages")) throw BoundDestinationChangedException() }
        assertEquals(OfflineChatKeeper.Outcome.TRY_LATER, run())
        assertEquals(setOf("c0"), kept())
    }

    @Test
    fun `its background job takes no other job's place`() {
        // Android replaces a scheduled job by one with the same id.
        val ids = listOf(
            OfflineChatsJobService.JOB_ID, AgentWidgetJobService.JOB_ID_REFRESH, AgentWidgetJobService.JOB_ID_REFRESH_NOW,
            OutboxDrainJobService.JOB_ID, DirectPushJobService.JOB_ID, HealthSyncJobService.JOB_ID,
        )
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `the app lock closing in the middle ends the run`() {
        chats["default"] = List(3) { HostChat("c$it", 1.0, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        before = { if (it.endsWith("/c1/messages")) dashboard = null }
        assertEquals(OfflineChatKeeper.Outcome.TRY_LATER, run())
        assertEquals(listOf("list default 0", "chat c0", "chat c1"), asked)
    }

    @Test
    fun `turning a bot off, or its days down, forgets what was fetched but not what was opened`() = runTest {
        chats["default"] = listOf(HostChat("new", 1.0, listOf("hi")), HostChat("old", 20.0, listOf("hi")), HostChat("opened", 20.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        cache.saveTranscript(home, "default", "opened", cache.loadTranscript(home, "default", "opened")!!.messages)
        dashboard = null // so choosing starts no run of its own

        keeper(this).choose(home, OfflineChats(bots = mapOf("default" to OfflineBot(7))))
        assertEquals(setOf("new", "opened"), kept())
        keeper(this).choose(home, OfflineChats())
        assertEquals(setOf("opened"), kept())
    }

    @Test
    fun `a chat deleted on the host, or grown too old, goes from the phone`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")), HostChat("b", 29.0, listOf("hi")), HostChat("c", 2.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        now += 2 * day
        chats["default"] = listOf(HostChat("a", 3.0, listOf("hi")), HostChat("b", 31.0, listOf("hi")))
        run()
        assertEquals(setOf("a"), kept())
    }

    @Test
    fun `fetched chats stop at the room there is and never push out an opened one`() {
        maxChats = 3
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "mine", timestamp = 1.0)))
        chats["default"] = List(5) { HostChat("c$it", 1.0 + it, listOf("hi")) }
        turnOn("default" to OfflineBot(30))
        val keeper = keeper()
        runBlocking { keeper.run() }
        assertEquals(setOf("opened", "c0", "c1"), kept())
        assertEquals(setOf("default"), keeper.full.value)

        // Opening another chat makes room by dropping the oldest fetched one.
        cache.saveTranscript(home, "default", "second", listOf(ChatMessage("1", Role.User, "mine too", timestamp = 1.0)))
        assertEquals(setOf("opened", "second", "c0"), kept())
    }

    @Test
    fun `a longer copy read here is not replaced by part of the chat`() {
        val mine = List(300) { ChatMessage("${it + 1}", Role.User, "row $it", timestamp = 1_000.0 + it) }
        cache.saveTranscript(home, "default", "a", mine)
        now += day
        chats["default"] = listOf(HostChat("a", 0.1, List(10) { "part $it" }))
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals(mine, cache.loadTranscript(home, "default", "a")!!.messages)
    }

    @Test
    fun `another account at the same address starts with everything off, opened chats too`() {
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "The made-up door code is 4812", timestamp = 1.0)))
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals("opened", find("4812").single().sessionId)

        assertTrue(forget())
        assertEquals(OfflineChats(), cache.offlineChats(home))
        assertEquals(emptySet<String>(), kept())
        assertTrue(find("4812").isEmpty())
        assertEquals(emptyList<File>(), root.walkTopDown().filter { it.isFile }.toList())
    }

    @Test
    fun `another account finds nothing of chats opened under another spelling of the address`() {
        val typed = "https://One.Example/"
        cache.saveTranscript(typed, "default", "opened", listOf(ChatMessage("1", Role.User, "The made-up door code is 4812", timestamp = 1.0)))
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        cache.setOfflineChats(typed, OfflineChats(bots = mapOf("default" to OfflineBot(30))))
        run()
        assertEquals("opened", find("4812").single().sessionId)

        assertTrue(forget())
        assertTrue(find("4812").isEmpty())
        assertEquals(emptySet<String>(), kept())
        assertEquals(emptyList<File>(), root.walkTopDown().filter { it.isFile }.toList())
    }

    @Test
    fun `the next account can turn its own bots on after the last account is forgotten`() = runTest {
        turnOn("default" to OfflineBot(30))
        assertTrue(forget())
        assertTrue(keeper(this).choose(home, OfflineChats(bots = mapOf("default" to OfflineBot(7)))))
        assertEquals(OfflineBot(7), cache.offlineChats(home).bots["default"])
    }

    @Test
    fun `progress ends with the run`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")), HostChat("b", 1.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        val keeper = keeper()
        val seen = mutableListOf<OfflineChatKeeper.Progress?>()
        before = { seen += keeper.progress.value }
        runBlocking { keeper.run() }
        assertEquals(listOf(null, OfflineChatKeeper.Progress("default", 0, 2), OfflineChatKeeper.Progress("default", 1, 2)), seen)
        assertNull(keeper.progress.value)
        assertEquals(true, keeper.isOn())
    }

    @Test
    fun `a newer chat takes the place of the oldest fetched one, and saved ones stay up to date when full`() {
        maxChats = 3
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "mine", timestamp = 1.0)))
        chats["default"] = listOf(HostChat("b", 2.0, listOf("hi")), HostChat("c", 3.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals(setOf("opened", "b", "c"), kept())

        // "new" pushes out "c"; "older" fits no more and is asked for once; "opened" is still brought up to date.
        now += day
        chats["default"] = listOf(
            HostChat("new", 0.1, listOf("hi")), HostChat("b", 3.0, listOf("hi")), HostChat("c", 4.0, listOf("hi")),
            HostChat("older", 5.0, listOf("hi")), HostChat("oldest", 6.0, listOf("hi")), HostChat("opened", 0.2, listOf("mine", "and more")),
        )
        asked.clear()
        run()
        assertEquals(setOf("opened", "new", "b"), kept())
        assertEquals("opened", find("more").single().sessionId)
        assertFalse("chat oldest" in asked)
    }

    @Test
    fun `a message Hermes got while the chat was fetched is fetched the next time`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("first")))
        turnOn("default" to OfflineBot(30))
        // One more arrives after the answer was put together, but before the phone saves it.
        now += day
        run()
        chats["default"] = listOf(HostChat("a", 0.5, listOf("first", "second")))
        run()
        assertEquals("a", find("second").single().sessionId)
    }

    @Test
    fun `a chat older than the days chosen meanwhile is not saved`() {
        chats["default"] = listOf(HostChat("a", 20.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        before = { if (it.endsWith("/messages")) turnOn("default" to OfflineBot(7)) }
        run()
        assertEquals(emptySet<String>(), kept())
    }

    @Test
    fun `a chat opened here is brought up to date whatever days are chosen meanwhile`() {
        cache.saveTranscript(home, "default", "a", listOf(ChatMessage("1", Role.User, "mine", timestamp = 1.0)), savedAt = now - 25 * day)
        chats["default"] = listOf(HostChat("a", 20.0, listOf("mine", "and more")))
        turnOn("default" to OfflineBot(30))
        before = { if (it.endsWith("/messages")) turnOn("default" to OfflineBot(7)) }
        run()
        assertEquals("a", find("more").single().sessionId)
    }

    @Test
    fun `the rest between requests also holds from one bot to the next`() {
        turnOn("default" to OfflineBot(30), "atlas" to OfflineBot(30))
        run()
        assertEquals(listOf("list default 0", "list atlas 0"), asked)
        assertEquals(1, pauses.size)
    }

    @Test
    fun `another account at the address clears every saved chat without the key`() {
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "The made-up door code is 4812", timestamp = 1.0)))
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        key.available = false
        // Wiping the copies needs no key, so a missing key never stops a sign-in.
        assertTrue(forget())
        assertEquals(OfflineChats(), cache.offlineChats(home))
        assertTrue(find("4812").isEmpty())
        assertEquals(emptyList<File>(), root.walkTopDown().filter { it.isFile }.toList())
        key.available = true
        assertEquals(emptySet<String>(), kept())
    }

    @Test
    fun `without Offline chats another account never waits for the key`() {
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "mine", timestamp = 1.0)))
        key.available = false
        assertTrue(forget())
    }

    @Test
    fun `whether a bot is on isn't known while the key can't be had`() {
        turnOn("default" to OfflineBot(30))
        assertEquals(true, keeper().isOn())
        key.available = false
        assertNull(keeper().isOn())
        dashboard = null
        assertEquals(false, keeper().isOn())
    }

    @Test
    fun `of two quick choices the last one stays`() = runTest {
        val keeper = keeper(this)
        val on = async { keeper.choose(home, OfflineChats(bots = mapOf("default" to OfflineBot(30)))) }
        val off = async { keeper.choose(home, OfflineChats()) }
        assertTrue(on.await() && off.await())
        assertEquals(OfflineChats(), cache.offlineChats(home))
    }

    @Test
    fun `a chat opened long ago is not pushed out by newer fetched ones`() {
        maxChats = 2
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "mine", timestamp = 1.0)))
        root.walkTopDown().single { it.name.startsWith("chat-") && it.isFile }.setLastModified(now - 300 * day)
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")), HostChat("b", 2.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals(setOf("opened", "a"), kept())

        now += day
        chats["default"] = listOf(HostChat("new", 0.1, listOf("hi"))) + chats["default"]!!
        run()
        assertEquals(setOf("opened", "new"), kept())
    }

    @Test
    fun `a saved chat is brought up to date after a newer one found no room`() {
        maxChats = 1
        cache.saveTranscript(home, "default", "opened", listOf(ChatMessage("1", Role.User, "mine", timestamp = 1.0)))
        now += day
        chats["default"] = listOf(HostChat("new", 0.1, listOf("hi")), HostChat("opened", 0.2, listOf("mine", "and more")))
        turnOn("default" to OfflineBot(30))
        run()
        assertEquals(setOf("opened"), kept())
        assertEquals("opened", find("more").single().sessionId)
    }

    @Test
    fun `another account waits while a chat can't be deleted, and the cleanup is done again`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        run()
        val folder = root.walkTopDown().single { it.isFile && it.name.startsWith("chat-") }.parentFile!!
        assertTrue(folder.setWritable(false))
        try {
            assertFalse(forget())
            assertFalse(forget())
        } finally {
            folder.setWritable(true)
        }
        assertTrue(forget())
        assertEquals(OfflineChats(), cache.offlineChats(home))
        assertEquals(emptySet<String>(), kept())
        assertEquals(emptyList<File>(), root.walkTopDown().filter { it.isFile }.toList())
    }

    @Test
    fun `an answer for the last account isn't saved once another turned the same bot on`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")), HostChat("b", 2.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        val keeper = keeper()
        before = {
            if (it.endsWith("/a/messages")) {
                assertTrue(keeper.forget(home))
                turnOn("default" to OfflineBot(30))
            }
        }
        assertEquals(OfflineChatKeeper.Outcome.TRY_LATER, runBlocking { keeper.run() })
        assertEquals(emptySet<String>(), kept())
        assertFalse("chat b" in asked)

        val chat = SessionSummary("a", "Title a", "", now / 1000.0, "default", false)
        val messages = listOf(ChatMessage("1", Role.User, "hi", timestamp = 1.0))
        assertEquals(ChatCache.Kept.UNWANTED, cache.saveFetched(home, "default", chat, shared = false, messages) { false })
        assertEquals(ChatCache.Kept.SAVED, cache.saveFetched(home, "default", chat, shared = false, messages) { true })
    }

    @Test
    fun `a run that started before the account was cleaned up saves nothing after it`() {
        chats["default"] = listOf(HostChat("a", 1.0, listOf("hi")))
        turnOn("default" to OfflineBot(30))
        val asking = CountDownLatch(1)
        val answer = CompletableDeferred<Unit>()
        before = {
            if (it.endsWith("/a/messages")) {
                asking.countDown()
                answer.await()
            }
        }
        val keeper = keeper()
        val run = thread(start = false) { runBlocking { keeper.run() } }
        run.start()
        assertTrue(asking.await(10, TimeUnit.SECONDS))
        assertTrue(runBlocking { keeper.forget(home) })
        turnOn("default" to OfflineBot(30))
        answer.complete(Unit)
        run.join(10_000)
        assertTrue("chat a" in asked)
        assertEquals(emptySet<String>(), kept())
    }

    @Test
    fun `a bot whose chats cannot be listed does not keep the next bot's chats from being kept`() {
        chats["first"] = listOf(HostChat("a", 1.0, listOf("hi")))
        chats["second"] = listOf(HostChat("b", 1.0, listOf("hi")))
        turnOn("first" to OfflineBot(30), "second" to OfflineBot(30))
        var listed = 0
        before = { path ->
            if (path == "/api/profiles/sessions" && ++listed == 1) throw DashboardHttpException(500, "broken")
        }
        assertEquals(OfflineChatKeeper.Outcome.DONE, run())
        assertEquals(setOf("b"), kept("second"))
    }
}
