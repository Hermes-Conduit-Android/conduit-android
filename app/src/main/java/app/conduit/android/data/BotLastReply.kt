package app.conduit.android.data

import app.conduit.android.proto.Parse
import app.conduit.android.proto.Role
import kotlinx.serialization.json.JsonArray

/** What a bot last said in its Bot Chat, as plain words, and when. */
data class BotLastReply(val text: String, val at: Double?) {
    companion object {
        /**
         * The newest assistant row with words in it. Each row is parsed alone, so a turn that
         * used tools previews its answer and not the words it started with. Scheduled reports
         * and other notes parse as system rows, so they are never taken for a reply.
         */
        fun newestIn(rows: JsonArray): BotLastReply? = rows.asReversed().firstNotNullOfOrNull { row ->
            val message = Parse.transcript(JsonArray(listOf(row))).firstOrNull { it.role == Role.Assistant }
                ?: return@firstNotNullOfOrNull null
            SessionSubtitle.snippet(MarkdownPlainText.forSpeech(message.text))?.let { BotLastReply(it, message.timestamp) }
        }
    }
}
