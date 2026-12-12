package app.conduit.android.data

import app.conduit.android.proto.ProjectProfileLanes
import app.conduit.android.proto.ProjectSessionLane
import app.conduit.android.proto.ProjectSummary

/**
 * Plan 2 task 2.7 slice B: a project's page gathers every profile's chats in
 * the project's folder. Hermes keeps each profile's projects in its own
 * projects.db, so the same folder is a separate project in each profile; the
 * page finds each one and merges their lanes. Copied from iOS
 * `ProjectAcrossProfiles` (`Conduit/Models/ProjectAcrossProfiles.swift:21-132`)
 * and `AppState+ProjectProfiles.swift:39-205`.
 */
object ProjectAcrossProfiles {

    /**
     * Another profile's project that is the same as [project]: Home is Home
     * (each profile's chats in no project), any other is the one with the
     * same main folder. A folderless project matches nothing.
     */
    fun match(project: ProjectSummary, candidates: List<ProjectSummary>): ProjectSummary? {
        if (project.isHome) return candidates.firstOrNull { it.isHome }
        val folder = folderKey(project.primaryPath) ?: return null
        return candidates.firstOrNull { !it.isHome && folderKey(it.primaryPath) == folder }
    }

    /**
     * A folder as compared: trimmed, without a trailing slash (a Windows
     * host's backslash too; iOS `folderKey`).
     */
    fun folderKey(path: String?): String? {
        var folder = path?.trim().orEmpty()
        while (folder.length > 1 && (folder.endsWith("/") || folder.endsWith("\\"))) {
            folder = folder.dropLast(1)
        }
        return folder.takeIf { it.isNotEmpty() }
    }

    /** The profiles that have chats here, in the order given. */
    fun profilesWithChats(parts: List<ProjectProfileLanes>): List<String> =
        parts.filter { it.sessionCount > 0 }.map { it.profile }

    /**
     * The page's lanes: [parts] in order (the page's own profile first), or
     * only [filter]'s. Lanes on the same folder are one lane, at the place
     * the first profile gave it, its chats newest first. A single profile's
     * lanes come back as Hermes gave them.
     */
    fun lanes(
        parts: List<ProjectProfileLanes>,
        filter: String? = null,
        workstreamSessionIds: Set<String> = emptySet(),
    ): List<ProjectSessionLane> {
        val shown = parts.filter { part ->
            filter == null || part.profile.equals(filter, ignoreCase = true)
        }
        if (shown.size <= 1) {
            val single = shown.firstOrNull()?.lanes.orEmpty()
            if (workstreamSessionIds.isEmpty()) return single
            return single.mapNotNull { lane ->
                val kept = SessionManagement.excludingWorkstreams(lane.sessions, workstreamSessionIds)
                if (kept.isEmpty()) null else lane.copy(sessions = kept)
            }
        }
        val merged = mutableListOf<ProjectSessionLane>()
        val indexByKey = mutableMapOf<String, Int>()
        for (part in shown) {
            for (lane in part.lanes) {
                val filteredSessions = SessionManagement.excludingWorkstreams(lane.sessions, workstreamSessionIds)
                if (filteredSessions.isEmpty()) continue
                val key = folderKey(lane.path) ?: folderKey(lane.title) ?: lane.id
                val index = indexByKey[key]
                if (index != null) {
                    merged[index] = merged[index].copy(sessions = merged[index].sessions + filteredSessions)
                } else {
                    indexByKey[key] = merged.size
                    merged += lane.copy(sessions = filteredSessions)
                }
            }
        }
        return merged
            .map { lane -> lane.copy(sessions = newestFirst(lane.sessions)) }
            .filter { it.sessions.isNotEmpty() }
    }

    /**
     * Which projects hold a conversation with a reply the user hasn't seen
     * (iOS `projectsWithUnread`, AppState+V2Shell.swift:99): each project's
     * preview chats' `unread` flag. Keyed by [ProjectSummary.listId], since
     * rows of different profiles can share an id.
     */
    fun projectsWithUnread(projects: List<ProjectSummary>): Set<String> =
        projects.filter { project -> project.previewSessions.any { it.unread == true } }
            .map { it.listId }
            .toSet()

    /** Newest first, rows without a time after the timed ones (iOS `AllProfilesChats.newestFirst`). */
    fun newestFirst(sessions: List<app.conduit.android.proto.SessionSummary>): List<app.conduit.android.proto.SessionSummary> =
        sessions.sortedWith(
            compareByDescending<app.conduit.android.proto.SessionSummary> { it.updatedAt != null }
                .thenByDescending { it.updatedAt ?: 0.0 },
        )
}
