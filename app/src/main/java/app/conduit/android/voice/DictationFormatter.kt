package app.conduit.android.voice

import java.util.Locale

/**
 * Lightweight on-device punctuation and cleanup pass for finalized Android
 * speech-recognition segments and turns. Preserves every spoken word and any
 * punctuation the recognizer already supplied while restoring capitalization,
 * custom-word casing, basic clause/sentence boundaries, and `.` / `?` on raw text.
 */
object DictationFormatter {
    private const val TERMINAL_PUNCT = ".!?…:;。！？"
    private const val INTERNAL_PUNCT = ",.!?;:—–…。！？、，"

    private val multiSpace = Regex("[ \\t]{2,}")
    private val spaceBeforePunct = Regex("[ \\t]+([,.!?;:])")
    private val missingSpaceAfterPunct = Regex("(?<=\\p{L})([,.!?;:])(?=\\p{L})")
    private val sentenceStartRegex = Regex("(^|\\n\\s*|[.!?]\\s+)([\\p{Ll}])")
    private val englishPronounI = Regex("\\bi(?=('(?:m|ve|ll|d)\\b)|\\b)")
    private val nonEnglishWord = Regex("[^a-z']+")
    private val protectedSpan = Regex(
        "(?i)(?:https?://\\S+|\\b[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}\\b|\\b(?:[a-z0-9-]+\\.)+(?:com|org|net|io|dev|ai|app|co|gov|edu|kt|py|js|ts|md|json)\\b|(?:\\b\\p{L}\\.){2,})",
    )

    private fun words(raw: String) = raw.split(' ').toSet()
    private fun phrases(raw: String) = raw.split('|').map { it.split(' ') }

    private val subjectPronouns = words("i you we they he she it this that there")
    private val greetingWords = words("hey hi hello")
    private val nonVocatives = words("there man guys everyone all")
    private val yesNoOpeners = words("yes yeah yep no nope sure")
    private val yesNoExtraFollowers = words("let's please thanks thank can could do don't just actually")
    private val trailingCommaWords = words("please right okay thanks")
    private val trailingGuards = words("is was be the a my your all no not")
    private val pivotPrevGuards = words("and or but so that if when while because to")
    private val shortPivots = phrases("by the way|never mind|nevermind")
    private val rightGuards = words("turn go is was that's you're be the my all")
    private val clauseStarters = words("can could would will do does did are is what when where why who how please tell show check find open send set remind make give let don't")
    private val multiWordOpeners = phrases("as a matter of fact|on the other hand|at the same time|by the way|for example|in addition|actually wait|okay wait|alright wait|well actually|of course|in fact|no worries|never mind|excuse me|thank you|okay so|alright so|oh wait|hey wait|so basically")
    private val singleWordOpeners = words("hey hi hello okay ok alright well actually honestly basically anyway anyways wait also meanwhile otherwise however unfortunately fortunately surprisingly obviously clearly frankly seriously oh thanks nevermind")
    private val openerBlocks = mapOf("well" to words("done known made tested behaved"), "wait" to words("a for until till"), "oh" to words("my no yeah yes okay ok well"))
    private val midSentencePivots = phrases("by the way|on the other hand|never mind|nevermind|actually wait|oh wait|however|otherwise|meanwhile|anyway|anyways|also")
    private val whWords = words("what whats where when why who whose which how")
    private val auxiliaries = words("is are was were am can could will would shall should have has had may might does did isn't aren't wasn't weren't doesn't didn't can't couldn't won't wouldn't shouldn't haven't hasn't hadn't")
    private val whExtraFollowers = words("do don't if about else time day kind sort type much many long far often old come happened makes")
    private val modalExtraSubjects = words("these those the my your our any anyone anybody someone somebody anything something everything all")
    private val doAuxiliaries = words("do don't")
    private val doSubjectPronouns = words("i you we they")
    private val questionTags = phrases("right|isn't it|aren't you|aren't they|aren't we|don't you|doesn't it|didn't you|didn't it|can't we|can't you|won't it|won't you|wouldn't it|should we|shouldn't we|haven't you|is it|are you|or not|or what")

    /** Counts punctuation marks in [text] (used to prefer richer formatted hypotheses). */
    fun punctuationScore(text: String): Int = text.count { it in INTERNAL_PUNCT }

    /** Formats a finalized dictation segment or turn; slash commands and punctuation-only text stay as-is. */
    fun format(raw: String, customWords: List<String> = emptyList(), locale: Locale = Locale.getDefault()): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.none(Char::isLetterOrDigit)) return trimmed
        var text = normalizeSpacing(trimmed)
        if (customWords.isNotEmpty()) text = applyCustomWordCasing(text, customWords)
        if (locale.language.equals("en", ignoreCase = true)) {
            text = punctuateEnglish(text)
            val protected = protectedSpan.findAll(text).map { it.range }.toList()
            text = englishPronounI.replace(text) { m ->
                if (protected.any { m.range.first in it }) m.value else "I${m.groupValues[1]}"
            }
        }
        text = capitalizeSentences(text, locale)
        return if (customWords.isEmpty()) text else applyCustomWordCasing(text, customWords)
    }

    private fun normalizeSpacing(input: String): String {
        val spaced = spaceBeforePunct.replace(multiSpace.replace(input, " "), "$1")
        val protected = protectedSpan.findAll(spaced).map { it.range }.toList()
        return missingSpaceAfterPunct.replace(spaced) { match ->
            if (protected.any { match.range.first in it }) match.value else "${match.groupValues[1]} "
        }.trim()
    }

    private fun punctuateEnglish(text: String): String {
        val hasPunct = text.any { it in INTERNAL_PUNCT }
        val sentences = if (hasPunct) listOf(text) else splitRawSentences(text)
        return sentences.mapNotNull { part ->
            val sentence = part.trim().ifEmpty { return@mapNotNull null }
            val withCommas = if (hasPunct) sentence else insertEnglishCommas(sentence)
            if (withCommas.last() in TERMINAL_PUNCT) {
                withCommas
            } else {
                val cleanEnd = withCommas.trimEnd(',', '—', '–', ' ')
                if (cleanEnd.isEmpty() || cleanEnd.last() in TERMINAL_PUNCT) cleanEnd
                else cleanEnd + if (isEnglishQuestion(cleanEnd)) "?" else "."
            }
        }.joinToString(" ")
    }

    private fun splitRawSentences(text: String): List<String> {
        val tokens = text.split(' ').filter(String::isNotEmpty)
        if (tokens.size < 6) return listOf(text)
        val lower = tokens.map { it.lowercase(Locale.US) }
        val out = mutableListOf<String>()
        var start = 0
        var i = 2
        while (i < tokens.size) {
            val pivotLen = matchPivot(lower, i, start)
            if (pivotLen > 0) {
                out += tokens.subList(start, i).joinToString(" ")
                start = i
                i += pivotLen
            } else {
                i++
            }
        }
        if (start < tokens.size) out += tokens.subList(start, tokens.size).joinToString(" ")
        return out
    }

    private fun matchPivot(lower: List<String>, index: Int, start: Int): Int {
        val before = index - start
        if (before < 2 || lower[index - 1] in pivotPrevGuards) return 0
        val pivot = midSentencePivots.firstOrNull { it.size < lower.size - index && lower.matchesAt(index, it) } ?: return 0
        if (pivot.size == 1 && pivot[0] == "also") {
            return if (isClauseStarter(lower[index + 1])) 1 else 0
        }
        return if (before >= 3 || pivot in shortPivots) pivot.size else 0
    }

    private fun insertEnglishCommas(sentence: String): String {
        val tokens = sentence.split(' ').filter(String::isNotEmpty).toMutableList()
        if (tokens.size < 2) return sentence
        val lower = tokens.map { it.lowercase(Locale.US) }

        val openerEnd = findOpenerEndIndex(lower)
        if (openerEnd in 0 until tokens.lastIndex) tokens[openerEnd] += ","

        if (tokens.size >= 8) {
            for (i in 4 until tokens.lastIndex) {
                val prev = tokens[i - 1]
                if (prev.last() in INTERNAL_PUNCT) continue
                val word = lower[i]
                val next = lower[i + 1]
                if (((word == "but" || word == "so") && next.substringBefore('\'') in subjectPronouns) ||
                    (word == "and" && next == "then")
                ) {
                    tokens[i - 1] = "$prev,"
                }
            }
        }

        if (tokens.size >= 4 && lower.last() in trailingCommaWords) {
            val beforeLast = tokens[tokens.lastIndex - 1]
            if (beforeLast.last() !in INTERNAL_PUNCT && lower[tokens.lastIndex - 1] !in trailingGuards) {
                tokens[tokens.lastIndex - 1] = "$beforeLast,"
            }
        }
        return tokens.joinToString(" ")
    }

    private fun findOpenerEndIndex(lower: List<String>): Int {
        if (lower.size >= 4 && lower[0] in greetingWords && isClauseStarter(lower[2]) &&
            (lower[1] == "there" || (!isClauseStarter(lower[1]) && lower[1] !in nonVocatives))
        ) return 1
        multiWordOpeners.firstOrNull { it.size < lower.size && lower.matchesAt(0, it) }?.let { return it.size - 1 }
        if (lower[0] in singleWordOpeners && lower[1] !in openerBlocks[lower[0]].orEmpty()) return 0
        if (lower.size >= 3 && lower[0] in yesNoOpeners &&
            (lower[1] in yesNoExtraFollowers || lower[1].substringBefore('\'') in subjectPronouns)
        ) return 0
        return -1
    }

    internal fun isEnglishQuestion(sentence: String): Boolean {
        val tail = sentence.trim().trimEnd('.', '!', '?').let { s ->
            val boundary = s.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'))
            if (boundary >= 0) s.substring(boundary + 1).trim() else s
        }
        val clean = tail.lowercase(Locale.US).split(nonEnglishWord).filter(String::isNotEmpty)
        if (clean.isEmpty()) return false
        for (tag in questionTags) {
            if (clean.size > tag.size && clean.matchesAt(clean.size - tag.size, tag)) {
                if (tag.size == 1 && tag[0] == "right" && clean[clean.size - 2] in rightGuards) continue
                return true
            }
        }
        val body = tail.substringAfter(',', "").trim()
            .takeIf { it.isNotEmpty() && tail.substringBefore(',').trim().split(' ').size <= 4 } ?: tail
        val words = body.lowercase(Locale.US).split(nonEnglishWord).filter(String::isNotEmpty)
        if (words.size < 2) return false
        val first = words[0]
        val second = words[1]
        val baseFirst = first.substringBefore('\'')
        if (baseFirst in whWords) {
            if ((first == "what" && second == "a") || (first == "how" && second == "to")) return false
            return '\'' in first || first == "whats" || second in auxiliaries || second in whExtraFollowers ||
                ((first == "which" || first == "whose") && words.size >= 3)
        }
        if (first in auxiliaries) {
            val rawSecond = body.split(' ').filter(String::isNotEmpty).getOrNull(1)
            return second in subjectPronouns || second in modalExtraSubjects || rawSecond?.firstOrNull()?.isUpperCase() == true
        }
        return first in doAuxiliaries && second in doSubjectPronouns
    }

    private fun capitalizeSentences(text: String, locale: Locale): String {
        val protected = protectedSpan.findAll(text).map { it.range }.toList()
        return sentenceStartRegex.replace(text) { match ->
            val prefix = match.groupValues[1]
            if (prefix.isNotEmpty() && protected.any { match.range.first in it }) return@replace match.value
            val start = match.range.first + prefix.length
            var end = start
            while (end < text.length && !text[end].isWhitespace()) end++
            val word = text.substring(start, end)
            if (word.drop(1).any(Char::isUpperCase) || word.contains("://") || word.startsWith("www.", ignoreCase = true)) {
                match.value
            } else {
                prefix + match.groupValues[2].uppercase(locale)
            }
        }
    }

    private fun applyCustomWordCasing(text: String, customWords: List<String>): String =
        customWords.map(String::trim).filter(String::isNotEmpty).sortedByDescending(String::length)
            .fold(text) { acc, word ->
                // Most of a long list isn't in the text, and a pattern for each word is slow.
                if (!acc.contains(word, ignoreCase = true)) return@fold acc
                val pattern = Regex("(?i)(?<![\\p{L}\\p{N}_])${Regex.escape(word)}(?![\\p{L}\\p{N}_])")
                pattern.replace(acc) { word }
            }

    private fun isClauseStarter(word: String): Boolean =
        word in clauseStarters || (word != "there" && word.substringBefore('\'') in subjectPronouns) || word.substringBefore('\'') in whWords

    private fun List<String>.matchesAt(index: Int, phrase: List<String>): Boolean =
        index + phrase.size <= size && phrase.indices.all { this[index + it] == phrase[it] }
}
