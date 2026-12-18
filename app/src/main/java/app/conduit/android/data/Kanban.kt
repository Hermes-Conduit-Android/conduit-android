package app.conduit.android.data

import app.conduit.android.data.tr
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * Hermes' Kanban tasks, ported from iOS `Conduit/Models/KanbanModels.swift`
 * and `Conduit/Models/KanbanStatus.swift`. Only what the Tasks board, a
 * task's detail and the new-task form read is carried; every field is read
 * leniently (iOS `decodeLossy*`), so a plugin that adds or drops a field
 * never loses the board.
 */
@Serializable
data class KanbanTask(
    val id: String,
    val title: String,
    val body: String? = null,
    val status: String,
    val assignee: String? = null,
    val priority: Int? = null,
    val latestSummary: String? = null,
    val commentCount: Int? = null,
    val progressDone: Int? = null,
    val progressTotal: Int? = null,
    val parentCount: Int = 0,
    val childCount: Int = 0,
    val result: String? = null,
    val lastFailureError: String? = null,
    val createdAt: Long? = null,
)

data class KanbanColumn(val name: String, val tasks: List<KanbanTask>)

data class KanbanBoard(val columns: List<KanbanColumn>) {
    fun task(id: String): KanbanTask? = columns.firstNotNullOfOrNull { col -> col.tasks.firstOrNull { it.id == id } }
}

@Serializable
data class KanbanBoardInfo(
    val slug: String,
    val name: String?,
    val total: Int?,
    val isCurrent: Boolean,
    val archived: Boolean,
    val description: String? = null,
    val defaultWorkdir: String? = null,
    val projectId: String? = null,
    val defaultWorkspaceKind: String? = null,
) {
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: slug
}

data class KanbanBoards(val boards: List<KanbanBoardInfo>, val current: String)

/** One profile on the Kanban plugin's roster (`GET /profiles`, iOS `KanbanProfile`); the composer only needs the name. */
data class KanbanProfile(
    val name: String,
    val isDefault: Boolean = false,
)

data class KanbanComment(
    val id: String,
    val author: String,
    val body: String,
    val createdAt: Long?,
)

data class KanbanEvent(val id: String, val kind: String, val createdAt: Long?)

data class KanbanTaskDetail(
    val task: KanbanTask,
    val comments: List<KanbanComment>,
    val events: List<KanbanEvent>,
    val parents: List<String>,
    val children: List<String>,
)

/** A lane's name, icon-less label and what a person may do with it (iOS `KanbanStatusPresentation`). */
data class KanbanStatusPresentation(
    val rawValue: String,
    val displayName: String,
    val sortOrder: Int,
    val isManuallySelectable: Boolean,
    val isTaskCreatable: Boolean,
) {
    companion object {
        val knownStatuses = listOf(
            "triage", "todo", "scheduled", "ready", "running", "blocked", "review", "done", "archived",
        )

        /**
         * Upstream `LOCKED_COLUMNS`: system-owned lanes that are never a
         * manual move or create destination, though they stay on the board.
         */
        val lockedDestinations = listOf("review", "running", "scheduled")

        fun isLockedDestination(raw: String): Boolean = raw in lockedDestinations

        fun forStatus(raw: String): KanbanStatusPresentation = when (raw) {
            "triage" -> KanbanStatusPresentation(raw, tr("Triage"), 0, true, true)
            "todo" -> KanbanStatusPresentation(raw, tr("To Do"), 1, true, true)
            "scheduled" -> KanbanStatusPresentation(raw, tr("Scheduled"), 2, false, false)
            "ready" -> KanbanStatusPresentation(raw, tr("Ready"), 3, true, true)
            "running" -> KanbanStatusPresentation(raw, tr("Running"), 4, false, false)
            "blocked" -> KanbanStatusPresentation(raw, tr("Blocked"), 5, true, true)
            "review" -> KanbanStatusPresentation(raw, tr("Review"), 6, false, false)
            "done" -> KanbanStatusPresentation(raw, tr("Done"), 7, true, true)
            "archived" -> KanbanStatusPresentation(raw, tr("Archived"), 8, true, false)
            else -> {
                val name = raw.replace('_', ' ').trim()
                    .split(' ').filter { it.isNotEmpty() }
                    .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
                KanbanStatusPresentation(raw, name.ifEmpty { tr("Other") }, 100, false, false)
            }
        }

        val manuallySelectableStatuses: List<KanbanStatusPresentation>
            get() = knownStatuses.map(::forStatus).filter { it.isManuallySelectable }

        val taskCreatableStatuses: List<KanbanStatusPresentation>
            get() = knownStatuses.map(::forStatus).filter { it.isTaskCreatable }

        fun canSelectManually(raw: String): Boolean =
            raw in knownStatuses && forStatus(raw).isManuallySelectable

        fun canCreateTask(raw: String): Boolean =
            raw in knownStatuses && forStatus(raw).isTaskCreatable

        /** The board's lanes in workflow order, unknown ones last by name (iOS `orderedColumns`). */
        fun orderedColumns(columns: List<KanbanColumn>): List<KanbanColumn> =
            columns.sortedWith(
                compareBy<KanbanColumn> { forStatus(it.name).sortOrder }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { forStatus(it.name).displayName },
            )
    }
}

/** Why a new-task form can't be sent (iOS `KanbanDraftValidationError`). */
object KanbanDraft {
    val TITLE_REQUIRED: String get() = tr("A title is required.")

    /** The error for [title], or null when the form may be sent. */
    fun validate(title: String): String? = if (title.isBlank()) TITLE_REQUIRED else null

    /**
     * The status a new task starts in: the lane being looked at when a task
     * may be created there, else the backend's landing lane, To Do (iOS
     * `newTaskInitialStatus`).
     */
    fun initialStatus(lane: String?): String =
        if (lane != null && KanbanStatusPresentation.canCreateTask(lane)) lane else "todo"
}

/** Parsers from the Kanban plugin's wire JSON (iOS `KanbanModels.swift` decoders). */
object KanbanParse {

    fun task(element: JsonElement?): KanbanTask? {
        val o = element as? JsonObject ?: return null
        val id = text(o["id"])?.takeIf { it.isNotBlank() } ?: return null
        val progress = o["progress"] as? JsonObject
        val links = o["link_counts"] as? JsonObject
        return KanbanTask(
            id = id,
            title = text(o["title"]) ?: "",
            body = text(o["body"]),
            status = text(o["status"]) ?: "todo",
            assignee = text(o["assignee"])?.takeIf { it.isNotBlank() },
            priority = int(o["priority"]),
            latestSummary = text(o["latest_summary"]),
            commentCount = int(o["comment_count"]),
            progressDone = int(progress?.get("done")),
            progressTotal = int(progress?.get("total")),
            parentCount = int(links?.get("parents")) ?: 0,
            childCount = int(links?.get("children")) ?: 0,
            result = text(o["result"]),
            lastFailureError = text(o["last_failure_error"]),
            createdAt = time(o["created_at"]),
        )
    }

    /** `GET /board`: a lane that can't be read is dropped, never the board. */
    fun board(root: JsonObject): KanbanBoard {
        val columns = (root["columns"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val name = text(o["name"])?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            KanbanColumn(name, (o["tasks"] as? JsonArray).orEmpty().mapNotNull(::task))
        }
        return KanbanBoard(columns)
    }

    /** `GET /boards`. */
    fun boards(root: JsonObject): KanbanBoards {
        val rows = (root["boards"] as? JsonArray).orEmpty().mapNotNull(::boardInfo)
            .filterNot { it.archived }
        val sent = text(root["current"])?.trim().orEmpty()
        val current = when {
            sent.isNotEmpty() && rows.any { it.slug == sent } -> sent
            else -> rows.firstOrNull { it.isCurrent }?.slug ?: rows.firstOrNull()?.slug ?: "default"
        }
        return KanbanBoards(rows, current)
    }

    /** One board's metadata, as `GET /boards` lists it and a board write echoes it; null without a slug. */
    fun boardInfo(element: JsonElement?): KanbanBoardInfo? {
        val o = element as? JsonObject ?: return null
        val slug = text(o["slug"])?.takeIf { it.isNotBlank() } ?: return null
        return KanbanBoardInfo(
            slug = slug,
            name = text(o["name"]),
            total = int(o["total"]),
            isCurrent = (o["is_current"] as? JsonPrimitive)?.booleanOrNull ?: false,
            archived = (o["archived"] as? JsonPrimitive)?.booleanOrNull ?: false,
            description = text(o["description"]),
            defaultWorkdir = text(o["default_workdir"]),
            projectId = text(o["project_id"]),
            defaultWorkspaceKind = text(o["default_workspace_kind"]),
        )
    }

    /** `GET /profiles`: the roster the composer's Assignment section picks from; rows without a name are dropped. */
    fun profiles(root: JsonObject): List<KanbanProfile> =
        (root["profiles"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val name = text(o["name"])?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            KanbanProfile(name, (o["is_default"] as? JsonPrimitive)?.booleanOrNull ?: false)
        }

    /** `GET /projects`: the roster a board's project scope picks from. */
    fun projects(root: JsonObject): List<KanbanProject> =
        (root["projects"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = text(o["id"])?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            KanbanProject(
                id = id,
                slug = text(o["slug"])?.takeIf { it.isNotBlank() } ?: id,
                name = text(o["name"])?.takeIf { it.isNotBlank() } ?: id,
                primaryPath = text(o["primary_path"])?.takeIf { it.isNotBlank() },
            )
        }

    /** `GET /tasks/{id}`. */
    fun taskDetail(root: JsonObject): KanbanTaskDetail? {
        val task = task(root["task"]) ?: return null
        val comments = (root["comments"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = text(o["id"]) ?: return@mapNotNull null
            KanbanComment(id, text(o["author"]) ?: "", text(o["body"]) ?: "", time(o["created_at"]))
        }
        val events = (root["events"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = text(o["id"]) ?: return@mapNotNull null
            KanbanEvent(id, text(o["kind"]) ?: "", time(o["created_at"]))
        }
        val links = root["links"] as? JsonObject
        fun ids(key: String) = (links?.get(key) as? JsonArray).orEmpty().mapNotNull(::text).filter { it.isNotBlank() }
        return KanbanTaskDetail(task, comments, events, ids("parents"), ids("children"))
    }

    // iOS decodeLossyString / decodeLossyInt: a string, an integer or a whole double.
    private fun text(e: JsonElement?): String? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.contentOrNull
    }

    /** Epoch milliseconds from an ISO string (with or without an offset) or an epoch. */
    private fun time(e: JsonElement?): Long? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        val raw = p.contentOrNull?.trim().orEmpty()
        if (raw.isEmpty() || raw == "null") return null
        return CronScheduleText.parseDate(raw)?.toEpochMilli()
    }

    private fun long(e: JsonElement?): Long? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        p.contentOrNull?.toLongOrNull()?.let { return it }
        val d = p.doubleOrNull ?: return null
        return if (d.isFinite() && d == Math.floor(d)) d.toLong() else null
    }

    private fun int(e: JsonElement?): Int? = long(e)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null }
}

/** Request bodies (iOS `KanbanCreateTaskRequest`, `KanbanTaskPatch`, `KanbanCommentRequest`). */
object KanbanRequests {

    /**
     * `POST /tasks`. [assignee] is the orchestration's resolved default (iOS
     * `KanbanAssigneeSelection.inheritDefault`: a title-only create must
     * run, so never a silent null); `triage` is set for a task made in
     * Triage and every other lane is reached by a follow-up move.
     */
    fun createTask(
        title: String,
        body: String?,
        priority: Int,
        triage: Boolean,
        assignee: String?,
        workspaceKind: String = "scratch",
        workspacePath: String? = null,
    ): JsonObject = buildJsonObject {
        put("title", title.trim())
        assignee?.let { put("assignee", it) }
        body?.trim()?.takeIf { it.isNotEmpty() }?.let { put("body", it) }
        put("priority", priority)
        put("workspace_kind", workspaceKind)
        // A path rides only worktree/dir tasks (iOS `allowsPathOverride`); the
        // composer validator refuses the scratch combination before this.
        workspacePath?.trim()?.takeIf { it.isNotEmpty() && workspaceKind != "scratch" }?.let { put("workspace_path", it) }
        put("parents", JsonArray(emptyList()))
        put("triage", triage)
        put("goal_mode", false)
    }

    /** `PATCH /tasks/{id}` for a manual status move. */
    fun move(status: String): JsonObject = buildJsonObject { put("status", status) }

    /**
     * `PATCH /tasks/{id}` for the edit form (iOS detail `saveChanges`): only
     * the fields that differ from [baseline] are sent, so an untouched field
     * can never overwrite a concurrent server edit. An empty result means
     * there is nothing to save. A missing baseline priority reads as 0.
     */
    fun taskPatch(baseline: KanbanTask, title: String, body: String, priority: Int, status: String): JsonObject =
        buildJsonObject {
            val trimmedTitle = title.trim()
            if (trimmedTitle != baseline.title) put("title", trimmedTitle)
            if (body != (baseline.body ?: "")) put("body", body)
            if (priority != (baseline.priority ?: 0)) put("priority", priority)
            if (status != baseline.status) put("status", status)
        }

    /**
     * `POST /tasks/{id}/reassign` (iOS `KanbanReassignRequest`): reclaim-first,
     * so switching profiles releases a running worker claim. No [profile]
     * unassigns the task (parked — it won't run).
     */
    fun reassign(profile: String?): JsonObject = buildJsonObject {
        profile?.let { put("profile", it) }
        put("reclaim_first", true)
    }

    /** `POST /tasks/{id}/comments`. */
    fun comment(body: String, author: String): JsonObject = buildJsonObject {
        put("author", author)
        put("body", body.trim())
    }
}

/** The assignee a new task inherits (iOS `KanbanAssigneeSelection.requestValue`): the resolved default, else "default". */
fun resolvedAssignee(resolvedDefault: String?): String =
    resolvedDefault?.trim()?.takeIf { it.isNotEmpty() } ?: "default"
