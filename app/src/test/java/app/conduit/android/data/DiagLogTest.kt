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

        val slashless = DiagLog.redact("see https://host.example?email=user@example.com now")
        assertEquals("see https://host.example now", slashless)
    }

    @Test fun `redact replaces long base64 runs data uris and jwts`() {
        val run = "A".repeat(200)
        assertEquals("[redacted 200 chars]", DiagLog.redact(run))
        assertEquals("prefix [redacted 120 chars] suffix", DiagLog.redact("prefix ${"a_-B".repeat(30)} suffix"))
        val stdB64 = "Ab+/".repeat(30) + "=="
        assertEquals("[redacted ${stdB64.length} chars]", DiagLog.redact(stdB64))
        val dataUri = DiagLog.redact("img data:image/png;base64,iVBORw0KGgoAAAANSUhEUg==")
        assertEquals("img data:image/png;base64,[redacted]", dataUri)
        val paramDataUri = DiagLog.redact("txt data:text/plain;charset=utf-8;base64,SGVsbG8=")
        assertEquals("txt data:text/plain;charset=utf-8;base64,[redacted]", paramDataUri)
        val jwt = DiagLog.redact("tok eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c")
        assertEquals("tok [redacted jwt]", jwt)
    }

    @Test fun `redact hides token and authorization values`() {
        assertEquals("token=[redacted]", DiagLog.redact("token=abc123"))
        assertEquals("access_token=[redacted]", DiagLog.redact("access_token=abc123"))
        assertEquals("api_key=[redacted]", DiagLog.redact("api_key=sk_live_123"))
        assertEquals("""{"apiKey": "[redacted]"}""", DiagLog.redact("""{"apiKey": "xyz987"}"""))
        assertEquals("x-api-key: [redacted]", DiagLog.redact("x-api-key: secret456"))
        assertEquals("cfClientSecret=[redacted]", DiagLog.redact("cfClientSecret=supersecret"))
        assertEquals("CF-Access-Client-Secret: [redacted]", DiagLog.redact("CF-Access-Client-Secret: xyz"))
        assertEquals("""{"token": "[redacted]"}""", DiagLog.redact("""{"token": "abc123"}"""))
        val header = DiagLog.redact("Authorization: Bearer xyz")
        assertFalse(header.contains("xyz"))
        assertTrue(header.contains("[redacted]"))
        val basic = DiagLog.redact("Authorization: Basic dXNlcjpwYXNz")
        assertFalse(basic.contains("dXNlcjpwYXNz"))
        assertEquals("Authorization: Basic [redacted]", basic)
        val tokenAuth = DiagLog.redact("Authorization: Token tok_secret_123")
        assertFalse(tokenAuth.contains("tok_secret_123"))
        assertEquals("Authorization: Token [redacted]", tokenAuth)
        assertEquals("password=[redacted]", DiagLog.redact("password=hunter2"))
        assertEquals("my secret=[redacted] def", DiagLog.redact("my secret=abc def"))
    }

    @Test fun `redact stays linear on long adversarial non-matching inputs`() {
        val longAlpha = "a".repeat(32_768)
        val longTokens = "token".repeat(6_553) + "!"
        val longSchemes = "a://".repeat(8_192)
        val startNs = System.nanoTime()
        assertEquals("[redacted 32768 chars]", DiagLog.redact(longAlpha))
        assertEquals("[redacted ${longTokens.length - 1} chars]!", DiagLog.redact(longTokens))
        assertEquals(longSchemes, DiagLog.redact(longSchemes))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("DiagLog.redact took ${elapsedMs}ms on 32KB adversarial inputs", elapsedMs < 1_500L)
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

    @Test fun `stale owner cannot update chat status after beginChat reset or clear`() {
        val owner = Any()
        DiagLog.beginChat(owner)
        DiagLog.markRunning(true, owner = owner)
        DiagLog.noteHostEvent(at = 1_000L, owner = owner)
        assertEquals(true, DiagLog.chatStatus.value.hostRunning)
        assertEquals(1_000L, DiagLog.chatStatus.value.lastHostEventAt)

        // Sign-out / dashboard switch resets owner to null; stale owner must be ignored.
        DiagLog.beginChat()
        DiagLog.markRunning(true, owner = owner)
        DiagLog.noteHostEvent(at = 2_000L, owner = owner)
        assertNull(DiagLog.chatStatus.value.hostRunning)
        assertNull(DiagLog.chatStatus.value.lastHostEventAt)

        // Returning chat re-claims ownership, then Clear resets owner to null again.
        DiagLog.restoreChat(owner, hostRunning = false, lastHostEventAt = 3_000L)
        assertEquals(false, DiagLog.chatStatus.value.hostRunning)
        assertEquals(3_000L, DiagLog.chatStatus.value.lastHostEventAt)

        DiagLog.clear()
        DiagLog.markRunning(true, owner = owner)
        DiagLog.noteHostEvent(at = 4_000L, owner = owner)
        assertNull(DiagLog.chatStatus.value.hostRunning)
        assertNull(DiagLog.chatStatus.value.lastHostEventAt)
        assertTrue(DiagLog.entries.value.isEmpty())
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
}
