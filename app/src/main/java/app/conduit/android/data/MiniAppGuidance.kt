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
            - Sensors in Conduit's own viewer, each its own yes asked on the first call: `const stop = await hermes.device.light(ev => { ... })` gives `{ lux }` events; the same for `pressure` (`{ hPa }`), `steps` (`{ steps }`, counted since the call), `heartRate` (`{ bpm }`) and `activity` (`{ activity, confidence }`; activity is still, walking, running, on foot, on bicycle, in vehicle, tilting or unknown). They stop when the user leaves the app and when you call stop(). Offer one only if `window.hermes && hermes.device && hermes.device.features.includes('light')` (or 'pressure', 'steps', 'heartRate', 'activity'). The accelerometer, gyroscope and compass need no bridge and no permission: listen to `devicemotion` and `deviceorientation` in both places, and stop listening when the page is hidden.
            - Health Connect in Conduit's own viewer: `const data = await hermes.device.healthRead({ types: ['steps', 'sleep'], from: '2026-12-01', to: '2026-12-07' })` gives `{ zone, from, to, types, refused }`. Types: steps, distance_walking_running, active_energy, flights_climbed, heart_rate, resting_heart_rate, heart_rate_variability_rmssd, oxygen_saturation, respiratory_rate, blood_pressure_systolic, blood_pressure_diastolic, body_temperature, body_mass, body_fat_percentage, height, lean_body_mass, vo2_max, basal_body_temperature, blood_glucose, dietary_energy, dietary_water, dietary_protein, dietary_carbohydrates, dietary_fat, dietary_caffeine, sleep and workouts (all when omitted). A metric gives `{ unit, grain, buckets: [{ start, end, sum }] }` or `{ min, avg, max }`; `sleep` gives `{ nights: [{ date, start, end, source, data: { asleep, in_bed, awake, wake_count, bedtime, wake_time, core?, deep?, rem? } }] }` in minutes, and `workouts` gives `[{ start, end, source, activity, duration_min, energy_kcal?, distance_m?, avg_heart_rate?, max_heart_rate? }]`. `from` and `to` are dates like '2026-12-01' (whole days, both included) or times like '2026-12-01T08:00:00Z' (`to` exclusive); up to a year at a time, and `grain: 'hour'` up to 31 days. The user is asked once for the app to read health data, Health Connect asks per data type (only the allowed types are read; the rest are listed in `refused`), data from more than 30 days ago asks a second yes, and reading while the app isn't on screen (`background: true`) asks a third. Offer it only if `window.hermes && hermes.device && hermes.device.features.includes('healthRead')`, and show an Error's message when it rejects.
            - Adding records to Health Connect (`hermes.device.healthWrite({ records: [...] })`), only in Conduit's own viewer: needs a separate yes and Health Connect's own permission for each record type; it resolves with `{ written, refused }`, where `refused` lists the types Health Connect didn't allow, and rejects with a sentence to show. Write on a tap, not in a loop, up to 100 records a call. Each record is `{ type, ... }`. A span takes `start` and `end`: steps (count), distance_walking_running and elevation_gained (m), active_energy and total_energy (kcal), floors_climbed and wheelchair_pushes (count), dietary_water (mL), nutrition (kcal and any of protein_g, carbs_g, fat_g, saturated_fat_g, trans_fat_g, unsaturated_fat_g, monounsaturated_fat_g, polyunsaturated_fat_g, fiber_g, sugar_g, cholesterol_g, sodium_g, potassium_g, calcium_g, iron_g, magnesium_g, zinc_g, vitamin_a_g, vitamin_b12_g, vitamin_b6_g, vitamin_c_g, vitamin_d_g, vitamin_e_g, vitamin_k_g, folate_g, niacin_g, caffeine_g, name), skin_temperature (celsius), sleep (stages: [{ stage: 'awake'|'sleeping'|'light'|'deep'|'rem'|'awake in bed'|'out of bed', start, end }], title, notes), workouts and planned_exercise (activity: 'running'|'walking'|'cycling'|'swimming'|'hiking'|'yoga'|'other', title, notes), mindfulness (session: 'meditation'|'breathing'|'music'|'movement'|'unguided', title, notes), menstruation_period, and heart_rate, speed, power, steps_cadence and cycling_cadence with `samples: [{ time, bpm | mps | watts | rate | rpm }]`. The others take `time`: resting_heart_rate (bpm), heart_rate_variability_rmssd (ms), oxygen_saturation (percent), respiratory_rate (rate), blood_pressure (systolic, diastolic), body_temperature and basal_body_temperature (celsius), body_mass, lean_body_mass, body_water_mass and bone_mass (kg), body_fat_percentage (percent), height (m), vo2_max (value), blood_glucose (mgDl), basal_metabolic_rate (watts), menstruation_flow (flow: 'light'|'medium'|'heavy'), cervical_mucus (appearance: 'dry'|'sticky'|'creamy'|'watery'|'egg white'|'unusual', sensation: 'light'|'medium'|'heavy'), ovulation_test (result: 'positive'|'negative'|'high'|'inconclusive'), sexual_activity (protection: 'protected'|'unprotected') and intermenstrual_bleeding. Offer it only if `window.hermes && hermes.device && hermes.device.features.includes('healthWrite')`.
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
