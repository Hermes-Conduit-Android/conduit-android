package app.conduit.android.voice.live

import app.conduit.android.data.DiagLog

/**
 * Privacy-safe live-voice steps for Settings > Diagnostics. Steps carry
 * outcomes and counts only: never transcripts, audio, SDP bodies or keys.
 * [DiagLog] adds its own redaction and exposes the entries through the
 * shareable, savable diagnostics snapshot.
 */
object LiveVoiceLog {
    private const val TAG = "live"
    private val SDP_LINE = Regex("""^(?:v|o|s|i|u|e|p|c|b|t|r|z|k|a|m)=""")
    private val WHITESPACE = Regex("""\s+""")

    fun event(provider: String, message: String) {
        DiagLog.record(TAG, "$provider ${sanitize(message)}")
    }

    internal fun sanitize(message: String): String {
        val lines = message.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val scrubbed = lines.joinToString(" ") { line ->
            val trimmed = line.trim()
            if (trimmed.contains("v=0") || SDP_LINE.containsMatchIn(trimmed)) "[redacted sdp]" else trimmed
        }
        return WHITESPACE.replace(scrubbed, " ").trim().take(300)
    }
}
