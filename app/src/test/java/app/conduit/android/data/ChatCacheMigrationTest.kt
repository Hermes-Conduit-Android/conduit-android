package app.conduit.android.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The one-time move of the chat copy from `cacheDir` to `filesDir`. */
class ChatCacheMigrationTest {

    private lateinit var parent: File
    private lateinit var legacy: File
    private lateinit var current: File

    @Before fun setUp() {
        parent = Files.createTempDirectory("chat-migration-test").toFile()
        legacy = File(parent, "cache/chat-cache")
        current = File(parent, "files/chat-cache")
        File(parent, "cache").mkdirs()
        File(parent, "files").mkdirs()
    }

    @After fun tearDown() {
        parent.deleteRecursively()
    }

    private fun seedLegacy() {
        val deep = File(legacy, "scopeOne/scopeTwo")
        deep.mkdirs()
        File(deep, "chat-a.json").writeText("{\"messages\":[]}")
        File(legacy, "scopeOne/list.json").writeText("{\"sessions\":[]}")
    }

    private fun tree(dir: File): Map<String, String> =
        dir.walkTopDown().filter { it.isFile }
            .associate { it.toRelativeString(dir) to it.readText() }

    @Test
    fun `no legacy copy is a no-op`() {
        assertTrue(ChatCacheMigration.migrate(legacy, current))
        assertFalse(current.exists())
    }

    @Test
    fun `an existing legacy copy renames into place`() {
        seedLegacy()
        val before = tree(legacy)

        assertTrue(ChatCacheMigration.migrate(legacy, current))

        assertFalse(legacy.exists())
        assertEquals(before, tree(current))
    }

    @Test
    fun `an empty destination directory does not block the move`() {
        seedLegacy()
        current.mkdirs()

        assertTrue(ChatCacheMigration.migrate(legacy, current))
        assertFalse(legacy.exists())
        assertTrue(File(current, "scopeOne/list.json").isFile)
    }

    @Test
    fun `when a rename is refused the copy is verified then landed`() {
        seedLegacy()
        val before = tree(legacy)
        // Refuse only the directory rename; the staging rename succeeds.
        val rename: (File, File) -> Boolean = { from, to ->
            if (from == legacy) false else from.renameTo(to)
        }

        assertTrue(ChatCacheMigration.migrate(legacy, current, rename))

        assertFalse(legacy.exists())
        assertEquals(before, tree(current))
        assertFalse(File(current.parentFile, "chat-cache.migrating").exists())
    }

    @Test
    fun `when both copies exist the new one wins and the old is cleaned up`() {
        seedLegacy()
        current.mkdirs()
        File(current, "new.json").writeText("new")

        assertTrue(ChatCacheMigration.migrate(legacy, current))

        assertFalse(legacy.exists())
        assertEquals("new", File(current, "new.json").readText())
        assertFalse(File(current, "scopeOne/list.json").exists())
    }

    @Test
    fun `a failed move keeps the legacy copy readable and leaves no staging`() {
        seedLegacy()
        val before = tree(legacy)

        val moved = ChatCacheMigration.migrate(legacy, current, rename = { _, _ -> false })

        // False tells the caller to keep reading the legacy location.
        assertFalse(moved)
        assertEquals(before, tree(legacy))
        assertFalse(File(current.parentFile, "chat-cache.migrating").exists())
        assertFalse(current.walkTopDown().any { it.isFile })
    }
}
