package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Tasks board's pure parts, after iOS KanbanModels.swift / KanbanStatus.swift. */
class KanbanTest {

    private fun obj(text: String) = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun `a board keeps its lanes and skips a task without an id`() {
        val board = KanbanParse.board(
            obj(
                """{"columns":[
                  {"name":"todo","tasks":[{"id":"t1","title":"Write","status":"todo","priority":2},{"title":"no id"}]},
                  {"name":"done","tasks":[]},
                  {"tasks":[]}
                ]}""",
            ),
        )
        assertEquals(listOf("todo", "done"), board.columns.map { it.name })
        assertEquals(listOf("t1"), board.columns[0].tasks.map { it.id })
        assertEquals(2, board.columns[0].tasks[0].priority)
    }

    @Test
    fun `fields are read leniently`() {
        val task = KanbanParse.task(
            obj("""{"id":7,"title":"x","status":"ready","assignee":"","comment_count":"3","progress":{"done":1.0,"total":4},"link_counts":{"parents":1,"children":2}}"""),
        )!!
        assertEquals("7", task.id)
        assertNull(task.assignee)
        assertEquals(3, task.commentCount)
        assertEquals(1, task.progressDone)
        assertEquals(4, task.progressTotal)
        assertEquals(2, task.childCount)
    }

    @Test
    fun `lanes are ordered by workflow and unknown ones come last`() {
        val ordered = KanbanStatusPresentation.orderedColumns(
            listOf("done", "weird_lane", "todo", "running", "triage").map { KanbanColumn(it, emptyList()) },
        )
        assertEquals(listOf("triage", "todo", "running", "done", "weird_lane"), ordered.map { it.name })
        assertEquals("Weird Lane", KanbanStatusPresentation.forStatus("weird_lane").displayName)
    }

    @Test
    fun `locked lanes are neither move nor create destinations`() {
        for (lane in listOf("review", "running", "scheduled")) {
            assertTrue(KanbanStatusPresentation.isLockedDestination(lane))
            assertFalse(KanbanStatusPresentation.canSelectManually(lane))
            assertFalse(KanbanStatusPresentation.canCreateTask(lane))
        }
        assertTrue(KanbanStatusPresentation.canSelectManually("archived"))
        assertFalse(KanbanStatusPresentation.canCreateTask("archived"))
        assertEquals(
            listOf("triage", "todo", "ready", "blocked", "done"),
            KanbanStatusPresentation.taskCreatableStatuses.map { it.rawValue },
        )
    }

    @Test
    fun `a new task starts in the lane looked at, else To Do`() {
        assertEquals("ready", KanbanDraft.initialStatus("ready"))
        assertEquals("todo", KanbanDraft.initialStatus("running"))
        assertEquals("todo", KanbanDraft.initialStatus(null))
        assertEquals("A title is required.", KanbanDraft.validate("   "))
        assertNull(KanbanDraft.validate("Ship it"))
    }

    @Test
    fun `boards pick the current one and drop archived boards`() {
        val boards = KanbanParse.boards(
            obj("""{"boards":[{"slug":"a","name":"Alpha"},{"slug":"b","is_current":true},{"slug":"c","archived":true}],"current":"gone"}"""),
        )
        assertEquals(listOf("a", "b"), boards.boards.map { it.slug })
        assertEquals("b", boards.current)
        assertEquals("Alpha", boards.boards[0].displayName)
        assertEquals("b", boards.boards[1].displayName)
    }

    @Test
    fun `a task detail reads comments and links`() {
        val detail = KanbanParse.taskDetail(
            obj(
                """{"task":{"id":"t","title":"T","status":"todo"},
                    "comments":[{"id":1,"author":"me","body":"hi","created_at":5}],
                    "events":[{"id":9,"kind":"created"}],
                    "links":{"parents":["p",""],"children":["c1","","c2"]}}""",
            ),
        )!!
        assertEquals("hi", detail.comments.single().body)
        assertEquals(5_000L, detail.comments.single().createdAt)
        assertNull(detail.events.single().createdAt)
        assertEquals(listOf("p"), detail.parents)
        assertEquals(listOf("c1", "c2"), detail.children)
        assertEquals("created", detail.events.single().kind)
        assertNull(KanbanParse.taskDetail(obj("""{"comments":[]}""")))
    }

    @Test
    fun `timestamps normalize seconds, millis and ISO to epoch milliseconds`() {
        val cases = listOf(
            "1700000000" to 1_700_000_000_000L,
            "1700000000.5" to 1_700_000_000_500L,
            "1700000000500" to 1_700_000_000_500L,
            "\"2023-11-14T22:13:20Z\"" to 1_700_000_000_000L,
            "0" to null,
            "-5" to null,
            "\"not-a-date\"" to null,
        )
        for ((raw, expected) in cases) {
            val detail = KanbanParse.taskDetail(
                obj(
                    """{"task":{"id":"t","title":"T","status":"todo","created_at":$raw},
                        "comments":[{"id":"c","author":"me","body":"hi","created_at":$raw}],
                        "events":[{"id":"e","kind":"created","created_at":$raw}]}""",
                ),
            )!!
            assertEquals("task $raw", expected, detail.task.createdAt)
            assertEquals("comment $raw", expected, detail.comments.single().createdAt)
            assertEquals("event $raw", expected, detail.events.single().createdAt)
        }
    }

    @Test
    fun `linked tasks resolve from any lane on the board`() {
        val board = KanbanBoard(
            listOf(
                KanbanColumn("todo", listOf(KanbanTask(id = "task-123456", title = "Child", status = "todo"))),
                KanbanColumn("done", listOf(KanbanTask(id = "parent-9", title = "Parent", status = "done"))),
            ),
        )
        assertEquals("Child", board.task("task-123456")?.title)
        assertEquals("Parent", board.task("parent-9")?.title)
        assertEquals("done", board.task("parent-9")?.status)
    }

    @Test
    fun `unknown links resolve to null`() {
        val board = KanbanBoard(listOf(KanbanColumn("todo", emptyList())))
        assertNull(board.task("missing"))
        assertNull((null as KanbanBoard?)?.task("task-123456"))
    }

    @Test
    fun `requests carry what iOS sends`() {
        val create = KanbanRequests.createTask("  Title ", " body ", 1, triage = true, assignee = resolvedAssignee(null))
        assertEquals("Title", create["title"]!!.jsonPrimitive.content)
        assertEquals("body", create["body"]!!.jsonPrimitive.content)
        assertEquals("default", create["assignee"]!!.jsonPrimitive.content)
        assertEquals("true", create["triage"]!!.jsonPrimitive.content)
        assertEquals("scratch", create["workspace_kind"]!!.jsonPrimitive.content)
        assertFalse(KanbanRequests.createTask("t", "  ", 0, false, null).containsKey("body"))
        assertEquals("ana", resolvedAssignee(" ana "))
        assertEquals("done", KanbanRequests.move("done")["status"]!!.jsonPrimitive.content)
    }
}
