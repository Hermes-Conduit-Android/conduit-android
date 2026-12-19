package app.conduit.android.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * A bot's screen (Hermes' Bot Screen, iOS `BotScreen.swift`): the headless desktop on the Hermes
 * host that the bot's `computer_use` and headed browser act on, one per bot. Conduit watches it,
 * takes over (a sign-in, 2FA, a CAPTCHA) and hands back, through Hermes' `display.*` methods and
 * the screen's RFB stream on `/api/display/ws`, drawn by the bundled noVNC viewer page.
 */
data class BotScreenLease(val holder: String = "agent", val viewerHash: String? = null, val epoch: Int = 0) {
    /** A person took over. */
    val isHuman: Boolean get() = holder == "human"

    fun isHeld(byViewerHash: String?): Boolean =
        isHuman && byViewerHash != null && viewerHash != null && viewerHash == byViewerHash

    companion object {
        fun parse(value: JsonElement?): BotScreenLease {
            val o = value as? JsonObject ?: return BotScreenLease()
            return BotScreenLease(
                holder = o.botScreenStr("holder") ?: "agent",
                viewerHash = o.botScreenStr("viewer_hash"),
                epoch = (o["epoch"] as? JsonPrimitive)?.intOrNull ?: 0,
            )
        }

        /** `viewer_hash` as Hermes writes it for a viewer id: the first 12 hex characters of its sha256. */
        fun hash(viewerId: String): String =
            MessageDigest.getInstance("SHA-256").digest(viewerId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(12)
    }
}

data class BotScreenStatus(
    val profile: String,
    /** A host that can have a screen (Linux). */
    val isSupported: Boolean,
    val isInstalled: Boolean,
    val missing: List<String>,
    val isRunning: Boolean,
    val geometry: String,
    /** The command that installs the packages, as typed on the host. */
    val installCommand: String?,
    /** Why a start would be refused now (low memory); shown in place of Start. */
    val blocker: String?,
    val lease: BotScreenLease,
    /** Hermes' key for the profile's home, which its events carry. */
    val profileKey: String,
    /** Pending sandbox switch to the desktop image, when the bot's sandbox needs it. */
    val imageSwitch: ImageSwitch? = null,
) {
    data class ImageSwitch(val current: String, val target: String)

    /** The screen's size, for the viewer's frame; 16:10 when unknown. */
    val aspectRatio: Float
        get() {
            val parts = geometry.lowercase().split('x').mapNotNull { it.trim().toDoubleOrNull() }
            return if (parts.size == 2 && parts[0] > 0 && parts[1] > 0) (parts[0] / parts[1]).toFloat() else 1.6f
        }

    companion object {
        /** Null when the answer doesn't say whether the host is supported. */
        fun parse(o: JsonObject): BotScreenStatus? {
            val supported = (o["supported"] as? JsonPrimitive)?.booleanOrNull ?: return null
            fun flag(key: String) = (o[key] as? JsonPrimitive)?.booleanOrNull ?: false
            val imageSwitch = (o["image_switch"] as? JsonObject)?.let { img ->
                img.botScreenStr("target_image")?.takeIf { it.isNotEmpty() }?.let { target ->
                    ImageSwitch(current = img.botScreenStr("current_image").orEmpty(), target = target)
                }
            }
            return BotScreenStatus(
                profile = o.botScreenStr("profile") ?: "",
                isSupported = supported,
                isInstalled = flag("installed"),
                missing = (o["missing"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                isRunning = flag("running"),
                geometry = o.botScreenStr("geometry") ?: "",
                installCommand = o.botScreenStr("install_command")?.takeIf { it.isNotEmpty() },
                blocker = o.botScreenStr("blocker")?.takeIf { it.isNotEmpty() },
                lease = BotScreenLease.parse(o["lease"]),
                profileKey = o.botScreenStr("profile_key") ?: "",
                imageSwitch = imageSwitch,
            )
        }
    }
}

/** Live display and install-sudo frames routed from the gateway socket. */
sealed interface BotScreenEvent {
    data class Display(val type: String, val payload: JsonObject) : BotScreenEvent
    data class SudoRequested(val requestId: String, val profileKey: String) : BotScreenEvent
    data class SudoCancelled(val requestId: String) : BotScreenEvent
}

/**
 * Coalesces RFB stream bytes arriving off the main thread and drains them as bounded base64 pieces,
 * matching iOS `BotScreenStreamBuffer` so bursts don't flood the WebView bridge.
 */
class BotScreenStreamBuffer(pieceBytes: Int = DEFAULT_PIECE_BYTES) {
    private val pieceSize = pieceBytes.coerceAtLeast(1)
    private val lock = Any()
    private var opened = false
    private val pending = ByteArrayOutputStream()

    /** Buffers [bytes]; returns true when the stream is open and a drain should be scheduled. */
    fun append(bytes: ByteArray): Boolean = synchronized(lock) {
        if (bytes.isNotEmpty()) pending.write(bytes)
        opened && pending.size() > 0
    }

    /** Marks the page stream open and returns any early bytes that arrived beforehand, in order. */
    fun markOpenedAndDrain(): List<String> = synchronized(lock) { opened = true; drainLocked() }

    /** Drains pending bytes once the stream is open, cut into base64 pieces of at most [pieceSize] bytes. */
    fun drain(): List<String> = synchronized(lock) { if (opened) drainLocked() else emptyList() }

    private fun drainLocked(): List<String> {
        if (pending.size() == 0) return emptyList()
        val all = pending.toByteArray()
        pending.reset()
        val encoder = Base64.getEncoder()
        if (all.size <= pieceSize) return listOf(encoder.encodeToString(all))
        return (0 until all.size step pieceSize).map { offset ->
            encoder.encodeToString(all.copyOfRange(offset, (offset + pieceSize).coerceAtMost(all.size)))
        }
    }

    companion object {
        /** Max raw bytes per page call (~87 KB base64) to stay within Android WebView evaluateJavascript IPC limits. */
        const val DEFAULT_PIECE_BYTES = 64 * 1024
    }
}

/** The keys the screen's type bar sends besides text, as X keysyms (iOS `BotScreenKey`). */
enum class BotScreenKey(val keysym: Int) {
    Enter(0xFF0D), Tab(0xFF09), Backspace(0xFF08), Escape(0xFF1B);

    companion object {
        const val BATCH = 4096

        /** The keysym for one typed code point: Latin-1 as itself, the rest as Unicode keysyms, a line break as Return. */
        fun keysym(codePoint: Int): Int = when {
            codePoint == '\n'.code || codePoint == '\r'.code -> Enter.keysym
            codePoint == '\t'.code -> Tab.keysym
            codePoint in 0x20..0x7E || codePoint in 0xA0..0xFF -> codePoint
            else -> 0x0100_0000 + codePoint
        }

        /** [text] as keysyms: a pasted CRLF is one Return. */
        fun keysyms(text: String): List<Int> =
            text.replace("\r\n", "\n").codePoints().toArray().map(::keysym)
    }
}

/** What the viewer page says to the app (`window.webkit.messageHandlers.screen.postMessage`). */
sealed interface BotScreenPageMessage {
    data object Ready : BotScreenPageMessage
    data class Send(val stream: Int?, val base64: String) : BotScreenPageMessage
    data class Close(val stream: Int?) : BotScreenPageMessage
    data class Connected(val stream: Int?) : BotScreenPageMessage
    data class Disconnected(val stream: Int?, val clean: Boolean) : BotScreenPageMessage
    data class Failed(val stream: Int?, val reason: String) : BotScreenPageMessage

    companion object {
        fun parse(o: JsonObject): BotScreenPageMessage? {
            val stream = (o["stream"] as? JsonPrimitive)?.intOrNull
            return when (o.botScreenStr("type")) {
                "ready" -> Ready
                "send" -> Send(stream, o.botScreenStr("data") ?: return null)
                "close" -> Close(stream)
                "connected" -> Connected(stream)
                "disconnected" -> Disconnected(stream, (o["clean"] as? JsonPrimitive)?.booleanOrNull ?: false)
                "failed" -> Failed(stream, o.botScreenStr("reason") ?: "")
                else -> null
            }
        }
    }
}

/** The `display.*` calls (iOS `HermesClient.display`), each naming the bot's profile. */
class BotScreenApi(
    val events: Flow<BotScreenEvent> = emptyFlow(),
    val respondToDisplaySudo: suspend (requestId: String, password: String) -> Boolean = { _, _ -> false },
    val pendingDisplaySudo: () -> Map<String, String> = { emptyMap() },
    private val rpc: suspend (method: String, params: JsonObject, timeoutMs: Long) -> JsonObject,
) {
    suspend fun status(profile: String): BotScreenStatus? = BotScreenStatus.parse(call("display.status", profile))
    suspend fun start(profile: String): BotScreenStatus? = BotScreenStatus.parse(call("display.start", profile, timeoutMs = 60_000))
    suspend fun stop(profile: String): BotScreenStatus? = BotScreenStatus.parse(call("display.stop", profile))
    suspend fun install(profile: String): Boolean =
        (call("display.install", profile, timeoutMs = 900_000)["started"] as? JsonPrimitive)?.booleanOrNull ?: false

    suspend fun switchSandboxImage(profile: String, approve: Boolean): BotScreenStatus? =
        BotScreenStatus.parse(call("display.switchSandboxImage", profile, buildJsonObject { put("approve", approve) }))

    /** A single-use ticket for the RFB stream, the viewer id that holds the screen, and the status. */
    suspend fun observe(profile: String, viewerId: String?): Observed? {
        val answer = call("display.observe", profile, buildJsonObject { viewerId?.let { put("viewer_id", it) } })
        val ticket = answer.botScreenStr("ticket") ?: return null
        val id = answer.botScreenStr("viewer_id") ?: return null
        return Observed(ticket, id, answer.botScreenStr("path") ?: "/api/display/ws", BotScreenStatus.parse(answer))
    }

    /** Take over: the person's keyboard and pointer drive the screen; the bot's screen tools are refused. */
    suspend fun acquire(profile: String, viewerId: String): BotScreenLease =
        BotScreenLease.parse(call("display.lease.acquire", profile, buildJsonObject { put("viewer_id", viewerId); put("reason", "Conduit") })["lease"])

    /** Hand back: the bot has control again; [force] takes it from whoever holds it. */
    suspend fun release(profile: String, viewerId: String?, force: Boolean = false): BotScreenLease =
        BotScreenLease.parse(
            call(
                "display.lease.release",
                profile,
                buildJsonObject {
                    if (viewerId != null && !force) put("viewer_id", viewerId)
                    if (force) put("force", true)
                },
            )["lease"],
        )

    data class Observed(val ticket: String, val viewerId: String, val path: String, val status: BotScreenStatus?)

    private suspend fun call(method: String, profile: String, extra: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 20_000): JsonObject =
        rpc(method, buildJsonObject { extra.forEach { (k, v) -> put(k, v) }; put("profile", profile) }, timeoutMs)

    companion object {
        /** The gateway's "method not found": a Hermes without `display.*`. */
        const val METHOD_NOT_FOUND = -32601

        /** JSON-RPC's internal error: Hermes failed rather than refused, so an owed hand-back retries. */
        const val INTERNAL_ERROR = -32603

        /** A close code meaning someone else took the screen over (iOS `controlTakenCode`). */
        const val CONTROL_TAKEN_CODE = 4000
        const val MAX_RAPID_EVICTIONS = 3
    }
}

internal fun JsonObject.botScreenStr(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
