package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.proto.SessionSummary

/**
 * The Chats list's second line (issue #150), worked out in one place.
 *
 * Hermes' listing `preview` is a chat's first prompt, so on a long-running
 * chat the row's subtitle was weeks old. The chain, newest first:
 *
 * 1. the host's `last_message_preview`, when it ever sends one;
 * 2. the newest shown message in the phone's saved copy of the chat
 *    ([ChatCache.latestSnippet], sessions opened on this device only);
 * 3. the listing `preview` (the first prompt, as before);
 * 4. the model name (as before).
 *
 * Off (Settings > Appearance > "Show chat preview in session list") the
 * line is omitted entirely. Pure and cheap: the cached snippet arrives
 * ready-made, and the server fields are already in the row.
 */
object SessionSubtitle {

    private val WHITESPACE = Regex("\\s+")

    /** A line that draws a page or places a board, anywhere in the text: the host sends it on one line, maybe cut short. */
    private val DRAWN = Regex(
        """::(page|preview|conduit-board)\{(?=\s*(?:id|v|file|html|path)\s*=)(?:"[^"]*+(?:"|$)|'[^']*+(?:'|$)|[^}"']++)*+(?:\}|$)""",
    )

    /**
     * The longest snippet shown, before the ellipsis: the bound the iOS
     * host route sends its newest-message text at (300 characters), so a
     * saved copy's longest reply costs the row no more than that.
     */
    const val MAX_CHARS = 300

    /**
     * Display kinds that never carry the person's own words: `hidden` is
     * model-facing scaffolding, and a `cron_job` row is a scheduled job's
     * prompt (it reaches the cache as a system row, so the role check
     * already skips it; the kind is spelled out for older copies).
     */
    private val SKIPPED_KINDS = setOf("hidden", "cron_job")

    /**
     * [text] as a one-line preview: trimmed, every run of whitespace
     * (newlines included) folded to one space, a page's line named (iOS
     * `ReplyHTML.previewNote`) and a board's dropped, or null when nothing
     * is left. Bounded at [MAX_CHARS] (the push plugin's latest-preview cap,
     * as iOS reads it); the row ellipsizes the result in one line anyway.
     */
    fun snippet(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val named = DRAWN.replace(text) { if (it.groupValues[1] == "conduit-board") " " else " 🗂 " + tr("Page") + " " }
        val folded = named.trim().split(WHITESPACE).joinToString(" ")
        if (folded.isEmpty()) return null
        return if (folded.length <= MAX_CHARS) folded else folded.take(MAX_CHARS).trimEnd() + "..."
    }

    /**
     * The newest shown message of a saved/opened transcript as a snippet:
     * the newest non-empty user or assistant row, skipping system and
     * scaffold rows (see [SKIPPED_KINDS]) and held sends, which the cache
     * never stores. Null when the transcript holds nothing to show.
     */
    fun fromMessages(messages: List<ChatMessage>): String? =
        messages.asReversed().firstNotNullOfOrNull { eligibleSnippet(it) }

    private fun eligibleSnippet(message: ChatMessage): String? {
        if (message.pending) return null
        if (message.role != Role.User && message.role != Role.Assistant) return null
        if (message.displayKind in SKIPPED_KINDS) return null
        return snippet(message.text)
    }

    /**
     * The row's second line: the chain above, or null when the setting is
     * off ([showPreview] false) or the chain runs out (the row then shows
     * its "No messages yet" placeholder, as before).
     */
    fun derive(
        session: SessionSummary,
        cachedSnippet: String? = null,
        showPreview: Boolean = true,
    ): String? {
        if (!showPreview) return null
        return snippet(session.lastMessagePreview)
            ?: snippet(cachedSnippet)
            ?: snippet(session.preview)
            ?: snippet(session.model)
    }
}
