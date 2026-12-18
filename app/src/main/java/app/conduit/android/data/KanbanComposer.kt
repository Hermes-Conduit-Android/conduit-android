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

    /**
     * The profile `/reassign` receives on the edit form: a pinned profile's
     * trimmed name, or null to unassign (Parked). The edit form never offers
     * [InheritDefault] — create-time Default resolution must not leak into
     * `/reassign`, where no profile means unassign.
     */
    val reassignProfile: String?
        get() = when (this) {
            is Profile -> name.trim().takeIf { it.isNotEmpty() }
            Parked, InheritDefault -> null
        }
}

/** Where a task's worker runs (iOS `KanbanWorkspaceKind`: scratch | worktree | dir). */
enum class KanbanWorkspaceKind(val rawValue: String, val displayKey: String) {
    Scratch("scratch", "Scratch"),
    Worktree("worktree", "Worktree"),
    Dir("dir", "Directory");

    /** A user path override is only meaningful for worktree/dir tasks. */
    val allowsPathOverride: Boolean get() = this != Scratch

    /** The path to keep when switching to this kind: dropped for Scratch so a hidden field cannot block validation. */
    fun pathOverride(path: String): String = if (allowsPathOverride) path else ""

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
