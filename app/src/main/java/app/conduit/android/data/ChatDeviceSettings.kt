package app.conduit.android.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import app.conduit.android.proto.ChatMessage

/**
 * Settings › Chat's device-only sections, kept on this phone rather than in
 * the profile (iOS stores these in `@AppStorage`, not on the host): how big
 * and in which face chat text is drawn, what the Return key does, whether a
 * long reply is collapsed, the attachment limit, how tool steps and
 * scheduled-job reports read, and whether taps buzz.
 *
 * The policy is pure Kotlin so it is unit tested on the JVM; [ChatDeviceSettings]
 * is the thin layer over the `conduit_device` preferences that every screen
 * reads.
 */
enum class ChatTextSize(val label: String, val scale: Float) {
    Smallest("Smallest", 0.85f),
    Smaller("Smaller", 0.925f),
    Default("Default", 1.0f),
    Larger("Larger", 1.125f),
    Largest("Largest", 1.25f),
    ;

    companion object {
        /**
         * A saved choice; anything unknown falls back to [Default]. The
         * pre-five-step names (`Small`, `Large`, `ExtraLarge`) map to the
         * nearest new step, so an existing install keeps its place.
         */
        fun fromStored(value: String?): ChatTextSize =
            entries.firstOrNull { it.name == value } ?: when (value) {
                "Small" -> Smaller
                "Large" -> Larger
                "ExtraLarge" -> Largest
                else -> Default
            }
    }
}

/** The face chat text is drawn in: the system font and three alternatives. */
enum class ChatFontStyle(val label: String) {
    System("System"),
    Serif("Serif"),
    Monospace("Monospace"),

    /** Sans-serif at a medium weight, the nearest the system fonts come to rounded. */
    Rounded("Rounded"),
    ;

    companion object {
        /** A saved choice; anything unknown falls back to [System]. */
        fun fromStored(value: String?): ChatFontStyle =
            entries.firstOrNull { it.name == value } ?: System
    }
}

/** How a reply's tool rows read: one collapsible summary line, opened, or not at all. */
enum class ChatStepSummary(val label: String) {
    Summary("Summary"),
    Detailed("Detailed"),
    Hidden("Hidden"),
    ;

    companion object {
        /** A saved choice; anything unknown falls back to [Summary]. */
        fun fromStored(value: String?): ChatStepSummary =
            entries.firstOrNull { it.name == value } ?: Summary
    }
}

/** The line counts a long reply may be collapsed at. */
object ChatLongReplies {
    val THRESHOLDS = listOf(15, 30, 60)
    const val DEFAULT_LINES = 30

    /** A line count kept inside the choices: a tiny one reads 15, a huge one 60. */
    fun clampedLines(value: Int): Int = when {
        value < THRESHOLDS.first() -> THRESHOLDS.first()
        value > THRESHOLDS.last() -> THRESHOLDS.last()
        else -> value
    }

    /** A saved threshold; absent or nonsense falls back to [DEFAULT_LINES]. */
    fun fromStored(value: Int?): Int =
        if (value == null || value <= 0) DEFAULT_LINES else clampedLines(value)

    /** The lines a reply is written over, a trailing newline ending the last one. */
    fun lineCount(text: String): Int {
        if (text.isEmpty()) return 0
        val newlines = text.count { it == '\n' }
        return if (text.endsWith("\n")) newlines else newlines + 1
    }

    /** Whether [text] is over [limitLines] lines and its reply should start collapsed. */
    fun shouldCollapse(text: String, enabled: Boolean, limitLines: Int = DEFAULT_LINES): Boolean =
        enabled && lineCount(text) > clampedLines(limitLines)

    /**
     * [text] with CRLF and bare-CR line endings written as LF, as the Markdown readers
     * take a reply. A cut has to land on a line break: a `\r` left at the end of the
     * shown lines reads as an empty line, and the quote it is in as finished.
     */
    fun normalisedLines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    /** The first [limitLines] lines of [text], the collapsed reply's words. */
    fun firstLines(text: String, limitLines: Int = DEFAULT_LINES): String {
        val lines = normalisedLines(text).split("\n")
        val kept = lines.take(maxOf(1, clampedLines(limitLines)))
        return kept.joinToString("\n").trimEnd('\n')
    }
}

/** The attachment limit kept on this device, bounded like the composer's own. */
object ChatAttachmentLimitPolicy {
    val CHOICES = AttachmentSizeLimit.CHOICES
    const val DEFAULT_MEGABYTES = AttachmentSizeLimit.DEFAULT_MEGABYTES

    /** A saved limit, clamped to what the phone can send; absent or nonsense is the default. */
    fun fromStored(value: Int?): Int =
        if (value == null) DEFAULT_MEGABYTES else AttachmentSizeLimit.clampedMegabytes(value)
}

/**
 * Whether a transcript row is a scheduled-job (cron) report, and which rows
 * the "Show scheduled-job reports in chat" setting shows. Display only:
 * the rows stay in the transcript the ViewModel and the offline cache hold,
 * so toggling the setting back on brings them back. Only the `cron_job`
 * kind [app.conduit.android.proto.Parse] stamps on a cron job's prompt is
 * affected; every other kind (and kindless rows) always shows.
 */
object ChatCronReports {
    /** The display kind of a scheduled job's prompt row (see `Parse`). */
    const val DISPLAY_KIND = "cron_job"

    /** Whether [message] is a scheduled-job report row. */
    fun isCronReport(message: ChatMessage): Boolean = message.displayKind == DISPLAY_KIND

    /**
     * [messages] as the transcript shows them: unchanged when scheduled-job
     * reports are shown (the default), without the `cron_job` rows when
     * they are not. The one a search opened the chat at ([found]) always shows.
     */
    fun visibleMessages(messages: List<ChatMessage>, showCronReports: Boolean, found: String? = null): List<ChatMessage> =
        if (showCronReports) messages else messages.filterNot { isCronReport(it) && it.id != found }

    /**
     * The collapsed header's short label for a cron row: its first
     * non-empty line, with any leading markdown hashes stripped (the
     * remainder often opens with `## Your previous run's output`). A
     * line that is only hashes counts as empty, so the next non-empty
     * line wins. [fallback] (the localized "Cron job") is used when
     * [text] has no such line. The label is returned whole; the
     * composable ellipsizes it to one line at its own width.
     */
    fun headerLabel(text: String, fallback: String): String {
        for (rawLine in text.lineSequence()) {
            val cleaned = rawLine.trim().trimStart('#').trim()
            if (cleaned.isNotEmpty()) return cleaned
        }
        return fallback
    }
}

/** Every device-only chat setting at once, as the screens read it. */
data class ChatDeviceSettingsValues(
    val textSize: ChatTextSize = ChatTextSize.Default,
    val fontStyle: ChatFontStyle = ChatFontStyle.System,
    /** The Return key sends instead of starting a new line; off by default, as on iOS. */
    val returnKeySends: Boolean = false,
    /** Autocorrect and capitalise sentences after a full stop. */
    val autocorrect: Boolean = true,
    val collapseLongReplies: Boolean = false,
    val longReplyLines: Int = ChatLongReplies.DEFAULT_LINES,
    val attachmentLimitMegabytes: Int = ChatAttachmentLimitPolicy.DEFAULT_MEGABYTES,
    val stepSummary: ChatStepSummary = ChatStepSummary.Summary,
    /** Scheduled-job (cron) reports are shown in the transcript; on by default. */
    val cronReports: Boolean = true,
    val haptics: Boolean = true,
    val openReportsInFull: Boolean = false,
) {
    companion object {
        /**
         * What saved preferences mean: an unknown choice reads as its default,
         * and a line count or size outside its range is clamped.
         */
        fun read(
            textSize: String? = null,
            fontStyle: String? = null,
            returnKeySends: Boolean = false,
            autocorrect: Boolean = true,
            collapseLongReplies: Boolean = false,
            longReplyLines: Int? = null,
            attachmentLimitMegabytes: Int? = null,
            stepSummary: String? = null,
            cronReports: Boolean = true,
            haptics: Boolean = true,
            openReportsInFull: Boolean = false,
        ): ChatDeviceSettingsValues = ChatDeviceSettingsValues(
            textSize = ChatTextSize.fromStored(textSize),
            fontStyle = ChatFontStyle.fromStored(fontStyle),
            returnKeySends = returnKeySends,
            autocorrect = autocorrect,
            collapseLongReplies = collapseLongReplies,
            longReplyLines = ChatLongReplies.fromStored(longReplyLines),
            attachmentLimitMegabytes = ChatAttachmentLimitPolicy.fromStored(attachmentLimitMegabytes),
            stepSummary = ChatStepSummary.fromStored(stepSummary),
            cronReports = cronReports,
            haptics = haptics,
            openReportsInFull = openReportsInFull,
        )
    }
}

/**
 * The device-only chat settings, saved in `conduit_device` (the same
 * preferences as [ReplySpeedSetting]) and read by the chat transcript, the
 * composer and Settings › Chat the moment one moves.
 */
object ChatDeviceSettings {
    private const val PREFS_NAME = "conduit_device"

    private const val KEY_TEXT_SIZE = "conduit.chat.textSize"
    private const val KEY_FONT_STYLE = "conduit.chat.fontStyle"
    private const val KEY_RETURN_KEY_SENDS = "conduit.chat.returnKeySends"
    private const val KEY_AUTOCORRECT = "conduit.chat.autocorrect"
    private const val KEY_COLLAPSE_LONG_REPLIES = "conduit.chat.collapseLongReplies"
    private const val KEY_LONG_REPLY_LINES = "conduit.chat.longReplyLines"
    private const val KEY_ATTACHMENT_LIMIT = "conduit.chat.attachmentLimitMegabytes"
    private const val KEY_STEP_SUMMARY = "conduit.chat.stepSummary"
    private const val KEY_CRON_REPORTS = "conduit.chat.cronReports"
    private const val KEY_OPEN_REPORTS = "conduit.chat.cronReportsOpenInFull"
    private const val KEY_HAPTICS = "conduit.chat.haptics"

    private val _values = MutableStateFlow(ChatDeviceSettingsValues())

    /** Every setting at once; a screen collects this and reads what it needs. */
    val values: StateFlow<ChatDeviceSettingsValues> = _values.asStateFlow()

    /**
     * The chosen attachment limit in megabytes, for ChatViewModel's
     * `AttachmentSizeLimit.allows(size)` call when staging a file.
     */
    fun attachmentLimitMegabytes(): Int = _values.value.attachmentLimitMegabytes

    /** Read the saved choices once, when the app starts. */
    fun init(context: Context) {
        val prefs = prefs(context)
        _values.value = ChatDeviceSettingsValues.read(
            textSize = prefs.getString(KEY_TEXT_SIZE, null),
            fontStyle = prefs.getString(KEY_FONT_STYLE, null),
            returnKeySends = prefs.getBoolean(KEY_RETURN_KEY_SENDS, false),
            autocorrect = prefs.getBoolean(KEY_AUTOCORRECT, true),
            collapseLongReplies = prefs.getBoolean(KEY_COLLAPSE_LONG_REPLIES, false),
            longReplyLines = prefs.getInt(KEY_LONG_REPLY_LINES, ChatLongReplies.DEFAULT_LINES),
            attachmentLimitMegabytes = prefs.getInt(
                KEY_ATTACHMENT_LIMIT,
                ChatAttachmentLimitPolicy.DEFAULT_MEGABYTES,
            ),
            stepSummary = prefs.getString(KEY_STEP_SUMMARY, null),
            cronReports = prefs.getBoolean(KEY_CRON_REPORTS, true),
            openReportsInFull = prefs.getBoolean(KEY_OPEN_REPORTS, false),
            haptics = prefs.getBoolean(KEY_HAPTICS, true),
        )
    }

    /** Change one setting and keep it: `ChatDeviceSettings.update(context) { it.copy(...) }`. */
    fun update(
        context: Context,
        transform: (ChatDeviceSettingsValues) -> ChatDeviceSettingsValues,
    ) {
        val next = transform(_values.value)
        write(prefs(context).edit(), next)
        _values.value = next
    }

    private fun write(editor: SharedPreferences.Editor, values: ChatDeviceSettingsValues) {
        editor
            .putString(KEY_TEXT_SIZE, values.textSize.name)
            .putString(KEY_FONT_STYLE, values.fontStyle.name)
            .putBoolean(KEY_RETURN_KEY_SENDS, values.returnKeySends)
            .putBoolean(KEY_AUTOCORRECT, values.autocorrect)
            .putBoolean(KEY_COLLAPSE_LONG_REPLIES, values.collapseLongReplies)
            .putInt(KEY_LONG_REPLY_LINES, values.longReplyLines)
            .putInt(KEY_ATTACHMENT_LIMIT, values.attachmentLimitMegabytes)
            .putString(KEY_STEP_SUMMARY, values.stepSummary.name)
            .putBoolean(KEY_CRON_REPORTS, values.cronReports)
            .putBoolean(KEY_OPEN_REPORTS, values.openReportsInFull)
            .putBoolean(KEY_HAPTICS, values.haptics)
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
