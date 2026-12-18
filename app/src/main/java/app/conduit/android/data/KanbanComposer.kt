package app.conduit.android.data

import app.conduit.android.data.tr
import kotlinx.serialization.Serializable

/**
 * The New task / Edit task form's choices and validation, ported from iOS
 * `KanbanComposerDraft` / `KanbanAssigneeSelection` / `KanbanWorkspaceKind` /
 * `KanbanComposerValidator` (KanbanV2Support.swift). Pure logic: the sheet in
 * `ui/TaskComposerSheet.kt` only renders and collects these.
 */
@Serializable
sealed interface KanbanAssigneeSelection {

    /** Send the orchestration-resolved default assignee (never a silent null). */
    @Serializable data object InheritDefault : KanbanAssigneeSelection

    /**
     * Pin one roster profile. [name] is a profile name from the Kanban
     * plugin's `/profiles` roster, never a display name.
     */
    @Serializable data class Profile(val name: String) : KanbanAssigneeSelection

    /**
     * Leave the task unassigned so no worker claims it: the create body omits
     * `assignee` entirely, and the reassign body carries no profile.
     */
    @Serializable data object Parked : KanbanAssigneeSelection

    /**
     * The `POST /tasks` wire value (iOS `requestValue(resolvedDefaultAssignee:)`):
     * the resolved default for [InheritDefault] ("default" when Hermes resolves
     * none), the profile name for [Profile], null (field omitted) for [Parked].
     * Edit's reassignment does not use this accessor: the `/reassign` endpoint
     * treats no-profile as unassign, which is not the create-time Default.
     */
    fun requestValue(resolvedDefaultAssignee: String): String? = when (this) {
        InheritDefault -> resolvedAssignee(resolvedDefaultAssignee)
        is Profile -> name
        Parked -> null
    }
}

/** Where a task's worker runs (iOS `KanbanWorkspaceKind`: scratch | worktree | dir). */
enum class KanbanWorkspaceKind(val rawValue: String, val displayKey: String) {
    Scratch("scratch", "Scratch"),
    Worktree("worktree", "Worktree"),
    Dir("dir", "Directory");

    /** A user path override is only meaningful for worktree/dir tasks. */
    val allowsPathOverride: Boolean get() = this != Scratch

    companion object {
        /** The board's configured default kind, else the backend's scratch fallback. */
        fun initialKind(boardDefault: String?): KanbanWorkspaceKind =
            entries.firstOrNull { it.rawValue == boardDefault?.trim()?.lowercase() } ?: Scratch
    }
}

/** One priority choice's wire value and label key (iOS composer Basics picker). */
data class KanbanPriorityOption(val value: Int, val displayKey: String)

/** The composer's priority ladder, in picker order. */
val kanbanPriorityOptions: List<KanbanPriorityOption> = listOf(
    KanbanPriorityOption(0, "Normal"),
    KanbanPriorityOption(1, "High"),
    KanbanPriorityOption(2, "Urgent"),
    KanbanPriorityOption(3, "Critical"),
)

/** The edit form's starting priority: the task's own value, with a missing one reading as Normal (0). Never clamped to the picker's ladder — an unknown server value must survive an untouched edit instead of being PATCHed back as 0. */
fun KanbanTask.initialComposerPriority(): Int = priority ?: 0

/**
 * Switches the composer's workspace kind. Moving to Scratch drops any path
 * override typed for Worktree/Directory: the field is hidden for Scratch, so
 * keeping its text would fail validation on a value the operator can no
 * longer see or clear.
 */
fun KanbanTaskDraft.withWorkspaceKind(kind: KanbanWorkspaceKind): KanbanTaskDraft =
    copy(workspaceKind = kind, workspacePath = if (kind.allowsPathOverride) workspacePath else "")

/**
 * The profile `/reassign` receives for an edit-form selection: a pinned
 * profile's name, or null to unassign (Parked). The edit form never offers
 * [KanbanAssigneeSelection.InheritDefault] — create-time Default resolution
 * must not leak into the reassign endpoint, where no profile means unassign.
 */
fun KanbanAssigneeSelection.reassignProfile(): String? = when (this) {
    is KanbanAssigneeSelection.Profile -> name
    KanbanAssigneeSelection.Parked, KanbanAssigneeSelection.InheritDefault -> null
}

/** The form's detached state until Create/Save: nothing touches Hermes before then. */
data class KanbanTaskDraft(
    val title: String,
    val body: String,
    val priority: Int,
    val lane: String,
    val assignee: KanbanAssigneeSelection,
    val workspaceKind: KanbanWorkspaceKind = KanbanWorkspaceKind.Scratch,
    val workspacePath: String = "",
)

/** The one validation layer for the composer (iOS `KanbanComposerValidator`). */
object KanbanComposerValidator {

    /** Why the draft can't be sent, or null when it may be. */
    fun validate(title: String, workspaceKind: KanbanWorkspaceKind, workspacePath: String): String? {
        if (title.isBlank()) return tr("A title is required.")
        // Scratch resolves its own directory upstream; a path there is an
        // invalid combination the backend would ignore or misread.
        if (!workspaceKind.allowsPathOverride && workspacePath.isNotBlank()) {
            return tr("A workspace path can only be set for Worktree and Directory tasks. Hermes scratch tasks resolve their own directory.")
        }
        return null
    }
}
