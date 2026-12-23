package app.conduit.android.push

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.CustomHeadersInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The push relay's HTTP API, the Android port of the relay calls in iOS
 * `PushNotificationService` (`relay/src/server.mjs`).
 *
 * The relay issues this phone a credential the first time it registers; every
 * later call carries it as a bearer token. [companion.AllowsCredentialTransport]
 * refuses to hand that credential to a transport it could be read on (iOS
 * `RelayTransportPolicy`).
 */
class RelayClient(
    sharedClient: OkHttpClient,
    private val tokenChallenges: TokenProofChallenges = TokenProofChallenges(),
    private val tokenProofTimeoutMs: Long = TOKEN_PROOF_TIMEOUT_MS,
) {

    /**
     * The app's shared client has no read timeout (it serves the websocket), so
     * relay calls get their own, and never follow a redirect from HTTPS to
     * cleartext, where the bearer credential would be readable. The extra
     * headers are for a dashboard's proxy and stay off them, as on iOS.
     */
    internal val client: OkHttpClient = sharedClient.newBuilder()
        .apply { interceptors().removeAll { it is CustomHeadersInterceptor } }
        .connectTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    /** What `POST /v1/installations` answered: this phone's relay identity. */
    data class Registration(val installationId: String, val credential: String, val relayUrl: String?)

    /** A one-time code the host claims (`POST …/pairings`). */
    data class PairingCode(val code: String, val expiresAt: String?)

    /**
     * Registers this phone at [relayUrl] and takes the credential the relay
     * issues. A relay that requires token proof (the default) first refuses
     * with `token_proof_required`; that is answered by fetching a challenge
     * nonce pushed to this phone ([awaitTokenProof]) and registering again
     * with it as `token_proof`. A relay in `optional` mode simply accepts the
     * first attempt, as before proof existed.
     *
     * A relay refuses to run without TLS, and this refuses to register
     * anywhere a credential couldn't be used.
     *
     * @throws PushException when the relay refuses, the proof push never
     *   arrives, or the relay can't be reached.
     */
    suspend fun register(
        relayUrl: String,
        deviceToken: String,
        preferences: NotificationPreferences,
    ): Registration {
        fun body(proof: String?) = buildJsonObject {
            put("bundle_id", BUNDLE_ID)
            put("device_token", deviceToken)
            put("environment", "production")
            put("preferences", preferences.toJson())
            proof?.let { put("token_proof", it) }
        }
        var answer = request("POST", relayUrl, "/v1/installations", bearer = null, body = body(null))
        if (isTokenProofRequired(answer)) {
            val proof = awaitTokenProof(relayUrl, deviceToken)
            answer = request("POST", relayUrl, "/v1/installations", bearer = null, body = body(proof))
        }
        val accepted = requireSuccess(answer)
        val installation = accepted["installation"] as? JsonObject ?: throw malformedAnswer()
        val installationId = installation.string("id") ?: throw malformedAnswer()
        val credential = accepted.string("credential") ?: throw malformedAnswer()
        return Registration(
            installationId = installationId,
            credential = credential,
            relayUrl = accepted.string("relay_url"),
        )
    }

    /**
     * Tells the relay a new token or new preferences for this registration
     * (`PUT /v1/installations/{id}`).
     *
     * @return false when the relay answered 401: it no longer knows this
     *   installation (iOS `relayForgetRegistration`), so the registration
     *   must be made again rather than updated.
     */
    suspend fun update(
        relayUrl: String,
        installationId: String,
        credential: String,
        deviceToken: String,
        preferences: NotificationPreferences,
    ): Boolean {
        fun body(proof: String?) = buildJsonObject {
            put("device_token", deviceToken)
            put("preferences", preferences.toJson())
            proof?.let { put("token_proof", it) }
        }
        var answer = request("PUT", relayUrl, "/v1/installations/$installationId", bearer = credential, body = body(null))
        if (answer.status == 401) return false
        // Moving to a new device token takes the same proof as registering it
        // (server `proveDeviceToken`); keeping the token needs none, and the
        // relay only asks when the token actually changed.
        if (isTokenProofRequired(answer)) {
            val proof = awaitTokenProof(relayUrl, deviceToken)
            answer = request("PUT", relayUrl, "/v1/installations/$installationId", bearer = credential, body = body(proof))
            if (answer.status == 401) return false
        }
        requireSuccess(answer)
        return true
    }

    /**
     * A nonce the relay pushed to this phone for a registration waiting on it
     * ([ConduitMessagingService] routes challenge pushes here, via
     * [PushService.onTokenChallenge]).
     *
     * @return true when a registration was waiting and took the nonce.
     */
    fun onTokenChallenge(nonce: String): Boolean = tokenChallenges.deliver(nonce)

    /** Whether [answer] is the relay asking this phone to prove it holds its token. */
    private fun isTokenProofRequired(answer: Answer): Boolean =
        answer.status == 403 && answer.body?.string("error") == "token_proof_required"

    /**
     * Asks the relay for a challenge for [deviceToken] (`POST
     * /v1/token-challenges`, answered 202 once the nonce is pushed) and waits
     * for the nonce to arrive by FCM. The proof sent back is the nonce itself.
     *
     * @throws PushException when the relay refuses the challenge, or the
     *   pushed nonce doesn't arrive within [tokenProofTimeoutMs].
     */
    private suspend fun awaitTokenProof(
        relayUrl: String,
        tokenOrEndpoint: String,
        isUnifiedPush: Boolean = false,
        webPushKeys: WebPushPublicKeys? = null,
    ): String {
        // Begin waiting before asking, so a nonce pushed ahead of the 202
        // answer still lands in the slot.
        val waiting = tokenChallenges.begin()
        try {
            val asked = request(
                "POST",
                relayUrl,
                "/v1/token-challenges",
                bearer = null,
                body = buildJsonObject {
                    put("bundle_id", BUNDLE_ID)
                    put("environment", "production")
                    if (isUnifiedPush) {
                        put("platform", "unifiedpush")
                        put("endpoint", tokenOrEndpoint)
                        webPushKeys?.let { put("webpush_keys", it.toJson()) }
                    } else {
                        put("device_token", tokenOrEndpoint)
                    }
                },
            )
            requireSuccess(asked)
            return withTimeoutOrNull(tokenProofTimeoutMs) { waiting.await() }
                ?: throw PushException(tr(TOKEN_PROOF_TIMEOUT_MESSAGE))
        } finally {
            tokenChallenges.clear(waiting)
        }
    }

    /** Removes this phone's registration (`DELETE /v1/installations/{id}`). */
    suspend fun delete(relayUrl: String, installationId: String, credential: String) {
        val answer = request("DELETE", relayUrl, "/v1/installations/$installationId", bearer = credential, body = null)
        // A relay that already forgot the installation (401) or never had it
        // (404 for a registration it pruned) has nothing left to remove.
        if (answer.status == 401 || answer.status == 404) return
        requireSuccess(answer)
    }

    /**
     * Registers a UnifiedPush [endpoint] at [relayUrl] (`POST /v1/installations`
     * with `platform: "unifiedpush"`), answering `token_proof_required` via
     * [awaitTokenProof] just like FCM registrations.
     */
    suspend fun registerEndpoint(
        relayUrl: String,
        endpoint: String,
        preferences: NotificationPreferences,
        webPushKeys: WebPushPublicKeys? = null,
    ): Registration {
        fun body(proof: String?) = buildJsonObject {
            put("bundle_id", BUNDLE_ID)
            put("platform", "unifiedpush")
            put("endpoint", endpoint)
            put("environment", "production")
            put("preferences", preferences.toJson())
            webPushKeys?.let { put("webpush_keys", it.toJson()) }
            proof?.let { put("token_proof", it) }
        }
        var answer = request("POST", relayUrl, "/v1/installations", bearer = null, body = body(null))
        if (isTokenProofRequired(answer)) {
            val proof = awaitTokenProof(relayUrl, endpoint, isUnifiedPush = true, webPushKeys = webPushKeys)
            answer = request("POST", relayUrl, "/v1/installations", bearer = null, body = body(proof))
        }
        val accepted = requireSuccess(answer)
        val installation = accepted["installation"] as? JsonObject ?: throw malformedAnswer()
        val installationId = installation.string("id") ?: throw malformedAnswer()
        val credential = accepted.string("credential") ?: throw malformedAnswer()
        return Registration(
            installationId = installationId,
            credential = credential,
            relayUrl = accepted.string("relay_url"),
        )
    }

    /**
     * Updates a UnifiedPush registration's [endpoint] or [preferences]
     * (`PUT /v1/installations/{id}`), answering `token_proof_required` when
     * moving to a new endpoint. Returns false on 401 so the caller can register afresh.
     */
    suspend fun updateEndpoint(
        relayUrl: String,
        installationId: String,
        credential: String,
        endpoint: String,
        preferences: NotificationPreferences,
        webPushKeys: WebPushPublicKeys? = null,
    ): Boolean {
        fun body(proof: String?) = buildJsonObject {
            put("platform", "unifiedpush")
            put("endpoint", endpoint)
            put("preferences", preferences.toJson())
            webPushKeys?.let { put("webpush_keys", it.toJson()) }
            proof?.let { put("token_proof", it) }
        }
        var answer = request("PUT", relayUrl, "/v1/installations/$installationId", bearer = credential, body = body(null))
        if (answer.status == 401) return false
        if (isTokenProofRequired(answer)) {
            val proof = awaitTokenProof(relayUrl, endpoint, isUnifiedPush = true, webPushKeys = webPushKeys)
            answer = request("PUT", relayUrl, "/v1/installations/$installationId", bearer = credential, body = body(proof))
            if (answer.status == 401) return false
        }
        requireSuccess(answer)
        return true
    }

    /** Removes a single paired gateway from this installation on the relay (`DELETE /v1/installations/{id}/gateways/{gatewayId}`). */
    suspend fun deleteGateway(
        relayUrl: String,
        installationId: String,
        credential: String,
        gatewayId: String,
    ) {
        val answer = request(
            "DELETE",
            relayUrl,
            "/v1/installations/$installationId/gateways/$gatewayId",
            bearer = credential,
            body = null,
        )
        if (answer.status == 401 || answer.status == 404) return
        requireSuccess(answer)
    }

    /**
     * A new one-time pairing code, bound to the saved dashboard this phone
     * names (`POST /v1/installations/{id}/pairings`, relay #148).
     */
    suspend fun createPairing(
        relayUrl: String,
        installationId: String,
        credential: String,
        dashboardId: String,
    ): PairingCode {
        val answer = requireSuccess(
            request(
                "POST",
                relayUrl,
                "/v1/installations/$installationId/pairings",
                bearer = credential,
                body = buildJsonObject { put("dashboard_id", dashboardId) },
            ),
        )
        val code = answer.string("pairing_code") ?: throw malformedAnswer()
        return PairingCode(code = code, expiresAt = answer.string("expires_at"))
    }

    /** The relay's status and parsed answer, so a caller can read a refusal's code. */
    class Answer(val status: Int, val body: JsonObject?)

    private suspend fun request(
        method: String,
        relayUrl: String,
        path: String,
        bearer: String?,
        body: JsonObject?,
    ): Answer = withContext(Dispatchers.IO) {
        val base = relayUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?: throw PushException(tr("The push relay's address isn't a URL Conduit can use."))
        if (!allowsCredentialTransport(base)) {
            throw PushException(tr("The push relay must use HTTPS (or this phone's own loopback address)."))
        }
        val url = base.newBuilder().addPathSegments(path.trim('/')).build()
        val builder = Request.Builder().url(url)
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> builder.method(
                method,
                (body ?: JsonObject(emptyMap())).toString().toRequestBody(JSON_MEDIA_TYPE),
            )
        }
        val response = try {
            client.newCall(builder.build()).execute()
        } catch (e: IOException) {
            throw PushException(tr(UNREACHABLE_MESSAGE), e)
        }
        response.use { answered ->
            Answer(answered.code, parseObjectOrNull(answered.body?.string().orEmpty()))
        }
    }

    /** [answer]'s body when the relay accepted the request, else a [PushException] saying why not. */
    private fun requireSuccess(answer: Answer): JsonObject {
        if (answer.status in 200..299) return answer.body ?: JsonObject(emptyMap())
        throw PushException(messageFor(answer.status, answer.body))
    }

    private fun parseObjectOrNull(text: String): JsonObject? {
        if (text.isBlank()) return null
        return try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** What a person can do about a refusal, in the relay's own error code terms. */
    private fun messageFor(status: Int, body: JsonObject?): String {
        val code = body?.string("error") ?: ""
        return when {
            status == 401 -> tr("The push relay no longer knows this phone. Turn notifications off and on again.")
            code == "invalid_topic" -> tr("This relay sends to another app, not Conduit. Check the relay's app id.")
            code == "invalid_device_token" -> tr("The push relay refused this phone's notification token. Turn notifications off and on again.")
            code == "token_proof_required" ->
                tr("The push relay wants registration proof Conduit couldn't complete. Turn notifications off and on again, then try again.")
            code == "token_proof_invalid" ->
                tr("The push relay refused this phone's registration proof. Turn notifications off and on again, then try again.")
            code == "installation_limit_reached" -> tr("The push relay is full. Try again later, or raise the relay's limit.")
            status == 429 -> tr("The push relay is busy right now. Wait a moment, then try again.")
            status == 400 -> if (code.isNotBlank()) trf("The push relay refused this request (%s).", code) else tr("The push relay refused this request.")
            status in 500..599 -> tr("The push relay had a problem. Check the relay's logs, then try again.")
            else -> if (code.isNotBlank()) trf("The push relay didn't accept this request (%s).", code) else tr("The push relay didn't accept this request.")
        }
    }

    private fun malformedAnswer(): PushException =
        PushException(tr("The push relay's answer wasn't one Conduit understands."))

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    companion object {
        /** How long one relay call may take before it fails. */
        const val CALL_TIMEOUT_SECONDS = 30L

        /** How long a registration waits for its proof nonce to arrive by push. */
        const val TOKEN_PROOF_TIMEOUT_MS = 30_000L

        /** The Android app id the relay registers as its topic (`APNS_TOPIC` on this fork). */
        const val BUNDLE_ID = "app.conduit.android"

        /**
         * Whether a credential may cross this transport: HTTPS, or plain HTTP
         * to this phone's own loopback, as iOS `RelayTransportPolicy` allows
         * for self-hosted development.
         */
        fun allowsCredentialTransport(url: HttpUrl): Boolean {
            if (url.isHttps) return true
            if (url.scheme != "http") return false
            return url.host.lowercase() in setOf("localhost", "127.0.0.1", "::1")
        }

        private const val TOKEN_PROOF_TIMEOUT_MESSAGE =
            "The push relay sent a registration proof to this phone, but it didn't arrive. Check this device's network connection, then try again."

        private const val UNREACHABLE_MESSAGE =
            "Conduit couldn't reach the push relay. Check this device's network connection, then try again."

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
