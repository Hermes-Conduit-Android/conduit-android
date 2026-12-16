package app.conduit.android.proto

import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Tone of a Hermes in-chat notice (`notification.show`). */
enum class NoticeLevel(val wire: String) {
    Info("info"), Warn("warn"), Error("error"), Success("success");

    companion object {
        fun fromWire(raw: String?): NoticeLevel =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: Info
    }
}

/** A Hermes in-chat notice (`notification.show`), kept locally per chat. */
data class HermesNotice(
    val key: String?,
    val id: String?,
    val text: String,
    val level: NoticeLevel,
    val detail: String?,
) {
    val displayKind: String get() = DISPLAY_KIND_PREFIX + level.wire

    /** Row id in [chatId]: keyed notices share one row per key and chat. */
    fun rowId(chatId: String): String =
        key?.let { rowId(it, chatId) } ?: "slash-notice-${id ?: UUID.randomUUID()}"

    companion object {
        const val DISPLAY_KIND_PREFIX = "conduit.notice."
        private val MARKS = setOf(0x2022, 0x26A0, 0x2713, 0x2715, 0x2717, 0x2139, 0x2714, 0x274C)

        fun parsePayload(payload: JsonObject): HermesNotice? {
            val text = payload.trimmed("text") ?: return null
            return HermesNotice(
                key = payload.trimmed("key"),
                id = payload.trimmed("id"),
                text = text,
                level = NoticeLevel.fromWire(payload.trimmed("level")),
                detail = payload.trimmed("detail"),
            )
        }

        fun rowId(key: String, chatId: String): String = "slash-notice-$chatId-$key"

        fun levelFromDisplayKind(displayKind: String?): NoticeLevel? =
            displayKind?.takeIf { it.startsWith(DISPLAY_KIND_PREFIX) }
                ?.let { NoticeLevel.fromWire(it.removePrefix(DISPLAY_KIND_PREFIX)) }

        /** Strips a leading Hermes mark (plus any variation selector) replaced by the row's icon. */
        fun shownText(text: String): String {
            val cps = text.codePoints().toArray()
            if (cps.isEmpty() || cps[0] !in MARKS) return text
            var i = 1
            while (i < cps.size && cps[i].let { it in 0xFE00..0xFE0F || it in 0xE0100..0xE01EF || it in 0x180B..0x180D }) i++
            return String(cps, i, cps.size - i).trim { it.isWhitespace() }.ifEmpty { text }
        }

        private fun JsonObject.trimmed(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim { it.isWhitespace() }?.ifEmpty { null }
    }
}
