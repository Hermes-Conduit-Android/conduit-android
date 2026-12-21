package app.conduit.android.data

import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * An agent-built mini app: one self-contained HTML page the agent wrote in a
 * ```conduit-app fence. Conduit keeps it on the phone, opens it full screen,
 * and can pin it to the home screen as its own icon.
 *
 * Everything but the page comes from its own tags: `<title>`, and the
 * optional `<meta name="conduit-app-id">` (reuse it to update an app; without
 * one the id comes from the page itself, so the same page is the same app),
 * `<meta name="conduit-app-icon">` (an emoji or short text drawn on the icon)
 * and `<meta name="theme-color">` (`#rrggbb`, the icon's background).
 */
data class MiniAppSpec(
    val id: String,
    val title: String,
    val icon: String?,
    val color: Int?,
    val html: String,
) {
    companion object {
        const val FENCE_LANGUAGE = "conduit-app"
    }
}

data class MiniAppRecord(
    val id: String,
    val spec: MiniAppSpec,
    val dashboardId: String,
    val profile: String,
    val createdAt: Long,
    val callsDate: String = "",
    val callsToday: Int = 0,
)

object MiniAppParse {
    const val MAX_HTML = 200_000
    const val MAX_TITLE = 40
    const val MAX_ICON = 4
    const val MAX_ID = 40

    private val TAG = Regex("""<[a-zA-Z!]""")
    private val TITLE = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val META = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("""([a-zA-Z-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val HEX_COLOR = Regex("""#[0-9a-fA-F]{6}""")
    private val HEAD = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val DOCTYPE = Regex("""^\s*<!doctype[^>]*>""", RegexOption.IGNORE_CASE)

    /** The page in a ```conduit-app fence; null when it isn't usable HTML. */
    fun parse(html: String): MiniAppSpec? {
        val page = html.trim()
        if (page.isEmpty() || page.length > MAX_HTML || !TAG.containsMatchIn(page)) return null
        val metas = META.findAll(page).map { attributes(it.value) }.toList()
        fun meta(name: String) = metas.firstOrNull { it["name"].equals(name, ignoreCase = true) }
            ?.get("content")?.trim()?.takeIf { it.isNotEmpty() }
        val title = TITLE.find(page)?.groupValues?.get(1)?.let(::decodeEntities)?.trim()?.takeIf { it.isNotEmpty() }
        return MiniAppSpec(
            id = meta("conduit-app-id")?.lowercase(Locale.US)?.takeIf(::isSafeId) ?: contentId(page),
            title = cut(title ?: "Mini app", MAX_TITLE),
            icon = meta("conduit-app-icon")?.let { cut(it, MAX_ICON) },
            color = meta("theme-color")?.takeIf { HEX_COLOR.matches(it) }
                ?.let { (0xFF000000 or it.substring(1).toLong(16)).toInt() },
            html = page,
        )
    }

    /** Ids name a web origin (`https://<id>.mini-app.invalid`), so they stay a plain hostname label. */
    fun isSafeId(id: String): Boolean =
        id.length in 1..MAX_ID && id.first().isLetterOrDigit() && id.last().isLetterOrDigit() &&
            id.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

    /** The id for [id] on a dashboard where another dashboard already owns [id]. */
    fun scopedId(id: String, dashboardId: String): String = "app-" + hash("$dashboardId\n$id")

    private fun contentId(page: String): String = "app-" + hash(page)

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    /** The page's own origin: its storage is kept apart from every other mini app's. */
    fun origin(id: String): String = "https://$id.mini-app.invalid"

    /**
     * The page with the `window.hermes` shim as the first script in `<head>`
     * (after the doctype, so the page keeps standards mode).
     */
    fun withBridge(html: String, bridgeName: String): String {
        val script = "<script>${bridgeScript(bridgeName)}</script>"
        HEAD.find(html)?.let { return html.substring(0, it.range.last + 1) + script + html.substring(it.range.last + 1) }
        DOCTYPE.find(html)?.let { return html.substring(0, it.range.last + 1) + script + html.substring(it.range.last + 1) }
        return script + html
    }

    /**
     * `hermes.ask(prompt)` resolves with the agent's reply text, or rejects
     * with an Error whose message says why (limit reached, no connection).
     */
    private fun bridgeScript(bridgeName: String): String = """
        (function(){var n=0,w={};var b=window.$bridgeName;
        window.__conduitDone=function(id,ok,text){var p=w[id];if(!p)return;delete w[id];ok?p[0](text):p[1](new Error(text));};
        window.hermes=Object.freeze({ask:function(prompt){return new Promise(function(res,rej){var id=String(++n);w[id]=[res,rej];b.ask(id,String(prompt));});}});
        })();
    """.trimIndent().replace("\n", "")

    private fun attributes(tag: String): Map<String, String> =
        ATTR.findAll(tag).associate { it.groupValues[1].lowercase(Locale.US) to decodeEntities(it.groupValues[2] + it.groupValues[3]) }

    private fun decodeEntities(text: String): String =
        text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

    private fun cut(text: String, max: Int): String =
        if (text.length <= max) text else text.substring(0, max).trimEnd()
}

object MiniAppLogic {
    /** Each mini app may call the agent at most this many times a day, as a widget may. */
    const val DAILY_CALL_CAP = AgentWidgetLogic.DAILY_CALL_CAP

    fun callsToday(record: MiniAppRecord, today: String): Int =
        if (record.callsDate == today) record.callsToday else 0

    fun canCall(record: MiniAppRecord, today: String): Boolean = callsToday(record, today) < DAILY_CALL_CAP

    fun recordCall(record: MiniAppRecord, today: String): MiniAppRecord =
        record.copy(callsDate = today, callsToday = callsToday(record, today) + 1)
}

object MiniAppCodec {
    fun encode(record: MiniAppRecord): String = buildJsonObject {
        put("id", record.id)
        put("html", record.spec.html)
        put("dashboardId", record.dashboardId)
        put("profile", record.profile)
        put("createdAt", record.createdAt)
        put("callsDate", record.callsDate)
        put("callsToday", record.callsToday)
    }.toString()

    /** The stored page is parsed again, so a record can't hold anything a chat card couldn't. */
    fun decode(raw: String): MiniAppRecord? {
        val obj = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        fun string(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
        val id = string("id")?.takeIf(MiniAppParse::isSafeId) ?: return null
        val spec = string("html")?.let(MiniAppParse::parse) ?: return null
        return MiniAppRecord(
            id = id,
            spec = spec.copy(id = id),
            dashboardId = string("dashboardId").orEmpty(),
            profile = string("profile")?.ifEmpty { null } ?: "default",
            createdAt = string("createdAt")?.toLongOrNull() ?: 0L,
            callsDate = string("callsDate").orEmpty(),
            callsToday = string("callsToday")?.toIntOrNull() ?: 0,
        )
    }
}
