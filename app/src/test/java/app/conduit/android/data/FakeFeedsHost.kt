package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The notifier's `/feeds` routes over reports kept in memory, one set per profile. */
class FakeFeedsHost : DashboardRequest {
    data class Call(val method: String, val path: String, val profile: String, val query: Map<String, String>, val body: JsonObject?)

    val feeds = mutableMapOf<String, MutableList<Feed>>()
    val reports = mutableMapOf<String, MutableList<FeedReport>>()
    val calls = mutableListOf<Call>()

    /** Runs before each answer: suspend to hold it, throw to fail it. */
    var before: suspend (Call) -> Unit = {}

    fun feed(n: Int, name: String, profile: String = "default", change: (Feed) -> Feed = { it }): Feed =
        change(Feed(id = feedId(n), name = name)).also { feeds.getOrPut(profile) { mutableListOf() } += it }

    fun report(
        feed: Feed,
        n: Int,
        title: String,
        profile: String = "default",
        at: Double = n.toDouble(),
        severity: FeedSeverity = FeedSeverity.INFO,
        body: String = "",
        links: List<FeedLink> = emptyList(),
        read: Boolean = false,
    ): FeedReport = FeedReport(reportId(n), feed.id, feed.name, at, title, body, severity, links, read)
        .also { reports.getOrPut(profile) { mutableListOf() } += it }

    fun reads(path: String) = calls.count { it.method == "GET" && it.path == FeedsApi.PATH + path }

    override suspend fun request(
        method: String,
        path: String,
        profile: String,
        query: List<Pair<String, String>>,
        body: JsonObject?,
    ): JsonObject {
        val call = Call(method, path, profile, query.toMap(), body)
        calls += call
        before(call)
        val mine = reports.getOrPut(profile) { mutableListOf() }
        val owned = feeds[profile].orEmpty()
        return when (val route = path.removePrefix(FeedsApi.PATH)) {
            "" -> buildJsonObject { putJsonArray("feeds") { owned.forEach { add(json(it, mine)) } } }
            "/reports" -> page(call, owned, mine)
            "/reports/mark" -> {
                val ids = body!!.getValue("ids").jsonArray.map { it.jsonPrimitive.content }
                val read = body.getValue("read").jsonPrimitive.boolean
                mine.replaceAll { if (it.id in ids) it.copy(read = read) else it }
                JsonObject(emptyMap())
            }
            "/reports/read-all" -> {
                val upTo = body!!.getValue("up_to").jsonPrimitive.double
                val feed = body["feed"]?.jsonPrimitive?.content
                val muted = owned.filter { it.muted }.map { it.id }
                mine.replaceAll {
                    val covered = if (feed != null) it.feedId == feed else it.feedId !in muted
                    if (covered && it.at <= upTo) it.copy(read = true) else it
                }
                JsonObject(emptyMap())
            }
            else -> mine.firstOrNull { "/reports/${it.id}" == route }
                ?.let { report -> buildJsonObject { put("report", json(report)) } }
                ?: throw DashboardHttpException(404, "gone")
        }
    }

    private fun page(call: Call, owned: List<Feed>, mine: List<FeedReport>): JsonObject {
        val feed = call.query["feed"]
        if (feed != null && owned.none { it.id == feed }) throw DashboardHttpException(404, "gone")
        val muted = owned.filter { it.muted }.map { it.id }
        val words = call.query["q"]?.lowercase()?.split(' ').orEmpty()
        val limit = call.query.getValue("limit").toInt()
        val found = mine.sortedWith(compareByDescending<FeedReport> { it.at }.thenByDescending { it.id })
            .filter { feed == null || it.feedId == feed }
            .filter { call.query["unmuted"] != "true" || it.feedId !in muted }
            .filter { call.query["unread"] != "true" || !it.read }
            .filter { r -> call.query["severity"]?.let { it == r.severity.wire } ?: true }
            .filter { r -> words.all { it in "${r.title} ${r.body}".lowercase() } }
            .filter { r ->
                val (at, id) = call.query["before"]?.split(':') ?: return@filter true
                r.at < at.toDouble() || (r.at == at.toDouble() && r.id < id)
            }
        return buildJsonObject {
            putJsonArray("reports") { found.take(limit).forEach { add(json(it)) } }
            put("next", found.take(limit).lastOrNull()?.takeIf { found.size > limit }?.let { JsonPrimitive("${it.at}:${it.id}") } ?: kotlinx.serialization.json.JsonNull)
        }
    }

    private fun json(feed: Feed, all: List<FeedReport>): JsonObject = buildJsonObject {
        val mine = all.filter { it.feedId == feed.id }
        put("id", feed.id)
        put("name", feed.name)
        put("group", feed.group)
        put("pinned", feed.pinned)
        put("muted", feed.muted)
        put("push", feed.push.wire)
        put("token", TOKEN)
        put("unread", mine.count { !it.read })
        put("critical_unread", mine.count { !it.read && it.severity == FeedSeverity.CRITICAL })
        mine.maxByOrNull { it.at }?.let { putJsonObject("latest") { put("title", it.title); put("at", it.at) } }
    }

    private fun json(report: FeedReport): JsonObject = buildJsonObject {
        put("id", report.id)
        put("feed", report.feedId)
        put("feed_name", report.feedName)
        put("at", report.at)
        put("title", report.title)
        put("body", report.body)
        put("severity", report.severity.wire)
        put("read", report.read)
        put("links", JsonArray(report.links.map { buildJsonObject { put("title", it.title); put("url", it.url) } }))
    }

    companion object {
        const val TOKEN = "cf_fictional_sender_token"

        fun feedId(n: Int) = "f_%012x".format(n)
        fun reportId(n: Int) = "r_%016x".format(n)
    }
}
