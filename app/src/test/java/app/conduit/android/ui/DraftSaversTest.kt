package app.conduit.android.ui

import androidx.compose.runtime.saveable.SaverScope
import app.conduit.android.data.BotCapabilities
import app.conduit.android.data.BotCapability
import app.conduit.android.data.BotEditorDraft
import app.conduit.android.data.KanbanAssigneeSelection
import app.conduit.android.data.KanbanBoardEditorDraft
import app.conduit.android.data.KanbanBoardInfo
import app.conduit.android.data.KanbanDefaultWorkspace
import app.conduit.android.data.KanbanTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DraftSaversTest {

    private val scope = SaverScope { it is String }

    private inline fun <reified T> roundTrip(value: T): T? {
        val saver = jsonSaver<T>()
        val saved = with(saver) { scope.save(value) } ?: return null
        return saver.restore(saved)
    }

    @Test
    fun `jsonSaver preserves empty and populated string lists and handles null or corrupt payloads`() {
        val listSaver = jsonSaver<List<String>>()
        val emptySaved = with(listSaver) { scope.save(emptyList()) }
        assertNotNull(emptySaved)
        assertEquals(emptyList<String>(), listSaver.restore(emptySaved!!))
        assertEquals(listOf("atlas", "codex"), roundTrip(listOf("atlas", "codex")))
        assertNull(roundTrip<KanbanTask?>(null))
        assertNull(jsonSaver<KanbanTask>().restore("{bad-json"))
    }

    @Test
    fun `jsonSaver round-trips BotEditorDraft and capabilities while excluding avatar PNG bytes`() {
        val caps = BotCapabilities(
            skills = listOf(BotCapability("github", "GitHub", "PRs", 4, enabled = true)),
            toolsets = listOf(BotCapability("terminal", description = "Shell", enabled = false)),
            mcpServers = listOf(BotCapability("linear", enabled = true)),
            toolsetsPinned = true,
        )
        val original = BotEditorDraft(
            name = "Atlas", description = "Reviews PRs", soul = "Concise.", color = "#3366FF", face = 4,
            newAvatarPng = byteArrayOf(1, 2, 3, 4), removesAvatar = true, category = "Engineering",
            cloneFrom = "main", provider = "openai", model = "gpt-5", reasoning = "high",
            reasoningBaseline = "medium", shareAuth = false, noSkills = true,
            capabilities = caps, capabilitiesBaseline = caps.copy(toolsetsPinned = false),
        )
        val restored = roundTrip(original)
        assertNotNull(restored)
        assertNull(restored!!.newAvatarPng)
        assertEquals(original.copy(newAvatarPng = null), restored)
        assertEquals(BotEditorDraft(), roundTrip(BotEditorDraft()))
    }

    @Test
    fun `jsonSaver round-trips Kanban assignee, board draft, board target, and task`() {
        listOf(
            KanbanAssigneeSelection.InheritDefault, KanbanAssigneeSelection.Parked,
            KanbanAssigneeSelection.Profile("atlas"), KanbanAssigneeSelection.Profile("default"),
        ).forEach { assertEquals(it, roundTrip(it)) }

        listOf(
            null,
            KanbanBoardEditorDraft("Main", "Desc", "proj-1", KanbanDefaultWorkspace.ProjectDefault),
            KanbanBoardEditorDraft("Scratch", "", null, KanbanDefaultWorkspace.None),
            KanbanBoardEditorDraft("Custom", "Path", "proj-2", KanbanDefaultWorkspace.Custom("/srv/repo")),
        ).forEach { assertEquals(it, roundTrip(it)) }

        val board = KanbanBoardInfo("eng", "Engineering", 12, true, false, "Sprint", "/repo", "proj-1", "worktree")
        assertEquals(board, roundTrip<KanbanBoardInfo?>(board))
        assertNull(roundTrip<KanbanBoardInfo?>(null))
        listOf(null, KanbanBoardEditorTarget.New, KanbanBoardEditorTarget.Settings(board)).forEach {
            assertEquals(it, roundTrip(it))
        }

        val task = KanbanTask(
            id = "task-42", title = "Preserve drafts", body = "Use rememberSaveable", status = "todo",
            assignee = "atlas", priority = 2, latestSummary = "In progress", commentCount = 3,
            progressDone = 1, progressTotal = 4, parentCount = 1, childCount = 2,
            result = null, lastFailureError = "timeout", createdAt = 1_700_000_000L,
        )
        assertEquals(task, roundTrip<KanbanTask?>(task))
    }
}
