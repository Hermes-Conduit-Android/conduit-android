package app.conduit.android.proto

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI

/** Private-input server→client request kinds (`tui_gateway/contracts/server_requests.py`). */
enum class InputPromptKind(val wireMethod: String) {
    Sudo("sudo"),
    Secret("secret"),
    VaultUnlock("vault.unlock_prompt"),
    VaultSaveLogin("vault.save_login"),
    VaultCode("vault.code");

    companion object {
        fun fromWire(method: String?): InputPromptKind? = entries.firstOrNull { it.wireMethod == method }
    }
}

enum class InputPromptStatus { Pending, Submitting, Submitted, Skipped, Expired, Error }

/**
 * Live-only private-input prompt (`sudo`, `secret`, `vault.*`). Never written to disk cache;
 * typed secrets stay in local Compose state and never enter this model.
 */
data class InputPromptActivity(
    val requestId: String,
    val sessionId: String,
    val kind: InputPromptKind,
    val command: String = "",
    val envVar: String = "",
    val prompt: String = "",
    val displayName: String = "",
    val origin: String = "",
    val site: String = "",
    val status: InputPromptStatus = InputPromptStatus.Pending,
    val error: String? = null,
    val profile: String = "",
) {
    val isAnswerable: Boolean
        get() = status == InputPromptStatus.Pending || status == InputPromptStatus.Error

    val title: String
        get() = when (kind) {
            InputPromptKind.Sudo -> tr("Hermes needs your sudo password")
            InputPromptKind.Secret -> prompt.ifEmpty { tr("Hermes needs a secret value") }
            InputPromptKind.VaultUnlock ->
                if (displayName.isEmpty()) tr("Unlock your password manager") else trf("Unlock %s", displayName)
            InputPromptKind.VaultSaveLogin -> trf("Save your %s login?", site)
            InputPromptKind.VaultCode ->
                if (site.isEmpty()) tr("Verification code") else trf("Verification code for %s", site)
        }

    companion object {
        fun fromServerRequest(requestId: String, method: String, params: JsonObject): InputPromptActivity? {
            val kind = InputPromptKind.fromWire(method) ?: return null
            val id = requestId.trim()
            val sessionId = text(params, "session_id")
            if (id.isEmpty() || sessionId.isEmpty()) return null
            val base = InputPromptActivity(id, sessionId, kind)
            return when (kind) {
                InputPromptKind.Sudo -> base.copy(command = text(params, "command"))
                InputPromptKind.Secret -> base.copy(envVar = text(params, "env_var"), prompt = text(params, "prompt"))
                InputPromptKind.VaultUnlock ->
                    base.copy(displayName = text(params, "display_name").ifEmpty { text(params, "backend") })
                InputPromptKind.VaultSaveLogin -> {
                    val origin = text(params, "origin").ifEmpty { return null }
                    // Derive site from origin's own host so the payload can never spoof another site.
                    val host = runCatching { URI(origin).host?.trim()?.ifEmpty { null } }.getOrNull()
                    base.copy(origin = origin, site = host ?: origin)
                }
                InputPromptKind.VaultCode -> base.copy(site = text(params, "site"))
            }
        }

        fun pendingFromOpenRequests(openRequests: JsonElement?): List<InputPromptActivity> =
            (openRequests as? JsonArray).orEmpty().mapNotNull { entry ->
                val obj = entry as? JsonObject ?: return@mapNotNull null
                fromServerRequest(text(obj, "id"), text(obj, "method"), obj["params"] as? JsonObject ?: JsonObject(emptyMap()))
            }

        /** Encodes `vault.save_login` as JSON; trims identifier, keeps password spaces untrimmed. */
        fun loginAnswer(identifier: String, password: String): String? {
            val id = identifier.trim()
            if (id.isEmpty() || password.isBlank()) return null
            return buildJsonObject {
                put("identifier", id)
                put("password", password)
            }.toString()
        }

        fun codeAnswer(typed: String): String = typed.filter { !it.isWhitespace() && it != '-' }

        fun withdrawnNotice(reason: String?): String = when (reason) {
            "timeout" -> tr("This request is no longer active — Hermes stopped waiting and continued.")
            "resolved" -> tr("This request was answered elsewhere.")
            else -> tr("This request is no longer active.")
        }

        private fun text(obj: JsonObject, key: String): String =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim().orEmpty()
    }
}
