package app.conduit.android.ui

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Held sends survive the app closing and go out once connected, even with no chat screen open. */
class HeldSendsTest {

    private lateinit var root: File
    private val dashA = "https://a.example"

    private fun held(id: String, profile: String? = null, dashboard: String = dashA, mode: HeldSendMode = HeldSendMode.Send) =
        HeldSends.Held(id = id, text = "text $id", mode = mode, profile = profile, dashboard = dashboard)

    private val sent = mutableListOf<Pair<String, String>>()

    private suspend fun sendWaiting(
        dashboard: String = dashA,
        resume: suspend (String, String?) -> String? = { stored, _ -> "live-$stored" },
        send: suspend (String, String) -> Unit = { live, text -> sent += live to text },
    ) = HeldSends.sendWaiting({ dashboard }, resume, send)

    @Before fun setUp() {
        root = Files.createTempDirectory("held-sends-test").toFile()
        HeldSends.persistTo(null)
        HeldSends.clear()
    }

    @After fun tearDown() {
        HeldSends.persistTo(null)
        HeldSends.clear()
        root.deleteRecursively()
    }

    @Test
    fun `held sends are read back after the app is closed`() {
        val file = File(root, "held-sends.json")
        HeldSends.persistTo(file)
        HeldSends.add("s1", held("a", profile = "atlas"))
        HeldSends.add("s1", held("b"))

        // A new run: memory is empty, the file is not.
        HeldSends.persistTo(null)
        HeldSends.clear()
        HeldSends.persistTo(file)

        assertEquals(listOf(held("a", profile = "atlas"), held("b")), HeldSends.all("s1"))
    }

    @Test
    fun `waiting sends go out in order, except a chat a screen has open`() = runTest {
        HeldSends.add("s1", held("a", profile = "atlas"))
        HeldSends.add("s1", held("b"))
        HeldSends.add("s2", held("c"))
        HeldSends.showing(Any(), "s2")
        val resumed = mutableListOf<Pair<String, String?>>()

        sendWaiting(resume = { stored, profile -> resumed += stored to profile; "live-$stored" })

        assertEquals(listOf("s1" to "atlas"), resumed)
        assertEquals(listOf("live-s1" to "text a", "live-s1" to "text b"), sent)
        assertTrue(HeldSends.all("s1").isEmpty())
        assertEquals(listOf(held("c")), HeldSends.all("s2"))
    }

    @Test
    fun `a failed resume keeps the messages for the next connect`() = runTest {
        HeldSends.add("s1", held("a"))

        sendWaiting(resume = { _, _ -> error("not_found") })
        assertEquals(listOf(held("a")), HeldSends.all("s1"))

        sendWaiting()
        assertEquals(listOf("live-s1" to "text a"), sent)
    }

    @Test
    fun `a failed send stays held, possibly sent, and is left for its chat`() = runTest {
        HeldSends.add("s1", held("a"))
        HeldSends.add("s1", held("b"))

        sendWaiting(send = { live, text -> if (text == "text b") error("busy") else sent += live to text })
        assertEquals(listOf(held("b").copy(possiblySent = true)), HeldSends.all("s1"))

        sendWaiting()
        assertEquals(listOf("live-s1" to "text a"), sent)
    }

    @Test
    fun `a timed-out send is possibly sent and the other chats still go`() = runTest {
        HeldSends.add("s1", held("a"))
        HeldSends.add("s2", held("b"))

        sendWaiting(send = { live, text -> if (live == "live-s1") withTimeout(1) { delay(10) } else sent += live to text })

        assertEquals(listOf(held("a").copy(possiblySent = true)), HeldSends.all("s1"))
        assertEquals(listOf("live-s2" to "text b"), sent)
        assertTrue(HeldSends.all("s2").isEmpty())
    }

    @Test
    fun `messages stay saved until each send returns`() = runTest {
        val file = File(root, "held-sends.json")
        HeldSends.persistTo(file)
        HeldSends.add("s1", held("a"))
        HeldSends.add("s1", held("b"))
        val onDisk = mutableListOf<String>()

        sendWaiting(send = { _, _ -> onDisk += file.readText() })

        assertTrue(onDisk[0].contains("text a") && onDisk[0].contains("text b"))
        assertTrue(onDisk[1].contains("text b") && !onDisk[1].contains("text a"))
    }

    @Test
    fun `Sign Out during a send leaves nothing behind`() = runTest {
        val file = File(root, "held-sends.json")
        HeldSends.persistTo(file)
        HeldSends.add("s1", held("a"))
        HeldSends.add("s1", held("b"))

        sendWaiting(send = { live, text -> sent += live to text; HeldSends.clear() })

        assertEquals(listOf("live-s1" to "text a"), sent)
        assertTrue(HeldSends.all("s1").isEmpty())
        assertTrue(!file.readText().contains("text"))
    }

    @Test
    fun `only the current dashboard's plain sends go out`() = runTest {
        HeldSends.add("s1", held("a", dashboard = "https://b.example"))
        HeldSends.add("s2", held("b", mode = HeldSendMode.Steer))

        sendWaiting()

        assertTrue(sent.isEmpty())
        assertEquals(1, HeldSends.all("s1").size)
        assertEquals(1, HeldSends.all("s2").size)
    }

    @Test
    fun `reconciles widget-guided held send against stripped transcript row`() {
        val raw = "Make a weather home-screen widget"
        val guided = app.conduit.android.data.AgentWidgetGuidance.middlewareAnnotation(raw)!!
        HeldSends.add(
            "s1",
            HeldSends.Held(
                id = "pending-w1",
                text = guided,
                mode = HeldSendMode.Send,
                possiblySent = true,
                dashboard = dashA,
                priorMatchingUserCount = 0,
            ),
        )
        val transcript = listOf(
            app.conduit.android.proto.ChatMessage(
                id = "u1",
                role = app.conduit.android.proto.Role.User,
                text = raw,
            ),
        )
        val result = HeldSends.reconcileArrivedDetailed(
            sessionKey = "s1",
            messages = transcript,
            dashboardScope = dashA,
            profile = null,
            allowTextHeuristic = true,
        )
        assertTrue(result.arrivedAny)
        assertTrue(HeldSends.all("s1").isEmpty())
    }
}
