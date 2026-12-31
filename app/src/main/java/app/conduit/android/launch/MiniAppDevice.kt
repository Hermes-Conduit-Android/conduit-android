package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.webkit.PermissionRequest
import android.webkit.WebView
import android.widget.Toast
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppStore.Slot
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.location.LocationFixProvider
import app.conduit.android.location.LocationPrecisionRules
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the page of one open mini app may use of the phone, one
 * [MiniAppFeature] at a time, each only after the user allowed it for this
 * app: `hermes.device`, `navigator.geolocation`, `getUserMedia`, the clipboard
 * and shares. The answer is kept with the app ([MiniAppRecord.permissions]).
 *
 * What goes on, like a brighter screen, ends when the page stops it or loads
 * again, when the app closes, or when the user takes the permission back. It
 * pauses while the app isn't on screen. WebView can't pause a live camera or
 * microphone, so a page that keeps one on after the user left is loaded again
 * ([reload]).
 */
internal class MiniAppDevice(
    private val activity: Activity,
    private val loaded: MiniAppRecord,
    private val reload: () -> Unit,
    /** True when the user touched this app's page only just now; reading the clipboard needs that. */
    private val tapped: () -> Boolean = { false },
    /** What was shared to this app, or null; built on the first ask and kept for the page. */
    private val sharedIn: () -> JSONObject? = { null },
    /** The open app's files: media lists, the chosen folder and all files. */
    private val files: () -> MiniAppFiles? = { null },
    /** The page on screen, for printing it. */
    private val page: () -> WebView? = { null },
) {
    /** What one call of the page started. [start] gives what stops it, or null when the phone can't do it now. */
    private class Running(
        val feature: MiniAppFeature,
        val call: String,
        val reply: (JSONObject) -> Unit,
        val start: () -> (() -> Unit)?,
    ) {
        var stop: (() -> Unit)? = null
    }

    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val asking = Mutex()
    private val running = mutableListOf<Running>()
    private val capture = MiniAppCapture(activity)
    private val speech by lazy { MiniAppSpeech(activity) }
    private val controls by lazy { MiniAppControls(activity, loaded.spec.title, page) }
    private var netRef: MiniAppNet? = null
    private val net get() = netRef ?: MiniAppNet(activity).also { netRef = it }
    private var wifiRef: MiniAppWifi? = null
    private val wifi get() = wifiRef ?: MiniAppWifi(
        activity,
        suggested = {
            MiniAppStore.get(activity, loaded.id)?.takeIf { it.instance == loaded.instance }?.wifiSuggestions.orEmpty()
        },
        saveSuggested = { keys -> MiniAppStore.setWifiSuggestions(activity, loaded.id, loaded.instance, keys) },
        otherSuggestion = { key -> MiniAppStore.wifiSuggestionOwner(activity, key, loaded.id) != null },
    ).also { wifiRef = it }
    private val infrared by lazy { MiniAppInfrared(activity) }
    private var bluetoothRef: MiniAppBluetooth? = null
    private val bluetooth get() = bluetoothRef ?: MiniAppBluetooth(activity, loaded.spec.title) { title, message, names ->
        chooseDevice(title, message, names)
    }.also { bluetoothRef = it }
    private var nfcRef: MiniAppNfc? = null
    private val nfc get() = nfcRef ?: MiniAppNfc(activity).also { nfcRef = it }
    private var usbRef: MiniAppUsb? = null
    private val usb get() = usbRef ?: MiniAppUsb(activity).also { usbRef = it }
    /** Features the user allowed since this app opened; only these need blocking when taken back. */
    private val everAllowed = mutableSetOf<MiniAppFeature>()
    private var inFront = false
    private var androidAnswer: CancellableContinuation<Unit>? = null
    private var scanned: CancellableContinuation<String?>? = null
    private var folderAnswer: CancellableContinuation<String?>? = null
    private var contactAnswer: CancellableContinuation<Uri?>? = null
    private var confirmAnswer: CancellableContinuation<Boolean>? = null
    private var leaving: Job? = null

    /** One message from the page: `{id, device, options}` starts a feature, `{stop: id}` ends what that call started. */
    fun receive(message: JSONObject, reply: (JSONObject) -> Unit) {
        val call = message.optString("id")
        if (message.has("stop")) return end(running.filter { it.call == message.optString("stop") })
        val feature = MiniAppFeature.entries.firstOrNull { it.id == message.optString("device") && it.callable && it !in CAPTURE.values } ?: return
        val options = message.optJSONObject("options") ?: JSONObject()
        calls.launch {
            val refused = asking.withLock { refusal(feature) }
            if (refused != null) return@launch reply(failure(call, refused))
            val done = JSONObject().put("id", call).put("ok", true)
            if (feature.oneOff) {
                // A page can't read the clipboard whenever it likes, only just after the user touched it.
                val why = if (feature == MiniAppFeature.CLIPBOARD_READ && !tapped()) tr("Tap the app, then try again") else null
                if (why != null) return@launch reply(failure(call, why))
                val value = try {
                    if (asksEachTime(feature)) {
                        if (!confirm(feature, options)) return@launch reply(failure(call, tr("Cancelled")))
                        // The app may have been left, locked or had this taken back while the question was open.
                        if (!inFront || lost(feature) != null) return@launch reply(failure(call, tr("Open the app, then try again")))
                    }
                    once(feature, options)
                } catch (e: MiniAppRefusal) {
                    return@launch reply(failure(call, e.message.orEmpty()))
                }
                return@launch reply(lost(feature)?.let { failure(call, it) } ?: done.put("value", value ?: JSONObject.NULL))
            }
            val same = running.filter { it.feature == feature }
            if (!feature.web) end(same)
            else if (same.size >= MAX_WATCHES) return@launch reply(failure(call, tr("Too many at once. Try again later."), POSITION_UNAVAILABLE))
            val new = Running(feature, call, reply) { start(feature, options) { reply(JSONObject().put("id", call).put("event", it)) } }
            running += new
            reply(done.put("stops", true))
            resume(new)
        }
    }

    /**
     * The page's `getUserMedia`, and Web MIDI's SysEx request, which asks on its
     * own. WebView takes one answer for everything it asks for at once, so a
     * request that mixes MIDI with anything else is refused.
     */
    fun receive(request: PermissionRequest) {
        val midi = request.resources.size == 1 && request.resources[0] == PermissionRequest.RESOURCE_MIDI_SYSEX
        val features = if (midi) listOf(MiniAppFeature.MIDI) else request.resources.mapNotNull(CAPTURE::get)
        if (features.isEmpty() || (!midi && features.size < request.resources.size)) return request.deny()
        calls.launch {
            val refused = asking.withLock { features.firstNotNullOfOrNull { refusal(it) } ?: features.firstNotNullOfOrNull(::lost) }
                ?: if (scanned != null) tr("Open the app, then try again") else null
            if (refused == null) {
                capture.allow(features)
                request.grant(request.resources)
            } else {
                // The page only learns that it was refused, not why.
                request.deny()
                if (inFront) Toast.makeText(activity, refused, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** The app is on screen (again). */
    fun comeBack() {
        leaving?.cancel()
        inFront = true
        capture.inFront = true
        net.resume()
        wifi.resume()
        stopRevoked()
        // NFC emulation restarts in onResumed: it needs a resumed Activity.
        running.filter { it.feature != MiniAppFeature.NFC_EMULATE }.forEach(::resume)
    }

    /** The Activity is resumed: what needed a resumed window starts now. */
    fun onResumed() {
        running.filter { it.feature == MiniAppFeature.NFC_EMULATE }.toList().forEach(::resume)
    }

    /** The app isn't on screen any more. */
    fun leave() {
        inFront = false
        capture.inFront = false
        running.forEach(::pause)
        val away = tr("Open the app, then try again")
        net.cancelPending(away, blockNew = true)
        wifi.cancelPending(away, blockNew = true)
        bluetoothRef?.leave()
        usbRef?.stop()
        if (capture.allowed.isEmpty()) return
        leaving = calls.launch {
            // Twice, for a camera that was only just opening.
            repeat(2) {
                delay(LET_GO_MS)
                if (capture.isOn()) return@launch reload()
            }
        }
    }

    /** The page loads again: nothing it asked for or started goes on. */
    fun reset() {
        calls.coroutineContext.cancelChildren()
        folderAnswer = null
        contactAnswer = null
        confirmAnswer = null
        end(running.toList())
        capture.reset()
        speech.release()
        val away = tr("Open the app, then try again")
        netRef?.cancelPending(away)
        wifiRef?.cancelPending(away)
        bluetoothRef?.close()
        nfcRef?.close()
        usbRef?.stop()
    }

    fun close() {
        reset()
        capture.close()
        netRef?.close()
        wifiRef?.close()
    }

    /** Ends what the user no longer allows. */
    fun stopRevoked() {
        for (one in running.toList()) lost(one.feature)?.let { fail(one, failure(one.call, it)) }
        lost(MiniAppFeature.LOCAL_NETWORK)?.let {
            if (MiniAppFeature.LOCAL_NETWORK in everAllowed) netRef?.cancelPending(it, blockNew = true)
        }
        lost(MiniAppFeature.WIFI_DIRECT)?.let {
            if (MiniAppFeature.WIFI_DIRECT in everAllowed) wifiRef?.cancelPending(it, blockNew = true)
        }
        if (lost(MiniAppFeature.BLUETOOTH_CONNECT) != null || lost(MiniAppFeature.BLUETOOTH_NOTIFY) != null) {
            bluetoothRef?.leave()
        }
        if (lost(MiniAppFeature.USB) != null) usbRef?.stopUsb()
        if (lost(MiniAppFeature.MIDI) != null || lost(MiniAppFeature.MIDI_LISTEN) != null) usbRef?.stopMidi()
        // A camera or microphone the page holds a grant for reloads the page, so a stream that is still opening can't go on.
        if (capture.allowed.any { lost(it) != null }) reload()
    }

    /** Why the page may not save, share or read files now, or null. Saving and sharing ask the user where, so they need no yes of their own. */
    fun filesBlocked(): String? = if (!inFront) tr("Open the app, then try again") else unusable()

    /** Android's own permission question was answered. */
    fun onPermissions() {
        androidAnswer?.takeIf { it.isActive }?.resume(Unit)
        androidAnswer = null
    }

    /** The scanner closed, with the code it read. */
    fun onScanned(code: String?) {
        capture.inFront = inFront
        scanned?.takeIf { it.isActive }?.resume(code)
        scanned = null
    }

    /** Starts [one], or tells the page why it can't now. It is tried again when the user comes back. */
    private fun resume(one: Running) {
        if (one.stop == null) {
            one.stop = try {
                one.start()
            } catch (e: MiniAppRefusal) {
                // The page gets the reason as an event: the call already resolved with its stop function.
                fail(one, JSONObject().put("id", one.call).put("event", JSONObject().put("error", e.message.orEmpty())))
                return
            }
        }
        if (one.stop != null) return
        val why = JSONObject().put("code", POSITION_UNAVAILABLE).put("message", tr("Location is turned off on this phone."))
        one.reply(JSONObject().put("id", one.call).put("event", why))
    }

    private fun pause(one: Running) {
        one.stop?.invoke()
        one.stop = null
    }

    private fun end(some: List<Running>) {
        some.forEach(::pause)
        running -= some.toSet()
    }

    private fun fail(one: Running, why: JSONObject) {
        end(listOf(one))
        one.reply(why)
    }

    /** [code] as in the web's GeolocationPositionError. */
    private fun failure(call: String, text: String, code: Int = PERMISSION_DENIED) =
        JSONObject().put("id", call).put("ok", false).put("text", text).put("code", code)

    /**
     * Why the app may not use [feature] now, or null. Asks the user the first
     * time, then Android if Conduit itself needs its permission, and checks
     * everything again after each. All on the main thread, so nothing changes
     * between the last check and the start.
     */
    private suspend fun refusal(feature: MiniAppFeature): String? {
        var askedAndroid = false
        while (true) {
            if (!inFront) return tr("Open the app, then try again")
            unusable()?.let { return it }
            missing(activity, feature)?.let { return it }
            when (answer(feature)) {
                false -> return notAllowed()
                null -> {
                    val canonical = MiniAppFeature.canonical(feature)
                    val allowed = ask(canonical, loaded.spec.title)
                    val saved = MiniAppStore.setPermission(activity, loaded.id, loaded.instance, canonical, allowed)
                    if (!saved) return tr("Couldn’t save that change. Try again.")
                }
                true -> {
                    everAllowed += MiniAppFeature.canonical(feature)
                    // Allowed again while the viewer stayed in front (split screen): let its helpers run.
                    if (feature == MiniAppFeature.LOCAL_NETWORK) netRef?.resume()
                    if (feature == MiniAppFeature.WIFI_DIRECT) wifiRef?.resume()
                    if (feature == MiniAppFeature.ALL_FILES) allFilesRefusal()?.let { return it }
                    val needed = androidNeeded(MiniAppFeature.canonical(feature)) ?: return null
                    val held = if (needed.all) needed.permissions.all(::granted) else needed.permissions.any(::granted)
                    if (askedAndroid || held) return if (held) null else androidRefused(MiniAppFeature.canonical(feature))
                    askedAndroid = true
                    askAndroid(needed.permissions)
                }
            }
        }
    }

    /** Why the app may no longer use a [feature] it was allowed, or null. */
    private fun lost(feature: MiniAppFeature): String? = unusable() ?: if (answer(feature) == true) null else notAllowed()

    /** Why the app may use nothing at all now, or null. */
    private fun unusable(): String? {
        val slot = MiniAppStore.slot(activity, loaded.id)
        if (slot == Slot.Unreadable) return tr("Conduit can't read this app right now. Try again.")
        val record = (slot as? Slot.Saved)?.record?.takeIf { it.instance == loaded.instance } ?: return tr("This app was removed")
        return if (MiniAppAsk.locked(activity.application as ConduitApp, record)) tr("Open Conduit and unlock it, then try again") else null
    }

    /** The user's answer for [feature], null before there is one. Who may see the precise position isn't asked about the approximate one. */
    private fun answer(feature: MiniAppFeature): Boolean? {
        val permissions = MiniAppStore.get(activity, loaded.id)?.permissions.orEmpty()
        val precise = feature == MiniAppFeature.LOCATION && permissions[MiniAppFeature.PRECISE_LOCATION.id] == true
        return permissions[MiniAppFeature.canonical(feature).id] ?: if (precise) true else null
    }

    private fun notAllowed() = tr("This app isn't allowed to do that. You can allow it in Settings > Mini apps.")

    private fun androidRefused(feature: MiniAppFeature) = when (feature) {
        MiniAppFeature.CAMERA -> tr("Conduit needs camera access for this. You can allow it in Settings.")
        MiniAppFeature.MICROPHONE, MiniAppFeature.LISTEN ->
            tr("Conduit needs microphone access for this. You can allow it in Settings.")
        MiniAppFeature.MEDIA -> tr("Conduit needs access to your photos, video and music for this. You can allow it in Settings.")
        MiniAppFeature.ALL_FILES -> tr("Conduit needs access to your files for this. You can allow it in Settings.")
        MiniAppFeature.CONTACTS, MiniAppFeature.CONTACTS_WRITE, MiniAppFeature.CONTACTS_DELETE ->
            tr("Conduit needs contacts access for this. You can allow it in Settings.")
        MiniAppFeature.CALENDAR, MiniAppFeature.CALENDAR_WRITE, MiniAppFeature.CALENDAR_DELETE ->
            tr("Conduit needs calendar access for this. You can allow it in Settings.")
        MiniAppFeature.SMS, MiniAppFeature.SMS_WATCH, MiniAppFeature.SMS_SEND ->
            restrictedRefused(feature, tr("Conduit needs access to your texts for this. You can allow it in Settings."))
        MiniAppFeature.CALL_LOG, MiniAppFeature.CALL_LOG_ADD, MiniAppFeature.CALL_LOG_DELETE ->
            restrictedRefused(feature, tr("Conduit needs access to your call log for this. You can allow it in Settings."))
        MiniAppFeature.CALL_PLACE, MiniAppFeature.CALL_ANSWER ->
            tr("Conduit needs phone access for this. You can allow it in Settings.")
        MiniAppFeature.PHONE -> tr("Conduit needs phone state access for this. You can allow it in Settings.")
        MiniAppFeature.ACCOUNTS -> tr("Conduit needs access to accounts for this. You can allow it in Settings.")
        MiniAppFeature.WIFI ->
            if (Build.VERSION.SDK_INT >= 33) tr("Conduit needs nearby devices and location access for this. You can allow it in Settings.")
            else tr("Conduit needs location access for this. You can allow it in Settings.")
        MiniAppFeature.WIFI_DIRECT ->
            if (Build.VERSION.SDK_INT >= 33) tr("Conduit needs nearby devices access for this. You can allow it in Settings.")
            else tr("Conduit needs location access for this. You can allow it in Settings.")
        MiniAppFeature.WIFI_SUGGEST -> tr("Conduit needs permission for Wi-Fi suggestions. Turn them on for Conduit in your phone's Wi-Fi settings.")
        MiniAppFeature.BLUETOOTH_SCAN ->
            if (Build.VERSION.SDK_INT >= 31) tr("Conduit needs nearby devices access for this. You can allow it in Settings.")
            else tr("Conduit needs location access for this. You can allow it in Settings.")
        MiniAppFeature.BLUETOOTH_CONNECT, MiniAppFeature.BLUETOOTH_ADVERTISE ->
            if (Build.VERSION.SDK_INT >= 31) tr("Conduit needs nearby devices access for this. You can allow it in Settings.")
            else tr("Conduit needs Bluetooth access for this. You can allow it in Settings.")
        else -> tr("Conduit needs location access for this. You can allow it in Settings.")
    }

    /**
     * Android's refusal for a text or call-log permission: only the store that
     * installed Conduit may allow it. Android 13 and newer lets the user turn on
     * "Allow restricted settings", which is where this sends them; Android 10
     * to 12 has no such switch.
     */
    private fun restrictedRefused(feature: MiniAppFeature, ordinary: String): String {
        val needed = androidNeeded(feature)?.permissions.orEmpty()
        // A plain Deny leaves Android willing to ask again; a restricted permission never got that far.
        val blocked = Build.VERSION.SDK_INT >= 29 && needed.none(::granted) && needed.none(activity::shouldShowRequestPermissionRationale)
        if (!blocked) return ordinary
        if (Build.VERSION.SDK_INT < 33) return tr("Android 10 to 12 only lets an app from a store have texts and the call log.")
        runCatching {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.packageName)))
        }
        return tr("Turn on access for Conduit in Settings. If Android says it's restricted, allow restricted settings for Conduit first.")
    }

    private fun granted(permission: String) = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private suspend fun askAndroid(permissions: List<String>) = suspendCancellableCoroutine { answer ->
        androidAnswer = answer
        activity.requestPermissions(permissions.toTypedArray(), REQUEST_PERMISSION)
    }

    private suspend fun ask(feature: MiniAppFeature, title: String): Boolean =
        choose { done ->
            AlertDialog.Builder(activity)
                .setTitle(trf("Allow “%s” to do this?", title))
                .setMessage(question(feature))
                .setPositiveButton(tr("Allow")) { _, _ -> done(AlertDialog.BUTTON_POSITIVE) }
                .setNegativeButton(tr("Deny")) { _, _ -> done(AlertDialog.BUTTON_NEGATIVE) }
                .setOnCancelListener { done(AlertDialog.BUTTON_NEGATIVE) }
                .create()
        } == AlertDialog.BUTTON_POSITIVE

    /** What the user is told about [feature] when it is asked about. */
    private fun question(feature: MiniAppFeature): String = buildList {
        add(feature.label())
        if (feature.sensitive) add(tr("The app can send what it gets to the internet."))
        feature.note()?.let { add(it) }
    }.joinToString("\n\n")

    /** Whether using [feature] asks the user again now: until they chose "without asking" for this app. */
    private fun asksEachTime(feature: MiniAppFeature): Boolean {
        val always = MiniAppFeature.ALWAYS[feature] ?: return false
        return answer(always) != true
    }

    /** Asks before an act that costs money or can't be undone. Choosing "Always allow" turns that switch on for the app. */
    private suspend fun confirm(feature: MiniAppFeature, options: JSONObject): Boolean {
        val always = MiniAppFeature.ALWAYS[feature]
        val which = choose { done ->
            val builder = AlertDialog.Builder(activity)
                .setTitle(trf("Allow “%s” to do this?", loaded.spec.title))
                .setMessage(confirmText(feature, options))
                .setPositiveButton(confirmAction(feature)) { _, _ -> done(AlertDialog.BUTTON_POSITIVE) }
                .setNegativeButton(tr("Cancel")) { _, _ -> done(AlertDialog.BUTTON_NEGATIVE) }
                .setOnCancelListener { done(AlertDialog.BUTTON_NEGATIVE) }
            if (always != null) builder.setNeutralButton(tr("Always allow")) { _, _ -> done(AlertDialog.BUTTON_NEUTRAL) }
            builder.create()
        }
        if (which == AlertDialog.BUTTON_NEUTRAL && always != null &&
            !MiniAppStore.setPermission(activity, loaded.id, loaded.instance, always, true)
        ) {
            throw MiniAppRefusal(tr("Couldn’t save that change. Try again."))
        }
        return which != AlertDialog.BUTTON_NEGATIVE
    }

    /** What [feature] would do, for the question it asks each time. */
    private fun confirmText(feature: MiniAppFeature, options: JSONObject): String = when (feature) {
        MiniAppFeature.CONTACTS_DELETE -> tr("Delete one of your contacts")
        MiniAppFeature.CALENDAR_DELETE -> tr("Delete one of your calendar events")
        MiniAppFeature.CALL_LOG_DELETE -> tr("Delete one of your calls from the call log")
        // The whole text, so what the user allows is what is sent; the number as the handler trims it, never hidden behind spaces.
        MiniAppFeature.SMS_SEND -> trf("Send a text to %s:\n%s", options.optString("to").trim().take(80), options.optString("text"))
        MiniAppFeature.CALL_PLACE -> trf("Call %s", options.optString("number").trim().take(80))
        else -> feature.label()
    }

    /** The button that does it, in the question it asks each time. */
    private fun confirmAction(feature: MiniAppFeature): String = when (feature) {
        MiniAppFeature.CONTACTS_DELETE, MiniAppFeature.CALENDAR_DELETE, MiniAppFeature.CALL_LOG_DELETE -> tr("Delete")
        MiniAppFeature.SMS_SEND -> tr("Send")
        MiniAppFeature.CALL_PLACE -> tr("Call")
        else -> tr("Allow")
    }

    /**
     * Shows the dialog [build] makes and answers the button tapped. The
     * buttons that allow something work only once the dialog has been in
     * front, so a page can't ask just as its own button in the same place is
     * tapped, nor cover the dialog with an alert() of its own.
     */
    private suspend fun choose(build: (done: (Int) -> Unit) -> AlertDialog): Int = suspendCancellableCoroutine { answer ->
        // Two quick taps can both arrive.
        fun done(which: Int) {
            if (answer.isActive) answer.resume(which)
        }
        val dialog = build(::done)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        for (id in ALLOW_BUTTONS) {
            val button = dialog.getButton(id) ?: continue
            button.isEnabled = false
            val enable = Runnable { button.isEnabled = true }
            button.viewTreeObserver.addOnWindowFocusChangeListener { inFront ->
                button.removeCallbacks(enable)
                button.isEnabled = false
                if (inFront) button.postDelayed(enable, ALLOW_DELAY_MS)
            }
        }
        answer.invokeOnCancellation { dialog.dismiss() }
    }

    /**
     * Asks the user to pick one thing: with no [names], Allow or Cancel
     * (0 or -1); otherwise the index of the item tapped, or -1. The list
     * waits for the dialog to be in front, like [choose]'s buttons.
     */
    private suspend fun chooseDevice(title: String, message: String, names: List<String>): Int {
        if (names.isEmpty()) {
            val which = choose { done ->
                AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton(tr("Allow")) { _, _ -> done(AlertDialog.BUTTON_POSITIVE) }
                    .setNegativeButton(tr("Cancel")) { _, _ -> done(AlertDialog.BUTTON_NEGATIVE) }
                    .setOnCancelListener { done(AlertDialog.BUTTON_NEGATIVE) }
                    .create()
            }
            return if (which == AlertDialog.BUTTON_POSITIVE) 0 else -1
        }
        return suspendCancellableCoroutine { answer ->
            fun done(index: Int) {
                if (answer.isActive) answer.resume(index)
            }
            val dialog = AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message.takeIf { it.isNotEmpty() })
                .setItems(names.toTypedArray()) { _, which -> done(which) }
                .setNegativeButton(tr("Cancel")) { _, _ -> done(-1) }
                .setOnCancelListener { done(-1) }
                .create()
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnShowListener {
                val list = dialog.listView
                list.isEnabled = false
                val enable = Runnable { list.isEnabled = true }
                list.viewTreeObserver.addOnWindowFocusChangeListener { inFront ->
                    list.removeCallbacks(enable)
                    list.isEnabled = false
                    if (inFront) list.postDelayed(enable, ALLOW_DELAY_MS)
                }
            }
            dialog.show()
            answer.invokeOnCancellation { dialog.dismiss() }
        }
    }

    /** What a [MiniAppFeature.oneOff] feature gives back: a code, what was copied, or what was shared in. */
    private suspend fun once(feature: MiniAppFeature, options: JSONObject): Any? = when (feature) {
        MiniAppFeature.SCAN -> scan()
        MiniAppFeature.CLIPBOARD_READ -> clipboard()?.toString().orEmpty()
        MiniAppFeature.CLIPBOARD_WRITE -> {
            val text = options.optString("text")
            activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("", text))
            null
        }
        MiniAppFeature.SHARE_IN -> sharedIn()
        MiniAppFeature.MEDIA -> JSONObject().put("items", files()?.mediaItems(options.optString("kind")) ?: JSONArray())
        MiniAppFeature.FOLDER -> folder()
        MiniAppFeature.ALL_FILES -> null
        MiniAppFeature.CONTACTS_PICK -> pickContact()
        MiniAppFeature.CONTACTS -> personal(feature).contacts()
        MiniAppFeature.CONTACTS_WRITE -> personal(feature).contactWrite(options)
        MiniAppFeature.CONTACTS_DELETE -> personal(feature).contactDelete(options)
        MiniAppFeature.CALENDAR -> personal(feature).calendar(options)
        MiniAppFeature.CALENDAR_WRITE -> personal(feature).calendarWrite(options)
        MiniAppFeature.CALENDAR_DELETE -> personal(feature).calendarDelete(options)
        MiniAppFeature.EMAIL -> compose(options)
        MiniAppFeature.SMS -> phone().sms(options)
        MiniAppFeature.SMS_SEND -> phone().sendSms(options)
        MiniAppFeature.CALL_PLACE -> phone().placeCall(options)
        MiniAppFeature.CALL_ANSWER -> phone().answerCall(options)
        MiniAppFeature.PHONE -> phone().phone()
        MiniAppFeature.CALL_LOG -> phone().callLog()
        MiniAppFeature.CALL_LOG_ADD -> phone().addCallLog(options)
        MiniAppFeature.CALL_LOG_DELETE -> phone().deleteCallLog(options)
        MiniAppFeature.ACCOUNTS -> phone().accounts()
        MiniAppFeature.LOCAL_NETWORK -> net.localNetwork(options)
        MiniAppFeature.WIFI -> wifi.wifi(options)
        MiniAppFeature.WIFI_DIRECT -> wifi.wifiDirect(options)
        MiniAppFeature.WIFI_SUGGEST -> wifi.wifiSuggest(options)
        MiniAppFeature.INFRARED -> infrared.ir(options)
        MiniAppFeature.BLUETOOTH_CONNECT -> bluetooth.connect(options)
        MiniAppFeature.NFC_REPLY -> nfc.reply(options)
        MiniAppFeature.USB -> usb.usb(options)
        MiniAppFeature.MIDI -> usb.midi(options)
        MiniAppFeature.CONFIRM -> confirmIdentity()
        MiniAppFeature.VOLUME -> controls.volume(options)
        MiniAppFeature.BATTERY -> controls.battery()
        MiniAppFeature.OPEN -> controls.open(options)
        MiniAppFeature.PRINT -> controls.print(options)
        MiniAppFeature.PIP -> controls.pip(options)
        else -> null
    }

    /** Contacts and calendar for [feature]: every change first checks the app is still open and still allowed. */
    private fun personal(feature: MiniAppFeature) = MiniAppPersonal(activity).also { personal ->
        personal.guard = {
            if (!inFront || lost(feature) != null) throw MiniAppRefusal(tr("Open the app, then try again"))
        }
    }

    private fun phone() = MiniAppPhone(activity)

    /** Why all files can't be used now, or null. Android 11+ needs the special access; Android 10 allows neither ordinary way. */
    private fun allFilesRefusal(): String? = when {
        Build.VERSION.SDK_INT >= 30 -> if (allFilesAllowed()) null else {
            runCatching {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + activity.packageName)),
                )
            }.onFailure {
                runCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
            tr("Turn on all files access for Conduit in Settings, then try again")
        }
        Build.VERSION.SDK_INT == 29 -> tr("Android 10 doesn't let an app use all your files. Choose a folder instead.")
        else -> null
    }

    /** The folder the user picked, asking for one when there isn't one yet. */
    private suspend fun folder(): JSONObject {
        val saved = MiniAppStore.get(activity, loaded.id)?.takeIf { it.instance == loaded.instance }?.folder.orEmpty()
        if (saved.isNotEmpty()) {
            val uri = Uri.parse(saved)
            val name = files()?.folderName(uri)
            if (name != null) return JSONObject().put("name", name)
            // The pick is no longer readable: forget it and ask for a folder again.
            MiniAppStore.setFolder(activity, loaded.id, loaded.instance, "")
        }
        pickFolder()?.let { throw MiniAppRefusal(it) }
        val picked = MiniAppStore.get(activity, loaded.id)?.takeIf { it.instance == loaded.instance }?.folder.orEmpty()
        if (picked.isEmpty()) throw MiniAppRefusal(tr("Couldn't keep that folder. Try again."))
        return JSONObject().put("name", files()?.folderName(Uri.parse(picked)).orEmpty())
    }

    /** Opens Android's folder picker and keeps the grant; null on success or the reason the page is told. */
    private suspend fun pickFolder(): String? {
        if (folderAnswer != null) return tr("The folder picker is already open")
        return suspendCancellableCoroutine { answer ->
            folderAnswer = answer
            try {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_FOLDER)
            } catch (_: ActivityNotFoundException) {
                folderAnswer = null
                if (answer.isActive) answer.resume(tr("No app can choose folders."))
            }
        }
    }

    /** Android's folder picker closed: [uri] is the tree the user chose, or null when they cancelled. */
    fun onFolderPicked(uri: Uri?) {
        val answer = folderAnswer
        folderAnswer = null
        val problem = when {
            uri == null -> tr("No folder chosen")
            else -> {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                var taken = false
                val kept = runCatching {
                    activity.contentResolver.takePersistableUriPermission(uri, flags)
                    taken = true
                    MiniAppStore.setFolder(activity, loaded.id, loaded.instance, uri.toString())
                }.getOrDefault(false)
                // If the record couldn't keep the folder, give the grant back rather than hold it with no owner.
                if (taken && !kept) runCatching { activity.contentResolver.releasePersistableUriPermission(uri, flags) }
                // Some file managers hand back a folder they can only read.
                if (kept) null else tr("Couldn't keep that folder. Try again.")
            }
        }
        answer?.takeIf { it.isActive }?.resume(problem)
    }

    /** What the clipboard holds as text, or null when it holds nothing Conduit can read. */
    private fun clipboard(): CharSequence? {
        val manager = activity.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return runCatching { clip.getItemAt(0).coerceToText(activity) }.getOrNull()
    }

    /** The code the user scans, or null when they close the scanner. */
    private suspend fun scan(): String? {
        if (scanned != null) return null // A second tap while the scanner opens.
        return suspendCancellableCoroutine {
            scanned = it
            capture.inFront = false // The next camera to open is the scanner's.
            @Suppress("DEPRECATION")
            activity.startActivityForResult(Intent(activity, MiniAppScanActivity::class.java), REQUEST_SCAN)
        }
    }

    /** Starts [feature], which may [send] events; the result ends it. Null when it can't start. */
    private fun start(feature: MiniAppFeature, options: JSONObject, send: (JSONObject) -> Unit): (() -> Unit)? = when (feature) {
        MiniAppFeature.BRIGHTNESS -> {
            // Never fully dark, which would look like the phone is off. NaN gives the least too.
            val level = options.optDouble("level", 1.0).let { if (it > MIN_BRIGHTNESS) minOf(it, 1.0) else MIN_BRIGHTNESS }
            setBrightness(level.toFloat());
            { setBrightness(BRIGHTNESS_OVERRIDE_NONE) }
        }
        MiniAppFeature.LOCATION -> LocationFixProvider(activity).watch(precise = false, APPROXIMATE_EVERY_MS) { send(position(it, precise = false)) }
        MiniAppFeature.PRECISE_LOCATION -> LocationFixProvider(activity).watch(precise = true, PRECISE_EVERY_MS) { send(position(it, precise = true)) }
        MiniAppFeature.SMS_WATCH -> phone().watchSms { send(it) }
        MiniAppFeature.LOCAL_NETWORK_WATCH -> net.watch(options) { send(it) }
        MiniAppFeature.BLUETOOTH_SCAN -> bluetooth.scan(options, send)
        MiniAppFeature.BLUETOOTH_NOTIFY -> bluetooth.notify(options, send)
        MiniAppFeature.BLUETOOTH_ADVERTISE -> bluetooth.advertise(options, send)
        MiniAppFeature.NFC -> nfc.nfc(options, send)
        MiniAppFeature.NFC_EMULATE -> nfc.emulate(options, send)
        MiniAppFeature.MIDI_LISTEN -> usb.listen(options, send)
        MiniAppFeature.SPEAK -> speech.speak(options, send)
        MiniAppFeature.LISTEN -> speech.listen(options, send)
        MiniAppFeature.ROTATE -> controls.rotate(options)
        MiniAppFeature.TORCH -> controls.torch()
        MiniAppFeature.SCAN, MiniAppFeature.CAMERA, MiniAppFeature.MICROPHONE,
        MiniAppFeature.CLIPBOARD_READ, MiniAppFeature.CLIPBOARD_WRITE, MiniAppFeature.SHARE_IN,
        MiniAppFeature.MEDIA, MiniAppFeature.FOLDER, MiniAppFeature.ALL_FILES,
        MiniAppFeature.CONTACTS_PICK, MiniAppFeature.CONTACTS, MiniAppFeature.CONTACTS_WRITE,
        MiniAppFeature.CONTACTS_DELETE, MiniAppFeature.CONTACTS_DELETE_ALWAYS, MiniAppFeature.CALENDAR,
        MiniAppFeature.CALENDAR_WRITE, MiniAppFeature.CALENDAR_DELETE, MiniAppFeature.CALENDAR_DELETE_ALWAYS,
        MiniAppFeature.EMAIL, MiniAppFeature.SMS, MiniAppFeature.SMS_SEND, MiniAppFeature.SMS_SEND_ALWAYS,
        MiniAppFeature.CALL_PLACE, MiniAppFeature.CALL_PLACE_ALWAYS, MiniAppFeature.CALL_ANSWER, MiniAppFeature.PHONE,
        MiniAppFeature.CALL_LOG, MiniAppFeature.CALL_LOG_ADD, MiniAppFeature.CALL_LOG_DELETE,
        MiniAppFeature.CALL_LOG_DELETE_ALWAYS, MiniAppFeature.ACCOUNTS,
        MiniAppFeature.LOCAL_NETWORK, MiniAppFeature.WIFI, MiniAppFeature.WIFI_DIRECT,
        MiniAppFeature.WIFI_SUGGEST, MiniAppFeature.INFRARED, MiniAppFeature.BLUETOOTH_CONNECT,
        MiniAppFeature.NFC_REPLY, MiniAppFeature.USB, MiniAppFeature.MIDI,
        MiniAppFeature.CONFIRM, MiniAppFeature.VOLUME, MiniAppFeature.BATTERY, MiniAppFeature.OPEN,
        MiniAppFeature.PRINT, MiniAppFeature.PIP -> error("$feature isn't started here")
    }

    /**
     * One contact from Android's own picker, which needs no contacts
     * permission, or null when the user closes it.
     */
    private suspend fun pickContact(): Any? {
        if (contactAnswer != null) return null // A second tap while the picker opens.
        var missing = false
        val uri = suspendCancellableCoroutine<Uri?> { answer ->
            contactAnswer = answer
            try {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(
                    Intent(Intent.ACTION_PICK).setType(ContactsContract.Contacts.CONTENT_TYPE), REQUEST_CONTACT,
                )
            } catch (_: ActivityNotFoundException) {
                contactAnswer = null
                missing = true
                if (answer.isActive) answer.resume(null)
            }
        }
        if (missing) throw MiniAppRefusal(tr("No app can pick contacts."))
        if (uri == null) return null
        return personal(MiniAppFeature.CONTACTS_PICK).picked(uri) ?: throw MiniAppRefusal(tr("Couldn't read that contact."))
    }

    /** Android's contact picker closed: [uri] is the contact the user picked, or null when they cancelled. */
    fun onContactPicked(uri: Uri?) {
        contactAnswer?.takeIf { it.isActive }?.resume(uri)
        contactAnswer = null
    }

    /** Android's screen-lock prompt closed: true when the user confirmed it was them. */
    fun onConfirmed(resultCode: Int) {
        confirmAnswer?.takeIf { it.isActive }?.resume(resultCode == Activity.RESULT_OK)
        confirmAnswer = null
    }

    /** Asks for the phone's screen lock (fingerprint, face, PIN or pattern) and gives only the yes or no. */
    @Suppress("DEPRECATION")
    private suspend fun confirmIdentity(): Boolean {
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || !keyguard.isDeviceSecure) throw MiniAppRefusal(tr("Set a screen lock on this phone first"))
        if (confirmAnswer != null) throw MiniAppRefusal(tr("Already asking"))
        val prompt = keyguard.createConfirmDeviceCredentialIntent(loaded.spec.title.take(MiniAppParse.MAX_TITLE), null)
            ?: throw MiniAppRefusal(tr("Set a screen lock on this phone first"))
        return suspendCancellableCoroutine { answer ->
            confirmAnswer = answer
            try {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(prompt, REQUEST_CONFIRM)
            } catch (_: ActivityNotFoundException) {
                confirmAnswer = null
                if (answer.isActive) answer.resume(false)
            }
        }
    }

    /** Opens the phone's mail app on a new draft; the user sends it there. */
    private fun compose(options: JSONObject): Any? {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
            addresses(options.opt("to")).takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_EMAIL, it) }
            addresses(options.opt("cc")).takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_CC, it) }
            addresses(options.opt("bcc")).takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_BCC, it) }
            options.optString("subject").take(EMAIL_SUBJECT).takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
            options.optString("body").take(EMAIL_BODY).takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_TEXT, it) }
        }
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            throw MiniAppRefusal(tr("No email app can do that."))
        }
        return true
    }

    private fun addresses(value: Any?): Array<String> = when (value) {
        is JSONArray -> List(value.length()) { value.optString(it).trim() }.filter { it.isNotEmpty() }.toTypedArray()
        is String -> value.split(',').map(String::trim).filter { it.isNotEmpty() }.toTypedArray()
        else -> emptyArray()
    }

    private fun setBrightness(level: Float) {
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = level }
    }

    companion object {
        const val REQUEST_PERMISSION = 3
        const val REQUEST_SCAN = 4
        const val REQUEST_FOLDER = 6
        const val REQUEST_CONTACT = 7
        const val REQUEST_CONFIRM = 8
        private const val ALLOW_DELAY_MS = 500L
        private const val MIN_BRIGHTNESS = 0.05
        private const val MAX_WATCHES = 8
        private const val PRECISE_EVERY_MS = 1_000L
        private const val APPROXIMATE_EVERY_MS = 60_000L
        private const val EMAIL_SUBJECT = 200
        private const val EMAIL_BODY = 20_000

        /** The buttons a dialog offers that let something happen, which wait until it has been in front. */
        private val ALLOW_BUTTONS = intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEUTRAL)

        /** How long a page has to turn its camera and microphone off after the app was left. */
        private const val LET_GO_MS = 2_000L
        private const val PERMISSION_DENIED = 1
        private const val POSITION_UNAVAILABLE = 2

        private val CAPTURE = mapOf(
            PermissionRequest.RESOURCE_VIDEO_CAPTURE to MiniAppFeature.CAMERA,
            PermissionRequest.RESOURCE_AUDIO_CAPTURE to MiniAppFeature.MICROPHONE,
        )

        /** Android 11+ lets the user give an app all files in Settings; replaceable in tests. */
        @Volatile
        internal var allFilesAllowed: () -> Boolean = {
            Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
        }

        /** Android's permissions for a feature, and whether it needs all of them or any one. */
        private class Required(val permissions: List<String>, val all: Boolean = false)

        /**
         * Android's permissions for a feature. One of them is enough: Android's
         * own question offers only the approximate location too, and it puts a
         * contact or calendar permission pair in one dialog. The media ones are
         * separate on Android 13 and newer; before that one storage permission covers them.
         */
        private fun androidNeeded(feature: MiniAppFeature): Required? = when (feature) {
            MiniAppFeature.CAMERA -> Required(listOf(Manifest.permission.CAMERA))
            MiniAppFeature.MICROPHONE, MiniAppFeature.LISTEN -> Required(listOf(Manifest.permission.RECORD_AUDIO))
            MiniAppFeature.LOCATION -> Required(listOf(Manifest.permission.ACCESS_COARSE_LOCATION))
            MiniAppFeature.PRECISE_LOCATION -> Required(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            MiniAppFeature.MEDIA -> Required(
                if (Build.VERSION.SDK_INT >= 33) {
                    listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
                } else {
                    listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                },
            )
            // Below Android 11 (which uses the special access instead) one storage permission is all files.
            MiniAppFeature.ALL_FILES -> if (Build.VERSION.SDK_INT < 30) Required(listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)) else null
            MiniAppFeature.CONTACTS -> Required(listOf(Manifest.permission.READ_CONTACTS))
            MiniAppFeature.CONTACTS_WRITE, MiniAppFeature.CONTACTS_DELETE ->
                Required(listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS), all = true)
            MiniAppFeature.CALENDAR -> Required(listOf(Manifest.permission.READ_CALENDAR))
            MiniAppFeature.CALENDAR_WRITE, MiniAppFeature.CALENDAR_DELETE ->
                Required(listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), all = true)
            MiniAppFeature.SMS -> Required(listOf(Manifest.permission.READ_SMS))
            MiniAppFeature.SMS_WATCH -> Required(listOf(Manifest.permission.RECEIVE_SMS))
            MiniAppFeature.SMS_SEND -> Required(listOf(Manifest.permission.SEND_SMS))
            MiniAppFeature.CALL_PLACE -> Required(listOf(Manifest.permission.CALL_PHONE))
            MiniAppFeature.CALL_ANSWER -> Required(listOf(Manifest.permission.ANSWER_PHONE_CALLS))
            MiniAppFeature.PHONE -> Required(listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS))
            MiniAppFeature.CALL_LOG -> Required(listOf(Manifest.permission.READ_CALL_LOG))
            MiniAppFeature.CALL_LOG_ADD, MiniAppFeature.CALL_LOG_DELETE -> Required(listOf(Manifest.permission.WRITE_CALL_LOG))
            MiniAppFeature.ACCOUNTS -> Required(listOf(Manifest.permission.GET_ACCOUNTS))
            // Listing Wi-Fi networks still needs location on Android 13 and newer, with nearby devices access.
            // Android 12 and newer wants coarse location asked alongside fine, or the dialog never shows.
            MiniAppFeature.WIFI ->
                if (Build.VERSION.SDK_INT >= 33) {
                    Required(
                        listOf(
                            Manifest.permission.NEARBY_WIFI_DEVICES,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        ),
                        all = true,
                    )
                } else {
                    Required(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), all = true)
                }
            MiniAppFeature.WIFI_DIRECT ->
                if (Build.VERSION.SDK_INT >= 33) {
                    Required(listOf(Manifest.permission.NEARBY_WIFI_DEVICES))
                } else {
                    Required(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), all = true)
                }
            MiniAppFeature.BLUETOOTH_SCAN ->
                if (Build.VERSION.SDK_INT >= 31) {
                    Required(listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT), all = true)
                } else {
                    Required(listOf(Manifest.permission.ACCESS_FINE_LOCATION))
                }
            MiniAppFeature.BLUETOOTH_CONNECT ->
                if (Build.VERSION.SDK_INT >= 31) Required(listOf(Manifest.permission.BLUETOOTH_CONNECT)) else null
            MiniAppFeature.BLUETOOTH_ADVERTISE ->
                if (Build.VERSION.SDK_INT >= 31) Required(listOf(Manifest.permission.BLUETOOTH_ADVERTISE)) else null
            else -> null
        }

        /** Everything that needs a phone service: absent on tablets and phones without one. */
        private val TELEPHONY = setOf(
            MiniAppFeature.SMS, MiniAppFeature.SMS_WATCH, MiniAppFeature.SMS_SEND,
            MiniAppFeature.CALL_PLACE, MiniAppFeature.CALL_ANSWER, MiniAppFeature.PHONE,
            MiniAppFeature.CALL_LOG, MiniAppFeature.CALL_LOG_ADD, MiniAppFeature.CALL_LOG_DELETE,
        )

        /** Everything that needs Wi-Fi. */
        private val WIFI_FEATURES = setOf(MiniAppFeature.WIFI, MiniAppFeature.WIFI_DIRECT, MiniAppFeature.WIFI_SUGGEST)

        /** Everything that needs Bluetooth. */
        private val BLUETOOTH_FEATURES = setOf(
            MiniAppFeature.BLUETOOTH_SCAN, MiniAppFeature.BLUETOOTH_CONNECT,
            MiniAppFeature.BLUETOOTH_NOTIFY, MiniAppFeature.BLUETOOTH_ADVERTISE,
        )

        /** Everything that needs NFC. */
        private val NFC_FEATURES = setOf(MiniAppFeature.NFC, MiniAppFeature.NFC_EMULATE, MiniAppFeature.NFC_REPLY)

        /** Card emulation for a mini app needs Android 12 or newer to register the app's own AIDs. */
        private val NFC_EMULATE_FEATURES = setOf(MiniAppFeature.NFC_EMULATE, MiniAppFeature.NFC_REPLY)

        /** What `hermes.device` can't offer on this phone. */
        fun lacking(activity: Activity): Set<MiniAppFeature> = buildSet {
            val manager = activity.packageManager
            if (!manager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) add(MiniAppFeature.SCAN)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) add(MiniAppFeature.TORCH)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) || !SpeechRecognizer.isRecognitionAvailable(activity)) {
                add(MiniAppFeature.LISTEN)
            }
            val keyguard = activity.getSystemService(KeyguardManager::class.java)
            if (keyguard == null || !keyguard.isDeviceSecure) add(MiniAppFeature.CONFIRM)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) addAll(TELEPHONY)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_WIFI)) addAll(WIFI_FEATURES)
            else if (!manager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) add(MiniAppFeature.WIFI_DIRECT)
            if (Build.VERSION.SDK_INT < 30) add(MiniAppFeature.WIFI_SUGGEST)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_CONSUMER_IR)) add(MiniAppFeature.INFRARED)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) addAll(BLUETOOTH_FEATURES)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_NFC)) addAll(NFC_FEATURES)
            if (Build.VERSION.SDK_INT < 31) addAll(NFC_EMULATE_FEATURES)
            if (!manager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) add(MiniAppFeature.USB)
        }

        /** Why this phone can't do [feature], or null when it can. */
        internal fun missing(activity: Activity, feature: MiniAppFeature): String? = when {
            feature !in lacking(activity) -> null
            feature == MiniAppFeature.SCAN -> tr("This phone has no camera")
            feature == MiniAppFeature.TORCH -> tr("This phone has no flashlight")
            feature == MiniAppFeature.LISTEN ->
                if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)) tr("This phone has no microphone")
                else tr("This phone can't turn speech into text")
            feature == MiniAppFeature.CONFIRM -> tr("Set a screen lock on this phone first")
            feature == MiniAppFeature.WIFI -> tr("This phone has no Wi-Fi")
            feature == MiniAppFeature.WIFI_DIRECT -> tr("This phone can't use Wi-Fi Direct")
            feature == MiniAppFeature.WIFI_SUGGEST ->
                if (Build.VERSION.SDK_INT < 30) tr("Suggesting Wi-Fi networks needs Android 11 or newer")
                else tr("This phone can't suggest Wi-Fi networks")
            feature == MiniAppFeature.INFRARED -> tr("This phone can't send infrared signals")
            feature in BLUETOOTH_FEATURES -> tr("This phone has no Bluetooth")
            feature == MiniAppFeature.NFC -> tr("This phone has no NFC")
            feature in NFC_EMULATE_FEATURES ->
                if (Build.VERSION.SDK_INT < 31) tr("Card emulation needs Android 12 or newer")
                else tr("This phone has no NFC")
            feature == MiniAppFeature.USB -> tr("This phone can't use USB devices")
            else -> tr("This phone can't make calls or send texts")
        }

        /** [at] as the web's GeolocationPosition. Without [precise], as rough as the area Conduit shares with Hermes. */
        internal fun position(at: Location, precise: Boolean): JSONObject {
            fun place(degrees: Double) = if (precise) degrees else LocationPrecisionRules.rounded(degrees, 2)
            fun detail(known: Boolean, value: Number): Any = if (precise && known) value else JSONObject.NULL
            val accuracy = at.accuracy.toDouble()
            val coords = JSONObject()
                .put("latitude", place(at.latitude))
                .put("longitude", place(at.longitude))
                .put("accuracy", if (precise) accuracy else maxOf(accuracy, LocationPrecisionRules.AREA_MINIMUM_ACCURACY))
                .put("altitude", detail(at.hasAltitude(), at.altitude))
                .put("altitudeAccuracy", detail(at.hasVerticalAccuracy(), at.verticalAccuracyMeters))
                .put("heading", detail(at.hasBearing(), at.bearing))
                .put("speed", detail(at.hasSpeed(), at.speed))
            return JSONObject().put("coords", coords).put("timestamp", at.time)
        }
    }
}
