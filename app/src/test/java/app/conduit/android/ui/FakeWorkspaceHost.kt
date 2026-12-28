package app.conduit.android.ui

import app.conduit.android.data.WorkspaceApi
import app.conduit.android.data.WorkspacePaths
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** The plugin's workspace over an in-memory folder `/w`, with a date per write. */
internal class FakeWorkspaceHost : Dispatcher() {
    class HostedFile(val text: String, val modified: Double)

    val files = ConcurrentHashMap<String, HostedFile>()
    val folders = CopyOnWriteArrayList<String>()
    /** Links by path, followed as the host does before anything else. */
    val links = ConcurrentHashMap<String, String>()
    val gets = CopyOnWriteArrayList<String>()
    val posts = CopyOnWriteArrayList<Pair<String, JsonObject>>()

    /** Lists as an SSH profile does: the path comes back as asked, even a link's. */
    @Volatile var ssh = false

    /** False answers as a host without the plugin. */
    @Volatile var plugin = true

    /** Takes over a POST: gets the action and what applies it, and answers in its place. */
    @Volatile var onPost: ((action: String, apply: () -> MockResponse) -> MockResponse)? = null

    /** Runs between a GET's reading and its answer, with its action. */
    @Volatile var afterGet: (action: String) -> Unit = {}

    /** The words of each search, as they came. */
    val searches = CopyOnWriteArrayList<String>()

    /** Takes over a search: gets its words and what answers it. */
    @Volatile var onSearch: (words: String, find: () -> MockResponse) -> MockResponse = { _, find -> find() }

    /** Lists and searches say that there is more. */
    @Volatile var truncated = false

    /** Left out of listings, as what is past the host's limit. */
    val unlisted = CopyOnWriteArrayList<String>()

    /** What Recently Changed lists. */
    val recent = CopyOnWriteArrayList<String>()

    /** Refuses every read, as a host that went away. */
    @Volatile var readsFail = false

    private var clock = 1770000000.5
    private val server = MockWebServer().also {
        it.dispatcher = this
        it.start()
    }

    val api = WorkspaceApi(DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), OkHttpClient()))

    @Synchronized
    fun put(path: String, text: String) {
        clock += 1
        files[path] = HostedFile(text, clock)
    }

    /** Where the host lands for [asked]: stripped, through links, and to the decoded name when this one isn't there. */
    private fun real(asked: String): String {
        val path = asked.trim()
        links.entries.firstOrNull { path == it.key || path.startsWith(it.key + "/") }
            ?.let { return real(it.value + path.removePrefix(it.key)) }
        val decoded = URLDecoder.decode(path, "UTF-8")
        return if (path !in folders && !files.containsKey(path) && files.containsKey(decoded)) decoded else path
    }

    fun actions(): List<String> = posts.map { it.first }

    fun close() {
        runCatching { server.shutdown() }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val action = url.pathSegments.last()
        if (request.method == "POST") {
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            posts += action to body
            return onPost?.invoke(action) { apply(action, body) } ?: apply(action, body)
        }
        gets += action
        if (action == "search" && plugin && !readsFail) {
            val words = url.queryParameter("q").orEmpty()
            searches += words
            return onSearch(words) { search(real(url.queryParameter("root").orEmpty()), words) }
        }
        val path = url.queryParameter("path").orEmpty()
        val answer = if (action == "list" && "plugins" in url.pathSegments && plugin && !readsFail) {
            list(url.queryParameter("root").orEmpty(), path)
        } else {
            read(action, real(path), "plugins" in url.pathSegments)
        }
        return answer.also { afterGet(action) }
    }

    /** The plugin's listing: its root is always resolved, its path only on this host. */
    private fun list(askedRoot: String, askedPath: String): MockResponse {
        val root = real(askedRoot)
        var path = askedPath.trim()
        if (!ssh) {
            path = real(path)
        } else if (!WorkspacePaths.isIn(path, root)) {
            path = real(path.substringBeforeLast('/')).trimEnd('/') + "/" + path.substringAfterLast('/')
        }
        if (!WorkspacePaths.isIn(path, root) || !WorkspacePaths.isIn(real(path), root)) return refuse(403, "That's outside this workspace")
        if (files.containsKey(real(path))) return refuse(400, "That's not a folder")
        if (real(path) != "/w" && real(path) !in folders) return refuse(404, "That file is no longer there")
        return answer("""{"ok":true,"path":"$path","root":"$root","entries":[${rows(real(path))}],"truncated":$truncated}""")
    }

    /** The plugin's search: any letter case, links passed over, five lines a file and no size for them. */
    private fun search(root: String, words: String): MockResponse {
        if (words.length > 200) return refuse(400, "That search is too long")
        val names = (folders + files.keys).filter { WorkspacePaths.isIn(it, root) && it != root }
            .filter { it.substringAfterLast('/').contains(words, ignoreCase = true) }.sorted().joinToString(",", transform = ::row)
        val matches = files.filterKeys { WorkspacePaths.isIn(it, root) }.toSortedMap().mapNotNull { (path, file) ->
            // Python's splitlines here, grep over SSH.
            val lines = file.text.split(if (ssh) Regex("\n") else Regex("\r\n|[\n\r\u000C\u2028]")).withIndex().filter { it.value.contains(words, ignoreCase = true) }.take(5)
                .joinToString(",") { """{"line":${it.index + 1},"text":${JsonPrimitive(it.value)},"matchStart":0,"matchLength":1}""" }
            """{"path":"$path","name":"${path.substringAfterLast('/')}","mtime":${if (ssh) null else file.modified},"lines":[$lines]}"""
                .takeIf { lines.isNotEmpty() }
        }
        return answer("""{"ok":true,"root":"$root","names":[$names],"matches":[${matches.joinToString(",")}],"truncated":$truncated}""")
    }

    private fun read(action: String, path: String, fromPlugin: Boolean): MockResponse =
        when {
            readsFail -> refuse(500, "down")
            !plugin && fromPlugin -> refuse(404, "Plugin not found")
            action == "recent" -> answer("""{"ok":true,"entries":[${recent.joinToString(",", transform = ::row)}]}""")
            action == "list" -> answer("""{"ok":true,"path":"$path","entries":[${rows(path)}]}""")
            action == "stat" -> files[path]?.let { answer("""{"path":"$path","size":${it.text.length},"stamp":"s"}""") }
            action == "read-text" -> files[path]?.let { answer("""{"path":"$path","byteSize":${it.text.toByteArray().size},"text":${JsonPrimitive(it.text)}}""") }
            else -> files[path]?.let {
                answer("""{"dataUrl":"data:text/plain;base64,${Base64.getEncoder().encodeToString(it.text.toByteArray())}"}""")
            }
        } ?: refuse(404, "That file is no longer there")

    private fun apply(action: String, body: JsonObject): MockResponse {
        fun text(key: String) = body.getValue(key).jsonPrimitive.content
        val path = real(text("path"))
        when (action) {
            "save" -> {
                if (files[path]?.modified != body.getValue("expected_mtime").jsonPrimitive.double) {
                    return refuse(409, "This file changed since you opened it")
                }
                put(path, text("content"))
                return done(path)
            }
            "delete" -> {
                files.keys.removeIf { it == path || it.startsWith("$path/") }
                folders.remove(path)
                return answer("""{"ok":true,"path":"$path"}""")
            }
        }
        if (action == "duplicate") return duplicate(path, body["to"]?.let { real(it.jsonPrimitive.content) })
        val folder = if (action == "move") real(text("to")) else path
        val target = folder + "/" + text("name").trim()
        if (action == "move" && WorkspacePaths.isIn(folder, path)) return refuse(400, "A folder can't go inside itself")
        if (files.containsKey(target) || target in folders) return refuse(409, "Something with that name is already there")
        when (action) {
            "mkdir" -> folders += target
            "new-file" -> put(target, text("content"))
            "upload" -> put(target, String(Base64.getDecoder().decode(text("data"))))
            "move" -> {
                folders.replaceAll { if (WorkspacePaths.isIn(it, path)) target + it.removePrefix(path) else it }
                files.keys.filter { it == path || it.startsWith("$path/") }
                    .forEach { files[target + it.removePrefix(path)] = files.remove(it)!! }
            }
        }
        return done(target)
    }

    /** As the plugin's `copy_name`: the name itself in another folder, else "a copy.txt", "a copy 2.txt"… */
    private fun duplicate(path: String, to: String?): MockResponse {
        val beside = path.substringBeforeLast('/')
        val folder = to ?: beside
        if (path in folders && WorkspacePaths.isIn(folder, path)) return refuse(400, "A folder can't be copied into itself")
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val copies = generateSequence(1) { it + 1 }.map { name.take(dot) + " copy" + (if (it == 1) "" else " $it") + name.drop(dot) }
        val target = ((if (folder == beside) emptySequence() else sequenceOf(name)) + copies)
            .map { "$folder/$it" }.first { it !in folders && !files.containsKey(it) }
        folders += folders.filter { WorkspacePaths.isIn(it, path) }.map { target + it.removePrefix(path) }
        files.filterKeys { WorkspacePaths.isIn(it, path) }.forEach { (from, file) -> files[target + from.removePrefix(path)] = file }
        return done(target)
    }

    private fun rows(folder: String): String =
        (folders + files.keys + links.keys).filter { it.substringBeforeLast('/') == folder && it !in unlisted }.sorted().joinToString(",", transform = ::row)

    private fun row(path: String): String {
        val name = path.substringAfterLast('/')
        val file = files[real(path)] ?: return """{"name":"$name","path":"$path","isDirectory":true}"""
        return """{"name":"$name","path":"$path","isDirectory":false,"size":${file.text.toByteArray().size},"mtime":${file.modified}}"""
    }

    private fun done(path: String) = answer("""{"ok":true,"entry":${row(path)}}""")

    companion object {
        fun answer(body: String): MockResponse = MockResponse().setBody(body)

        fun refuse(status: Int, detail: String): MockResponse =
            MockResponse().setResponseCode(status).setBody("""{"detail":"$detail"}""")
    }
}
