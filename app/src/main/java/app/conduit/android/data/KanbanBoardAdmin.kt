package app.conduit.android.data

import app.conduit.android.data.tr
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A Hermes project a board may follow (iOS `KanbanProject`). Read from the
 * Kanban plugin's own `GET /projects` roster, with the primary repository
 * the board's default workspace mirrors.
 */
data class KanbanProject(
    val id: String,
    val slug: String,
    val name: String,
    val primaryPath: String? = null,
)

/**
 * Slug derivation and validation, ported from iOS `KanbanBoardSlugPolicy`
 * (KanbanBoardAdministrationSupport.swift):
 * - Desktop derives a slug from the name with
 *   `trim().toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '')`;
 * - the backend accepts `^[a-z0-9][a-z0-9\-_]{0,63}$` after normalizing and
 *   answers 400 for anything else.
 */
object KanbanBoardSlugPolicy {

    fun derivedSlug(name: String): String {
        val lowered = name.trim().lowercase()
        val slug = StringBuilder()
        var pendingDash = false
        for (c in lowered) {
            val isAlnum = c in 'a'..'z' || c in '0'..'9'
            if (isAlnum) {
                if (pendingDash && slug.isNotEmpty()) slug.append('-')
                pendingDash = false
                slug.append(c)
            } else {
                pendingDash = true
            }
        }
        return slug.toString()
    }

    /** Lowercase alphanumeric start, then lowercase alphanumerics, hyphens or underscores, at most 64 characters. */
    fun isValid(slug: String): Boolean {
        if (slug.isEmpty() || slug.length > 64) return false
        val allowed = "abcdefghijklmnopqrstuvwxyz0123456789-_"
        val first = slug.first()
        if (first !in allowed || first == '-' || first == '_') return false
        return slug.drop(1).all { it in allowed }
    }
}

/** How a board's default workspace is represented in the editor (iOS `KanbanDefaultWorkspaceChoice`). */
@Serializable
sealed interface KanbanDefaultWorkspace {
    /** Follow the selected project's primary repository. */
    @Serializable data object ProjectDefault : KanbanDefaultWorkspace

    /** No workdir (scratch workspaces); `""` clears the field. */
    @Serializable data object None : KanbanDefaultWorkspace

    /** An explicit directory path. */
    @Serializable data class Custom(val path: String) : KanbanDefaultWorkspace
}

/** The editor's draft for New Board / Board Settings (iOS `KanbanBoardEditorDraft`). */
@Serializable
data class KanbanBoardEditorDraft(
    val name: String,
    val description: String,
    val projectId: String?,
    val workspace: KanbanDefaultWorkspace,
)

/**
 * The tri-state wire rules of board writes (iOS `KanbanBoardPatchPolicy`):
 * nil = omit (leave unchanged), "" = clear, a value = set. Every wire value
 * is decided explicitly, so a missing Kotlin nullable can never turn into a
 * JSON clear and a pure name edit never touches project or workdir.
 */
object KanbanBoardPatchPolicy {

    /** Primary repository path of a project, used to tell whether the workdir already follows it. */
    fun primaryPath(projectId: String?, projects: List<KanbanProject>): String? {
        val id = projectId?.takeIf { it.isNotEmpty() } ?: return null
        val project = projects.firstOrNull { it.id == id } ?: return null
        return project.primaryPath?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** `PATCH /boards/{slug}` body built from the server baseline and the submitted draft. */
    fun patch(
        baseline: KanbanBoardInfo,
        draft: KanbanBoardEditorDraft,
        projects: List<KanbanProject>,
    ): JsonObject {
        val baselineName = baseline.name.orEmpty()
        val baselineDescription = baseline.description.orEmpty()
        val baselineProject = baseline.projectId?.takeIf { it.isNotEmpty() }
        val baselineWorkdir = baseline.defaultWorkdir?.takeIf { it.isNotEmpty() }

        return buildJsonObject {
            val trimmedName = draft.name.trim()
            if (trimmedName != baselineName) put("name", trimmedName)
            if (draft.description != baselineDescription) put("description", draft.description)

            val draftProject = draft.projectId?.takeIf { it.isNotEmpty() }
            val projectChanged = draftProject != baselineProject
            if (projectChanged) put("project_id", draftProject ?: "")

            when (val workspace = draft.workspace) {
                KanbanDefaultWorkspace.ProjectDefault ->
                    // The workdir must follow the project's primary repo: a
                    // project write alone re-mirrors it, a drifted workdir is
                    // re-mirrored by re-sending the same project id.
                    if (!projectChanged && draftProject != null) {
                        val primary = primaryPath(draftProject, projects)
                        if (baselineWorkdir != primary) put("project_id", draftProject)
                    }
                KanbanDefaultWorkspace.None ->
                    // Clear any existing workdir, and on a project change too,
                    // so the new project's implicit mirror is suppressed.
                    if (projectChanged || baselineWorkdir != null) put("default_workdir", "")
                is KanbanDefaultWorkspace.Custom -> {
                    val trimmedPath = workspace.path.trim()
                    // A project change makes Hermes mirror the project's repo
                    // unless default_workdir is sent, so the explicit path
                    // travels even when it equals the old baseline workdir.
                    if (projectChanged || trimmedPath != baselineWorkdir.orEmpty()) {
                        put("default_workdir", trimmedPath)
                    }
                }
            }
        }
    }

    /**
     * `POST /boards` body. The server mirrors a selected project's repository
     * into `default_workdir` unless one is sent, and `switch` is always false:
     * Conduit never moves the server-wide current-board pointer.
     */
    fun createRequest(
        slug: String,
        name: String,
        description: String,
        projectId: String?,
        workspace: KanbanDefaultWorkspace,
    ): JsonObject = buildJsonObject {
        put("slug", slug)
        if (name.isNotEmpty()) put("name", name)
        if (description.isNotEmpty()) put("description", description)
        projectId?.takeIf { it.isNotEmpty() }?.let { put("project_id", it) }
        (workspace as? KanbanDefaultWorkspace.Custom)
            ?.path?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { put("default_workdir", it) }
        put("switch", false)
    }
}

/**
 * One derivation of the editor's workspace rows from authoritative board
 * metadata and the projects roster (iOS `KanbanBoardWorkspacePresentation`),
 * used for the initial seed and for the post-save echo alike:
 * - project + workdir == project primary (or no workdir) -> Project Default
 * - project + drifted workdir -> Custom
 * - no project + workdir -> Custom
 * - no project + no workdir -> None
 */
object KanbanBoardWorkspacePresentation {

    fun derive(
        projectId: String?,
        defaultWorkdir: String?,
        projects: List<KanbanProject>,
    ): KanbanDefaultWorkspace {
        val project = projectId?.takeIf { it.isNotEmpty() }
        val workdir = defaultWorkdir?.takeIf { it.isNotEmpty() }
        if (project != null) {
            val primary = KanbanBoardPatchPolicy.primaryPath(project, projects)
            if (workdir != null && workdir != primary) return KanbanDefaultWorkspace.Custom(workdir)
            return KanbanDefaultWorkspace.ProjectDefault
        }
        if (workdir != null) return KanbanDefaultWorkspace.Custom(workdir)
        return KanbanDefaultWorkspace.None
    }

    fun derive(board: KanbanBoardInfo, projects: List<KanbanProject>): KanbanDefaultWorkspace =
        derive(board.projectId, board.defaultWorkdir, projects)

    /** The effective directory the current draft implies, or null when there is none. */
    fun previewDirectory(
        workspace: KanbanDefaultWorkspace,
        projectId: String?,
        projects: List<KanbanProject>,
    ): String? = when (workspace) {
        is KanbanDefaultWorkspace.Custom -> workspace.path.trim().takeIf { it.isNotEmpty() }
        KanbanDefaultWorkspace.ProjectDefault ->
            KanbanBoardPatchPolicy.primaryPath(projectId, projects)
        KanbanDefaultWorkspace.None -> null
    }
}

/** Why a board write can't be sent (iOS `KanbanServiceError` cases the editor meets). */
object KanbanBoardAdminMessages {
    val INVALID_SLUG: String
        get() = tr("Invalid board slug — use 1-64 lowercase letters or numbers with hyphens/underscores.")

    val NO_CHANGES: String get() = tr("No board changes to save.")
}
