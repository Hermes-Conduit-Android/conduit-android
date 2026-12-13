package app.conduit.android.voice.live

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.location.SealedHostClient
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.json.JSONObject

/** A Local Live status or key request that can't be used, with the words to show (iOS `LocalLiveClientError`). */
class LocalLiveClientException(message: String) : Exception(message)

/**
 * Local Live's host routes: whether the profile's speech server can run a call, and a new key for it.
 * Ported from iOS `LocalLiveClient` (`Conduit/Voice/LocalLive/LocalLiveClient.swift`), status and key
 * only.
 *
 * The call's socket is not opened here: [app.conduit.android.ConduitApp.openLocalLiveRelay] opens the
 * host's relay with the same signed socket (and dashboard ticket) Grok Live's does, so no ticket is
 * minted by hand.
 */
class LocalLiveClient(
    private val request: DashboardRequest,
    private val profile: () -> String,
    /** The dashboard address, for the model address the status shows. */
    private val dashboardBaseURL: () -> String? = { null },
) {
    /** `GET /local-live/status`: the speech server and what Local Live needs from it. */
    suspend fun status(): LocalLiveStatus {
        val response = try {
            withTimeout(STATUS_TIMEOUT_MS) {
                request.request("GET", LocalLiveProtocol.STATUS_PATH, profile(), emptyList(), null)
            }
        } catch (e: DashboardHttpException) {
            val remedy = SealedHostClient.pluginOffRemedy(e.detail)
            if (remedy != null) return LocalLiveStatus.pluginOff(remedy)
            if (GeminiLiveTokenClient.isMissingRoute(e)) return LocalLiveStatus.pluginMissing()
            throw e
        }
        // The protocol reads org.json; the dashboard answers in kotlinx.serialization's JSON.
        return LocalLiveStatus.fromResponse(JSONObject(response.toString()), dashboardBaseURL())
    }

    /**
     * `POST /local-live/key`: a new key for the server (the old one stops working at once), as
     * `SpeechServerSpeechStream.keyPath` gives it on iOS.
     */
    suspend fun rotateKey(): String {
        val response = try {
            withTimeout(KEY_TIMEOUT_MS) {
                request.request("POST", KEY_PATH, profile(), emptyList(), JsonObject(emptyMap()))
            }
        } catch (e: DashboardHttpException) {
            throw LocalLiveClientException(trf("Could not make a new key: %s", dashboardErrorMessage(e)))
        }
        val key = (response["api_key"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        return key ?: throw LocalLiveClientException(tr("Your Hermes host didn't send a key."))
    }

    companion object {
        /** The plugin's key route (iOS `SpeechServerSpeechStream.keyPath`). */
        const val KEY_PATH = "/api/plugins/conduit_push/local-live/key"
        const val STATUS_TIMEOUT_MS = 30_000L
        const val KEY_TIMEOUT_MS = 30_000L
    }
}
