package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role

/**
 * Teaches the agent the ```conduit-app format without any setup on the
 * Hermes side: when the user asks for an app (or tweaks one in a chat that
 * already has one), the outbound turn gets a short guide appended. The guide
 * travels with the message, so the transcript keeps it, and held-send
 * matching compares like with like; only the user's bubble hides it
 * ([strippingAnnotation]), along with copy, quote and edit, which all start
 * from the bubble's text.
 */
object MiniAppGuidance {
    internal const val HEADER = "\n\n[[Conduit mini app guide v1, for the agent; hidden from the user]]\n"
    internal const val END = "\n[[/Conduit mini app guide]]"
    internal const val BODY_START = "Conduit (the user's Android app) can turn your reply into a mini app:"
    private const val MAX_LISTED_APPS = 50

    /** The apps saved for a dashboard; set by [app.conduit.android.ConduitApp] (no Context in the view model). */
    @Volatile var savedApps: ((dashboardId: String?) -> List<MiniAppRecord>)? = null

    fun middlewareAnnotation(text: String, dashboardId: String?, chatHasMiniApp: Boolean): String? =
        ChatGuidance.middlewareAnnotation(text, dashboardId, emptyList(), chatHasMiniApp)

    fun strippingAnnotation(text: String): String = ChatGuidance.strippingAnnotation(text)

    fun chatContainsMiniApp(messages: List<ChatMessage>): Boolean =
        messages.any { it.role == Role.Assistant && it.text.contains("```${MiniAppSpec.FENCE_LANGUAGE}", ignoreCase = true) }

    internal fun guide(apps: List<MiniAppRecord>): String = buildString {
        append(HEADER)
        append(
            """
            Conduit (the user's Android app) can turn your reply into a mini app: one self-contained HTML page in a ```conduit-app fence. Conduit shows it as a card with "Install app" (it becomes a real app through Chrome) and "Open". Ignore this guide unless the user wants a small app on their phone.
            - Reply with one short sentence, then exactly one ```conduit-app fence holding a complete page (<!doctype html>…). Max ${MiniAppParse.MAX_HTML} characters. Don't repeat or explain the code.
            - Tags: <title> (≤${MiniAppParse.MAX_TITLE} chars); <meta name="conduit-app-id" content="lowercase-words"> (always set it; send the whole page again with the same id to update the app, never a diff); optional <meta name="conduit-app-icon" content="🍅"> (one emoji or letter) and <meta name="theme-color" content="#rrggbb">.
            - The page may use inline or CDN scripts, fetch (normal CORS rules) and localStorage/IndexedDB (kept per app). Popups and navigating away don't work; http(s) links open in the browser. Never put API keys or passwords in the page.
            - The user can install the app through Chrome as a real app (Conduit serves it with a manifest and a service worker that keeps it working offline; don't add your own). Installed, it may also use notifications with the browser's permission prompt; in Conduit's own viewer those are unavailable, so feature-detect and degrade gracefully.
            - hermes.ask(prompt) returns a Promise of your reply, from the profile the app was saved on. Max ${MiniAppLogic.DAILY_CALL_CAP} calls per app per day, so call it on a tap, never on load or a timer. Prompts over ${AgentWidgetParse.MAX_PROMPT} chars are cut. An app's calls share a short chat with you, but include all context each call needs. For data, ask for strict JSON and parse it defensively. Guard with `if (window.hermes)`; a rejected Error's message can be shown to the user as-is.
            - Photos: `hermes.ask("What's on this plate?", { images: [input.files[0]] })`, up to ${MiniAppPhotos.MAX_PHOTOS} File/Blob images. Get them with <input type="file" accept="image/*"> (add `capture` to open the camera). Show the photo button only if `window.hermes && hermes.maxImages`.
            - File inputs take any file type, several at once (`multiple`) and video. In Conduit's viewer, image-only inputs open Android's photo picker, anything else its file picker, and `capture` opens the camera for `image/*` or `video/*`.
            - Live camera and microphone (navigator.mediaDevices.getUserMedia) and location (navigator.geolocation; `enableHighAccuracy: true` asks for the precise position) work in both places. The user is asked the first time and may refuse, so call them on a tap and keep the app usable without. Stop the camera and microphone when the page is hidden (visibilitychange), or Conduit's viewer loads the page again.
            - The phone, only in Conduit's own viewer: `const code = await hermes.device.scan()` opens a barcode and QR scanner and gives the code's text (the digits on a food packet, say), or null if the user closes it; use it instead of BarcodeDetector, and offer a text field where it's missing. `const stop = await hermes.device.brightness({ level: 1 })` sets the screen brightness (0 to 1) until you call stop(). The user is asked the first time, so call them on a tap, and show the Error's message if one rejects. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('scan')` (or 'brightness'). navigator.vibrate and navigator.wakeLock (keeps the screen on) work in both places without asking; feature-detect them.
            - Files, sharing and the clipboard in Conduit's own viewer: `navigator.clipboard.readText()` and `writeText(text)` work in both places (reading only just after a tap). `navigator.share({ text, title, files })` opens Android's share sheet (`navigator.canShare` says when it is there). `hermes.files.save(blobOrFile, 'name.csv')` saves through Android's Save to picker, as does a tapped <a download href="blob:...">. `hermes.shared()` gives `{ text, files }` the user shared to the app (each file has `blob()`), or null; the app then appears under "Mini app" in the share sheet once allowed. Wider file access, each its own yes: `const folder = await hermes.files.folder()` (folder.name; list/read/write/remove with relative paths), `await hermes.files.media('images'|'video'|'audio')` (entries with name, type, size, date and blob()), `const all = await hermes.files.allFiles()` (list/read/write/remove with paths under shared storage). On Android 11+ all files also needs "all files access" turned on for Conduit in Android's Settings, and Android 10 has no all files. Offer each only when it exists, call it on a tap, and show an Error's message.
            - Contacts, calendar and email in Conduit's own viewer, each asked for by name: `hermes.device.contactsPick()` opens Android's contact picker and gives one contact `{id, name, phones, emails, birthday}`, or null; `hermes.device.contacts()` gives up to 500 as `{items}`; `hermes.device.contactsWrite({action:'add'|'update', id, given_name, family_name, nickname, organization, birthday, phones:[{number, label}], emails:[{address, label}]})` returns `{id}`; `hermes.device.contactsDelete({id})` asks every time unless the user taps Always allow. `hermes.device.calendar({from, to})` (ISO dates, up to a year) gives `{calendars, events}` with ids like `e_…`; `hermes.device.calendarWrite({action:'add'|'update', id, at, start, end, title, all_day, location, notes, url, alarms_min, calendar_id, span:'this'|'future'})` returns `{id}` (`at` is where the event is now when changing it to another time, `start` the new time; otherwise `start` is where it is); `hermes.device.calendarDelete({id, start, span})` asks every time too. `hermes.device.email({to, subject, body})` opens the phone's mail app on a draft. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('<name>')`, call them on a tap, and show an Error's message.
            - Texts, calls and the call log in Conduit's own viewer, each asked for by name: `hermes.device.sms({ limit })` lists texts (`items` with id, from, body, date, read, sent); `const stop = await hermes.device.smsWatch(undefined, onSms)` resolves with a function that ends it, and calls `onSms({ from, body, date })` for texts that arrive while the app is open; `hermes.device.smsSend({ to, text })` and `hermes.device.callPlace({ number })` ask the user every time unless they tap Always allow; `hermes.device.callAnswer({ action: 'answer' | 'end' })` answers or ends the current call (ending needs Android 9 or newer); `hermes.device.phone()` gives `{ callState, simState, operator, simOperator, network, numbers }`; `hermes.device.callLog({ limit })` gives `{ items }` (id, number, name, type, date, seconds); `hermes.device.callLogAdd({ number, name, type: 'in' | 'out' | 'missed', date, seconds })`; `hermes.device.callLogDelete({ id })` asks every time; `hermes.device.accounts()` gives `{ items }` with name and type. Picture messages (`mms: true`) need Conduit to be the default Messages app, so offer SMS only. Android gives texts and the call log only to apps from a store until the user allows restricted settings for Conduit in Settings > Apps, so if one of those calls fails with that message, ask the user to do that. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('<name>')`.
            - Mobile first: a viewport meta tag, tap targets ≥44px, `color-scheme: light dark`.
            - Local network, Wi-Fi and infrared in Conduit's own viewer, each asked for by name: `hermes.device.localNetwork({ op })` reaches devices on the network the phone is on: `op: 'addresses'` gives this phone's addresses; `{ op: 'tcp', host, port, data, timeoutMs }` sends data and gives back what came back as `{ data }`; `{ op: 'udp', host, port, data, timeoutMs }` sends one datagram and gives `{ items }` of `{ from, port, data }` that answered; `{ op: 'devices', type: '_http._tcp.', timeoutMs }` lists devices advertising a DNS-SD service; `{ op: 'reply', connection, data }` writes to a connection a listener opened. `const stop = await hermes.device.localNetworkWatch({ op: 'udp' | 'tcp', port, group }, onEvent)` listens (port 0 picks one; the first event is `{ listening }`): UDP events are `{ from, port, data }`, TCP events `{ connection, from, port }`, `{ connection, data }` and `{ connection, closed }`. Data is text (UTF-8) unless you pass `encoding: 'base64'`. Allowing "Reach devices on your network" lets the app reach devices at home. `hermes.device.wifi({ op: 'state' | 'scan' })` gives the network you're on and the ones last seen (`{ items }` with ssid, signal, secured); `hermes.device.wifiDirect({ op: 'state' | 'peers' | 'group' | 'discover' | 'connect' | 'disconnect', address, timeoutMs })` finds and joins nearby Wi-Fi Direct devices; `hermes.device.wifiSuggest({ op: 'add' | 'remove' | 'list', ssid, passphrase, open, wpa3 })` suggests networks the phone may join (Android 11 and newer); `hermes.device.ir({ op: 'send' | 'carriers', carrierHz, pattern })` sends an infrared burst. Network type and whether the phone is online are already there as `navigator.connection` and the browser's online events. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('<name>')`, call them on a tap when the user's answer is needed, and show an Error's message. A streaming call that can't start sends `{ error }` as its first event.
            """.trimIndent(),
        )
        if (apps.isNotEmpty()) {
            append("\nThe user's saved mini apps (reuse an id to update that app):")
            for (app in apps.take(MAX_LISTED_APPS)) {
                append("\n- id=\"").append(app.id).append("\" title=\"").append(listedTitle(app.spec.title)).append('"')
            }
        }
        append(END)
    }

    internal fun listedTitle(title: String) = ChatGuidance.listedTitle(title)
}
