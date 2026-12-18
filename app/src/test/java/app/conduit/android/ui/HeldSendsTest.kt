package app.conduit.android.ui

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Held sends survive the app closing and go out once connected, even with no chat screen open. */
class HeldSendsTest {

    private lateinit var root: File

    private fun held(id: String, profile: String? = null) =
        HeldSends.Held(id = id, text = "text $id", mode = HeldSendMode.Send, profile = profile)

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
        val screen = Any()
        HeldSends.showing(screen, "s2")
        val resumed = mutableListOf<Pair<String, String?>>()
        val sent = mutableListOf<Pair<String, String>>()

        HeldSends.sendWaiting(
            resume = { stored, profile -> resumed += stored to profile; "live-$stored" },
            send = { live, text -> sent += live to text },
        )

        assertEquals(listOf("s1" to "atlas"), resumed)
        assertEquals(listOf("live-s1" to "text a", "live-s1" to "text b"), sent)
        assertTrue(HeldSends.all("s1").isEmpty())
        assertEquals(listOf(held("c")), HeldSends.all("s2"))
    }

    @Test
    fun `a send that fails stays held and is left for its chat`() = runTest {
        HeldSends.add("s1", held("a"))
        HeldSends.add("s1", held("b"))
        var sends = 0

        HeldSends.sendWaiting(resume = { _, _ -> "live" }, send = { _, _ -> if (sends++ == 1) error("busy") })

        // "a" went; "b" may have reached Hermes, so only its chat (which checks the transcript) sends it.
        assertEquals(listOf(held("b").copy(possiblySent = true)), HeldSends.all("s1"))
        HeldSends.sendWaiting(resume = { _, _ -> error("not again") }, send = { _, _ -> error("not again") })
        assertEquals(listOf(held("b").copy(possiblySent = true)), HeldSends.all("s1"))
    }
}
