package app.conduit.android.data

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Folder tab's paths, after iOS `AppState.workspace*` (AppState+Workspace.swift:190-280). */
class WorkspacePathsTest {

    @Test
    fun `a path loses its trailing separators, but not its last character`() {
        assertEquals("/w/atlas", WorkspacePaths.normalized("/w/atlas/"))
        assertEquals("/", WorkspacePaths.normalized("/"))
        // A POSIX name may end in a backslash: only a Windows path trims one.
        assertEquals("/w/back\\", WorkspacePaths.normalized("/w/back\\"))
        assertEquals("C:\\work", WorkspacePaths.normalized("C:\\work\\"))
    }

    @Test
    fun `containment is the folder itself or below it`() {
        assertTrue(WorkspacePaths.isIn("/w/atlas/main.py", "/w/atlas"))
        assertTrue(WorkspacePaths.isIn("/w/atlas", "/w/atlas/"))
        assertFalse(WorkspacePaths.isIn("/w/atlas-2/main.py", "/w/atlas"))
        assertEquals("main.py", WorkspacePaths.name("/w/atlas/main.py"))
        // A POSIX path splits on slashes only (issue 2303).
        assertEquals("back\\file", WorkspacePaths.name("/w/atlas/back\\file"))
        assertEquals("app", WorkspacePaths.name("C:\\work\\app"))
    }

    @Test
    fun `an entry moves only somewhere new, and a folder never into itself`() {
        assertTrue(WorkspacePaths.canMove("/w/docs/a.md", "/w/out"))
        assertTrue("a sibling sharing its start", WorkspacePaths.canMove("/w/docs", "/w/docs2"))
        assertTrue(WorkspacePaths.canMove("/w/docs/a.md", "/w"))
        listOf("/w/docs", "/w/docs/").forEach { assertFalse("already there", WorkspacePaths.canMove("/w/docs/a.md", it)) }
        listOf("/w/docs", "/w/docs/", "/w/docs/sub").forEach { assertFalse("into itself", WorkspacePaths.canMove("/w/docs", it)) }
        assertTrue(WorkspacePaths.canMove("""C:\dev\Site\a.md""", """C:\dev\Site\out"""))
        assertFalse(WorkspacePaths.canMove("""C:\dev\Site\docs""", """C:\dev\Site\docs\sub"""))
    }

    @Test
    fun `the folder above a path, or none at the top of a disk`() {
        assertEquals("/w/atlas", WorkspacePaths.parent("/w/atlas/main.py"))
        assertEquals("/", WorkspacePaths.parent("/w"))
        assertNull(WorkspacePaths.parent("/"))
        assertNull(WorkspacePaths.parent("~"))
        assertEquals("C:\\work", WorkspacePaths.parent("C:\\work\\app"))
        assertEquals("C:\\", WorkspacePaths.parent("C:\\work"))
        assertNull(WorkspacePaths.parent("C:\\"))
    }

    @Test
    fun `a path from the root's top`() {
        assertEquals("src/app.ts", WorkspacePaths.relative("/w/atlas/src/app.ts", "/w/atlas/"))
        assertNull(WorkspacePaths.relative("/w/atlas", "/w/atlas"))
        assertNull(WorkspacePaths.relative("/w/other/app.ts", "/w/atlas"))
        assertEquals("src\\app.ts", WorkspacePaths.relative("C:\\work\\src\\app.ts", "C:\\work"))
    }

    @Test
    fun `absolute paths start at a disk or a home folder`() {
        assertTrue(WorkspacePaths.isAbsolute("/w/atlas"))
        assertTrue(WorkspacePaths.isAbsolute("~/notes.txt"))
        assertTrue(WorkspacePaths.isAbsolute("C:\\work\\app.ts"))
        assertFalse(WorkspacePaths.isAbsolute("src/app.ts"))
    }

    @Test
    fun `a name is exact only when the plugin takes it and keeps it`() {
        listOf("a", ".hidden", "a b.txt", "a:b", "...", "ñ".repeat(127)).forEach { assertTrue(it, WorkspacePaths.isExactName(it)) }
        listOf("", " ", ".", "..", "a/b", "a\\b", "a\u0000", " a", "a ", "a\n", "a\u0085", "ñ".repeat(128), "a\uD800")
            .forEach { assertFalse(it, WorkspacePaths.isExactName(it)) }
    }

    @Test
    fun `a file's kind follows its ending`() {
        assertEquals(WorkspaceFileKind.Markdown, WorkspaceFileKind.forName("notes.md"))
        assertEquals(WorkspaceFileKind.Page, WorkspaceFileKind.forName("index.HTML"))
        assertEquals(WorkspaceFileKind.Picture, WorkspaceFileKind.forName("chart.png"))
        assertEquals(WorkspaceFileKind.Text, WorkspaceFileKind.forName("main.py"))
        assertEquals(WorkspaceFileKind.Text, WorkspaceFileKind.forName("README"))
    }

    @Test
    fun `a date is the time today, else the day, else the day and year`() {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-07-01T12:00:00Z").toEpochMilli()
        // The time today, in the locale's own shape (its AM/PM separator is
        // the JDK's business): only the hour and minute are asserted.
        assertTrue(
            WorkspacePaths.dateText(
                Instant.parse("2026-07-01T09:30:00Z").epochSecond.toDouble(),
                now = now,
                locale = Locale.US,
                zone = zone,
            ).startsWith("9:30"),
        )
        assertEquals(
            "Mar 5",
            WorkspacePaths.dateText(
                Instant.parse("2026-03-05T09:30:00Z").epochSecond.toDouble(),
                now = now,
                locale = Locale.US,
                zone = zone,
            ),
        )
        assertEquals(
            "Mar 5, 2024",
            WorkspacePaths.dateText(
                Instant.parse("2024-03-05T09:30:00Z").epochSecond.toDouble(),
                now = now,
                locale = Locale.US,
                zone = zone,
            ),
        )
    }
}
