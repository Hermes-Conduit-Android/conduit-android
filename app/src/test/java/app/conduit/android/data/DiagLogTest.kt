package app.conduit.android.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DiagLogTest {

    @Before fun setUp() {
        DiagLog.clear()
    }

    @After fun tearDown() {
        DiagLog.clear()
    }

    @Test fun `ring buffer drops the oldest past CAPACITY and keeps order`() {
        val total = DiagLog.CAPACITY + 12
        for (i in 0 until total) DiagLog.record("test", "entry $i")
        val entries = DiagLog.entries.value
        assertEquals(DiagLog.CAPACITY, entries.size)
        assertEquals("entry 12", entries.first().message)
        assertEquals("entry ${total - 1}", entries.last().message)
        assertEquals("test", entries.first().tag)
    }

    @Test fun `redact removes url credentials and query strings`() {
        val out = DiagLog.redact("see https://user:pass@host/x?a=b now")
        assertFalse(out.contains("user:pass"))
        assertFalse(out.contains("?a=b"))
        assertTrue(out.contains("https://host/x"))
    }

    @Test fun `redact replaces long base64 runs with their length`() {
        val run = "A".repeat(200)
        assertEquals("[redacted 200 chars]", DiagLog.redact(run))
        assertEquals("prefix [redacted 120 chars] suffix", DiagLog.redact("prefix ${"a_-B".repeat(30)} suffix"))
    }

    @Test fun `redact hides token and authorization values`() {
        assertEquals("token=[redacted]", DiagLog.redact("token=abc123"))
        val header = DiagLog.redact("Authorization: Bearer xyz")
        assertFalse(header.contains("xyz"))
        assertTrue(header.contains("[redacted]"))
        assertEquals("password=[redacted]", DiagLog.redact("password=hunter2"))
        assertEquals("my secret=[redacted] def", DiagLog.redact("my secret=abc def"))
    }

    @Test fun `redact leaves ordinary text alone`() {
        assertEquals("state=connected", DiagLog.redact("state=connected"))
        assertEquals("Staged <1MB", DiagLog.redact("Staged <1MB"))
    }

    @Test fun `markRunning records the host turn flag`() {
        DiagLog.markRunning(true)
        val entry = DiagLog.entries.value.single()
        assertEquals("turn", entry.tag)
        assertTrue(entry.message.contains("running=true"))
    }

    @Test fun `a crash line mentioning running= does not count as the host turn`() {
        DiagLog.record("crash", "x running=true")
        DiagLog.markRunning(false)
        DiagLog.record("crash", "later running=true")
        val turn = DiagLog.entries.value.lastOrNull { it.tag == "turn" && it.message.contains("running=") }
        assertEquals("turn", turn?.tag)
        assertTrue(turn!!.message.contains("running=false"))
        assertEquals("later running=true", DiagLog.entries.value.last().message)
    }

    @Test fun `crash handler records then calls the previous handler`() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var delegatedThread: Thread? = null
        var delegatedError: Throwable? = null
        val previous = Thread.UncaughtExceptionHandler { thread, error ->
            delegatedThread = thread
            delegatedError = error
        }
        Thread.setDefaultUncaughtExceptionHandler(previous)
        try {
            DiagLog.installCrashHandler()
            val error = IllegalStateException("boom")
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), error)
            assertEquals(error, delegatedError)
            assertEquals(Thread.currentThread(), delegatedThread)
            val entry = DiagLog.entries.value.last()
            assertEquals("crash", entry.tag)
            assertTrue(entry.message.contains("boom"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }
}
