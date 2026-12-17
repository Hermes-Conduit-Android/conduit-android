package app.conduit.android.data

import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.GroupDriverStatus
import app.conduit.android.proto.GroupEvent
import app.conduit.android.proto.GroupLogPage
import app.conduit.android.proto.GroupMember
import app.conduit.android.proto.GroupRoomLimits
import java.security.MessageDigest

/**
 * The room-log replay engine (iOS `GroupRoomReplay`): turns `groups.log`
 * pages into one ordered, duplicate-free event list. The cursor advances only
 * over accepted events, a page for another room never bleeds in, and a gap
 * (the first event past `cursor + 1`) raises [hasGap] so the caller resyncs.
 */
class GroupRoomReplay(val roomId: String) {
    var events: List<GroupEvent> = emptyList()
        private set
    var cursor: Int = 0
        private set
    var hasGap: Boolean = false
        private set

    /** The `since_seq` the next `groups.log` call sends. */
    val sinceSeq: Int get() = cursor

    /** The initial bounded tail: its truncation point is by design, not a gap. */
    fun adoptInitialTail(page: GroupLogPage) {
        val incoming = page.events.filter { it.roomId == roomId }.sortedBy { it.seq }
        events = incoming
        cursor = incoming.lastOrNull()?.seq ?: 0
        hasGap = false
    }

    /** Whether adopting [page] would skip unseen events. */
    fun pageSkipsAhead(page: GroupLogPage): Boolean {
        var expected = cursor + 1
        for (seq in page.events.filter { it.roomId == roomId && it.seq > cursor }.map { it.seq }.toSortedSet()) {
            if (seq != expected) return true
            expected += 1
        }
        return false
    }

    /** One incremental page; an empty page is a no-op. */
    fun adopt(page: GroupLogPage) {
        val incoming = page.events.filter { it.roomId == roomId && it.seq > cursor }.sortedBy { it.seq }
        val grown = events.toMutableList()
        for (event in incoming) {
            if (event.seq <= cursor) continue
            if (event.seq > cursor + 1) hasGap = true
            grown.add(event)
            cursor = event.seq
        }
        events = if (grown.size > RETAINED_LIMIT) grown.takeLast(TAIL_WINDOW) else grown
    }

    /** A full resync from an authoritative page; clears the gap flag. */
    fun replaceAll(page: GroupLogPage) = adoptInitialTail(page)

    companion object {
        /** The bounded tail an open room fetches (upstream keeps 200). */
        const val TAIL_WINDOW = 200
        const val RETAINED_LIMIT = 2 * TAIL_WINDOW
    }
}

/**
 * The composer's retry-key keeper (iOS `GroupRoomOutbox`): `groups.send` is
 * idempotent by the client event id, so one logical message keeps its id
 * until an accepted send settles it, and a different text is refused while
 * one is pending.
 */
class GroupRoomOutbox {
    data class Pending(val text: String, val eventId: String)

    var pending: Pending? = null
        private set

    fun accepts(text: String): Boolean = pending?.let { it.text == text } ?: true

    fun beginSend(text: String, mintEventId: () -> String): Pending {
        pending?.let { return it }
        return Pending(text, mintEventId()).also { pending = it }
    }

    fun accept(eventId: String) {
        if (pending?.eventId == eventId) pending = null
    }

    companion object {
        /** The id the gateway files a user message under: `user:` + SHA-256 hex of the trimmed client id. */
        fun serverEventId(clientEventId: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(clientEventId.trim().toByteArray())
            return "user:" + digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/** What the transcript draws for one log event. */
sealed interface GroupRow {
    val seq: Int
    val key: String

    /** A person's message; [youSent] is false for a scheduled post. */
    data class User(val event: GroupEvent, val text: String, val scheduled: Boolean) : GroupRow {
        override val seq get() = event.seq
        override val key get() = event.id
    }

    data class Member(val event: GroupEvent, val text: String, val author: String) : GroupRow {
        override val seq get() = event.seq
        override val key get() = event.id
    }

    /** A room event as a small centred caption (iOS `GroupSystemEventCaption`); Continue sits under a turn-limit one. */
    data class Caption(val event: GroupEvent, val text: String, val turnLimit: Boolean) : GroupRow {
        override val seq get() = event.seq
        override val key get() = event.id
    }

    /** A neutral line: a turn that failed or was stopped. */
    data class Notice(val event: GroupEvent, val text: String) : GroupRow {
        override val seq get() = event.seq
        override val key get() = event.id
    }
}

/** A member's pill under the room's title (iOS `GroupMemberStatus`). */
enum class GroupMemberStatus(private val labelEn: String) {
    NeedsApproval("· needs approval"),
    Responding("· responding…"),
    Waiting("· waiting"),
    Replied("· replied"),
    Passed("· passed"),
    Failed("· failed"),
    Stopped("· stopped"),
    Unavailable("· unavailable"),;
    val label: String get() = tr(labelEn)
}

object GroupTranscript {
    /** The rows a room draws: chat messages, and a line for a failed or stopped turn. */
    fun rows(events: List<GroupEvent>, members: List<GroupMember>): List<GroupRow> =
        events.sortedBy { it.seq }.mapNotNull { e ->
            when {
                e.isUserMessage -> e.messageText?.takeIf { it.isNotBlank() }
                    ?.let { GroupRow.User(e, it, e.isScheduledPost) }
                e.isMemberMessage -> e.messageText?.takeIf { it.isNotBlank() }
                    ?.let { GroupRow.Member(e, it, e.actor.displayLabel(members).ifEmpty { "Bot" }) }
                e.kind == "turn.failed" -> GroupRow.Notice(e, "${who(e, members)} couldn't answer.")
                e.kind == "turn.cancelled" -> GroupRow.Notice(e, "${who(e, members)} was stopped.")
                GroupRoomSettings.isCaptionKind(e) -> GroupRow.Caption(
                    e, GroupRoomSettings.caption(e, members),
                    turnLimit = e.kind == "room.activity" && GroupRoomSettings.outcome(e) == GroupRoomSettings.Outcome.Bounded,
                )
                else -> null
            }
        }

    private fun who(e: GroupEvent, members: List<GroupMember>): String {
        val id = (e.payload["member_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        return members.firstOrNull { it.memberId.equals(id, true) || it.profile.equals(id, true) }?.label
            ?: id ?: "A bot"
    }

    /**
     * Each member's pill: outcomes of the turns since the last person's
     * message, then waiting/responding from the driver, then approvals on top
     * (iOS `GroupRoomTurns.memberStatuses`, reduced to the latest discussion).
     */
    fun memberStatuses(
        events: List<GroupEvent>,
        members: List<GroupMember>,
        driver: GroupDriverStatus?,
    ): Map<String, GroupMemberStatus> {
        fun find(id: String?): GroupMember? =
            members.firstOrNull { id != null && (it.memberId.equals(id, true) || it.profile.equals(id, true)) }
        val statuses = linkedMapOf<String, GroupMemberStatus>()
        val lastMessage = events.lastOrNull { it.isUserMessage && !it.isScheduledPost }
        val discussion = lastMessage?.eventId
        for (e in events.sortedBy { it.seq }) {
            if (lastMessage == null || e.seq <= lastMessage.seq) continue
            val d = (e.payload["discussion_event_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (d != null && discussion != null && d != discussion) continue
            val member = find((e.payload["member_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content) ?: continue
            val passed = (e.payload["passed"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
            val outcome = when (e.kind) {
                "turn.settled" -> if (passed) GroupMemberStatus.Passed else GroupMemberStatus.Replied
                "turn.failed" -> GroupMemberStatus.Failed
                "turn.cancelled" -> GroupMemberStatus.Stopped
                "turn.deferred" ->
                    if ((e.payload["reason"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "member_unavailable")
                        GroupMemberStatus.Unavailable else null
                else -> null
            }
            if (outcome != null) statuses[member.identityKey] = outcome
        }
        if (driver?.working == true) {
            driver.memberActivity?.let { rows ->
                rows.filter { it.isQueued }.forEach { r -> find(r.memberId)?.let { statuses[it.identityKey] = GroupMemberStatus.Waiting } }
                rows.filter { it.isWorking }.forEach { r -> find(r.memberId)?.let { statuses[it.identityKey] = GroupMemberStatus.Responding } }
            }
        }
        driver?.pendingApprovals?.forEach { a ->
            find(a.memberId)?.let { statuses[it.identityKey] = GroupMemberStatus.NeedsApproval }
        }
        return statuses
    }
}

/**
 * @mentions in rooms. A room's composer sends the words unchanged; the
 * gateway routes `@handle`, `@all` and `@everyone` (iOS `GroupRoomMentions`,
 * `BotMentions.roomHandles`).
 */
object GroupMentions {
    /**
     * `(?<![A-Za-z0-9._:/-])@([a-z0-9][a-z0-9._:-]*)`: a tag starts the text or
     * follows something that is not an ASCII word character, dot, colon, slash
     * or hyphen, so CJK prose and full-width punctuation do not block it.
     */
    private val scan = Regex("(?<![A-Za-z0-9._:/-])@([a-z0-9][a-z0-9._:-]*)", RegexOption.IGNORE_CASE)

    private val reserved = setOf("all", "everyone", "user", "default", "hermes")

    private fun isTokenChar(c: Char) = c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

    /** `^[a-z0-9][a-z0-9_-]*$`, case-insensitive. */
    fun isValidToken(value: String): Boolean {
        val v = value.lowercase()
        if (v.isEmpty() || v[0] == '_' || v[0] == '-') return false
        return v.all(::isTokenChar)
    }

    /** The slug and collapsed forms of a friendly name ("Research Buddy" → research-buddy, researchbuddy). */
    fun nameForms(value: String?): List<String> {
        val name = value?.trim()?.lowercase().orEmpty()
        if (name.isEmpty()) return emptyList()
        val slug = StringBuilder()
        var inRun = false
        for (c in name) {
            if (isTokenChar(c)) { slug.append(c); inRun = false } else if (!inRun) { slug.append('-'); inRun = true }
        }
        val trimmed = slug.toString().trim('-')
        val collapsed = name.filter(::isTokenChar)
        return listOf(trimmed, collapsed).distinct().filter { isValidToken(it) && it !in reserved }
    }

    /** The primary profile answers to `@hermes`. */
    fun handle(bot: BotProfile): String {
        val name = bot.name.trim()
        return if (name.lowercase() == "default") "hermes" else name
    }

    /** The first friendly-name form (title, then display name), else the profile handle. */
    fun tag(bot: BotProfile): String {
        for (friendly in listOf(bot.botTitle, bot.displayName)) nameForms(friendly).firstOrNull()?.let { return it }
        return handle(bot)
    }

    /** The handle each bot takes in a room, in order; null when two would claim one. */
    fun roomHandles(bots: List<BotProfile>): List<String>? {
        val used = mutableSetOf("all", "everyone", "user")
        val handles = mutableListOf<String>()
        for (bot in bots) {
            var tag = tag(bot)
            if (tag.lowercase() in used) tag = handle(bot)
            if (!isValidToken(tag) || tag.lowercase() in used) return null
            used += tag.lowercase()
            handles += tag
        }
        return handles
    }

    enum class Kind { Agent, Broadcast, Human }

    /** What a lone `@token` means in this room, or null when routing ignores it. */
    fun classify(token: String, members: List<GroupMember>): Kind? {
        val handle = token.lowercase()
        if (handle == "user") return Kind.Human
        if (handle == "all" || handle == "everyone") return Kind.Broadcast
        val collapsed = handle.replace(".", "").replace("-", "").replace("_", "")
        for (m in members) {
            val candidates = listOfNotNull(m.handle, m.memberId, m.profile, m.displayName) + m.previousNames
            for (c in candidates) {
                val lowered = c.lowercase()
                if (lowered == handle || lowered == collapsed) return Kind.Agent
                if (handle in nameForms(c)) return Kind.Agent
                if (lowered.split(' ').firstOrNull() == handle) return Kind.Agent
            }
        }
        return null
    }

    /** The recognised `@tags` in [text], with their span, skipping fenced and inline code. */
    fun spans(text: String, members: List<GroupMember>): List<Pair<IntRange, Kind>> {
        val code = codeRanges(text)
        return scan.findAll(text).mapNotNull { m ->
            if (code.any { m.range.first in it }) return@mapNotNull null
            val token = m.groupValues[1]
            // Only a period is trimmed: '-' and '_' are legal handle characters, and the
            // colon is deliberately left in so `@mira:` stays unrecognised (a highlight must
            // not promise routing the gateway does not do).
            val name = token.trimEnd('.')
            if (name.isEmpty()) return@mapNotNull null
            val kind = classify(name, members) ?: return@mapNotNull null
            (m.range.first until (m.range.first + 1 + name.length)) to kind
        }.toList()
    }

    private fun codeRanges(text: String): List<IntRange> {
        val out = mutableListOf<IntRange>()
        Regex("```[\\s\\S]*?(```|$)").findAll(text).forEach { out += it.range }
        Regex("`[^`\\n]*`").findAll(text).forEach { m -> if (out.none { m.range.first in it }) out += m.range }
        return out
    }

    /** Member tags the composer offers after a trailing `@part`; empty when none is being typed. */
    fun suggestions(draft: String, members: List<GroupMember>): List<String> {
        val m = Regex("(?<![A-Za-z0-9._:/-])@([a-z0-9._:-]*)$", RegexOption.IGNORE_CASE).find(draft) ?: return emptyList()
        val part = m.groupValues[1].lowercase()
        val tags = members.mapNotNull { it.handle?.takeIf(String::isNotBlank) ?: it.profile } + listOf("all")
        return tags.distinct().filter { it.lowercase().startsWith(part) && it.lowercase() != part }
    }

    /** [draft] with its trailing `@part` completed to [tag]. */
    fun completing(draft: String, tag: String): String =
        Regex("(?<![A-Za-z0-9._:/-])@[a-z0-9._:-]*$", RegexOption.IGNORE_CASE).replace(draft, "@$tag ")

    fun canCreate(count: Int) = count in GroupRoomLimits.MIN_MEMBERS..GroupRoomLimits.MAX_MEMBERS
}
