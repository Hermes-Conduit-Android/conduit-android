package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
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
    var listener = FeedListener(enabled = true, state = "listening")
    var token = TOKEN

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
        read: Boolean = false,
        byHermes: Boolean = false,
    ): FeedReport = FeedReport(reportId(n), feed.id, feed.name, at, title, body, severity, emptyList(), read, byHermes)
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
            "" -> if (method == "POST") {
                val made = feed(100 + owned.size, body!!.text("name"), profile) { it.copy(push = FeedPush.of(body.text("push"))) }
                listener = listener.copy(enabled = true, state = "listening")
                afterWrite()
                buildJsonObject { put("feed", json(made, mine, profile)) }
            } else {
                buildJsonObject {
                    putJsonArray("feeds") { owned.forEach { add(json(it, mine, profile)) } }
                    put("listener", json(listener))
                }
            }
            "/listener" -> {
                body!!["enabled"]?.let { listener = listener.copy(enabled = it.jsonPrimitive.boolean) }
                body["bind"]?.let { listener = listener.copy(bind = it.jsonPrimitive.content) }
                body["port"]?.let { listener = listener.copy(port = it.jsonPrimitive.int) }
                JsonObject(emptyMap())
            }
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
            else -> if (route.startsWith("/f_")) manage(call, route.drop(1), mine) else mine.firstOrNull { "/reports/${it.id}" == route }
                ?.let { report -> buildJsonObject { put("report", json(report)) } }
                ?: throw DashboardHttpException(404, "gone")
        }
    }

    /** Runs once a write has taken, before its answer: throw to lose the answer. */
    var afterWrite: () -> Unit = {}

    private fun manage(call: Call, route: String, mine: MutableList<FeedReport>): JsonObject {
        val owned = feeds[call.profile].orEmpty() as MutableList<Feed>
        val at = owned.indexOfFirst { it.id == route.substringBefore('/') }
        if (at < 0) throw DashboardHttpException(404, "No such feed")
        val body = call.body
        when {
            call.method == "DELETE" -> { val gone = owned.removeAt(at); mine.removeAll { it.feedId == gone.id } }
            route.endsWith("/rotate") -> token = "cf_fictional_new_token"
            else -> owned[at] = owned[at].copy(
                name = body!!["name"]?.jsonPrimitive?.content ?: owned[at].name,
                group = body["group"]?.jsonPrimitive?.content ?: owned[at].group,
                pinned = body["pinned"]?.jsonPrimitive?.boolean ?: owned[at].pinned,
                muted = body["muted"]?.jsonPrimitive?.boolean ?: owned[at].muted,
                push = body["push"]?.jsonPrimitive?.content?.let(FeedPush::of) ?: owned[at].push,
                hermesReports = body["hermes_reports"]?.jsonPrimitive?.boolean ?: owned[at].hermesReports,
                inboxDot = body["inbox_dot"]?.jsonPrimitive?.content?.let(FeedDot::of) ?: owned[at].inboxDot,
                keepDays = body["keep_days"]?.jsonPrimitive?.int ?: owned[at].keepDays,
            )
        }
        afterWrite()
        return if (call.method == "DELETE") JsonObject(emptyMap()) else buildJsonObject { put("feed", json(owned[at], mine, call.profile)) }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun json(listener: FeedListener) = buildJsonObject {
        put("enabled", listener.enabled)
        put("port", listener.port)
        put("bind", listener.bind)
        put("host", listener.host)
        put("state", listener.state)
    }

    private fun page(call: Call, owned: List<Feed>, mine: List<FeedReport>): JsonObject {
        val feed = call.query["feed"]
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

    private fun json(feed: Feed, all: List<FeedReport>, profile: String): JsonObject = buildJsonObject {
        val mine = all.filter { it.feedId == feed.id }
        put("id", feed.id)
        put("name", feed.name)
        put("group", feed.group)
        put("pinned", feed.pinned)
        put("muted", feed.muted)
        put("push", feed.push.wire)
        feed.hermesReports?.let { put("hermes_reports", it) }
        feed.inboxDot?.let { dot ->
            put("inbox_dot", dot.wire)
            put("dot_unread", mine.count { !it.read && when (dot) {
                FeedDot.ALL -> true
                FeedDot.WARNING -> it.severity != FeedSeverity.INFO
                FeedDot.CRITICAL -> it.severity == FeedSeverity.CRITICAL
                FeedDot.NEVER -> false
            } })
        }
        put("token", token)
        put("keep_days", feed.keepDays)
        put("path", "/p/$profile/feeds/${feed.id}")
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
        if (report.byHermes) put("by", "hermes")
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
