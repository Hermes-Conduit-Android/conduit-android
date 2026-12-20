package app.conduit.android.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DiagLogTest {

    @Before fun setUp() {
        DiagLog.crashFile = null
        DiagLog.clear()
    }

    @After fun tearDown() {
        DiagLog.crashFile = null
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

    @Test fun `redact removes url credentials query strings and fragments`() {
        val out = DiagLog.redact("see https://user:pass@host/x?a=b#access_token=xyz and https://secret@host/y now")
        assertFalse(out.contains("user:pass"))
        assertFalse(out.contains("?a=b"))
        assertFalse(out.contains("access_token"))
        assertFalse(out.contains("secret@"))
        assertTrue(out.contains("https://host/x"))
        assertTrue(out.contains("https://host/y"))
    }

    @Test fun `redact replaces long base64 runs data uris and jwts`() {
        val run = "A".repeat(200)
        assertEquals("[redacted 200 chars]", DiagLog.redact(run))
        assertEquals("prefix [redacted 120 chars] suffix", DiagLog.redact("prefix ${"a_-B".repeat(30)} suffix"))
        val stdB64 = "Ab+/".repeat(30) + "=="
        assertEquals("[redacted ${stdB64.length} chars]", DiagLog.redact(stdB64))
        val dataUri = DiagLog.redact("img data:image/png;base64,iVBORw0KGgoAAAANSUhEUg==")
        assertEquals("img data:image/png;base64,[redacted]", dataUri)
        val jwt = DiagLog.redact("tok eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c")
        assertEquals("tok [redacted jwt]", jwt)
    }

    @Test fun `redact hides token and authorization values`() {
        assertEquals("token=[redacted]", DiagLog.redact("token=abc123"))
        assertEquals("access_token=[redacted]", DiagLog.redact("access_token=abc123"))
        assertEquals("cfClientSecret=[redacted]", DiagLog.redact("cfClientSecret=supersecret"))
        assertEquals("CF-Access-Client-Secret: [redacted]", DiagLog.redact("CF-Access-Client-Secret: xyz"))
        assertEquals("""{"token": "[redacted]"}""", DiagLog.redact("""{"token": "abc123"}"""))
        val header = DiagLog.redact("Authorization: Bearer xyz")
        assertFalse(header.contains("xyz"))
        assertTrue(header.contains("[redacted]"))
        val basic = DiagLog.redact("Authorization: Basic dXNlcjpwYXNz")
        assertFalse(basic.contains("dXNlcjpwYXNz"))
        assertEquals("Authorization: Basic [redacted]", basic)
        assertEquals("password=[redacted]", DiagLog.redact("password=hunter2"))
        assertEquals("my secret=[redacted] def", DiagLog.redact("my secret=abc def"))
    }

    @Test fun `redact leaves ordinary text and stack frames alone`() {
        assertEquals("state=connected", DiagLog.redact("state=connected"))
        assertEquals("Staged <1MB", DiagLog.redact("Staged <1MB"))
        val frame = "at app.conduit.android.ui.ChatViewModel.onEvent(ChatViewModel.kt:2410)"
        assertEquals(frame, DiagLog.redact(frame))
    }

    @Test fun `markRunning records the host turn flag`() {
        DiagLog.markRunning(true)
        val entry = DiagLog.entries.value.single()
        assertEquals("turn", entry.tag)
        assertTrue(entry.message.contains("running=true"))
        assertEquals(true, DiagLog.chatStatus.value.hostRunning)
    }

    @Test fun `chat status tracks running changes and host events without flooding the ring`() {
        DiagLog.record("attach", "Staged <1MB")
        assertNull(DiagLog.chatStatus.value.lastHostEventAt)

        DiagLog.markRunning(true)
        DiagLog.markRunning(true)
        DiagLog.noteHostEvent(at = 5_000L)
        assertEquals(true, DiagLog.chatStatus.value.hostRunning)
        assertEquals(5_000L, DiagLog.chatStatus.value.lastHostEventAt)
        assertEquals(2, DiagLog.entries.value.size)

        DiagLog.markRunning(false)
        assertEquals(false, DiagLog.chatStatus.value.hostRunning)
        assertEquals(3, DiagLog.entries.value.size)

        DiagLog.beginChat()
        assertNull(DiagLog.chatStatus.value.hostRunning)
        assertNull(DiagLog.chatStatus.value.lastHostEventAt)
    }

    @Test fun `formatSnapshot includes host running and last host event lines`() {
        val emptyOut = DiagLog.formatSnapshot("Hermes Conduit diagnostics\n", now = 10_000L)
        assertTrue(emptyOut.contains("host running: unknown\n"))
        assertTrue(emptyOut.contains("last host event: none\n"))

        DiagLog.markRunning(true)
        DiagLog.noteHostEvent(at = 6_000L)
        // Evict the turn entry from the ring; export summary must still reflect live status.
        for (i in 0 until DiagLog.CAPACITY + 5) DiagLog.record("conn", "tick $i")
        val out = DiagLog.formatSnapshot("Hermes Conduit diagnostics\n", now = 10_000L)
        assertTrue(out.contains("host running: yes\n"))
        assertTrue(out.contains("last host event: 4s ago\n"))
    }

    @Test fun `a crash line mentioning running= does not count as the host turn`() {
        DiagLog.record("crash", "x running=true")
        DiagLog.markRunning(false)
        DiagLog.record("crash", "later running=true")
        assertEquals(false, DiagLog.chatStatus.value.hostRunning)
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

    @Test fun `crash persists redacted across restart and clear removes it`() {
        val dir = Files.createTempDirectory("diaglog-crash-test").toFile()
        val crashStore = File(dir, "diagnostics/last-crash.log")
        val original = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        try {
            DiagLog.installCrashHandler(crashStore)
            val error = IllegalStateException("failed at https://u:p@host/p?token=secret123")
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), error)
            assertTrue(crashStore.isFile)
            val onDisk = crashStore.readText()
            assertFalse(onDisk.contains("u:p"))
            assertFalse(onDisk.contains("secret123"))
            assertTrue(onDisk.contains("https://host/p"))
            val crashTimestamp = DiagLog.entries.value.last().at

            // Simulate a fresh process restart: wipe memory without deleting the file, then re-install.
            DiagLog.crashFile = null
            DiagLog.clear()
            assertTrue(DiagLog.entries.value.isEmpty())
            assertTrue(crashStore.isFile)

            DiagLog.installCrashHandler(crashStore)
            val reloaded = DiagLog.entries.value.lastOrNull { it.tag == "crash" }
            assertNotNull(reloaded)
            assertEquals(crashTimestamp, reloaded!!.at)
            assertTrue(reloaded.message.contains("IllegalStateException"))
            assertFalse(reloaded.message.contains("secret123"))

            // Clearing removes the persisted crash so another restart starts clean.
            DiagLog.clear()
            assertFalse(crashStore.exists())
            DiagLog.installCrashHandler(crashStore)
            assertTrue(DiagLog.entries.value.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
            DiagLog.crashFile = null
            dir.deleteRecursively()
        }
    }

    @Test fun `repeated installCrashHandler does not duplicate crashes and handles corrupt crash file`() {
        val dir = Files.createTempDirectory("diaglog-crash-edge").toFile()
        val crashStore = File(dir, "last-crash.log")
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var delegatedCount = 0
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> delegatedCount++ }
        try {
            // Corrupt file without a valid numeric timestamp still loads redacted.
            crashStore.writeText("not-a-timestamp\ntoken=abc123")
            DiagLog.installCrashHandler(crashStore)
            DiagLog.installCrashHandler(crashStore)
            assertEquals(1, DiagLog.entries.value.count { it.tag == "crash" })
            assertTrue(DiagLog.entries.value.single().message.contains("token=[redacted]"))

            // Triggering a crash after repeated installs records once and delegates once.
            DiagLog.clear()
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(
                Thread.currentThread(),
                IllegalStateException("single-boom"),
            )
            assertEquals(1, delegatedCount)
            assertEquals(1, DiagLog.entries.value.count { it.tag == "crash" && it.message.contains("single-boom") })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
            DiagLog.crashFile = null
            dir.deleteRecursively()
        }
    }

    @Test fun `direct push status tracks armed state, sweeps, redaction, clear, and snapshot output`() {
        val empty = DiagLog.formatSnapshot("H\n", now = 10_000L)
        listOf("direct armed: no", "direct profiles: none", "direct last sweep: none", "direct last result: none", "direct last error: none")
            .forEach { assertTrue(empty.contains("$it\n")) }
        DiagLog.setDirectArmed(true)
        DiagLog.setDirectArmed(true)
        assertEquals(1, DiagLog.entries.value.count { it.tag == "direct" })
        DiagLog.noteDirectSweep(listOf("default", "chloe-fitness"), 0, true, null, at = 6_000L)
        DiagLog.noteDirectSweep(listOf("default", "chloe-fitness"), 0, true, null, at = 8_000L)
        assertEquals(2, DiagLog.entries.value.count { it.tag == "direct" })
        DiagLog.noteDirectSweep(listOf("default", "chloe-fitness"), 1, true, null, at = 8_500L)
        assertEquals("ok (1 alert)", DiagLog.directStatus.value.lastResult)
        DiagLog.noteDirectSweep(listOf("default", "chloe-fitness"), 0, false, "token=secret123 HTTP 401", at = 9_000L)
        val out = DiagLog.formatSnapshot("H\n", now = 10_000L)
        listOf("direct armed: yes", "direct profiles: default, chloe-fitness", "direct last sweep: 1s ago", "direct last result: error", "direct last error: token=[redacted] HTTP 401")
            .forEach { assertTrue(out.contains("$it\n")) }
        assertFalse(out.contains("secret123"))
        // Transition from error -> partial with the same error string still records a ring entry.
        val countBeforePartial = DiagLog.entries.value.count { it.tag == "direct" }
        DiagLog.noteDirectSweep(listOf("default", "chloe-fitness"), 0, true, "token=secret123 HTTP 401", at = 9_500L)
        assertEquals("partial (0 alerts)", DiagLog.directStatus.value.lastResult)
        assertEquals(countBeforePartial + 1, DiagLog.entries.value.count { it.tag == "direct" })
        // Sweeps where every endpoint is unsupported report "unsupported", not "ok".
        DiagLog.noteDirectSweep(listOf("default"), 0, false, null, at = 9_800L)
        assertEquals("unsupported", DiagLog.directStatus.value.lastResult)
        // Clearing Diagnostics preserves live armed state without appending a synthetic entry.
        DiagLog.clear(preserveDirectArmed = true)
        assertTrue(DiagLog.entries.value.isEmpty())
        assertTrue(DiagLog.directStatus.value.armed)
        assertTrue(DiagLog.directStatus.value.profilesPolled.isEmpty())
        DiagLog.setDirectArmed(false)
        assertFalse(DiagLog.directStatus.value.armed)
    }
}
