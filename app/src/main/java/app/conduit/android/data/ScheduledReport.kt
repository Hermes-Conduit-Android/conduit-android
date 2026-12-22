package app.conduit.android.data

/** A completed "Just show it" note. Scheduler prompts and turns asking the bot to act stay separate. */
internal data class ScheduledReport(val name: String, val body: String) {
    val preview get() = MarkdownPlainText.forSpeech(body).lineSequence().take(6).joinToString("\n")
    val quote get() = "$name\n$body"
}

internal fun scheduledReport(kind: String?, text: String): ScheduledReport? {
    if (kind != "internal_notification") return null
    val normalized = text.replace("\r\n", "\n")
    val header = normalized.substringBefore('\n')
    val prefix = "[Cron job \""
    val suffix = "\" report: shown in the chat, no reply asked for]"
    if (!header.startsWith(prefix) || !header.endsWith(suffix)) return null
    val name = header.removePrefix(prefix).removeSuffix(suffix).trim()
    val body = normalized.substringAfter('\n', "").trim()
    if (name.isBlank() || body.isBlank()) return null
    return ScheduledReport(name, reportFileNames(body))
}

private val reportReference = Regex("""^(?:(?:[-*+]|[0-9]{1,9}[.)])\s+)?(?:@image:|@file:|MEDIA:(?=\s*[`"'/~]|\s*[A-Za-z]:[/\\]))\s*(.+)$""")
private val reportFence = Regex("""^(`{3,}(?!.*`)|~{3,})""")

/**
 * A line that is only a delivered file shows the file's name, not its host path.
 * Any other line stays as written (iOS `CronBotChatReport.referencePath`).
 */
private fun reportFileNames(text: String): String {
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
        val name = reportReference.matchEntire(trimmed)?.groupValues?.get(1)?.let(::referencedFileName)
        if (name == null) line else "`" + name.replace('`', 'ʼ') + "`"
    }
}

/** The file name in one bare or quoted reference, or null when the text is prose or several references. */
private fun referencedFileName(value: String): String? {
    val quote = value.first().takeIf { it in "`\"'" && value.length >= 2 && value.last() == it }
    val path = if (quote != null) value.substring(1, value.length - 1) else value
    if (quote != null && quote in path) return null
    if (quote == null && path.any { it.isWhitespace() }) return null
    if ("@image:" in path || "@file:" in path || "MEDIA:" in path) return null
    return path.substringAfterLast('/').substringAfterLast('\\').trim().ifEmpty { null }
}
