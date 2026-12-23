package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** An HTML page Hermes published with `conduit_page_publish` (the plugin's `page_store.py`). */
data class ConduitPage(
    val id: String,
    val title: String,
    val description: String?,
    val updatedAtMs: Long,
    /** The newest version's number. */
    val current: Int,
    /** How many versions the host still keeps. */
    val versionCount: Int = 1,
) {
    companion object {
        fun parse(raw: JsonElement?): ConduitPage? {
            val obj = raw as? JsonObject ?: return null
            fun text(name: String) = (obj[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val id = text("id")?.takeIf(PagesApi::isPageId) ?: return null
            return ConduitPage(
                id = id,
                title = text("title") ?: id,
                description = text("description"),
                updatedAtMs = (((obj["updated_at"] as? JsonPrimitive)?.doubleOrNull ?: 0.0) * 1000).toLong(),
                current = (obj["current"] as? JsonPrimitive)?.intOrNull ?: return null,
                versionCount = (obj["version_count"] as? JsonPrimitive)?.intOrNull ?: 1,
            )
        }
    }
}

/** One version of a page the host keeps. */
data class PageVersion(val number: Int, val createdAtMs: Long, val note: String?)

/** A page ready to draw: its title, one version's HTML, and what it saved. */
class OpenPage(
    val title: String,
    val html: String,
    val storage: PageStorage,
    /** The version asked for by number, which is read-only; null for the newest. */
    val version: Int? = null,
)

/** The notifier plugin's Pages routes (`dashboard/api/pages.py`) for one profile. */
class PagesApi(
    private val http: DashboardHttp,
    private val profileQuery: () -> List<Pair<String, String>>,
) {
    /** Every page, the one updated last first. */
    suspend fun list(): List<ConduitPage> =
        (http.json("GET", PATH, profileQuery())["pages"] as? JsonArray ?: throw IOException(tr(ArtifactsApi.MALFORMED)))
            .mapNotNull(ConduitPage::parse)

    /**
     * The page's newest version, or [version] read-only: it shows the page's data but can't change it, as on iOS.
     * With [editIfCurrent], a [version] that is still the newest can be changed too.
     */
    suspend fun open(id: String, version: Int? = null, editIfCurrent: Boolean = false): OpenPage {
        val page = ConduitPage.parse(http.json("GET", path(id), profileQuery())["page"])
            ?: throw IOException(tr(ArtifactsApi.MALFORMED))
        val query = listOf("v" to (version ?: page.current).toString()) + profileQuery()
        val html = http.bytes("${path(id)}/html", query, HtmlPreviewDocument.maxDocumentBytes.toLong())
            ?: throw IOException(tr("Live Pages couldn't load"))
        val pinned = version.takeUnless { editIfCurrent && it == page.current }
        return OpenPage(page.title, html.decodeToString(), PageStorage(this, id, readOnly = pinned != null), pinned)
    }

    /** The versions the host keeps of the page, newest first. */
    suspend fun versions(id: String): List<PageVersion> {
        val page = http.json("GET", path(id), profileQuery())["page"] as? JsonObject
        val versions = page?.get("versions") as? JsonArray ?: throw IOException(tr(ArtifactsApi.MALFORMED))
        return versions.mapNotNull { raw ->
            val entry = raw as? JsonObject ?: return@mapNotNull null
            PageVersion(
                number = (entry["n"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null,
                createdAtMs = (((entry["created_at"] as? JsonPrimitive)?.doubleOrNull ?: 0.0) * 1000).toLong(),
                note = (entry["note"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            )
        }.sortedByDescending { it.number }
    }

    suspend fun delete(id: String) {
        http.json("DELETE", path(id), profileQuery())
    }

    suspend fun data(id: String): JsonObject =
        http.json("GET", "${path(id)}/data", profileQuery(), callTimeoutMs = STORE_TIMEOUT_MS)["data"] as? JsonObject
            ?: throw IOException(tr(ArtifactsApi.MALFORMED))

    suspend fun save(id: String, key: String, value: JsonElement) {
        http.json(
            "PUT", dataPath(id, key), profileQuery(), buildJsonObject { put("value", value) },
            callTimeoutMs = STORE_TIMEOUT_MS,
        )
    }

    suspend fun remove(id: String, key: String) {
        http.json("DELETE", dataPath(id, key), profileQuery(), callTimeoutMs = STORE_TIMEOUT_MS)
    }

    private fun path(id: String): String {
        require(isPageId(id)) { "Not a page id" }
        return "$PATH/$id"
    }

    /** [key] comes from the page's own script, so it is checked before it joins a signed-in request's path. */
    private fun dataPath(id: String, key: String): String {
        require(DATA_KEY.matches(key)) { "A storage key is 1 to 128 letters, digits, dots, dashes or underscores" }
        return "${path(id)}/data/$key"
    }

    companion object {
        const val PATH = "/api/plugins/conduit_push/pages"

        /** How long a page's or card's saved data may take: calls wait in line, so a stalled one would hold up the rest. */
        const val STORE_TIMEOUT_MS = 30_000L

        // The host's own rules (`page_store.py` PAGE_ID, DATA_KEY).
        private val PAGE_ID = Regex("[a-z0-9-]{3,64}")
        private val DATA_KEY = Regex("""(?!\.{1,2}$)[A-Za-z0-9._-]{1,128}""")

        fun isPageId(id: String): Boolean = PAGE_ID.matches(id)
    }
}

/**
 * What a page keeps through `window.hermes.storage`, saved on the host. Calls
 * run one at a time in the order the page made them. They outlive the page's
 * view, so a tap just before closing it is still saved.
 */
class PageStorage(private val api: PagesApi, private val pageId: String, private val readOnly: Boolean = false) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val order = Mutex()
    private var held: JsonObject? = null

    /** Runs one call and answers with its result as JSON text, or the reason it failed as a JSON string. */
    fun launch(op: String, key: String, value: String?, answer: (ok: Boolean, json: String) -> Unit) {
        // UNDISPATCHED: the call takes its place in line before the page makes its next one.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val result = try {
                Result.success(call(op, key, value))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // No answer: the host may have saved it, so the next call reads again.
                if ((t as? DashboardHttpException)?.status == 0) order.withLock { held = null }
                Result.failure(t)
            }
            result.fold(
                onSuccess = { answer(true, it.toString()) },
                onFailure = { answer(false, JsonPrimitive(it.message.orEmpty()).toString()) },
            )
        }
    }

    internal suspend fun call(op: String, key: String, value: String?): JsonElement = order.withLock {
        if (readOnly && (op == "set" || op == "remove")) throw IOException("read_only")
        val data = held ?: api.data(pageId).also { held = it }
        when (op) {
            "get" -> data[key] ?: JsonNull
            "keys" -> JsonArray(data.keys.map(::JsonPrimitive))
            "set" -> {
                val json = Json.parseToJsonElement(requireNotNull(value))
                api.save(pageId, key, json)
                held = JsonObject(data + (key to json))
                JsonNull
            }
            "remove" -> {
                api.remove(pageId, key)
                held = JsonObject(data - key)
                JsonNull
            }
            else -> throw IllegalArgumentException("Unknown storage call")
        }
    }
}
