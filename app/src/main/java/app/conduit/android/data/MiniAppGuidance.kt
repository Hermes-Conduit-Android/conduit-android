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
            - Photos: `hermes.ask("What's on this plate?", { images: [input.files[0]] })`, up to ${MiniAppPhotos.MAX_PHOTOS} File/Blob images. Get them with <input type="file" accept="image/*"> (add `capture` to open the camera); it works in both places, for photos only. Show the photo button only if `window.hermes && hermes.maxImages`.
            - Live camera and microphone (navigator.mediaDevices.getUserMedia) and location (navigator.geolocation; `enableHighAccuracy: true` asks for the precise position) work in both places. The user is asked the first time and may refuse, so call them on a tap and keep the app usable without. Stop the camera and microphone when the page is hidden (visibilitychange), or Conduit's viewer loads the page again.
            - The phone, only in Conduit's own viewer: `const code = await hermes.device.scan()` opens a barcode and QR scanner and gives the code's text (the digits on a food packet, say), or null if the user closes it; use it instead of BarcodeDetector, and offer a text field where it's missing. `const stop = await hermes.device.brightness({ level: 1 })` sets the screen brightness (0 to 1) until you call stop(). The user is asked the first time, so call them on a tap, and show the Error's message if one rejects. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('scan')` (or 'brightness'). navigator.vibrate and navigator.wakeLock (keeps the screen on) work in both places without asking; feature-detect them.
            - Notifications and reminders, only in Conduit's own viewer, each asking the user the first time: `await hermes.device.notify({ title, body, tag })` shows a notification on the app's own channel (the same `tag` replaces it; `await hermes.device.dismiss({ tag })` removes it, or `dismiss()` all); `const id = await hermes.device.remind({ in: 600, title, body })` sets a reminder 10 minutes from now (`at` is a timestamp in ms) that survives a restart and opens the app when tapped; `await hermes.device.cancelReminder({ id })` cancels it; `await hermes.device.refresh({ minutes: 60 })` lets Conduit run a hidden copy of the page every 15 minutes or more (only notify, dismiss, remind and cancelReminder work there, for a few seconds; `await hermes.device.cancelRefresh()` stops it). `const stop = await hermes.device.background()` keeps the app working after the user leaves it, and `const stop = await hermes.device.foreground({ title, body })` shows an ongoing notification for a task that keeps going; both end when you call stop(). Add `exact: true` to a reminder for an exact alarm and `fullScreen: true` to a notification or reminder to show over the lock screen; each asks separately. Each app may have ${MiniAppLimits.MAX_NOTIFICATIONS} notifications showing, ${MiniAppLimits.MAX_REMINDERS} reminders and one refresh. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('notify')` (or 'remind', 'refresh', 'background', 'foreground', 'fullScreen') and show the Error's message if one rejects. Three more ask separately: `const stop = await hermes.device.overlay({ text })` leaves a small text over other apps until stop(); `await hermes.device.notifications()` gives what other apps are showing now as `{ app, package, title, text, time }`; `await hermes.device.dnd()` reads Do Not Disturb and `await hermes.device.dnd({ mode: 'priority' })` sets it ('all', 'priority', 'alarms' or 'none'); offer them only if `window.hermes && hermes.device && hermes.device.features.includes('overlay')` (or 'readNotifications', 'dnd').
            - Speech, sound, the screen and the phone's own controls in Conduit's own viewer, each asked for by name: `const stop = await hermes.device.speak({ text, rate, pitch }, onEvent)` reads text aloud and sends `{ done }` when it ends, or `{ error }`; stop() silences it. `const stop = await hermes.device.listen({ language, partial }, onEvent)` turns speech into text: `{ partial }` while the user talks, `{ text }` for each finished sentence, `{ error }` if it fails; stop() ends the microphone. `const stop = await hermes.device.rotate({ mode: 'portrait' | 'landscape' | 'auto' })` locks the screen's rotation until stop(). `await hermes.device.confirm()` asks for the phone's screen lock and gives true or false only, so use it before a private page. `await hermes.device.volume({ op: 'get' })` gives `{ level, step, steps }` (level 0 to 1) and `{ op: 'set', level }` changes it. `await hermes.device.battery()` gives `{ level, charging, plugged, temperature, health, technology }`. `const stop = await hermes.device.torch()` turns the flashlight on until stop(). `await hermes.device.open({ uri })` opens a web link, phone number, email, text or place, and `{ page: 'top' | 'wifi' | 'bluetooth' | 'nfc' | 'location' | 'display' | 'sound' | 'battery' | 'storage' | 'data' | 'apps' | 'notifications' | 'accessibility' | 'usage' | 'keyboard' | 'allFiles' }` opens an Android Settings screen. `await hermes.device.print({ name })` prints the page. `await hermes.device.pip({ aspect })` shows the app in a small floating window over other apps. `element.requestFullscreen()` fills the screen with a video or other view after a tap. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('<name>')`, pass onEvent where the call takes one, and show an Error's message.
            - Playback, casting and other apps' sound, only in Conduit's own viewer, each asked for by name: `const stop = await hermes.device.player({ title, artist, state: 'playing' | 'paused', position, duration }, onEvent)` tells Android what your own `<audio>` or WebAudio is playing (seconds) so the lock screen, the notification shade and headphones show Pause/Resume, Stop and a seek bar, and the sound keeps going while the person is on another app; onEvent gets `{ action: 'play' | 'pause' | 'stop' | 'seek', position }` (seconds) and your page must start, pause, stop or seek its own sound in answer, then call `hermes.device.player({ state, position, ... })` again with what it is doing now. Calling stop(), or `player({ state: 'stopped' })`, ends the controls. `await hermes.device.cast()` lists the cast outputs Android sees (`{ displays: [{ name, description, connected }] }`) and opens Android's cast screen; a page can't send its own video to a Chromecast itself (that needs the Cast SDK and a registered receiver app, which Conduit doesn't have). `await hermes.device.media()` gives what other apps are playing now (`[{ app, package, title, artist, playing, position, duration }]`, seconds), and `await hermes.device.media({ op: 'play' | 'pause' | 'next' | 'previous' | 'seek', position, app })` presses those controls (without `op` it only reads; `app` is the package name, the first one when left out). This one needs notification access. Offer each only if `window.hermes && hermes.device && hermes.device.features.includes('player')` (or 'cast', 'media') and show an Error's message.
            - Mobile first: a viewport meta tag, tap targets ≥44px, `color-scheme: light dark`.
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
