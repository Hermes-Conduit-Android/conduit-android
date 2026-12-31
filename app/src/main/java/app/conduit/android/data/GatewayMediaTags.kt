package app.conduit.android.data

/**
 * Hermes' `MEDIA:<path>` delivery tags, read by the chat, its picture gallery and voice calls: the same grammar as iOS
 * `Conduit/Views/Components/GatewayMediaTags.swift` (its `segments`, `soleMediaPath`,
 * `removingTags`, `normalizedPath`, `appendText`, `leftoverMarkers` and inline-code spans), so a tag
 * Hermes would deliver as a file is a card in the chat, and is shown, not said, in a call.
 *
 * Not ported: the Desktop directives beside the tags (`TranscriptDirectives`).
 */
internal object GatewayMediaTags {
    /** One piece of a line that holds at least one tag. */
    sealed interface Segment {
        data class Text(val text: String) : Segment

        /** A file path, with the label a Markdown image or link gave it. */
        data class Media(val path: String, val alt: String? = null) : Segment
    }

    /**
     * Hermes' `MEDIA_DELIVERY_EXTS` plus the Apple formats Conduit already recognised. A tag is
     * matched mid-sentence only when its path ends in one of these, as on Hermes.
     */
    val knownExtensions: List<String> = listOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "tiff", "tif", "heic", "heif", "svg",
        "mp4", "mov", "m4v", "avi", "mkv", "webm", "3gp",
        "mp3", "m2a", "wav", "ogg", "oga", "opus", "m4a", "aac", "flac", "caf", "aiff", "aif",
        "pdf", "docx", "doc", "odt", "rtf", "txt", "md", "epub",
        "xlsx", "xls", "ods", "csv", "tsv", "json", "xml", "yaml", "yml",
        "kmz", "kml", "geojson", "gpx",
        "pptx", "ppt", "odp", "key", "pages", "numbers",
        "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "apk", "ipa",
        "html", "htm",
    )

    /** Message-wide Hermes directives. They only steer delivery on other platforms, so Conduit never shows them. */
    val directives: List<String> = listOf("[[audio_as_voice]]", "[[as_document]]")

    /** A longer line isn't parsed: the bot writes it, and the phone's regex engine has a bounded stack. */
    private const val MAX_LINE = 4096

    private const val CJK_TERMINATORS = "（）〈〉《》：，。；！？、\u201C\u201D\u2018\u2019【】"

    private val extensionAlternation: String =
        knownExtensions.sortedWith(compareByDescending<String> { it.length }.thenBy { it }).joinToString("|")

    /** The grammar's path alternatives for a quoted path ([quote] is the quote itself). */
    private fun quoted(quote: String): String = quote +
        """(?:(?:~/|/|[A-Za-z]:[/\\])[^""" + quote + """\n]+?|[^""" + quote + """\n]+?\.(?:""" +
        extensionAlternation + "))" + quote

    private val tagExpression: Regex = Regex(
        """[`"'*_]{0,3}MEDIA:[^\S\n]*""" +
            "(" + quoted("`") + "|" + quoted("\"") + "|" + quoted("'") + "|" +
            """(?:~/|/|[A-Za-z]:[/\\])\S+?(?:[^\S\n]+\S+?)*?\.(?:""" + extensionAlternation + "))" +
            // Unlike iOS, `_` before a letter or digit is part of the name: `/a.pdf_backup.zip`.
            """(?=[\s`"'*,;:)\]}\[""" + CJK_TERMINATORS + """]|_(?![A-Za-z0-9])|MEDIA:|\.(?:\s|\z)|\z)[`"'*_]{0,3}\.?""",
        RegexOption.IGNORE_CASE,
    )

    private val wholeLineExpression: Regex = Regex(
        """\A[`"'*_]{0,3}MEDIA:[^\S\n]*((?:~/|/|[A-Za-z]:[/\\]).*?)[`"'*_]{0,3}\z""",
        RegexOption.IGNORE_CASE,
    )

    private val markdownImageExpression: Regex = Regex(
        """\A!?\[([^\]]*)]\([^\S\n]*MEDIA:[^\S\n]*(.+?)(?:[^\S\n]+(?:"[^"\n]*"|'[^'\n]*'))?[^\S\n]*\)\z""",
        RegexOption.IGNORE_CASE,
    )

    /** The `[label](` or `![label](` just before a mid-line tag. */
    private val linkOpenerExpression: Regex = Regex("""!?\[([^\]]*)]\([^\S\n]*\z""")

    /** The optional quoted title and `)` just after a mid-line tag. */
    private val linkCloserExpression: Regex = Regex("""(?:[^\S\n]+(?:"[^"\n]*"|'[^'\n]*'))?[^\S\n]*\)""")

    private val pathSeparatorFollowedBySpace = Regex("""\)\s""")

    private val extendedName = Regex("""\.[A-Za-z0-9]{1,10}\z""")

    /** Text between tags, dropped when it is only list markers, emphasis or punctuation left behind by the tag. */
    val leftoverMarkers: Set<Char> =
        setOf('-', '+', '*', '_', '~', '`', '\'', '"', '(', ')', '[', ']', '{', '}', '.', ',', ';', ':', '!', '?', '>', '#')

    /**
     * Splits [line] into text and media, or returns null when it holds no tag (and no directive) so
     * the caller says it unchanged. An empty list means the line held only directives.
     */
    fun segments(line: String): List<Segment>? {
        if (!line.contains("MEDIA:", ignoreCase = true) && directives.none { line.contains(it) }) return null
        if (line.length > MAX_LINE) return null
        var source = line
        var removedDirective = false
        for (directive in directives) {
            if (source.contains(directive)) {
                source = source.replace(directive, "")
                removedDirective = true
            }
        }
        val trimmed = source.trim()
        // Hermes masks blockquotes: a quoted tag is an example, not a file.
        if (trimmed.startsWith(">")) {
            if (!removedDirective) return null
            val quoted = trimmed.dropWhile { it == '>' || it.isWhitespace() }
            return if (quoted.isEmpty()) emptyList() else listOf(Segment.Text(trimmed))
        }

        markdownImageExpression.find(trimmed)?.let { image ->
            val path = normalizedPath(image.groupValues[2])
            // Two tags, a tag and a link, or a tag and words in brackets, on the line: each is read
            // on its own below.
            if (path != null &&
                !path.contains("MEDIA:", ignoreCase = true) &&
                !path.contains("](") &&
                !pathSeparatorFollowedBySpace.containsMatchIn(path)
            ) {
                val alt = image.groupValues[1].trim()
                return listOf(Segment.Media(path, alt.ifEmpty { null }))
            }
        }

        val codeSpans = inlineCodeSpans(trimmed)
        val result = mutableListOf<Segment>()
        var cursor = 0
        for (match in tagExpression.findAll(trimmed)) {
            // A link title consumed with an earlier tag can hold another tag; it is part of that
            // link, not a file of its own.
            if (match.range.first < cursor) continue
            val within = trimmed.substring(match.range)
            val keywordOffset = within.indexOf("MEDIA:", ignoreCase = true)
            if (keywordOffset >= 0) {
                val keyword = match.range.first + keywordOffset
                if (codeSpans.any { keyword > it.first && keyword < it.last }) continue
            }
            val path = normalizedPath(match.groupValues[1]) ?: continue
            var before = trimmed.substring(cursor, match.range.first)
            var end = match.range.last + 1
            var alt: String? = null
            // A Markdown link or image around a mid-sentence tag ("see [the report](MEDIA:/r.pdf)
            // here"): its label names the card and its brackets don't stay behind as text.
            val opener = linkOpenerExpression.find(before)
            if (opener != null) {
                val closer = linkCloserExpression.matchAt(trimmed, end)
                if (closer != null) {
                    val label = opener.groupValues[1].trim()
                    alt = label.ifEmpty { null }
                    before = before.substring(0, opener.range.first)
                    end = closer.range.last + 1
                }
            }
            appendText(before, result)
            result.add(Segment.Media(path, alt))
            cursor = end
        }
        if (result.any { it is Segment.Media }) {
            appendText(trimmed.substring(cursor), result)
            return result
        }
        val whole = wholeLinePath(trimmed)
        if (whole != null && codeSpans.none { it.first == 0 }) return listOf(Segment.Media(whole))
        if (removedDirective) return if (trimmed.isEmpty()) emptyList() else listOf(Segment.Text(trimmed))
        return null
    }

    /** The path when [line] is exactly one tag and nothing else. */
    fun soleMediaPath(line: String): String? {
        val segments = segments(line.trim()) ?: return null
        if (segments.size != 1) return null
        val only = segments[0]
        return if (only is Segment.Media) only.path else null
    }

    /** [text] with every tag and directive removed, for places that read a reply rather than render it. */
    // A link's label is words the reader wrote; the path is not.
    fun removingTags(text: String): String = rewritingTags(text) { it.alt }

    /** [text] with each file named instead of given by its path, for a model that tells about it (iOS `namingFiles`). */
    fun namingFiles(text: String): String = rewritingTags(text, plainTags = true) { media ->
        (media.alt?.let { "$it " } ?: "") + "(a file in the chat: ${fileName(media.path)})"
    }

    /** A file's name, never its path on the host or the rest of its address (iOS `fileName`). */
    private fun fileName(path: String): String =
        (if ("://" in path) path.substringBefore('?').substringBefore('#') else path)
            .split('/', '\\').lastOrNull { it.isNotEmpty() } ?: path

    /** With [plainTags], a line [plainTagExpression] reads is a file too. */
    private fun rewritingTags(text: String, plainTags: Boolean = false, media: (Segment.Media) -> String?): String {
        if (!text.contains("MEDIA:", ignoreCase = true) && directives.none { text.contains(it) }) return text
        return text.split("\n").mapNotNull { line ->
            val segments = segments(line)
                ?: plainTagExpression.matchEntire(line.trim())?.takeIf { plainTags }?.let { listOf(Segment.Media(it.groupValues[1])) }
                ?: return@mapNotNull line
            val kept = segments.mapNotNull { segment ->
                when (segment) {
                    is Segment.Text -> segment.text
                    is Segment.Media -> media(segment)
                }
            }
            if (kept.isEmpty()) null else kept.joinToString(" ")
        }.joinToString("\n")
    }

    /** The one-tag line Android also reads where [segments] doesn't: `MEDIA:https://…` and `MEDIA:<…>`. */
    private val plainTagExpression = Regex("""MEDIA:[ \t]*<?([^\s>]+)>?""")

    /**
     * [text] with its tags as Markdown pictures on their own lines, for the chat and its gallery.
     * A file is a picture of `MEDIA:<path>`, which the chat draws as a card. Tags in code, quotes and
     * tables stay as written. Without [files] only a picture or video alone on its line is
     * rewritten. While not [complete], a file on the last line waits: its path may be half written.
     * Without [videos], a video is written as a file, so the gallery doesn't take it for a picture.
     */
    fun asMarkdown(text: String, files: Boolean = true, complete: Boolean = true, videos: Boolean = true): String {
        if (!text.contains("MEDIA:", ignoreCase = true) && directives.none { text.contains(it) }) return text
        val lines = text.split("\n")
        val fence = CodeFence()
        var inTable = false
        return lines.flatMapIndexed { index, line ->
            inTable = '|' in line && (inTable || isTableSeparator(lines.getOrNull(index + 1)))
            val rewritten = if (fence.isCode(line) || inTable) null
            else pictureLines(line, files, unfinished = !complete && index == lines.lastIndex, videos)
            rewritten ?: listOf(line)
        }.joinToString("\n")
    }

    private fun isTableSeparator(line: String?): Boolean =
        line != null && '-' in line && '|' in line && line.all { it in "|:- \t\r" }

    private fun pictureLines(line: String, files: Boolean, unfinished: Boolean, videos: Boolean): List<String>? {
        if (line.length > MAX_LINE) return null
        val plain = plainTagExpression.matchEntire(line.trim())?.groupValues?.get(1)
        // First, a whole picture or video path: the grammar would split `/a.pdf,1.png` at `.pdf`.
        val segments = plain?.takeIf { isInline(it, files = false) && !it.contains("MEDIA:", ignoreCase = true) }
            ?.let { listOf(Segment.Media(it)) }
            ?: (if (files) segments(line) else null)
            ?: plain?.takeIf { files && isHostPath(it) }?.let { listOf(Segment.Media(it)) }
            ?: return null
        return segments.mapIndexedNotNull { index, segment ->
            when (segment) {
                // The grammar trims the line: a nested list item keeps its indent, and a number left alone goes.
                is Segment.Text -> when {
                    index > 0 -> segment.text
                    segments.size > 1 && listNumber.matches(segment.text) -> null
                    else -> line.takeWhile { it.isWhitespace() } + segment.text
                }
                is Segment.Media -> {
                    val path = segment.path
                    val inline = isInline(path, files)
                    // The dashboard can't fetch a link, and a bracket would end the Markdown destination.
                    if (path.any { it in "<>" } || !inline && (unfinished || "://" in path)) return null
                    val name = segment.alt?.filterNot { it in "[]" } ?: pictureName(path)
                    if (inline && (videos || !isVideo(path))) markdownPicture(path, name) else "![](<MEDIA:$path>)"
                }
            }
        }
    }

    private val listNumber = Regex("""\d+[.)]""")

    private val drivePath = Regex("""[A-Za-z]:[/\\].*""")

    private fun isHostPath(path: String) =
        path.startsWith("/") || path.startsWith("~/") || drivePath.matches(path)

    /** The label [asMarkdown] gives a picture or video whose tag has none. */
    fun pictureName(path: String): String = path.substringAfterLast('/').filterNot { it in "[]" }

    private fun extension(path: String) =
        path.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()

    fun isVideo(path: String): Boolean = AttachmentTypePolicy.videoExtension(extension(path))

    /** Whether [path] is a picture on the Hermes host that the chat can draw. */
    fun isHostPicture(path: String): Boolean =
        path.startsWith("/") && isInline(path, files = true) && !isVideo(path) && path.none { it in "<>" }

    /** [path] as the Markdown picture the chat draws. */
    fun markdownPicture(path: String, name: String = pictureName(path)): String = "![$name](<$path>)"

    /** Whether the chat draws [path] itself. With [files], what it can't draw (SVG, `~/`, `C:/`) is a card instead. */
    private fun isInline(path: String, files: Boolean): Boolean {
        val ext = extension(path)
        if (!AttachmentTypePolicy.imageExtension(ext) && !isVideo(path)) return false
        return !files || ext != "svg" && (path.startsWith("/") || !isHostPath(path))
    }

    private fun wholeLinePath(line: String): String? {
        val raw = wholeLineExpression.find(line)?.groupValues?.get(1) ?: return null
        // A second tag on the line means two files, not one spaced path.
        if (raw.contains("MEDIA:", ignoreCase = true)) return null
        val path = normalizedPath(raw) ?: return null
        // With spaces, only a name ending in an extension reads as a file.
        if (path.any { it.isWhitespace() }) {
            val name = path.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: ""
            if (extendedName.find(name) == null) return null
        }
        return path
    }

    /** Strips quoting and trailing punctuation, as Hermes' `_normalize_media_tag_path` does. */
    fun normalizedPath(raw: String): String? {
        var path = raw.trim()
        if (path.length >= 2 && path.first() == path.last() && "`\"'".contains(path.first())) {
            path = path.substring(1, path.length - 1).trim()
        }
        while (path.isNotEmpty() && "`\"'".contains(path.first())) path = path.drop(1)
        while (path.isNotEmpty() && "`\"',.;:)}]".contains(path.last())) path = path.dropLast(1)
        // A path that is only an anchor ("/", "~/") names no file.
        val name = path.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: ""
        if (name.isEmpty() || name == "~" || (name.length == 2 && name.endsWith(":"))) return null
        return path
    }

    /** Text between tags, dropped when it is only list markers, emphasis or punctuation left behind. */
    private fun appendText(raw: String, result: MutableList<Segment>) {
        val text = raw.trim()
        if (text.none { !it.isWhitespace() && it !in leftoverMarkers }) return
        result.add(Segment.Text(text))
    }

    /** Inline code opens and closes with the same number of backticks. */
    private val inlineCode = Regex("""(?<!`)(`+)(?!`).+?(?<!`)\1(?!`)""")

    /** Ranges of inline code, so a tag shown as an example stays text. */
    private fun inlineCodeSpans(line: String): List<IntRange> = inlineCode.findAll(line).map { it.range }.toList()
}

/**
 * Fenced code blocks, line by line: a directive inside one is code, said as written. The closer is
 * the opener's mark, at least as long, with nothing after it. Ported from iOS `CodeFence`
 * (`Conduit/Views/Components/TranscriptDirectives.swift`).
 */
internal class CodeFence {
    private var openMark: Char? = null
    private var openLength = 0

    /** Whether [line] is a fence line or inside a fenced block. Call it for every line, in order. */
    fun isCode(line: String): Boolean {
        val trimmed = line.trim()
        val mark = trimmed.firstOrNull()
        if (mark == '`' || mark == '~') {
            val run = trimmed.takeWhile { it == mark }.length
            val open = openMark
            if (open != null) {
                if (mark == open && run >= openLength && trimmed.drop(run).all { it.isWhitespace() }) {
                    openMark = null
                    openLength = 0
                }
                return true
            }
            if (run >= 3 && !(mark == '`' && trimmed.drop(run).contains('`'))) {
                openMark = mark
                openLength = run
                return true
            }
        }
        return openMark != null
    }

    fun reset() {
        openMark = null
        openLength = 0
    }
}
