package app.conduit.android.data

import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
    /** The folder the user picked for the app (a document tree URI), or empty. */
    val folder: String = "",
    /** Wi-Fi network names this app suggested through `wifiSuggest`, so its list and removal stay its own. */
    val wifiSuggestions: List<String> = emptyList(),
)

/**
 * What a page can use of the phone in Conduit's own viewer once the user
 * allows it: as `hermes.device.<id>`, or through the web's own API ([web]),
 * which is getUserMedia or navigator.geolocation.
 *
 * [oneOff] answers once with its value, rather than starting something with a
 * stop function. [sensitive] features hand the page what the phone holds, so
 * its question also says the app can send it to the internet. [callable]
 * features have a `hermes.device.<id>` call; the others are only a switch the
 * user can turn on, such as "without asking" for the acts that ask each time
 * ([ALWAYS]).
 */
enum class MiniAppFeature(
    val id: String,
    val web: Boolean = false,
    val oneOff: Boolean = false,
    val sensitive: Boolean = false,
    val callable: Boolean = true,
) {
    BRIGHTNESS("brightness"),
    SCAN("scan", oneOff = true),
    CAMERA("camera", web = true, sensitive = true),
    MICROPHONE("microphone", web = true, sensitive = true),
    LOCATION("location", web = true, sensitive = true),
    PRECISE_LOCATION("preciseLocation", web = true, sensitive = true),
    CLIPBOARD_READ("clipboardRead", oneOff = true, sensitive = true),
    CLIPBOARD_WRITE("clipboardWrite", oneOff = true),
    SHARE_IN("shareIn", oneOff = true, sensitive = true),
    MEDIA("media", oneOff = true, sensitive = true),
    FOLDER("folder", oneOff = true, sensitive = true),
    ALL_FILES("allFiles", oneOff = true, sensitive = true),
    CONTACTS_PICK("contactsPick", oneOff = true, sensitive = true),
    CONTACTS("contacts", oneOff = true, sensitive = true),
    CONTACTS_WRITE("contactsWrite", oneOff = true, sensitive = true),
    CONTACTS_DELETE("contactsDelete", oneOff = true, sensitive = true),
    CONTACTS_DELETE_ALWAYS("contactsDeleteAlways", sensitive = true, callable = false),
    CALENDAR("calendar", oneOff = true, sensitive = true),
    CALENDAR_WRITE("calendarWrite", oneOff = true, sensitive = true),
    CALENDAR_DELETE("calendarDelete", oneOff = true, sensitive = true),
    CALENDAR_DELETE_ALWAYS("calendarDeleteAlways", sensitive = true, callable = false),
    EMAIL("email", oneOff = true),
    SMS("sms", oneOff = true, sensitive = true),
    SMS_WATCH("smsWatch", sensitive = true),
    SMS_SEND("smsSend", oneOff = true, sensitive = true),
    SMS_SEND_ALWAYS("smsSendAlways", sensitive = true, callable = false),
    CALL_PLACE("callPlace", oneOff = true, sensitive = true),
    CALL_PLACE_ALWAYS("callPlaceAlways", sensitive = true, callable = false),
    CALL_ANSWER("callAnswer", oneOff = true, sensitive = true),
    PHONE("phone", oneOff = true, sensitive = true),
    CALL_LOG("callLog", oneOff = true, sensitive = true),
    CALL_LOG_ADD("callLogAdd", oneOff = true, sensitive = true),
    CALL_LOG_DELETE("callLogDelete", oneOff = true, sensitive = true),
    CALL_LOG_DELETE_ALWAYS("callLogDeleteAlways", sensitive = true, callable = false),
    ACCOUNTS("accounts", oneOff = true, sensitive = true),
    LOCAL_NETWORK("localNetwork", oneOff = true, sensitive = true),
    LOCAL_NETWORK_WATCH("localNetworkWatch", sensitive = true),
    WIFI("wifi", oneOff = true, sensitive = true),
    WIFI_DIRECT("wifiDirect", oneOff = true, sensitive = true),
    WIFI_SUGGEST("wifiSuggest", oneOff = true, sensitive = true),
    INFRARED("ir", oneOff = true),
    BLUETOOTH_SCAN("bluetoothScan", sensitive = true),
    BLUETOOTH_CONNECT("bluetoothConnect", oneOff = true, sensitive = true),
    BLUETOOTH_NOTIFY("bluetoothNotify", sensitive = true),
    BLUETOOTH_ADVERTISE("bluetoothAdvertise", sensitive = true),
    NFC("nfc", sensitive = true),
    NFC_EMULATE("nfcEmulate", sensitive = true),
    NFC_REPLY("nfcReply", oneOff = true, sensitive = true),
    USB("usb", oneOff = true, sensitive = true),
    MIDI("midi", oneOff = true),
    MIDI_LISTEN("midiListen"),
    SPEAK("speak"),
    LISTEN("listen", sensitive = true),
    CONFIRM("confirm", oneOff = true),
    ROTATE("rotate"),
    VOLUME("volume", oneOff = true),
    BATTERY("battery", oneOff = true),
    TORCH("torch"),
    OPEN("open", oneOff = true),
    PRINT("print", oneOff = true),
    PIP("pip", oneOff = true),
    ;

    /** What the user allows, in the question and next to its switch in Settings. */
    fun label(): String = when (this) {
        BRIGHTNESS -> tr("Change the screen brightness")
        SCAN -> tr("Scan codes with the camera")
        CAMERA -> tr("Use the camera")
        MICROPHONE -> tr("Use the microphone")
        LOCATION -> tr("See your approximate location")
        PRECISE_LOCATION -> tr("See your precise location")
        CLIPBOARD_READ -> tr("Read your clipboard")
        CLIPBOARD_WRITE -> tr("Write to your clipboard")
        SHARE_IN -> tr("Receive things you share")
        MEDIA -> tr("See all your photos, videos and music")
        FOLDER -> tr("Use a folder you choose")
        ALL_FILES -> tr("Use all files on this phone")
        CONTACTS_PICK -> tr("Pick one of your contacts")
        CONTACTS -> tr("Read your contacts")
        CONTACTS_WRITE -> tr("Add and change contacts")
        CONTACTS_DELETE -> tr("Delete contacts")
        CONTACTS_DELETE_ALWAYS -> tr("Delete contacts without asking")
        CALENDAR -> tr("Read your calendar")
        CALENDAR_WRITE -> tr("Add and change calendar events")
        CALENDAR_DELETE -> tr("Delete calendar events")
        CALENDAR_DELETE_ALWAYS -> tr("Delete calendar events without asking")
        EMAIL -> tr("Write an email in your mail app")
        SMS -> tr("Read your texts")
        SMS_WATCH -> tr("Read texts as they arrive")
        SMS_SEND -> tr("Send texts")
        SMS_SEND_ALWAYS -> tr("Send texts without asking")
        CALL_PLACE -> tr("Make phone calls")
        CALL_PLACE_ALWAYS -> tr("Make phone calls without asking")
        CALL_ANSWER -> tr("Answer and end calls")
        PHONE -> tr("See phone state and your number")
        CALL_LOG -> tr("Read your call log")
        CALL_LOG_ADD -> tr("Write to your call log")
        CALL_LOG_DELETE -> tr("Delete from your call log")
        CALL_LOG_DELETE_ALWAYS -> tr("Delete from your call log without asking")
        ACCOUNTS -> tr("See the accounts on this phone")
        LOCAL_NETWORK, LOCAL_NETWORK_WATCH -> tr("Reach devices on your network")
        WIFI -> tr("See the Wi-Fi networks nearby")
        WIFI_DIRECT -> tr("Find and join nearby devices with Wi-Fi Direct")
        WIFI_SUGGEST -> tr("Suggest Wi-Fi networks to join")
        INFRARED -> tr("Send infrared signals")
        BLUETOOTH_SCAN -> tr("Look for nearby Bluetooth devices")
        BLUETOOTH_CONNECT, BLUETOOTH_NOTIFY -> tr("Connect to a Bluetooth device")
        BLUETOOTH_ADVERTISE -> tr("Be seen by nearby Bluetooth devices")
        NFC -> tr("Read and write NFC tags")
        NFC_EMULATE, NFC_REPLY -> tr("Emulate an NFC card")
        USB -> tr("Use USB devices")
        MIDI, MIDI_LISTEN -> tr("Use MIDI devices")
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
    }

    /** What the question adds that isn't clear from [label], or null. */
    fun note(): String? = when (this) {
        CONTACTS_DELETE, CALENDAR_DELETE, CALL_LOG_DELETE -> tr("Deleted items can't be brought back.")
        SMS_SEND -> tr("Sending a text may cost money.")
        CALL_PLACE -> tr("Calls may cost money.")
        LOCAL_NETWORK, LOCAL_NETWORK_WATCH -> tr("It can connect to devices at home or work, like a TV, printer or router, and receive what they send.")
        WIFI -> tr("It can see the network you're on and the ones around you.")
        WIFI_DIRECT -> tr("It can find devices near you that use Wi-Fi Direct and join them.")
        WIFI_SUGGEST -> tr("Your phone may join a network the app suggests when you're nearby.")
        INFRARED -> tr("It can control TVs, air conditioners and other devices in the room.")
        BLUETOOTH_SCAN -> tr("It can see nearby devices by their Bluetooth name and address.")
        BLUETOOTH_CONNECT, BLUETOOTH_NOTIFY -> tr("It can use the one device you pick and read or change what that device offers.")
        BLUETOOTH_ADVERTISE -> tr("Other nearby devices can see this phone as the app names it.")
        NFC -> tr("It can read tags you hold to the phone and write to them while the app is open.")
        NFC_EMULATE, NFC_REPLY -> tr("A card reader you hold the phone to can talk to the app as if it were a card.")
        USB -> tr("It can use a USB device you connect.")
        else -> null
    }

    companion object {
        /**
         * Features whose every use asks the user first, unless they chose the
         * "without asking" switch of the same act for this app.
         */
        val ALWAYS: Map<MiniAppFeature, MiniAppFeature> = mapOf(
            CONTACTS_DELETE to CONTACTS_DELETE_ALWAYS,
            CALENDAR_DELETE to CALENDAR_DELETE_ALWAYS,
            SMS_SEND to SMS_SEND_ALWAYS,
            CALL_PLACE to CALL_PLACE_ALWAYS,
            CALL_LOG_DELETE to CALL_LOG_DELETE_ALWAYS,
        )

        /**
         * Features that share another's answer: one question, one switch in
         * Settings, and one stored yes covers both (watching a network is the
         * same permission as reaching it).
         */
        val SHARED: Map<MiniAppFeature, MiniAppFeature> = mapOf(
            LOCAL_NETWORK_WATCH to LOCAL_NETWORK,
            BLUETOOTH_NOTIFY to BLUETOOTH_CONNECT,
            NFC_REPLY to NFC_EMULATE,
            MIDI_LISTEN to MIDI,
        )

        /** The feature whose answer covers [feature]: itself, or the one it shares. */
        fun canonical(feature: MiniAppFeature): MiniAppFeature = SHARED[feature] ?: feature
    }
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
     * Saving and sharing files, what was shared in, and the clipboard are in
     * [MiniAppFilesScript.SCRIPT]; `hermes.files.save`, `hermes.shared` and the
     * `navigator.share` and `navigator.clipboard` shims only exist with the bridge.
     *
     * `window.$PICKED()` tells Conduit whether this page itself has just opened a
     * file input: Android doesn't say if one was in an iframe, whose clicks this
     * page never sees. An input outside the document is clicked by script only.
     */
    private fun bridgeScript(bridgeName: String, lacking: Set<MiniAppFeature>): String = """
        (function(){var n=0,w={};var b=window.$bridgeName;
        if(b){b.onmessage=function(e){var m;try{m=JSON.parse(e.data);}catch(x){return;}var p=w[m.id];if(!p)return;
        if(m.event){p[2](m.event);return;}
        if(!m.ok){var x=new Error(m.text);x.code=m.code;if(p[2]&&p[4]&&!p[3]){p[2]({error:m.text});return;}if(!p[2])delete w[m.id];(p[3]||p[1])(x);return;}
        if(m.stops){if(p[2])p[4]=1;p[0](function(){delete w[m.id];b.postMessage(JSON.stringify({stop:m.id}));});return;}
        if(!p[2])delete w[m.id];
        p[0]('value' in m?m.value:m.text);};}
        ${MiniAppPhotos.SCRIPT}
        function send(m,got,lost){return new Promise(function(res,rej){if(!b){rej(new Error("This phone's WebView is too old for this"));return;}m.id=String(++n);w[m.id]=[res,rej,got,lost];b.postMessage(JSON.stringify(m));});}
        var d={},f=[${ids(MiniAppFeature.entries.filter { !it.web && it.callable })}],no=[${ids(lacking)}];
        f.forEach(function(k){d[k]=function(o,g){return send({device:k,options:o},g);};});d.features=Object.freeze(b?f.filter(function(k){return no.indexOf(k)<0;}):[]);
        $GEOLOCATION
        window.hermes=Object.freeze({device:Object.freeze(d),files:Object.freeze({save:saveFile,folder:folderOpen,media:mediaOpen,allFiles:allOpen}),shared:sharedIn,maxImages:${MiniAppPhotos.MAX_PHOTOS},ask:function(prompt,o){var m={prompt:String(prompt)};if(!o||o.images==null)return send(m);return photos(o).then(function(l){m.images=l;return send(m);});}});
        var at=0;function own(e){if(e&&e.type==='file')at=Date.now();}
        addEventListener('click',function(e){own(e.composedPath()[0]);},true);
        [[HTMLElement,'click'],[HTMLInputElement,'showPicker']].forEach(function(k){var p=k[0].prototype,f=p[k[1]];if(f)p[k[1]]=function(){own(this);return f.apply(this,arguments);};});
        window.$PICKED=function(){var ok=Date.now()-at<30000;at=0;return ok;};
        ${MiniAppFilesScript.SCRIPT}
        })();
    """.trimIndent().replace("\n", "")

    private fun ids(features: Collection<MiniAppFeature>) = features.joinToString(",") { "'${it.id}'" }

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
        put("folder", record.folder)
        put("wifiSuggestions", buildJsonArray { record.wifiSuggestions.forEach { add(JsonPrimitive(it)) } })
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
            folder = string("folder").orEmpty(),
            wifiSuggestions = (obj["wifiSuggestions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
        )
    }
}
