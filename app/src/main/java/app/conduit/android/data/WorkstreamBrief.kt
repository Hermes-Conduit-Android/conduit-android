package app.conduit.android.data

/**
 * A workstream's coordinator prompt: either its opening brief (`WORKER_PROMPT`,
 * parsed by [parse]) or a follow-up note passed on by the coordinator
 * (`FOLLOW_UP`, parsed by [parseFollowUp]). Its chat renders these as
 * coordinator cards rather than something the user typed.
 *
 * Mirrors iOS `WorkstreamBrief` (`Conduit/Services/BotWorkstreams.swift`).
 */
sealed interface WorkstreamBrief {
    /** The coordinating bot's name. */
    val botName: String

    /** What the coordinator asked for or passed on. */
    val body: String

    /** The user's message the coordinator was answering, when quoted in `«…»`. */
    val userWords: String?

    /** True for a coordinator follow-up note (`FOLLOW_UP`), false for the initial brief. */
    val isFollowUp: Boolean

    data class Brief(
        override val botName: String,
        override val body: String,
        override val userWords: String? = null,
    ) : WorkstreamBrief {
        override val isFollowUp: Boolean get() = false
    }

    data class FollowUp(
        override val botName: String,
        override val body: String,
        override val userWords: String? = null,
    ) : WorkstreamBrief {
        override val isFollowUp: Boolean get() = true
    }

    companion object {
        const val OPENING = "You're working on a task for "
        const val TASK_MARK = "\n\nTask:\n"
        const val WORDS_MARK = "\n\nThe user's message that "
        const val FOLLOW_UP_HEAD = ", who coordinates this work, passes on:"

        /** Where the plugin's go-ahead rules begin, after the task. */
        val RULES_MARKS = listOf(
            "\nBefore a step that can't be undone",
            "\nHermes' approvals decide which steps",
        )

        /**
         * The range of the `Task:` separator. When the user's message is quoted
         * before the first ordinary mark, any `"Task:"` line inside `«…»` stays
         * inside the quote by matching `"»\n\nTask:\n"`. A quote appearing inside
         * the task itself is left alone.
         */
        fun taskMarkRange(text: String): IntRange? {
            val first = text.indexOf(TASK_MARK)
            if (first < 0) return null
            val quoted = text.indexOf(WORDS_MARK)
            if (quoted in 0 until first) {
                val mark = text.indexOf("»$TASK_MARK", startIndex = quoted + WORDS_MARK.length)
                if (mark >= 0) {
                    val start = mark + 1
                    return start until (start + TASK_MARK.length)
                }
            }
            return first until (first + TASK_MARK.length)
        }

        /** Parses a workstream's opening coordinator brief (`WORKER_PROMPT`). */
        fun parse(text: String): Brief? {
            if (!text.startsWith(OPENING)) return null
            val mark = taskMarkRange(text) ?: return null
            val head = text.substring(OPENING.length, mark.first)
            val comma = head.indexOf(", who coordinates")
            if (comma < 0) return null

            val bot = head.substring(0, comma).trimHorizontalWhitespace()
            var task = text.substring(mark.last + 1)
            val rulesIdx = RULES_MARKS
                .mapNotNull { marker -> task.indexOf(marker).takeIf { it >= 0 } }
                .minOrNull()
            if (rulesIdx != null) {
                task = task.substring(0, rulesIdx)
            }
            val trimmed = task.trim()
            if (bot.isEmpty() || trimmed.isEmpty()) return null

            var words: String? = null
            val quotedIdx = head.indexOf(WORDS_MARK)
            if (quotedIdx >= 0) {
                val openIdx = head.indexOf('«', startIndex = quotedIdx + WORDS_MARK.length)
                if (openIdx >= 0) {
                    val closeIdx = head.lastIndexOf('»')
                    if (closeIdx > openIdx) {
                        val said = head.substring(openIdx + 1, closeIdx).trim()
                        words = said.ifEmpty { null }
                    }
                }
            }
            return Brief(botName = bot, body = trimmed, userWords = words)
        }

        /**
         * Parses a coordinator follow-up (`FOLLOW_UP`: `"{bot}, who coordinates this
         * work, passes on:\n…"`), stripping a trailing quoted user message `«…»`
         * only when it sits at the end of the body.
         */
        fun parseFollowUp(text: String): FollowUp? {
            val normalized = text.replace("\r\n", "\n")
            val newline = normalized.indexOf('\n')
            if (newline < 0) return null
            val head = normalized.substring(0, newline)
            if (!head.endsWith(FOLLOW_UP_HEAD)) return null

            val bot = head.dropLast(FOLLOW_UP_HEAD.length).trimHorizontalWhitespace()
            var body = normalized.substring(newline + 1).trimEnd { it.isWhitespace() }
            var words: String? = null

            if (body.endsWith('»')) {
                val quotedIdx = body.lastIndexOf(WORDS_MARK)
                if (quotedIdx >= 0) {
                    val openIdx = body.indexOf('«', startIndex = quotedIdx + WORDS_MARK.length)
                    if (openIdx >= 0 && openIdx < body.length - 1) {
                        val said = body.substring(openIdx + 1, body.length - 1).trim()
                        words = said.ifEmpty { null }
                        body = body.substring(0, quotedIdx)
                    }
                }
            }

            val task = body.trim()
            if (bot.isEmpty() || task.isEmpty()) return null
            return FollowUp(botName = bot, body = task, userWords = words)
        }

        /** Parses either an opening brief or a coordinator follow-up note. */
        fun parseAny(text: String): WorkstreamBrief? = parse(text) ?: parseFollowUp(text)

        private fun String.trimHorizontalWhitespace(): String =
            trim { it == ' ' || it == '\t' || Character.isSpaceChar(it) }
    }
}
