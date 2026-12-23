package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Hermes' Tool Search runs deferred tools (every `conduit_*` one among them)
 * through a `tool_call` wrapper. Live events name the real tool, but a resumed
 * history row names the wrapper, so its cards and icons need it unwrapped.
 * Port of iOS `ToolSearchBridge` (`Conduit/Models/ToolSearchBridge.swift`).
 */
object ToolSearchBridge {
    private val BRIDGE_NAMES = setOf("tool_call", "tool_search", "tool_describe")

    /**
     * [step] as the one tool its envelope runs: `{"calls": [{name, arguments}]}`
     * or the legacy `{name, arguments}`, either level possibly a JSON string.
     * A batch, a connector call (Hermes runs those as a batch) or an envelope
     * Hermes refuses keeps the wrapper.
     */
    fun unwrapped(step: ToolStep): ToolStep {
        if (!step.name.trim().equals("tool_call", ignoreCase = true)) return step
        val envelope = decoded(JsonPrimitive(step.input)) as? JsonObject ?: return step
        val calls = decoded(envelope["calls"].takeUnless { it is JsonNull } ?: envelope)
        val call = (if (calls is JsonArray) calls.singleOrNull() else calls) as? JsonObject ?: return step

        val name = (call["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val key = name.lowercase()
        if (key.isEmpty() || key in BRIDGE_NAMES || key.startsWith("connectors__")) return step

        val input = Parse.firstDisplay(call["arguments"])
        if (input != null && decoded(JsonPrimitive(input)) !is JsonObject) return step
        return step.copy(name = name, input = input)
    }

    /** A string holding JSON, decoded once; any other value as it is. */
    private fun decoded(value: JsonElement): JsonElement? =
        if (value is JsonPrimitive) runCatching { Json.parseToJsonElement(value.content) }.getOrNull() else value
}
