package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import java.io.IOException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The Artifacts list's reads (iOS `ArtifactsClient`, `Artifacts.swift:386-460`):
 * the host's notifier plugin lists what a chat or a profile produced, and
 * Hermes' own file route gives an artifact's bytes as a data URL.
 *
 * Not ported: Saved artifacts (`ArtifactPinsClient`), whose pins keep a copy
 * of each file. Pages, which the plugin keeps separately, are [PagesApi]'s.
 */
class ArtifactsApi(private val http: DashboardHttp) {

    /**
     * One page of the list. [sessionIds] names one chat by every id it's
     * known by; empty reads every chat in [profile] (iOS `ArtifactsClient.page`).
     * [callTimeoutMs] gives up on a host that never answers; without it the read waits.
     */
    suspend fun page(
        profile: String,
        sessionIds: List<String> = emptyList(),
        filter: ArtifactFilter = ArtifactFilter.All,
        query: String = "",
        showMissing: Boolean = true,
        before: Int? = null,
        callTimeoutMs: Long? = null,
    ): ArtifactPage {
        val parameters = requestQuery(profile, sessionIds, filter, query, showMissing, before)
        val answer = http.json("GET", PATH, parameters, callTimeoutMs = callTimeoutMs)
        return ArtifactParse.page(answer, showMissing)
            ?: throw ArtifactFailure(tr(MALFORMED))
    }

    internal suspend fun bytes(path: String, profile: String): ByteArray? =
        // The shared decoder answers null for no bytes, which here is a valid file.
        dataUrl(path, profile)?.let { if (it.endsWith(",")) ByteArray(0) else DataURLLimits.decodeBase64DataUrl(it) }

    /**
     * A file on the host as a data URL, within the gateway's 16 MB read
     * (iOS' `GatewayMediaDataURLResolver`); null when the host won't give it.
     */
    suspend fun dataUrl(path: String, profile: String): String? {
        val answer = http.json("GET", DATA_URL_PATH, listOf("path" to path) + profileQuery(profile))
        return (answer["dataUrl"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { DataURLLimits.isBoundedBase64DataUrl(it) }
    }

    companion object {
        /** The notifier plugin's artifacts route (iOS `ArtifactsClient.path`). */
        const val PATH = "/api/plugins/conduit_push/artifacts"

        /** Hermes' file route, as a data URL (iOS `AppState+ChatSupport.swift:137`). */
        const val DATA_URL_PATH = "/api/fs/read-data-url"

        /** Rows per page (iOS `ArtifactsClient.pageSize`). */
        const val PAGE_SIZE = 60

        /** iOS `Failure.malformed`, in the words the plugin's other routes use. */
        const val MALFORMED = "The host's answer couldn't be read. Update the Conduit plugin and try again."

        /**
         * The list's query, in iOS' order: the page size, each of the chat's
         * ids, the kind, the words, missing files, the cursor, then the
         * profile (iOS `requestPath`, Artifacts.swift:357-380).
         */
        fun requestQuery(
            profile: String,
            sessionIds: List<String>,
            filter: ArtifactFilter,
            query: String,
            showMissing: Boolean,
            before: Int?,
        ): List<Pair<String, String>> {
            val parameters = ArrayList<Pair<String, String>>()
            parameters += "limit" to PAGE_SIZE.toString()
            for (id in sessionIds.filter { it.isNotBlank() }.sorted()) parameters += "session_id" to id
            filter.hostKind?.let { parameters += "kind" to it }
            val words = query.trim()
            if (words.isNotEmpty()) parameters += "q" to words
            if (!showMissing) parameters += "missing" to "hide"
            before?.let { parameters += "before" to it.toString() }
            parameters += profileQuery(profile)
            return parameters
        }

        /** The profile named on every request unless the host's stores default to it. */
        private fun profileQuery(profile: String): List<Pair<String, String>> =
            if (profile.isBlank()) emptyList() else listOf("profile" to profile)
    }
}

/** Why the artifacts list couldn't be read: the host's own words. */
class ArtifactFailure(message: String) : IOException(message)

internal class ArtifactFile(val bytes: ByteArray, val name: String)
