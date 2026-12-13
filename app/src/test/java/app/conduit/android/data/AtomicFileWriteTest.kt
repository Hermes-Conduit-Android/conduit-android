package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AtomicFileWriteTest {

    @Rule @JvmField val tmp = TemporaryFolder()

    private fun block(target: File) {
        target.deleteRecursively()
        assertTrue(target.mkdirs() && File(target, "x").createNewFile())
    }

    @Test
    fun `fallback rename over empty dir succeeds and write exception cleans up tmp`() {
        val root = tmp.root
        val store = BotPictureStore(root)

        assertTrue(File(root, "${BotPictureStore.fileKey("atlas")}.bin").mkdirs())
        assertTrue(store.put("atlas", byteArrayOf(1, 2, 3), fetchedAt = 1L))
        assertArrayEquals(byteArrayOf(1, 2, 3), store.read("atlas")?.bytes)

        val vegaKey = BotPictureStore.fileKey("vega")
        val tmpDir = File(root, "$vegaKey.bin.tmp").apply { assertTrue(mkdirs()) }
        assertFalse(store.put("vega", byteArrayOf(4, 5), fetchedAt = 1L))
        assertFalse(tmpDir.exists())
        assertFalse(File(root, "$vegaKey.meta").exists())
    }

    @Test
    fun `all four caches report rename failure without side effects or orphan tmp files`() {
        val root = tmp.root
        val msg = listOf(ChatMessage("m1", Role.Assistant, "Hello", timestamp = 10.0))
        val chatRoot = File(root, "chat")
        val chat = ChatCache(chatRoot)
        assertTrue(chat.saveTranscript("https://h.test", "default", "s1", msg))
        val revBefore = chat.snippetRevision.value
        block(chatRoot.walkTopDown().first { it.isFile && it.name.startsWith("chat-") })
        assertFalse(chat.saveTranscript("https://h.test", "default", "s1", msg))
        assertNull(chat.latestSnippet("https://h.test", "default", "s1"))
        assertEquals(revBefore + 1, chat.snippetRevision.value)
        val freshChat = ChatCache(chatRoot)
        assertFalse(freshChat.saveTranscript("https://h.test", "default", "s1", msg))
        assertNull(freshChat.latestSnippet("https://h.test", "default", "s1"))
        assertEquals(0, freshChat.snippetRevision.value)

        val picRoot = File(root, "pics")
        val picKey = BotPictureStore.fileKey("atlas")
        block(File(picRoot, "$picKey.bin"))
        assertFalse(BotPictureStore(picRoot).put("atlas", byteArrayOf(1, 2, 3), fetchedAt = 1L))
        assertFalse(File(picRoot, "$picKey.meta").exists())

        val wsRoot = File(root, "ws")
        val preview = WorkspaceFilePreview("/w/a.txt", false, 2L, "text", "text/plain", "hi", false)
        assertTrue(WorkspaceTextCache(wsRoot).store("default", "/w/a.txt", preview))
        block(wsRoot.walkTopDown().first { it.isFile && it.name.endsWith(".json") })
        assertFalse(WorkspaceTextCache(wsRoot).store("default", "/w/a.txt", preview))

        val workRoot = File(root, "work")
        val work = BotWorkDiskCache(workRoot) { "dash-1" }
        work.write("default", """{"ok":true,"work":[]}""")
        block(workRoot.walkTopDown().first { it.isFile && it.name.endsWith(".json") })
        work.write("default", """{"ok":true,"work":[]}""")
        assertNull(work.read("default"))

        assertTrue(root.walkTopDown().none { it.name.endsWith(".tmp") })
    }
}
