package app.conduit.android.data

import app.conduit.android.launch.ConduitSessionLink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/**
 * A Bot Chat's work tool call, as its transcript card shows it ("Started
 * W3: Login bug", "Asked Nahida", "Told Nahida"). A model behind Tool Search
 * calls these tools through `tool_call`, which names the tool and its arguments.
 *
 * Mirrors iOS `BotWorkCall` (`Conduit/Services/BotWorkstreams.swift`).
 */
data class BotWorkCall(
    val tool: Tool,
    /** The work's ref, from the answer or the arguments ("W3"). */
    val ref: String?,
    val title: String?,
    /** The other bot of an ask or tell. */
    val otherBot: String?,
    /** What was sent or asked. */
    val text: String?,
    /** The workstream's chat, from the answer's link. */
    val sessionId: String?,
    /** The bot's profile the link names. */
    val profile: String?,
    /** False when the answer says nothing was done. */
    val succeeded: Boolean,
    /** A `work_propose` call that records the user's answer, not a question. */
    val answered: Boolean = false,
) {
    enum class Tool(val rawValue: String) {
        Start("work_start"),
        Send("work_send"),
        Stop("work_stop"),
        Read("work_read"),
        Close("work_close"),
        List("work_list"),
        Ask("work_ask"),
        Reply("work_reply"),
        Tell("work_tell"),
        Note("work_note"),
        Progress("work_progress"),
        Propose("work_propose"),
        ;

        companion object {
            fun fromRawValue(value: String): Tool? = entries.firstOrNull { it.rawValue == value }
        }
    }

    /** The card's title, or null to keep the step's own words. */
    fun title(running: Boolean): String? {
        val ref = this.ref.orEmpty()
        if (running) {
            return when (tool) {
                Tool.Start -> tr("Starting work…")
                Tool.Ask -> otherBot?.let { trf("Asking %s…", it) }
                else -> null
            }
        }
        if (!succeeded) return null
        return when (tool) {
            Tool.Start -> {
                if (ref.isEmpty()) return null
                val named = title?.let { "$ref: $it" } ?: ref
                trf("Started %s", named)
            }
            Tool.Send -> if (ref.isEmpty()) null else trf("Sent to %s", ref)
            Tool.Stop -> if (ref.isEmpty()) null else trf("Stopped %s", ref)
            Tool.Read -> if (ref.isEmpty()) null else trf("Read %s", ref)
            Tool.Close -> if (ref.isEmpty()) null else trf("Closed %s", ref)
            Tool.Ask -> otherBot?.let { trf("Asked %s", it) }
            Tool.Reply -> if (ref.isEmpty()) null else trf("Answered %s", ref)
            Tool.Tell -> otherBot?.let { trf("Told %s", it) }
            Tool.Propose -> if (answered) tr("Kept your answer") else tr("Asked you")
            Tool.List, Tool.Note, Tool.Progress -> null
        }
    }

    companion object {
        const val SCAN_LIMIT = 64 * 1024
        private const val SESSION_PREFIX = "conduit://session/"
        private const val URL_DELIMITERS = ")]> \t\r\n\"'"
        private val INSTRUCTION_KEYS = listOf("text", "instructions", "goal", "task")
        private val WRAPPER_KEYS = listOf("result", "output", "content")

        fun parse(toolName: String, input: String?, output: String?): BotWorkCall? {
            var name = toolName.trim().lowercase(Locale.ROOT)
            if (name != "tool_call" && Tool.fromRawValue(name) == null) return null
            if (!withinScanLimit(input) || !withinScanLimit(output)) return null

            var arguments = input?.let(::jsonObject) ?: JsonObject(emptyMap())
            if (name == "tool_call") {
                val inner = arguments.stringValue("name") ?: return null
                name = inner.trim().lowercase(Locale.ROOT)
                val nested = arguments["arguments"]
                arguments = when {
                    nested is JsonObject -> nested
                    nested is JsonPrimitive && nested.isString -> jsonObject(nested.content) ?: JsonObject(emptyMap())
                    else -> JsonObject(emptyMap())
                }
            }
            val tool = Tool.fromRawValue(name) ?: return null
            val answer = output?.let(::answerObject) ?: JsonObject(emptyMap())

            val instructions = INSTRUCTION_KEYS.firstNotNullOfOrNull { trimmedText(it, arguments) }
            val link = trimmedText("link", answer)
            val parsedLink = link?.let(::parseSessionLink)
            val ok = (answer["ok"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

            return BotWorkCall(
                tool = tool,
                ref = trimmedText("ref", answer) ?: trimmedText("ref", arguments)?.uppercase(Locale.ROOT),
                title = trimmedText("title", answer) ?: trimmedText("title", arguments),
                otherBot = trimmedText("bot", answer) ?: trimmedText("bot", arguments),
                text = instructions,
                sessionId = parsedLink?.sessionId,
                profile = parsedLink?.profile,
                // An answer that can't be read keeps the step's own words.
                succeeded = ok ?: answer.isNotEmpty(),
                answered = tool == Tool.Propose && trimmedText("answer", arguments) != null,
            )
        }

        /**
         * Extracts a `conduit://session/...` URL embedded in [link] and validates it strictly
         * through [ConduitSessionLink.parse] so malformed/unsafe tokens cannot reach navigation.
         */
        private fun parseSessionLink(link: String): ConduitSessionLink? {
            val start = link.indexOf(SESSION_PREFIX, ignoreCase = true)
            if (start < 0) return null
            val rawUrl = link.substring(start).takeWhile { it !in URL_DELIMITERS }
            return ConduitSessionLink.parse(rawUrl)
        }

        /** The validated stored id in a `conduit://session/<id>` link the tools answer with. */
        fun sessionIdInLink(link: String): String? = parseSessionLink(link)?.sessionId

        /** The validated `profile` query parameter a `conduit://session/` link names. */
        fun profileInLink(link: String): String? = parseSessionLink(link)?.profile

        private fun withinScanLimit(text: String?): Boolean {
            if (text == null) return true
            if (text.length > SCAN_LIMIT) return false
            return text.toByteArray(Charsets.UTF_8).size <= SCAN_LIMIT
        }

        private fun jsonObject(text: String): JsonObject? =
            runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

        /** The tool's answer: its JSON, or a bridge's answer wrapping it. */
        private fun answerObject(text: String): JsonObject? {
            val obj = jsonObject(text) ?: return null
            if (!obj.containsKey("ref") && !obj.containsKey("ok")) {
                for (key in WRAPPER_KEYS) {
                    val inner = obj[key]
                    if (inner is JsonObject) return inner
                    // A bridge's plain-text answer ("W3 is not running") says
                    // nothing was done for sure: the step keeps its own words.
                    if (inner is JsonPrimitive && inner.isString) return jsonObject(inner.content)
                }
            }
            return obj
        }

        private fun JsonObject.stringValue(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        private fun trimmedText(key: String, obj: JsonObject): String? =
            obj.stringValue(key)?.trim()?.takeIf { it.isNotEmpty() }
    }
}
