package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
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
    ): ArtifactPage = page(requestQuery(profile, sessionIds, filter, query, showMissing, before), showMissing, callTimeoutMs)

    private suspend fun page(query: List<Pair<String, String>>, showMissing: Boolean, timeout: Long?): ArtifactPage {
        val answer = http.json("GET", PATH, query, callTimeoutMs = timeout)
        return ArtifactParse.page(answer, showMissing)
            ?: throw ArtifactFailure(tr(MALFORMED))
    }

    /**
     * The bytes of a file the profile's Artifacts lists at exactly [path], looked up by its name. A path is
     * listed once, as its newest mention, so one the bot sent and then edited counts however it's marked.
     * The plugin takes the page's own profile parameter; the file route always calls it "profile".
     */
    internal suspend fun listedFile(path: String, profileQuery: List<Pair<String, String>>): ArtifactFile {
        val profile = if (profileQuery.isEmpty()) "" else profileQuery.single().second
        val unlisted = tr("This file isn't listed in Artifacts.")
        val name = path.substringAfterLast('/').ifBlank { throw ArtifactFailure(unlisted) }
        var before: Int? = null
        while (true) {
            val query = requestQuery("", emptyList(), ArtifactFilter.All, name, true, before) + profileQuery
            val list = try {
                page(query, true, PagesApi.STORE_TIMEOUT_MS)
            } catch (e: DashboardHttpException) {
                if (e.status != 404) throw e
                throw ArtifactFailure(tr("Artifacts") + " · " + tr("Update the Conduit plugin"))
            }
            val item = list.items.firstOrNull { it.path == path && it.kind != ArtifactKind.Link }
            if (item != null) {
                val gone = tr("This file is no longer on your Hermes host.")
                val listed = item.openPath ?: throw ArtifactFailure(gone)
                val bytes = try {
                    bytes(listed, profile)
                } catch (e: DashboardHttpException) {
                    throw ArtifactFailure(if (e.status == 404 || e.status == 410) gone else tr("Couldn't open this file"))
                } ?: throw ArtifactFailure(tr("Couldn't open this file"))
                return ArtifactFile(bytes, item.name)
            }
            val next = list.nextBefore ?: throw ArtifactFailure(unlisted)
            if (before != null && next >= before) throw ArtifactFailure(tr(MALFORMED))
            before = next
        }
    }

    internal suspend fun bytes(path: String, profile: String): ByteArray? =
        dataUrl(path, profile)?.let { DataURLLimits.decodeBase64DataUrl(it) }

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
