package app.conduit.android.data

/**
 * A finished job's report in its Bot Chat (iOS `CronBotChatReport`). [acted] is one Hermes handed the
 * bot as a turn, so its reply follows. [body] names each delivered file; [shown] draws the pictures.
 */
internal data class ScheduledReport(
    val name: String,
    val body: String,
    val acted: Boolean = false,
    val shown: String = body,
) {
    val preview get() = MarkdownPlainText.forSpeech(body).lineSequence().take(6).joinToString("\n")
    val quote get() = "$name\n$body"
}

/** Scheduler prompts and ordinary notices are not reports. */
internal fun scheduledReport(kind: String?, text: String): ScheduledReport? {
    if (kind != "internal_notification") return null
    val normalized = text.replace("\r\n", "\n")
    val (name, acted) = scheduledReportHeader(normalized.substringBefore('\n')) ?: return null
    val body = normalized.substringAfter('\n', "").trim()
    if (body.isEmpty() && !acted) return null
    return ScheduledReport(name, reportFiles(body, pictures = false), acted, reportFiles(body, pictures = true))
}

/** Hermes' wrapper on a report it hands the bot. The line has to end as the wrapper does, so a quote or `]` inside is kept. */
private val actedHeader = Regex("""\[Cronjob "(.*?)" output(?: [—-].*)?]""")
private val shownHeader = Regex("""\[Cron job "(.+)" report: shown in the chat, no reply asked for]""")

/** The job a report's first line names, and whether the bot was asked to act on it; null for any other line. */
internal fun scheduledReportHeader(line: String): Pair<String, Boolean>? {
    val acted = actedHeader.matchEntire(line)
    val name = (acted ?: shownHeader.matchEntire(line))?.groupValues?.get(1)?.trim()
    return if (name.isNullOrEmpty()) null else name to (acted != null)
}

private val reportReference = Regex("""^(?:(?:[-*+]|[0-9]{1,9}[.)])\s+)?(?:@image:|@file:|MEDIA:(?=\s*[`"'/~]|\s*[A-Za-z]:[/\\]))\s*(.+)$""")
private val reportFence = Regex("""^(`{3,}(?!.*`)|~{3,})""")

/**
 * A line that is only a delivered file shows the file's name, not its host path. With [pictures], one
 * that names a picture draws it instead. An `@image:` or `@file:` among other words stays as written (iOS
 * `CronBotChatReport.referencePath`).
 */
private fun reportFiles(text: String, pictures: Boolean): String {
    if ("@file:" !in text && "@image:" !in text && "MEDIA:" !in text) return text
    var fence: String? = null
    return text.lineSequence().joinToString("\n") { line ->
        val trimmed = line.trim()
        val open = fence
        if (open != null) {
            if (trimmed.startsWith(open) && trimmed.all { it == open.first() }) fence = null
            return@joinToString line
        }
        fence = reportFence.find(trimmed)?.value
        val path = reportReference.matchEntire(trimmed)?.groupValues?.get(1)?.let(::referencedPath)
        val name = path?.let(::fileName)
        when {
            name.isNullOrEmpty() -> if (pictures) line else namingTags(line)
            // A `?` or `#` would make the picture loader ask for a dashboard address instead of this file.
            pictures && GatewayMediaTags.isHostPicture(path) && path.none { it in "?#" } ->
                GatewayMediaTags.markdownPicture(path)
            else -> "`$name`"
        }
    }
}

/** The name [path] ends in, safe between backticks. */
private fun fileName(path: String): String = path.substringAfterLast('/').substringAfterLast('\\').trim().replace('`', 'ʼ')

/** [line] with each `MEDIA:` tag among its words as the file's name; the open report draws those itself. */
private fun namingTags(line: String): String = GatewayMediaTags.segments(line)?.joinToString(" ") {
    when (it) {
        is GatewayMediaTags.Segment.Text -> it.text
        is GatewayMediaTags.Segment.Media -> it.alt ?: "`${fileName(it.path)}`"
    }
} ?: line

/** The path in one bare or quoted reference, or null when the text is prose or several references. */
private fun referencedPath(value: String): String? {
    val quote = value.first().takeIf { it in "`\"'" && value.length >= 2 && value.last() == it }
    val path = if (quote != null) value.substring(1, value.length - 1) else value
    if (quote != null && quote in path) return null
    if (quote == null && path.any { it.isWhitespace() }) return null
    return path.takeUnless { "@image:" in it || "@file:" in it || "MEDIA:" in it }
}
