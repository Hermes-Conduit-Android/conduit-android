package app.conduit.android.launch

import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore.Slot
import app.conduit.android.data.MiniAppWeb
import app.conduit.android.data.tr
import app.conduit.android.launch.MiniAppHttp.Request
import app.conduit.android.launch.MiniAppHttp.Response
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * What Conduit's local web server answers. Every request must name a saved
 * app in its Host header (`<id>-<instance>.localhost:<port>`): that keeps out
 * DNS rebinding and anyone who doesn't already know the app's unguessable
 * address. `hermes.ask` (`POST /api/ask`, or
 * `/api/ask-photos` with photos) also needs the app's own Origin,
 * which browsers set and pages can't fake, so no other site can spend the
 * app's calls. Pure Kotlin, so it's tested on the JVM.
 */
class MiniAppRoutes(
    private val port: Int,
    /** What's stored under this id. */
    private val lookup: (String) -> Slot,
    /** Conduit's accent, for apps without a theme color. */
    private val fallbackColor: () -> Int,
    /** The app's icon as PNG bytes at (size, maskable). */
    private val icon: (MiniAppRecord, Int, Boolean) -> ByteArray,
    /**
     * True when the app must only run inside Conduit: its dashboard uses App
     * Lock (whether or not it's unlocked right now) or Conduit is locked.
     */
    private val insideOnly: (MiniAppRecord) -> Boolean,
    /** Runs one `hermes.ask` with its photos in base64, blocking: (ok, reply or error). */
    private val ask: (MiniAppRecord, String, List<String>) -> Pair<Boolean, String>,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun handle(request: Request): Response {
        refusal(request)?.let { return it }
        val record = record(request) { return it }
        return if (isAsk(request)) askRoute(request, record) else file(request.path, record)
    }

    /** Why [request] is refused, or null. Reads only its path and headers, so it can come before the body. */
    fun refusal(request: Request): Response? {
        MiniAppWeb.parseHost(request.header("host"), port) ?: return Response.text(421, "Unknown host")
        val record = record(request) { return it }
        if (request.path != "/sw.js" && insideOnly(record)) return retired(request)
        if (request.method != if (isAsk(request)) "POST" else "GET") return Response.text(405, "Method not allowed")
        if (!isAsk(request)) return null
        // Browsers always send Origin on a POST fetch and pages can't change it.
        if (request.header("origin") != MiniAppWeb.origin(record, port)) return Response.text(403, "Forbidden")
        request.header("sec-fetch-site")?.let { if (it != "same-origin") return Response.text(403, "Forbidden") }
        if (request.header("content-type")?.substringBefore(';')?.trim() != "application/json") {
            return Response.text(415, "Send JSON")
        }
        return null
    }

    /** The saved app the request's Host names, while it is still that instance; [otherwise] gets the answer when there's none. */
    private inline fun record(request: Request, otherwise: (Response) -> Nothing): MiniAppRecord {
        val (id, instance) = MiniAppWeb.parseHost(request.header("host"), port) ?: otherwise(gone(request))
        return when (val slot = lookup(id)) {
            is Slot.Saved -> slot.record.takeIf { it.instance == instance } ?: otherwise(gone(request))
            Slot.Missing -> otherwise(gone(request))
            Slot.Unreadable -> otherwise(unreadable(request))
        }
    }

    private fun isAsk(request: Request) =
        request.path == MiniAppWeb.ASK_PATH || request.path == MiniAppWeb.ASK_PHOTOS_PATH

    /** The app was removed (or replaced): pages get a notice, the service worker sees 410 and forgets the app. */
    private fun gone(request: Request): Response =
        if (isAsk(request)) answer(410, false, tr("This app was removed"))
        else Response.text(410, MiniAppWeb.removedPage(), HTML, NO_CACHE)

    /**
     * The app may still be saved, so its copy must not forget itself or clear
     * its storage: on a 503 the service worker opens the cached page.
     */
    private fun unreadable(request: Request): Response {
        val text = tr("Conduit can't read this app right now. Try again.")
        return if (isAsk(request)) answer(503, false, text) else Response.text(503, text, headers = NO_CACHE)
    }

    /**
     * The app's dashboard uses App Lock, so no copy may run outside Conduit:
     * the page clears this copy's storage, and the service worker drops its
     * cache and unregisters on seeing 423, so it can't reopen offline.
     */
    private fun retired(request: Request): Response =
        if (isAsk(request)) answer(423, false, tr("This app now opens only inside Conduit"))
        else Response.text(423, MiniAppWeb.retiredPage(), HTML, NO_CACHE)

    private fun file(path: String, record: MiniAppRecord): Response {
        val color = fallbackColor()
        return when (path) {
            "/", "/index.html" -> Response.text(200, MiniAppWeb.page(record, color), HTML, NO_CACHE + PAGE_POLICY)
            "/manifest.webmanifest" -> Response.text(200, MiniAppWeb.manifest(record, color), "application/manifest+json", NO_CACHE)
            "/sw.js" -> Response.text(200, MiniAppWeb.serviceWorker(record, color), "text/javascript; charset=utf-8", NO_CACHE)
            else -> MiniAppWeb.iconFor(path)?.let { (size, maskable) ->
                Response(200, "image/png", icon(record, size, maskable), NO_CACHE)
            } ?: Response.text(404, "Not found")
        }
    }

    private fun askRoute(request: Request, record: MiniAppRecord): Response {
        val body = runCatching { json.parseToJsonElement(request.body.toString(Charsets.UTF_8)) as? JsonObject }.getOrNull()
        val prompt = (body?.get("prompt") as? JsonPrimitive)?.contentOrNull
            ?: return answer(400, false, tr("Nothing to send"))
        // An image that isn't text stays in the list, so the question is refused and not sent without it.
        val images = (body["images"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
        val (ok, text) = ask(record, prompt, images)
        // App Lock may have been turned on while the ask waited: retire the copy instead of answering.
        if (insideOnly(record)) return retired(request)
        return answer(200, ok, text)
    }

    private fun answer(status: Int, ok: Boolean, text: String): Response =
        Response.text(
            status,
            buildJsonObject {
                put("ok", ok)
                put("text", text)
            }.toString(),
            "application/json; charset=utf-8",
            NO_CACHE,
        )

    private companion object {
        const val HTML = "text/html; charset=utf-8"
        val NO_CACHE = mapOf("Cache-Control" to "no-cache")

        /** The page can't be framed by anyone else. */
        val PAGE_POLICY = mapOf("Content-Security-Policy" to "frame-ancestors 'self'")
    }
}
