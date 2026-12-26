package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.EOFException
import java.io.IOException
import java.math.BigDecimal
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * Low-level transport for Bot Workstreams plugin HTTP calls.
 *
 * Implementations resolve [path] against the active dashboard origin, attach the profile query
 * parameter according to [profile] and [useConduitProfileParam] (omitted when [profile] is
 * `"default"` or empty), append [query], and return the decoded JSON object.
 */
fun interface BotWorkTransport {
    suspend fun request(
        method: String,
        path: String,
        profile: String,
        query: List<Pair<String, String>>,
        body: JsonObject?,
        useConduitProfileParam: Boolean,
    ): JsonObject

    companion object {
        /** Adapts [DashboardHttp] to [BotWorkTransport] using iOS profile-parameter rules. */
        fun fromDashboardHttp(http: DashboardHttp): BotWorkTransport =
            BotWorkTransport { method, path, profile, query, body, useConduitProfileParam ->
                val fullQuery = BotWorkApi.profileQuery(profile, useConduitProfileParam) + query
                http.json(method, path, fullQuery, body)
            }
    }
}

/** Thrown when the plugin answers without the required shape (`ok: true`, expected fields). */
class BotWorkMalformedResponseException(
    message: String = "Malformed workstreams response",
) : IOException(message)

/** Result of fetching a bot's workstreams snapshot, including raw JSON for offline caching. */
data class BotWorkSnapshotFetch(
    val snapshot: BotWorkSnapshot,
    val rawJson: String,
)

/** One page of resolved work returned by `GET /api/plugins/conduit_push/workstreams?resolved=1`. */
data class BotWorkResolvedPage(
    val items: List<BotWorkItem>,
    val hasMore: Boolean,
)

/**
 * Wire client for the `conduit_push` workstreams plugin routes (iOS `BotWorkstreamsClient` and
 * `BotWorkSettingsClient` in `BotWorkstreams.swift`).
 */
class BotWorkApi(
    private val transport: BotWorkTransport,
    private val usesConduitProfileParam: () -> Boolean = { false },
) {
    constructor(
        transport: BotWorkTransport,
        usesConduitProfileParam: Boolean,
    ) : this(transport, { usesConduitProfileParam })

    /** `GET /api/plugins/conduit_push/workstreams` */
    suspend fun fetchSnapshot(profile: String): BotWorkSnapshotFetch {
        val response = transport.request(
            method = "GET",
            path = WORKSTREAMS_PATH,
            profile = profile,
            query = emptyList(),
            body = null,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        val snapshot = BotWorkSnapshot.parse(response, profile = profile)
            ?: throw BotWorkMalformedResponseException()
        return BotWorkSnapshotFetch(snapshot = snapshot, rawJson = response.toString())
    }

    /** `GET /api/plugins/conduit_push/workstreams?resolved=1[&before=...]` */
    suspend fun fetchResolved(profile: String, before: Double? = null): BotWorkResolvedPage {
        val query = buildList {
            add("resolved" to "1")
            if (before != null && before.isFinite()) {
                add("before" to formatTimestamp(before))
            }
        }
        val response = transport.request(
            method = "GET",
            path = WORKSTREAMS_PATH,
            profile = profile,
            query = query,
            body = null,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        if (response.workBool("ok") != true) throw BotWorkMalformedResponseException()
        val rows = response["work"] as? JsonArray ?: throw BotWorkMalformedResponseException()
        return BotWorkResolvedPage(
            items = rows.mapNotNull(BotWorkItem::parse),
            hasMore = response.workBool("more") ?: false,
        )
    }

    /** `POST /api/plugins/conduit_push/workstreams/{encoded_ref}/{action}` */
    suspend fun act(
        profile: String,
        ref: String,
        action: BotWorkAction,
        text: String? = null,
        requestId: String? = null,
    ): BotWorkItem? = act(
        profile = profile,
        ref = ref,
        actionWire = action.wire,
        text = text,
        requestId = requestId,
    )

    /** `POST /api/plugins/conduit_push/workstreams/{encoded_ref}/{manage_action}` */
    suspend fun act(
        profile: String,
        ref: String,
        action: BotWorkManageAction,
    ): BotWorkItem? = act(
        profile = profile,
        ref = ref,
        actionWire = action.wire,
        text = null,
        requestId = null,
    )

    /** Low-level action POST accepting a wire action name. */
    suspend fun act(
        profile: String,
        ref: String,
        actionWire: String,
        text: String? = null,
        requestId: String? = null,
    ): BotWorkItem? {
        if (ref.isEmpty() || actionWire.isEmpty()) throw BotWorkMalformedResponseException()
        val encodedRef = encodedQueryComponent(ref)
        val body = buildJsonObject {
            if (text != null) put("text", text)
            if (requestId != null) put("request_id", requestId)
        }
        val response = transport.request(
            method = "POST",
            path = "$WORKSTREAMS_PATH/$encodedRef/$actionWire",
            profile = profile,
            query = emptyList(),
            body = body,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        if (response.workBool("ok") != true) throw BotWorkMalformedResponseException()
        return BotWorkItem.parse(response["work"])
    }

    /** `POST /api/plugins/conduit_push/workstreams/{encoded_id}/{answer.action}` */
    suspend fun answerQuestion(
        profile: String,
        questionId: String,
        answer: BotQuestionAnswer,
    ) {
        if (questionId.isEmpty()) throw BotWorkMalformedResponseException()
        val encodedId = encodedQueryComponent(questionId)
        val response = transport.request(
            method = "POST",
            path = "$WORKSTREAMS_PATH/$encodedId/${answer.action}",
            profile = profile,
            query = emptyList(),
            body = answer.body,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        if (response.workBool("ok") != true) throw BotWorkMalformedResponseException()
    }

    /** `GET /api/plugins/conduit_push/workstreams/settings` */
    suspend fun fetchSettings(profile: String): BotWorkSettings {
        val response = transport.request(
            method = "GET",
            path = SETTINGS_PATH,
            profile = profile,
            query = emptyList(),
            body = null,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        return BotWorkSettings.parse(response) ?: throw BotWorkMalformedResponseException()
    }

    /** `POST /api/plugins/conduit_push/workstreams/settings` */
    suspend fun saveSettings(profile: String, diff: JsonObject): BotWorkSettings {
        val response = transport.request(
            method = "POST",
            path = SETTINGS_PATH,
            profile = profile,
            query = emptyList(),
            body = diff,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        return BotWorkSettings.parse(response) ?: throw BotWorkMalformedResponseException()
    }

    /** `POST /api/plugins/conduit_push/workstreams/adopt` */
    suspend fun adoptVoiceJob(
        profile: String,
        sessionId: String,
        title: String,
        via: String,
        goal: String,
        chat: String? = null,
        result: String? = null,
        call: String? = null,
    ): BotWorkItem? {
        val body = buildJsonObject {
            put("session_id", sessionId)
            put("title", title)
            put("via", via)
            put("goal", goal.take(ADOPT_GOAL_LIMIT))
            if (!chat.isNullOrEmpty()) put("chat", chat)
            if (result != null) put("result", result.take(ADOPT_RESULT_LIMIT))
            if (!call.isNullOrEmpty()) put("call", call)
        }
        val response = transport.request(
            method = "POST",
            path = ADOPT_PATH,
            profile = profile,
            query = emptyList(),
            body = body,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        if (response.workBool("ok") != true) throw BotWorkMalformedResponseException()
        return BotWorkItem.parse(response["work"])
    }

    /** `POST /api/plugins/conduit_push/workstreams/call-ended` */
    suspend fun callEnded(
        profile: String,
        chat: String,
        call: String? = null,
    ) {
        val body = buildJsonObject {
            put("chat", chat)
            if (!call.isNullOrEmpty()) put("call", call)
        }
        val response = transport.request(
            method = "POST",
            path = CALL_ENDED_PATH,
            profile = profile,
            query = emptyList(),
            body = body,
            useConduitProfileParam = usesConduitProfileParam(),
        )
        if (response.workBool("ok") != true) throw BotWorkMalformedResponseException()
    }

    companion object {
        const val WORKSTREAMS_PATH = "/api/plugins/conduit_push/workstreams"
        const val SETTINGS_PATH = "/api/plugins/conduit_push/workstreams/settings"
        const val ADOPT_PATH = "/api/plugins/conduit_push/workstreams/adopt"
        const val CALL_ENDED_PATH = "/api/plugins/conduit_push/workstreams/call-ended"

        const val CAPABILITY_WORKSTREAMS = "bot-workstreams"
        const val CAPABILITY_WORK_SETTINGS = "bot-work-settings"
        const val CAPABILITY_ADOPT = "work-adopt"
        const val CAPABILITY_CALL_ENDED = "work-call-ended"
        const val CAPABILITY_DASHBOARD_PROFILES = "dashboard-profiles"

        const val CONDUIT_PROFILE_PARAM = "conduit_profile"
        const val PROFILE_PARAM = "profile"

        // The host keeps 2,000 characters of each and refuses a body over 16 KB.
        private const val ADOPT_GOAL_LIMIT = 2_000
        private const val ADOPT_RESULT_LIMIT = 8_000

        /**
         * Percent-encodes [value] matching iOS `DashboardPath.encodedQueryComponent`:
         * keeps RFC 3986 unreserved characters (`A-Za-z0-9-._~`) intact and encodes all other
         * UTF-8 bytes as uppercase `%XX`.
         */
        fun encodedQueryComponent(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val out = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                if (isUnreserved(c)) {
                    out.append(c.toChar())
                } else {
                    out.append('%')
                    out.append(HEX_CHARS[(c ushr 4) and 0x0F])
                    out.append(HEX_CHARS[c and 0x0F])
                }
            }
            return out.toString()
        }

        /**
         * Profile query parameters matching iOS `DashboardPath.withProfile` + `NotifierPluginStatus`:
         * uses `conduit_profile` when the plugin reports `dashboard-profiles`, otherwise `profile`,
         * and omits the parameter altogether when [profile] is empty or `"default"`.
         */
        fun profileQuery(profile: String, useConduitProfileParam: Boolean): List<Pair<String, String>> {
            if (profile.isEmpty() || profile == "default") return emptyList()
            val param = if (useConduitProfileParam) CONDUIT_PROFILE_PARAM else PROFILE_PARAM
            return listOf(param to profile)
        }

        /** Appends the profile query parameter to [path] matching iOS `DashboardPath.withProfile`. */
        fun withProfile(path: String, profile: String, useConduitProfileParam: Boolean): String {
            if (profile.isEmpty() || profile == "default") return path
            val param = if (useConduitProfileParam) CONDUIT_PROFILE_PARAM else PROFILE_PARAM
            val sep = if ('?' in path) '&' else '?'
            return "$path$sep$param=${encodedQueryComponent(profile)}"
        }

        /**
         * Whether an action failure means the request may have already reached the plugin even
         * though no answer came back (iOS `AppState.workstreamActMayHaveLanded`).
         */
        fun workstreamActMayHaveLanded(error: Throwable): Boolean = when (error) {
            is CancellationException -> true
            is DashboardHttpException -> error.status in MAY_HAVE_LANDED_STATUSES
            is SocketTimeoutException, is EOFException -> true
            is SocketException -> error !is ConnectException
            else -> false
        }

        /**
         * User-facing refusal text for a failed workstream action (iOS `AppState.workstreamActRefusal`).
         */
        fun workstreamActRefusal(error: Throwable): String {
            if (workstreamActMayHaveLanded(error)) {
                return tr("No answer from this bot's work. Its chat shows whether it went in.")
            }
            if (error is DashboardHttpException && error.detail.isNotEmpty()) {
                return error.detail
            }
            return tr("Couldn't reach this bot's work. Try again in a moment.")
        }

        /**
         * User-facing refusal text for a failed coordination question answer
         * (iOS `AppState.answerBotQuestion`).
         */
        fun questionAnswerRefusal(error: Throwable): String {
            if (error is DashboardHttpException && error.detail.isNotEmpty()) {
                return error.detail
            }
            return tr("Couldn't reach this bot's work. Try again in a moment.")
        }

        private val MAY_HAVE_LANDED_STATUSES = setOf(0, 408, 502, 504)
        private const val HEX_CHARS = "0123456789ABCDEF"

        private fun isUnreserved(c: Int): Boolean =
            (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code

        private fun formatTimestamp(value: Double): String =
            BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }
}
