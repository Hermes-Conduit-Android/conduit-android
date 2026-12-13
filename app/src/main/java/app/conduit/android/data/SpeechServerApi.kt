package app.conduit.android.data

import app.conduit.android.location.SealedHostClient
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.live.GeminiLiveTokenClient
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * The user's own speech server (Hugging Face speech-to-speech, or any server speaking the OpenAI
 * Realtime WebSocket protocol) as the notifier plugin reads it, ported from iOS
 * `SpeechServerStatus` (`Conduit/Voice/SpeechServerTranscription.swift`). The settings live in the
 * profile's Hermes config (`voice.speech_server`), which the host reads when it relays Conduit's
 * audio: they are saved to the host, never kept on this phone.
 *
 * Not ported: the model, voice and transcription-model names (`model`, `voice`,
 * `transcription_model`, `namesItsModel`) and `readFailed` (the screen says a failed read itself).
 *
 * @property configured the address and key are set.
 * @property available the host can reach the server with them.
 * @property url the WebSocket address the host dials, normalized.
 * @property hasKey a key is set.
 * @property driveTurns Hermes answers on this server: the plugin runs every turn. Null from a plugin
 * before the setting.
 * @property ownModel the server's own model answers Live > Local calls. Null from a plugin before it.
 * @property reason why it can't be used, when it can't.
 * @property pluginMissing the plugin isn't on the host (or the profile turned it off, with [reason]).
 */
data class SpeechServerStatus(
    val configured: Boolean,
    val available: Boolean,
    val url: String?,
    val hasKey: Boolean,
    val driveTurns: Boolean?,
    val ownModel: Boolean?,
    val reason: String?,
    val pluginMissing: Boolean,
) {
    companion object {
        /** iOS `SpeechServerStatus.pluginMissingReason`, verbatim. */
        val pluginMissingReason: String
            get() = tr("Update the Conduit plugin on your Hermes host to use your own speech server.")

        /** The plugin isn't on the host (iOS `SpeechServerStatus.pluginMissing`). */
        fun pluginMissing(): SpeechServerStatus = SpeechServerStatus(
            configured = false,
            available = false,
            url = null,
            hasKey = false,
            driveTurns = null,
            ownModel = null,
            reason = pluginMissingReason,
            pluginMissing = true,
        )

        /** The profile turned the plugin off; [remedy] says how to turn it on. */
        fun pluginOff(remedy: String): SpeechServerStatus = pluginMissing().copy(reason = remedy)

        /** The plugin's answer, as iOS `SpeechServerStatus(response:)`. */
        fun parse(response: JsonObject): SpeechServerStatus = SpeechServerStatus(
            configured = response.bool("configured") ?: false,
            available = response.bool("available") ?: false,
            url = response.str("url")?.takeIf { it.isNotEmpty() },
            hasKey = response.bool("has_key") ?: false,
            driveTurns = response.bool("drive_turns"),
            ownModel = response.bool("own_model"),
            reason = (response.str("reason") ?: response.str("detail"))?.takeIf { it.isNotEmpty() },
            pluginMissing = false,
        )
    }
}

/**
 * What the Hermes host found when it dialled the speech server (iOS `SpeechServerTestResult`, minus
 * the server's model name). [answersAlone] says the server answered by itself, which is the kind of
 * server the "Hermes answers" switch is for.
 */
data class SpeechServerTestResult(
    val connected: Boolean,
    val latencyMilliseconds: Int?,
    val reason: String?,
    val answersAlone: Boolean?,
) {
    /** What the screen says under Test connection (iOS `SpeechServerTestResult.message`). */
    val message: String
        get() = when {
            connected && latencyMilliseconds != null -> trf("Connected. Your speech server answered in %s ms.", latencyMilliseconds)
            connected -> tr("Connected to your speech server.")
            else -> reason ?: tr("Could not reach your speech server.")
        }

    companion object {
        /** The host's answer (iOS `SpeechServerTestResult(response:)`), `abilities.answers_alone` included. */
        fun parse(response: JsonObject): SpeechServerTestResult {
            val abilities = response["abilities"] as? JsonObject
            return SpeechServerTestResult(
                connected = response.bool("connected") ?: false,
                latencyMilliseconds = (response["latency_ms"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toInt(),
                reason = (response.str("reason") ?: response.str("detail"))?.takeIf { it.isNotEmpty() },
                answersAlone = abilities?.bool("answers_alone"),
            )
        }
    }
}

/**
 * The notifier plugin's speech-server routes on the dashboard, ported from iOS
 * `HermesVoiceConfigurationService`'s `speechServerStatus()`, `testSpeechServer()` and
 * `save(value:for:)` (`Conduit/Voice/HermesVoiceConfigurationService.swift`).
 *
 * [saveConfig] writes one `voice.speech_server.*` key to the profile's Hermes config
 * (`Connection.setProfileSetting`), because the host relay is what dials the server: a value kept on
 * this phone would never reach it.
 */
class SpeechServerApi(
    private val request: DashboardRequest,
    private val profile: () -> String,
    private val saveConfig: suspend (String, ProfileSettingValue) -> Boolean,
) {
    /** `GET /speech-server/status`: the profile's speech server as the plugin reads it. */
    suspend fun status(): SpeechServerStatus {
        val response = try {
            request.request("GET", STATUS_PATH, profile(), emptyList(), null)
        } catch (e: DashboardHttpException) {
            val remedy = SealedHostClient.pluginOffRemedy(e.detail)
            if (remedy != null) return SpeechServerStatus.pluginOff(remedy)
            if (GeminiLiveTokenClient.isMissingRoute(e)) return SpeechServerStatus.pluginMissing()
            throw e
        }
        return SpeechServerStatus.parse(response)
    }

    /** `POST /speech-server/test`: the host dials the server and reports what it heard. */
    suspend fun test(): SpeechServerTestResult = try {
        SpeechServerTestResult.parse(request.request("POST", TEST_PATH, profile(), emptyList(), JsonObject(emptyMap())))
    } catch (e: CancellationException) {
        throw e
    } catch (e: DashboardHttpException) {
        val reason = if (GeminiLiveTokenClient.isMissingRoute(e)) {
            SealedHostClient.pluginOffRemedy(e.detail) ?: SpeechServerStatus.pluginMissingReason
        } else {
            e.userMessage
        }
        SpeechServerTestResult(connected = false, latencyMilliseconds = null, reason = reason, answersAlone = null)
    } catch (e: Exception) {
        SpeechServerTestResult(connected = false, latencyMilliseconds = null, reason = dashboardErrorMessage(e), answersAlone = null)
    }

    /** The server's address; the host normalizes it (http becomes ws, a bare host gets the path). */
    suspend fun saveUrl(url: String): Boolean = saveConfig(URL_KEY, ProfileSettingValue.Text(url.trim()))

    /** The server's key. An empty one removes it: the plugin reads "" as unset. */
    suspend fun saveKey(key: String): Boolean = saveConfig(API_KEY_KEY, ProfileSettingValue.Text(key))

    /** Whether Hermes answers on this server (the plugin runs every turn). */
    suspend fun saveDrivesTurns(on: Boolean): Boolean = saveConfig(DRIVE_TURNS_KEY, ProfileSettingValue.Bool(on))

    companion object {
        const val STATUS_PATH = "/api/plugins/conduit_push/speech-server/status"
        const val TEST_PATH = "/api/plugins/conduit_push/speech-server/test"

        /** The profile's Hermes config keys the plugin reads (iOS `SpeechServerSettingsView.urlKey`/`apiKeyKey`). */
        const val URL_KEY = "voice.speech_server.url"
        const val API_KEY_KEY = "voice.speech_server.api_key"
        const val DRIVE_TURNS_KEY = "voice.speech_server.drive_turns"
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
