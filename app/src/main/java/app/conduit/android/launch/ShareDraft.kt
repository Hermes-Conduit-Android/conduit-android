package app.conduit.android.launch

/**
 * What one share into Conduit can carry (iOS `ShareDraftLimits`,
 * Shared/ShareDraft/ShareDraftEnvelope.swift), except that every file a share
 * brings is kept. Pure, so it is unit tested.
 */
object ShareDraftLimits {
    /** Shared text past this is cut (a whole web page pasted as text). */
    const val MAXIMUM_TEXT_CHARACTERS = 100_000
    /** And past this many bytes of UTF-8, for text heavy in emoji or scripts. */
    const val MAXIMUM_TEXT_BYTES = 400_000

    /** [text] cut to at most [characters] characters and [MAXIMUM_TEXT_BYTES] bytes, on a character boundary. */
    fun truncated(text: String, characters: Int = MAXIMUM_TEXT_CHARACTERS): String {
        var cut = if (text.codePointCount(0, text.length) > characters) {
            text.substring(0, text.offsetByCodePoints(0, characters))
        } else text
        while (cut.toByteArray(Charsets.UTF_8).size > MAXIMUM_TEXT_BYTES) {
            val points = cut.codePointCount(0, cut.length)
            val excess = cut.toByteArray(Charsets.UTF_8).size - MAXIMUM_TEXT_BYTES
            val average = maxOf(1, cut.toByteArray(Charsets.UTF_8).size / maxOf(1, points))
            val drop = maxOf(1, excess / average)
            cut = cut.substring(0, cut.offsetByCodePoints(0, maxOf(0, points - drop)))
        }
        return cut
    }
}

/**
 * The words of a share and the files it points at, before any file is read.
 * [text] is the shared text, with a shared subject on top when the text lacks it.
 */
data class ShareDraftContent(val text: String, val uris: List<String>, val textWasCut: Boolean = false)

object ShareDraftBuilder {
    /**
     * Android's ACTION_SEND puts the words in EXTRA_TEXT (a page's link, a
     * note) and the title in EXTRA_SUBJECT/EXTRA_TITLE. iOS keeps the text and
     * the link together; a subject the text doesn't already contain is put on
     * a line above it.
     */
    fun build(subject: String?, text: String?, uris: List<String>): ShareDraftContent {
        val words = text?.trim().orEmpty()
        val title = subject?.trim().orEmpty()
        val joined = when {
            title.isNotEmpty() && words.isNotEmpty() && !words.contains(title) -> "$title\n$words"
            words.isNotEmpty() -> words
            else -> title
        }
        val distinct = uris.filter { it.isNotBlank() }.distinct()
        val cut = ShareDraftLimits.truncated(joined)
        return ShareDraftContent(
            text = cut,
            textWasCut = cut.length < joined.length,
            uris = distinct,
        )
    }
}
