package app.conduit.android.data

import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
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
    /** The Hermes chat `hermes.ask` reuses, so calls don't each open a new chat. */
    val sessionId: String = "",
    val sessionTurns: Int = 0,
    /**
     * Fixed for the life of one saved app and new each time an app is saved
     * from scratch (after a removal, too). It's part of the page's web origin,
     * so a removed app's leftover storage is never seen by a later app with
     * the same id, and a running page is bound to the instance it loaded.
     */
    val instance: String = "",
    /** The user's answer for each [MiniAppFeature] the page has asked for, by its id. */
    val permissions: Map<String, Boolean> = emptyMap(),
    /** Reminders the page set that haven't gone off yet, earliest first. */
    val reminders: List<MiniAppReminder> = emptyList(),
    /** Minutes between background page refreshes; 0 when none is scheduled. */
    val refreshMinutes: Int = 0,
    /** Notification tags the app has showing now. */
    val notifications: List<String> = emptyList(),
    /** What the app shows on its Quick Settings tile, once it has set one. */
    val tile: MiniAppTile? = null,
)

/** What a mini app puts on its Quick Settings tile: its own label and whether it is on. */
data class MiniAppTile(
    val label: String,
    val active: Boolean = false,
)

/** A reminder a page set: when it goes off, and what its notification says. */
data class MiniAppReminder(
    val id: String,
    /** Wall-clock time, millis since the epoch. */
    val at: Long,
    val title: String,
    val body: String,
    /** Asked for an exact alarm; Android may not allow it. */
    val exact: Boolean = false,
    /** Asked for a full-screen alert while the phone is locked. */
    val fullScreen: Boolean = false,
) {
    companion object {
        fun safeId(id: String): Boolean =
            id.length in 1..MiniAppLimits.MAX_REMINDER_ID && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
    }
}

/**
 * What a page can use of the phone in Conduit's own viewer once the user
 * allows it: as `hermes.device.<api name>`, or through the web's own API
 * ([web]), which is getUserMedia or navigator.geolocation.
 */
enum class MiniAppFeature(
    val id: String,
    val web: Boolean = false,
    /** The names `hermes.device` offers for this permission; the web's own API needs none of its own. */
    val api: List<String> = listOf(id),
    /** Keeps going while the app isn't on screen; otherwise leaving pauses it. */
    val keptWhenLeft: Boolean = false,
    /** What the page reads or does here it could send to the internet. */
    val sharesData: Boolean = false,
) {
    BRIGHTNESS("brightness"),
    SCAN("scan"),
    CAMERA("camera", web = true, api = emptyList()),
    MICROPHONE("microphone", web = true, api = emptyList()),
    LOCATION("location", web = true),
    PRECISE_LOCATION("preciseLocation", web = true),
    NOTIFY("notify", api = listOf("notify", "dismiss")),
    REMIND("remind", api = listOf("remind", "cancelReminder")),
    REFRESH("refresh", api = listOf("refresh", "cancelRefresh")),
    BACKGROUND("background", keptWhenLeft = true),
    FOREGROUND("foreground", keptWhenLeft = true),
    FULL_SCREEN("fullScreen", api = emptyList()),
    OVERLAY("overlay", keptWhenLeft = true),
    READ_NOTIFICATIONS("readNotifications", api = listOf("notifications"), sharesData = true),
    DND("dnd"),
    SPEAK("speak"),
    LISTEN("listen", sharesData = true),
    CONFIRM("confirm"),
    ROTATE("rotate"),
    VOLUME("volume"),
    BATTERY("battery"),
    TORCH("torch"),
    OPEN("open"),
    PRINT("print"),
    PIP("pip"),
    TILE("tile"),
    WALLPAPER("wallpaper"),
    ;

    /** What the user allows, in the question and next to its switch in Settings. */
    fun label(): String = when (this) {
        BRIGHTNESS -> tr("Change the screen brightness")
        SCAN -> tr("Scan codes with the camera")
        CAMERA -> tr("Use the camera")
        MICROPHONE -> tr("Use the microphone")
        LOCATION -> tr("See your approximate location")
        PRECISE_LOCATION -> tr("See your precise location")
        NOTIFY -> tr("Show notifications")
        REMIND -> tr("Set reminders")
        REFRESH -> tr("Refresh in the background")
        BACKGROUND -> tr("Keep running in the background")
        FOREGROUND -> tr("Show an ongoing notification")
        FULL_SCREEN -> tr("Show full-screen alerts")
        OVERLAY -> tr("Draw over other apps")
        READ_NOTIFICATIONS -> tr("Read notifications from other apps")
        DND -> tr("Change Do Not Disturb")
        SPEAK -> tr("Read text aloud")
        LISTEN -> tr("Turn your speech into text")
        CONFIRM -> tr("Confirm it's you with your screen lock")
        ROTATE -> tr("Lock the screen's rotation")
        VOLUME -> tr("Change the volume")
        BATTERY -> tr("See the battery's state")
        TORCH -> tr("Turn the flashlight on")
        OPEN -> tr("Open links and Settings screens")
        PRINT -> tr("Print the page")
        PIP -> tr("Show in a small window")
        TILE -> tr("Show a Quick Settings tile")
        WALLPAPER -> tr("Change the wallpaper")
    }

    companion object {
        /** The permission behind `hermes.device.<api>`, or null when there is no such call. */
        fun forApi(api: String): MiniAppFeature? =
            entries.firstOrNull { api in it.api }

        /** Every `hermes.device` call with the permission it needs, in a fixed order. */
        val METHODS: List<Pair<String, MiniAppFeature>> =
            entries.filter { !it.web }.flatMap { f -> f.api.map { it to f } }
    }
}

/** What a mini app may schedule or show, so one app can't fill the phone. */
object MiniAppLimits {
    const val MAX_REMINDERS = 10
    const val MAX_NOTIFICATIONS = 12
    const val MIN_REFRESH_MINUTES = 15
    const val MAX_REFRESH_MINUTES = 24 * 60
    const val MAX_TITLE = 100
    const val MAX_BODY = 1_000
    const val MAX_OVERLAY = 200
    const val MAX_TAG = 40
    const val MAX_REMINDER_ID = 32
    const val MAX_REMINDER_AHEAD_MS = 366L * 24 * 60 * 60 * 1000
    const val MAX_NOTIFICATIONS_READ = 50
    const val MAX_TILE_LABEL = 24
    /** The largest image a page may use as the wallpaper, once decoded. */
    const val MAX_WALLPAPER_BYTES = 2 * 1024 * 1024
}

object MiniAppParse {
    /** Characters in the longest page: more than a model writes in one reply. */
    const val MAX_HTML = 1_000_000
    const val MAX_TITLE = 40
    /** UTF-16 units in the longest icon accepted (family and flag emoji run long). */
    const val MAX_ICON_UNITS = 16
    const val MAX_ID = 40

    private const val MAX_METAS = 64
    private val WHITESPACE = Regex("""\s+""")
    private val TAG = Regex("""<[a-zA-Z!]""")
    // The lookbehind lets only the first letter of a run start a name, so a long run costs linear time, not quadratic.
    private val ATTR = Regex("""(?<![a-zA-Z-])([a-zA-Z-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val HEX_COLOR = Regex("""#[0-9a-fA-F]{6}""")
    private val DOCTYPE = Regex("""^\s*<!doctype[^>]*>""", RegexOption.IGNORE_CASE)

    /** The page in a ```conduit-app fence; null when it isn't usable HTML. */
    fun parse(html: String): MiniAppSpec? {
        val page = html.trim()
        if (page.isEmpty() || page.length > MAX_HTML || !TAG.containsMatchIn(page)) return null
        val metas = metaTags(page).take(MAX_METAS).map(::attributes).toList()
        fun meta(name: String) = metas.firstOrNull { it["name"].equals(name, ignoreCase = true) }
            ?.get("content")?.trim()?.takeIf { it.isNotEmpty() }
        val title = titleText(page)?.let(::decodeEntities)?.replace(WHITESPACE, " ")?.trim()?.takeIf { it.isNotEmpty() }
        return MiniAppSpec(
            id = meta("conduit-app-id")?.lowercase(Locale.US)?.takeIf(::isSafeId) ?: contentId(page),
            title = cut(title ?: "Mini app", MAX_TITLE),
            icon = meta("conduit-app-icon")?.let(::icon),
            color = meta("theme-color")?.takeIf { HEX_COLOR.matches(it) }
                ?.let { (0xFF000000 or it.substring(1).toLong(16)).toInt() },
            html = page,
        )
    }

    /**
     * The page's `<meta ...>` tags, in one forward pass: each search starts
     * where the last tag ended, and an unterminated tag ends the scan, so a
     * page full of `<meta` without `>` costs linear time, not quadratic.
     */
    internal fun metaTags(page: String): Sequence<String> = sequence {
        var from = 0
        while (true) {
            val start = page.indexOf("<meta", from, ignoreCase = true)
            if (start < 0) break
            val next = page.getOrNull(start + 5)
            if (next != null && (next.isLetterOrDigit() || next == '-')) {
                from = start + 5
                continue
            }
            val end = page.indexOf('>', start)
            if (end < 0) break
            yield(page.substring(start, end + 1))
            from = end + 1
        }
    }

    /** The first `<title>`'s text, found with three forward searches (no backtracking). */
    private fun titleText(page: String): String? {
        var from = 0
        while (true) {
            val open = page.indexOf("<title", from, ignoreCase = true)
            if (open < 0) return null
            val next = page.getOrNull(open + 6)
            if (next != null && (next.isLetterOrDigit() || next == '-')) {
                from = open + 6
                continue
            }
            val bodyStart = page.indexOf('>', open)
            if (bodyStart < 0) return null
            val close = page.indexOf("</title", bodyStart, ignoreCase = true)
            return if (close < 0) null else page.substring(bodyStart + 1, close)
        }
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

    /**
     * The page's own origin: its storage is kept apart from every other mini
     * app's, and from earlier apps that had the same id ([MiniAppRecord.instance]).
     */
    fun origin(id: String, instance: String): String =
        if (instance.isEmpty()) "https://$id.mini-app.invalid" else "https://$id-$instance.mini-app.invalid"

    /**
     * A new [MiniAppRecord.instance]: 16 hex digits (64 random bits). It's
     * part of the app's web address, which doubles as its key on Conduit's
     * local web server, so it must be unguessable; with a 40-character id the
     * host label stays at 57 of DNS's 63 characters.
     */
    fun newInstance(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    /**
     * The page with the `window.hermes` shim as its very first script: right
     * after a leading doctype (so the page keeps standards mode), else at the
     * start. It never searches the page for a tag, so text like `'<head>'`
     * inside the page's own scripts can't move it; a script before `<html>`
     * still runs first, in the document's head.
     *
     * A `form-action 'none'` policy comes first, so a form can never submit
     * and navigate the viewer away (JavaScript `onsubmit` handlers still
     * run). That holds however early a response arrives, unlike checks in
     * `onPageStarted`.
     */
    fun withBridge(html: String, bridgeName: String, lacking: Set<MiniAppFeature> = emptySet(), barcodeDetector: Boolean = true): String =
        withHead(html, NO_FORMS + "<script>${if (barcodeDetector) "" else "delete window.BarcodeDetector;"}${bridgeScript(bridgeName, lacking)}</script>")

    /** The page's answer to whether it opened the file input itself ([bridgeScript]). */
    const val PICKED = "ConduitPicked"

    const val NO_FORMS = """<meta http-equiv="Content-Security-Policy" content="form-action 'none'">"""

    /**
     * The page with [head] placed first: right after a leading doctype, else
     * at the very start. The parser puts elements before `<html>` into the
     * document's head, ahead of the page's own head content.
     */
    fun withHead(html: String, head: String): String {
        DOCTYPE.find(html)?.let { return html.substring(0, it.range.last + 1) + head + html.substring(it.range.last + 1) }
        return head + html
    }

    /**
     * `hermes.ask(prompt)` resolves with the agent's reply text, or rejects
     * with an Error whose message says why (limit reached, no connection).
     * `hermes.ask(prompt, { images: [file] })` sends photos with it
     * ([MiniAppPhotos.SCRIPT]); `hermes.maxImages` says how many it takes.
     * `hermes.device` has a function for each [MiniAppFeature] the web has no
     * API for. It resolves with its result, or with a function that ends what
     * goes on. `hermes.device.features` leaves out what this phone is [lacking].
     * It talks to Conduit through a web message listener (`window.<bridgeName>`)
     * that Android only gives this app's own origin, top frame only. Without
     * it (an old WebView), every call rejects.
     *
     * `navigator.geolocation` asks Conduit too. WebView's own gives every page
     * the precise position as soon as Conduit may have it, so it stays refused.
     *
     * `window.$PICKED()` tells Conduit whether this page itself has just opened a
     * file input: Android doesn't say if one was in an iframe, whose clicks this
     * page never sees. An input outside the document is clicked by script only.
     */
    private fun bridgeScript(bridgeName: String, lacking: Set<MiniAppFeature>): String = """
        (function(){var n=0,w={};var b=window.$bridgeName;
        if(b){b.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}var p=w[m.id];if(!p)return;
        if(m.event){p[2](m.event);return;}
        if(!m.ok||!p[2])delete w[m.id];
        if(!m.ok){var x=new Error(m.text);x.code=m.code;(p[3]||p[1])(x);return;}
        p[0](m.stops?function(){delete w[m.id];b.postMessage(JSON.stringify({stop:m.id}));}:'value' in m?m.value:m.text);};}
        ${MiniAppPhotos.SCRIPT}
        function send(m,got,lost){return new Promise(function(res,rej){if(!b){rej(new Error("This phone's WebView is too old for this"));return;}m.id=String(++n);w[m.id]=[res,rej,got,lost];b.postMessage(JSON.stringify(m));});}
        var d={},f=[${ids(MiniAppFeature.entries.filter { !it.web })}],no=[${ids(lacking)}],p=[${methods()}];
        p.forEach(function(x){d[x[0]]=function(o,g){return send({device:x[0],options:o},g);};});d.features=Object.freeze(b?f.filter(function(k){return no.indexOf(k)<0;}):[]);
        $GEOLOCATION
        window.hermes=Object.freeze({device:Object.freeze(d),maxImages:${MiniAppPhotos.MAX_PHOTOS},ask:function(prompt,o){var m={prompt:String(prompt)};if(!o||o.images==null)return send(m);return photos(o).then(function(l){m.images=l;return send(m);});}});
        var at=0;function own(e){if(e&&e.type==='file')at=Date.now();}
        addEventListener('click',function(e){own(e.composedPath()[0]);},true);
        [[HTMLElement,'click'],[HTMLInputElement,'showPicker']].forEach(function(k){var p=k[0].prototype,f=p[k[1]];if(f)p[k[1]]=function(){own(this);return f.apply(this,arguments);};});
        window.$PICKED=function(){var ok=Date.now()-at<30000;at=0;return ok;};
        })();
    """.trimIndent().replace("\n", "")

    private fun ids(features: Collection<MiniAppFeature>) = features.joinToString(",") { "'${it.id}'" }

    /** Each `hermes.device` call and the permission it needs, as JS pairs. */
    private fun methods() = MiniAppFeature.METHODS.joinToString(",") { (api, feature) -> "['$api','${feature.id}']" }

    /**
     * The web's geolocation over the bridge. `enableHighAccuracy` asks for the
     * precise position and, if that is refused, for the approximate one.
     */
    private val GEOLOCATION = """
        function place(ok,bad,o,once){o=o||{};var stop,over=false,t;
        function end(){over=true;clearTimeout(t);if(stop)stop();}
        function fail(c,s){if(over)return;if(once||c===1)end();if(bad)bad({code:c,message:s,PERMISSION_DENIED:1,POSITION_UNAVAILABLE:2,TIMEOUT:3});}
        function wait(){clearTimeout(t);if(o.timeout<Infinity)t=setTimeout(function(){fail(3,'Timeout expired');},Math.max(0,o.timeout));}
        function go(k){send({device:k},function(p){if(over)return;if(p.code){fail(p.code,p.message);return;}once?end():wait();ok(p);},
        function(e){k==='location'||e.code!==1||over?fail(e.code,e.message):(clearTimeout(t),go('location'));})
        .then(function(s){stop=s;over?s():wait();});}
        go(o.enableHighAccuracy?'${MiniAppFeature.PRECISE_LOCATION.id}':'${MiniAppFeature.LOCATION.id}');return end;}
        var ps={},pn=0;
        if(b&&navigator.geolocation)Object.defineProperty(navigator,'geolocation',{value:Object.freeze({
        getCurrentPosition:function(ok,bad,o){place(ok,bad,o,true);},
        watchPosition:function(ok,bad,o){ps[++pn]=place(ok,bad,o);return pn;},
        clearWatch:function(i){if(ps[i])ps[i]();delete ps[i];}})});
    """

    private fun attributes(tag: String): Map<String, String> =
        ATTR.findAll(tag).associate { it.groupValues[1].lowercase(Locale.US) to decodeEntities(it.groupValues[2] + it.groupValues[3]) }

    private fun decodeEntities(text: String): String =
        text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

    /**
     * At most [max] UTF-16 units of [text], cut only between whole characters
     * as people see them (grapheme clusters), so an emoji or accented letter
     * is never split; a first cluster longer than [max] gives an empty string.
     */
    internal fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        var end = 0
        while (end < text.length) {
            val next = clusterEnd(text, end)
            if (next > max) break
            end = next
        }
        return text.substring(0, end).trimEnd()
    }

    /** The icon: the first character as people see it (a ZWJ emoji counts as one), if it isn't too long. */
    private fun icon(text: String): String? {
        if (text.isEmpty()) return null
        return text.substring(0, clusterEnd(text, 0)).takeIf { it.length <= MAX_ICON_UNITS && it.isNotBlank() }
    }

    /**
     * Where the grapheme cluster starting at [start] ends. Deliberately simple
     * and the same on every JVM (JDK 17's BreakIterator splits ZWJ emoji): a
     * code point plus any combining marks, variation selectors, skin tones,
     * keycaps and tag characters, joined across zero-width joiners, with
     * regional-indicator flags taken in pairs.
     */
    internal fun clusterEnd(text: String, start: Int): Int {
        var i = start + Character.charCount(text.codePointAt(start))
        val first = text.codePointAt(start)
        var prev = first
        if (isRegionalIndicator(first) && i < text.length && isRegionalIndicator(text.codePointAt(i))) {
            prev = text.codePointAt(i)
            i += Character.charCount(prev)
        }
        while (i < text.length) {
            val cp = text.codePointAt(i)
            when {
                isExtender(cp) -> { i += Character.charCount(cp); prev = cp }
                cp == ZWJ && i + 1 < text.length -> {
                    i += 1
                    prev = text.codePointAt(i)
                    i += Character.charCount(prev)
                }
                joinsHangul(prev, cp) -> { i += Character.charCount(cp); prev = cp }
                else -> break
            }
        }
        return i
    }

    private const val ZWJ = 0x200D

    private fun isRegionalIndicator(cp: Int) = cp in 0x1F1E6..0x1F1FF

    /** Hangul syllable classes for grapheme joining: L, V, T, LV, LVT (UAX #29). */
    private fun hangulClass(cp: Int): Int = when {
        cp in 0x1100..0x115F || cp in 0xA960..0xA97C -> 1
        cp in 0x1160..0x11A7 || cp in 0xD7B0..0xD7C6 -> 2
        cp in 0x11A8..0x11FF || cp in 0xD7CB..0xD7FB -> 3
        cp in 0xAC00..0xD7A3 -> if ((cp - 0xAC00) % 28 == 0) 4 else 5
        else -> 0
    }

    private fun joinsHangul(prev: Int, next: Int): Boolean = when (hangulClass(prev)) {
        1 -> hangulClass(next).let { it == 1 || it == 2 || it == 4 || it == 5 }
        2 -> hangulClass(next).let { it == 2 || it == 3 }
        3 -> hangulClass(next) == 3
        4 -> hangulClass(next).let { it == 2 || it == 3 }
        5 -> hangulClass(next) == 3
        else -> false
    }

    private fun isExtender(cp: Int): Boolean =
        cp in 0xFE00..0xFE0F || cp in 0x1F3FB..0x1F3FF || cp == 0x20E3 || cp in 0xE0020..0xE007F ||
            Character.getType(cp).let {
                it == Character.NON_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() ||
                    it == Character.COMBINING_SPACING_MARK.toInt()
            }
}

object MiniAppLogic {
    /** Each mini app may call the agent at most this many times a day, as a widget may. */
    const val DAILY_CALL_CAP = AgentWidgetLogic.DAILY_CALL_CAP

    /** `hermes.ask` starts a fresh Hermes chat after this many calls, so one chat never grows long. */
    const val MAX_SESSION_TURNS = 12

    /** The chat the next call should continue, or null to start a new one. */
    fun reusableSession(record: MiniAppRecord): String? =
        record.sessionId.takeIf { it.isNotBlank() && record.sessionTurns < MAX_SESSION_TURNS }

    /** After a call answered in [sessionId]: one more turn there, or turn 1 of a new chat. */
    fun noteSession(record: MiniAppRecord, sessionId: String, reused: Boolean): MiniAppRecord =
        if (reused && sessionId == record.sessionId) record.copy(sessionTurns = record.sessionTurns + 1)
        else record.copy(sessionId = sessionId, sessionTurns = 1)

    /**
     * Black or white for the icon's glyph on [background], whichever has the
     * higher WCAG contrast, so a light `theme-color` still gets a readable icon.
     */
    fun glyphColor(background: Int): Int {
        fun channel(shift: Int): Double {
            val c = ((background shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        val luminance = 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        val withWhite = 1.05 / (luminance + 0.05)
        val withBlack = (luminance + 0.05) / 0.05
        return if (withBlack > withWhite) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }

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
        put("sessionId", record.sessionId)
        put("sessionTurns", record.sessionTurns)
        put("instance", record.instance)
        put("permissions", buildJsonObject { record.permissions.forEach { (feature, allowed) -> put(feature, allowed) } })
        put("reminders", buildJsonArray {
            record.reminders.forEach { r ->
                add(buildJsonObject {
                    put("id", r.id)
                    put("at", r.at)
                    put("title", r.title)
                    put("body", r.body)
                    put("exact", r.exact)
                    put("fullScreen", r.fullScreen)
                })
            }
        })
        put("refreshMinutes", record.refreshMinutes)
        put("notifications", buildJsonArray { record.notifications.forEach { add(JsonPrimitive(it)) } })
        record.tile?.let { t ->
            put("tile", buildJsonObject { put("label", t.label); put("active", t.active) })
        }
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
            sessionId = string("sessionId").orEmpty(),
            sessionTurns = string("sessionTurns")?.toIntOrNull() ?: 0,
            instance = string("instance").orEmpty(),
            permissions = (obj["permissions"] as? JsonObject).orEmpty()
                .mapNotNull { (feature, answer) -> (answer as? JsonPrimitive)?.booleanOrNull?.let { feature to it } }.toMap(),
            reminders = decodeReminders(obj["reminders"]),
            refreshMinutes = string("refreshMinutes")?.toIntOrNull()
                ?.takeIf { it in MiniAppLimits.MIN_REFRESH_MINUTES..MiniAppLimits.MAX_REFRESH_MINUTES } ?: 0,
            notifications = decodeNotifications(obj["notifications"]),
            tile = decodeTile(obj["tile"]),
        )
    }

    /** A tile whose label can't be shown as it was stored is no tile. */
    private fun decodeTile(element: JsonElement?): MiniAppTile? {
        val obj = element as? JsonObject ?: return null
        val label = (obj["label"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.let { MiniAppParse.cut(it, MiniAppLimits.MAX_TILE_LABEL) }?.takeIf { it.isNotBlank() } ?: return null
        return MiniAppTile(label, (obj["active"] as? JsonPrimitive)?.booleanOrNull == true)
    }

    private fun decodeReminders(element: JsonElement?): List<MiniAppReminder> =
        (element as? JsonArray).orEmpty().mapNotNull { el ->
            val r = el as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (r[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val id = text("id")?.takeIf(MiniAppReminder::safeId) ?: return@mapNotNull null
            val at = (r["at"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            MiniAppReminder(
                id = id,
                at = at,
                title = MiniAppParse.cut(text("title").orEmpty(), MiniAppLimits.MAX_TITLE),
                body = MiniAppParse.cut(text("body").orEmpty(), MiniAppLimits.MAX_BODY),
                exact = (r["exact"] as? JsonPrimitive)?.booleanOrNull == true,
                fullScreen = (r["fullScreen"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }.distinctBy { it.id }.take(MiniAppLimits.MAX_REMINDERS)

    private fun decodeNotifications(element: JsonElement?): List<String> {
        val tags = (element as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.takeIf(MiniAppNotifyTags::valid) }
            .distinct()
        val (reminders, ordinary) = tags.partition(MiniAppNotifyTags::isReminder)
        return ordinary.take(MiniAppLimits.MAX_NOTIFICATIONS) + reminders.take(MiniAppLimits.MAX_REMINDERS)
    }
}

/** What a notification tag may be: short, and part of no other app's state. */
internal object MiniAppNotifyTags {
    /** How every tag a fired reminder leaves behind starts; a page can't choose a tag that starts this way. */
    const val REMINDER_PREFIX = "r-"

    fun valid(tag: String) = tag.length in 1..MiniAppLimits.MAX_TAG &&
        tag.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }

    fun isReminder(tag: String) = tag.startsWith(REMINDER_PREFIX)

    /** The tag a reminder's notification carries, so it can be found again. Fits [MAX_TAG] even for the longest reminder id. */
    fun forReminder(reminderId: String) = REMINDER_PREFIX + reminderId
}
