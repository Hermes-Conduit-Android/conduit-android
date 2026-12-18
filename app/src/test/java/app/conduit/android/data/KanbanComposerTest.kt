package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The task composer's pure choices, validation and patch building, after iOS KanbanV2Support.swift. */
class KanbanComposerTest {

    private fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun `the workspace kind seeds from the board default, else scratch`() {
        assertEquals(KanbanWorkspaceKind.Worktree, KanbanWorkspaceKind.initialKind("worktree"))
        assertEquals(KanbanWorkspaceKind.Dir, KanbanWorkspaceKind.initialKind(" DIR "))
        assertEquals(KanbanWorkspaceKind.Scratch, KanbanWorkspaceKind.initialKind(null))
        assertEquals(KanbanWorkspaceKind.Scratch, KanbanWorkspaceKind.initialKind("bogus"))
        assertFalse(KanbanWorkspaceKind.Scratch.allowsPathOverride)
        assertTrue(KanbanWorkspaceKind.Worktree.allowsPathOverride)
        assertTrue(KanbanWorkspaceKind.Dir.allowsPathOverride)
        assertEquals(listOf("scratch", "worktree", "dir"), KanbanWorkspaceKind.entries.map { it.rawValue })
    }

    @Test
    fun `validation refuses a blank title and a scratch path`() {
        assertEquals(
            "A title is required.",
            KanbanComposerValidator.validate("  ", KanbanWorkspaceKind.Scratch, ""),
        )
        assertEquals(
            "A workspace path can only be set for Worktree and Directory tasks. Hermes scratch tasks resolve their own directory.",
            KanbanComposerValidator.validate("Ship", KanbanWorkspaceKind.Scratch, "/repo"),
        )
        assertNull(KanbanComposerValidator.validate("Ship", KanbanWorkspaceKind.Scratch, ""))
        assertNull(KanbanComposerValidator.validate("Ship", KanbanWorkspaceKind.Worktree, "/repo"))
        assertNull(KanbanComposerValidator.validate("Ship", KanbanWorkspaceKind.Dir, ""))
    }

    @Test
    fun `assignee choices resolve the way iOS sends them`() {
        assertEquals("ana", KanbanAssigneeSelection.InheritDefault.requestValue(" ana "))
        assertEquals("default", KanbanAssigneeSelection.InheritDefault.requestValue(""))
        assertEquals("bo", KanbanAssigneeSelection.Profile("bo").requestValue("ana"))
        assertNull(KanbanAssigneeSelection.Parked.requestValue("ana"))
    }

    @Test
    fun `the priority ladder is Normal High Urgent Critical`() {
        assertEquals(listOf(0, 1, 2, 3), kanbanPriorityOptions.map { it.value })
        assertEquals(listOf("Normal", "High", "Urgent", "Critical"), kanbanPriorityOptions.map { it.displayKey })
    }

    @Test
    fun `an edit keeps an unknown server priority untouched`() {
        val odd = KanbanTask(id = "t", title = "Old", status = "todo", priority = 7)
        // The form seeds priority from the task's own value (7), unclamped:
        // an untouched edit sends no priority, and a title-only edit sends
        // just the title (it must not reset the task to 0).
        assertTrue(KanbanRequests.taskPatch(odd, "Old", "", 7, "todo").isEmpty())
        val retitled = KanbanRequests.taskPatch(odd, "New", "", 7, "todo")
        assertEquals("New", retitled["title"]!!.jsonPrimitive.content)
        assertFalse(retitled.containsKey("priority"))
    }

    @Test
    fun `switching the workspace kind to scratch clears the hidden path`() {
        assertEquals("", KanbanWorkspaceKind.Scratch.pathOverride("/repo"))
        assertEquals("/repo", KanbanWorkspaceKind.Dir.pathOverride("/repo"))
        assertEquals("/repo", KanbanWorkspaceKind.Worktree.pathOverride("/repo"))
        // Otherwise the hidden field would fail validation with no way to clear it.
        assertNull(KanbanComposerValidator.validate("Ship", KanbanWorkspaceKind.Scratch, KanbanWorkspaceKind.Scratch.pathOverride("/repo")))
    }

    @Test
    fun `edit reassignment never resolves the create-time default`() {
        assertEquals("ana", KanbanAssigneeSelection.Profile("ana").reassignProfile)
        assertEquals("ana", KanbanAssigneeSelection.Profile(" ana ").reassignProfile)
        assertNull(KanbanAssigneeSelection.Profile("  ").reassignProfile)
        assertNull(KanbanAssigneeSelection.Parked.reassignProfile)
        assertNull(KanbanAssigneeSelection.InheritDefault.reassignProfile)
    }

    @Test
    fun `a workspace path rides only worktree and dir creates`() {
        val worktree = KanbanRequests.createTask(
            "t", null, 0, false, null,
            workspaceKind = "worktree", workspacePath = " /repo ",
        )
        assertEquals("worktree", worktree["workspace_kind"]!!.jsonPrimitive.content)
        assertEquals("/repo", worktree["workspace_path"]!!.jsonPrimitive.content)

        val scratch = KanbanRequests.createTask(
            "t", null, 0, false, null,
            workspaceKind = "scratch", workspacePath = "/repo",
        )
        assertFalse(scratch.containsKey("workspace_path"))
    }

    @Test
    fun `an edit patch carries only what changed`() {
        val baseline = KanbanTask(
            id = "t", title = "Old", body = "b", status = "todo", assignee = "ana", priority = 1,
        )
        assertTrue(KanbanRequests.taskPatch(baseline, " Old ", "b", 1, "todo").isEmpty())

        val changed = KanbanRequests.taskPatch(baseline, " New ", "b2", 3, "ready")
        assertEquals("New", changed["title"]!!.jsonPrimitive.content)
        assertEquals("b2", changed["body"]!!.jsonPrimitive.content)
        assertEquals("3", changed["priority"]!!.jsonPrimitive.content)
        assertEquals("ready", changed["status"]!!.jsonPrimitive.content)
        assertFalse(changed.containsKey("assignee"))

        val unprioritised = KanbanTask(id = "t", title = "Old", status = "todo")
        assertFalse(KanbanRequests.taskPatch(unprioritised, "Old", "", 0, "todo").containsKey("priority"))
        assertEquals(
            "2",
            KanbanRequests.taskPatch(unprioritised, "Old", "", 2, "todo")["priority"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `reassign is reclaim-first and omits the profile to unassign`() {
        val toAna = KanbanRequests.reassign("ana")
        assertEquals("ana", toAna["profile"]!!.jsonPrimitive.content)
        assertEquals("true", toAna["reclaim_first"]!!.jsonPrimitive.content)

        val parked = KanbanRequests.reassign(null)
        assertFalse(parked.containsKey("profile"))
        assertEquals("true", parked["reclaim_first"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the profile roster drops nameless rows`() {
        val profiles = KanbanParse.profiles(
            obj("""{"profiles":[{"name":"ana","is_default":true},{"name":""},{"model":"x"},{"name":"bo"}]}"""),
        )
        assertEquals(listOf("ana", "bo"), profiles.map { it.name })
        assertTrue(profiles[0].isDefault)
        assertFalse(profiles[1].isDefault)
    }

    @Test
    fun `a board's default workspace kind and directory are read`() {
        val info = KanbanParse.boardInfo(
            obj("""{"slug":"b","default_workspace_kind":"worktree","default_workdir":"/r"}"""),
        )!!
        assertEquals("worktree", info.defaultWorkspaceKind)
        assertEquals("/r", info.defaultWorkdir)
    }
}
