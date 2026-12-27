package app.conduit.android.data

import app.conduit.android.proto.Role
import java.text.Normalizer
import java.util.Locale

/** One bot's saved chats on one dashboard. */
data class ChatScope(val dashboard: String, val profile: String)

/** A line of a message with the found words marked. */
data class MatchLine(val text: String, val marks: List<IntRange>)

/** A saved message that has every word searched for. */
data class SavedChatHit(
    val scope: ChatScope,
    val sessionId: String,
    val title: String?,
    val messageId: String,
    val role: Role,
    /** When it was said, in milliseconds. */
    val saidAt: Long?,
    /** When this phone last saved the chat. */
    val savedAt: Long,
    val lines: List<MatchLine>,
)

data class SavedChatResults(
    val hits: List<SavedChatHit>,
    /** How many saved chats were searched. */
    val chats: Int,
    /** When the newest of them was saved. */
    val newestCopy: Long?,
    /** More messages matched than [hits] lists. */
    val hasMore: Boolean,
)

/**
 * Finds words in the chats saved on this phone, with no connection and no index: it reads each chat's
 * words and looks. An index was no faster to open, has to be sealed again after every reply and takes
 * space of its own (measured in docs/ARCHITECTURE.md, "Saved chats, offline search").
 */
object SavedChatSearch {
    const val MAX_HITS = 50
    /** One long chat about the thing searched for must not push every other chat out. */
    const val MAX_HITS_PER_CHAT = 3
    private const val MAX_LINES = 2
    private const val LINE_CHARS = 120
    private const val BEFORE_MARK_CHARS = 30

    /**
     * The newest messages that have every word of [query]; null when it has no words.
     * [checkWanted] is called before each chat, and stops a search nobody waits for by throwing.
     */
    fun search(cache: ChatCache, scopes: List<ChatScope>, query: String, checkWanted: () -> Unit = {}): SavedChatResults? {
        val words = words(query).ifEmpty { return null }
        var chats = 0
        var newestCopy: Long? = null
        var hasMore = false
        val found = mutableListOf<Found>()
        for (scope in scopes.distinct()) {
            fun mayHold(text: CharSequence, folded: StringBuilder): Boolean {
                checkWanted()
                folded.setLength(0)
                foldInto(text, folded, null)
                return words.all { folded.indexOf(it) >= 0 }
            }
            val looked = cache.lookThrough(scope.dashboard, scope.profile, ::mayHold) { chat, said ->
                checkWanted() // an older build's file never gets to mayHold
                chat to said.filter { matches(it.text, words) }
            }
            chats += looked.size
            newestCopy = (listOfNotNull(newestCopy) + looked.map { (chat, _) -> chat.savedAt }).maxOrNull()
            for ((chat, said) in looked) {
                hasMore = hasMore || said.size > MAX_HITS_PER_CHAT
                said.takeLast(MAX_HITS_PER_CHAT).mapTo(found) { Found(scope, chat, it) }
            }
        }
        val newest = found.sortedByDescending { it.said.timestamp?.let(ChatCache::epochMs) ?: 0L }.take(MAX_HITS)
        val titles = newest.map { it.scope }.distinct().associateWith { titles(cache, it) }
        val hits = newest.map { (scope, chat, said) ->
            SavedChatHit(
                scope = scope,
                sessionId = chat.sessionId,
                title = titles[scope]?.get(chat.sessionId) ?: chat.title,
                messageId = said.messageId,
                role = said.role,
                saidAt = ChatCache.epochMs(said.timestamp),
                savedAt = chat.savedAt,
                lines = lines(said.text, words),
            )
        }
        return SavedChatResults(hits, chats, newestCopy, hasMore || found.size > MAX_HITS)
    }

    private data class Found(val scope: ChatScope, val chat: ChatCache.SavedChat, val said: ChatCache.SavedWords)

    private fun titles(cache: ChatCache, scope: ChatScope): Map<String, String> =
        cache.loadList(scope.dashboard, scope.profile)?.sessions.orEmpty()
            .filter { it.title.isNotBlank() }
            .flatMap { row -> row.pinIds.map { it to row.title } }
            .toMap()

    /** The words of a search. Text without spaces, as in Japanese, is one word and is found anywhere in a sentence. */
    fun words(query: String): List<String> =
        fold(query).split(' ', '\n', '\t').filter { it.isNotEmpty() }.distinct()

    fun matches(text: String, words: List<String>): Boolean {
        val folded = fold(text)
        return words.all { it in folded }
    }

    /** The lines of a message to show for [words], without Markdown marks, cut to what is around the first one. */
    fun lines(text: String, words: List<String>): List<MatchLine> =
        // A word can be in what the marks hide, such as a link's address.
        linesOf(MarkdownPlainText.forCopy(text), words).ifEmpty { linesOf(text, words) }

    private fun linesOf(text: String, words: List<String>): List<MatchLine> = text.split('\n')
        .map { it.trim() }
        .map { line -> line to words.count { it in fold(line) } }
        .filter { (_, count) -> count > 0 }
        .withIndex()
        .sortedByDescending { it.value.second }
        .take(MAX_LINES)
        .sortedBy { it.index }
        .map { cut(it.value.first, words) }

    private fun cut(line: String, words: List<String>): MatchLine {
        val marks = marks(line, words)
        if (line.length <= LINE_CHARS) return MatchLine(line, marks)
        var start = ((marks.firstOrNull()?.first ?: 0) - BEFORE_MARK_CHARS).coerceIn(0, line.length - LINE_CHARS)
        var end = start + LINE_CHARS
        // Not between the halves of an emoji or a rare kanji.
        if (start > 0 && line[start].isLowSurrogate()) start -= 1
        if (end < line.length && line[end].isLowSurrogate()) end += 1
        val lead = if (start > 0) "…" else ""
        val shift = lead.length - start
        return MatchLine(
            text = lead + line.substring(start, end) + if (end < line.length) "…" else "",
            marks = marks.filter { it.first >= start && it.last < end }.map { it.first + shift..it.last + shift },
        )
    }

    /** Where [words] are in [line], in order and never overlapping. */
    private fun marks(line: String, words: List<String>): List<IntRange> {
        val starts = ArrayList<Int>(line.length)
        val folded = StringBuilder(line.length)
        foldInto(line, folded, starts)
        starts += line.length
        val found = words.flatMap { word ->
            generateSequence(folded.indexOf(word)) { folded.indexOf(word, it + word.length) }
                .takeWhile { it >= 0 }
                .map { at ->
                    // The next letter's start, so an accent or voicing mark is marked with its letter.
                    val last = starts[at + word.length - 1]
                    val end = (at + word.length until starts.size).first { starts[it] > last || it == starts.lastIndex }
                    starts[at] until starts[end]
                }
        }.filterNot { it.isEmpty() }.sortedWith(compareBy({ it.first }, { -it.last }))
        val out = mutableListOf<IntRange>()
        for (mark in found) if (out.isEmpty() || mark.first > out.last().last) out += mark
        return out
    }

    /**
     * Text as a search compares it: no upper case, accents or curly apostrophes, and full-width and
     * half-width letters as one. Kana keep their voicing marks, since は, ば and ぱ are different words.
     */
    fun fold(text: String): String = StringBuilder(text.length).also { foldInto(text, it, null) }.toString()

    /** [starts], when given, gets where in [text] each folded letter comes from. */
    private fun foldInto(text: CharSequence, out: StringBuilder, starts: MutableList<Int>?) {
        var at = 0
        while (at < text.length) {
            val c = text[at]
            if (staysAsIs(c) && (at + 1 == text.length || !isMark(text[at + 1]))) {
                out.append(if (c in 'A'..'Z') c + ('a' - 'A') else c)
                starts?.add(at)
                at += 1
                continue
            }
            var end = at + Character.charCount(Character.codePointAt(text, at))
            while (end < text.length && isMark(text[end])) end += 1
            val folded = foldLetter(text.substring(at, end))
            out.append(folded)
            if (starts != null) repeat(folded.length) { starts.add(at) }
            at = end
        }
    }

    private fun foldLetter(letter: String): String {
        if (letter == "’" || letter == "‘") return "'"
        val bare = Normalizer.normalize(letter.lowercase(Locale.ROOT), Normalizer.Form.NFKD).filterNot { it in ACCENTS }
        // Greek writes a sigma that ends a word its own way.
        return Normalizer.normalize(bare, Normalizer.Form.NFC).lowercase(Locale.ROOT).replace('ς', 'σ')
    }

    /** ASCII, kana, kanji and Hangul, which need no lookup: a search folds megabytes of them. */
    private fun staysAsIs(c: Char): Boolean =
        c < '\u0080' || c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FC' || c in '\u4E00'..'\u9FFF' || c in '\uAC00'..'\uD7A3'

    private fun isMark(c: Char): Boolean = c in ACCENTS || c == '\u3099' || c == '\u309A' || c == '\uFF9E' || c == '\uFF9F'

    private val ACCENTS = '\u0300'..'\u036F'
}
