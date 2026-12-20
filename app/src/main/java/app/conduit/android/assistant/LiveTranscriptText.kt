package app.conduit.android.assistant

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import app.conduit.android.ui.theme.ConduitMotion
import java.util.Locale

/** Tracks per-word reveal timing for streaming transcripts without flickering settled words or tail refinements. */
internal class WordFadeTracker(
    private val fadeDurationMs: Long = DEFAULT_FADE_DURATION_MS,
    private val wordStaggerMs: Long = DEFAULT_WORD_STAGGER_MS,
    private val maxBurstStaggerMs: Long = DEFAULT_MAX_BURST_STAGGER_MS,
) {
    internal data class Token(
        val start: Int,
        val end: Int,
        val key: String,
        val appearedAtMs: Long = PENDING,
        val staggerMs: Long = 0L,
    )

    private var lastText = ""
    var tokens: List<Token> = emptyList(); private set

    fun update(text: String): String {
        if (text == lastText) return text
        lastText = text
        if (text.isEmpty()) { tokens = emptyList(); return text }
        val next = tokenize(text)
        val prev = tokens
        var prefix = 0
        while (prefix < minOf(prev.size, next.size) && matches(prev[prefix], next[prefix], prefix == prev.lastIndex)) prefix++
        tokens = next.mapIndexed { i, cur ->
            if (i < prefix) cur.copy(appearedAtMs = prev[i].appearedAtMs, staggerMs = prev[i].staggerMs)
            else cur.copy(appearedAtMs = PENDING, staggerMs = ((i - prefix) * wordStaggerMs).coerceAtMost(maxBurstStaggerMs))
        }
        return text
    }

    fun stampPending(nowMs: Long) {
        if (tokens.none { it.appearedAtMs == PENDING }) return
        tokens = tokens.map { if (it.appearedAtMs == PENDING) it.copy(appearedAtMs = nowMs + it.staggerMs, staggerMs = 0L) else it }
    }

    fun alphaAt(token: Token, nowMs: Long): Float {
        if (token.appearedAtMs == PENDING || nowMs <= token.appearedAtMs) return 0f
        val elapsed = nowMs - token.appearedAtMs
        if (elapsed >= fadeDurationMs) return 1f
        val inv = 1f - (elapsed.toFloat() / fadeDurationMs).coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    fun hasPendingFade(nowMs: Long): Boolean =
        tokens.any { it.appearedAtMs == PENDING || nowMs < it.appearedAtMs + fadeDurationMs }

    companion object {
        const val PENDING = Long.MIN_VALUE
        const val DEFAULT_FADE_DURATION_MS = ConduitMotion.SETTLE_DURATION_MS.toLong()
        const val DEFAULT_WORD_STAGGER_MS = 28L
        const val DEFAULT_MAX_BURST_STAGGER_MS = 112L
        private val unspaced = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.THAI)

        private fun keyOf(raw: String) = raw.lowercase(Locale.ROOT).trim { !it.isLetterOrDigit() && it != '\'' }.ifEmpty { raw }
        private fun isUnspaced(cp: Int) = Character.UnicodeScript.of(cp) in unspaced
        private fun matches(prev: Token, next: Token, isLastPrev: Boolean) =
            prev.key == next.key || (isLastPrev && prev.key.isNotEmpty() && next.key.isNotEmpty() &&
                (next.key.startsWith(prev.key) || prev.key.startsWith(next.key)))

        internal fun tokenize(text: String): List<Token> = buildList {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (Character.isWhitespace(cp)) { i += Character.charCount(cp); continue }
                val start = i
                if (isUnspaced(cp)) i += Character.charCount(cp)
                else while (i < text.length) {
                    val cur = text.codePointAt(i)
                    if (Character.isWhitespace(cur) || isUnspaced(cur)) break
                    i += Character.charCount(cur)
                }
                add(Token(start, i, keyOf(text.substring(start, i))))
            }
        }
    }
}

/** Single-node [Text] that fades newly spoken words in smoothly and renders immediately under Reduce Motion. */
@Composable
internal fun LiveTranscriptText(text: String, color: Color, style: TextStyle, reduceMotion: Boolean, modifier: Modifier = Modifier) {
    if (reduceMotion) { Text(text, style = style, color = color, modifier = modifier); return }
    val tracker = remember { WordFadeTracker() }
    var nowMs by remember { mutableLongStateOf(0L) }
    val trackedText = remember(text) { tracker.update(text) }

    LaunchedEffect(trackedText) {
        while (withFrameNanos { ns -> val ms = ns / 1_000_000L; tracker.stampPending(ms); nowMs = ms; tracker.hasPendingFade(ms) }) {}
    }
    Text(buildLiveTranscriptAnnotatedString(trackedText, color, tracker, nowMs), style = style, color = color, modifier = modifier)
}

internal fun buildLiveTranscriptAnnotatedString(text: String, color: Color, tracker: WordFadeTracker, nowMs: Long): AnnotatedString =
    buildAnnotatedString {
        append(text)
        for (token in tracker.tokens) {
            val alpha = tracker.alphaAt(token, nowMs)
            if (alpha < 0.999f) addStyle(SpanStyle(color = color.copy(alpha = color.alpha * alpha)), token.start, token.end)
        }
    }
