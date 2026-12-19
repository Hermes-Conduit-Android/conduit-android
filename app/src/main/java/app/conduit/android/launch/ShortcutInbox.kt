package app.conduit.android.launch

import android.content.Context
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.location.SealedHostClient
import app.conduit.android.location.SealingScheme
import app.conduit.android.location.SharingStorage
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.regex.Pattern

/** Where the sealed inbox queue and its agreed keys live (encrypted on Android; a map in tests). */
interface ShortcutInboxStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** In-memory storage for JVM tests, which have no Android Keystore. */
class InMemoryShortcutInboxStorage : ShortcutInboxStorage {
    private val values = mutableMapOf<String, String>()
    @Synchronized override fun get(key: String): String? = values[key]
    @Synchronized override fun put(key: String, value: String) { values[key] = value }
    @Synchronized override fun remove(key: String) { values.remove(key) }
}

/** Encrypted preferences file for the inbox queue and keys; restarts cleanly on keystore loss. */
class AndroidShortcutInboxStorage(context: Context) : ShortcutInboxStorage {
    private val appContext = context.applicationContext
    private val prefs by lazy { SharingStorage(appContext, "conduit_shortcut_inbox") }
    override fun get(key: String): String? = prefs.get(key)
    override fun put(key: String, value: String) = prefs.put(key, value)
    override fun remove(key: String) = prefs.remove(key)
}

/** One run of an automation, as the inbox stores it (iOS `ShortcutEvent`). */
@ConsistentCopyVisibility
@Serializable
data class ShortcutEvent private constructor(
    val id: String,
    val kind: Kind,
    val atEpochMs: Long,
    val source: String?,
    val title: String?,
    val text: String?,
    val amount: String?,
) {
    @Serializable
    enum class Kind(val wire: String) {
        Notification("notification"), Message("message"), Email("email"),
        Transaction("transaction"), Nfc("nfc"), Sound("sound"), Other("other");

        companion object {
            fun fromWire(value: String?): Kind =
                entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: Other
        }
    }

    val carriesSomething: Boolean get() = source != null || title != null || text != null || amount != null

    /** The event as the batch sends it: its time with the phone's offset. */
    fun json(timeZone: ZoneId = ZoneId.systemDefault()): JsonObject = buildJsonObject {
        put("id", id)
        put("kind", kind.wire)
        put("at", TIME_FORMATTER.format(OffsetDateTime.ofInstant(Instant.ofEpochMilli(atEpochMs), timeZone)))
        source?.let { put("source", it) }
        title?.let { put("title", it) }
        text?.let { put("text", it) }
        amount?.let { put("amount", it) }
    }

    companion object {
        const val MAX_SOURCE = 120
        const val MAX_TITLE = 200
        const val MAX_TEXT = 4_000
        const val MAX_AMOUNT = 40
        private val TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)

        operator fun invoke(
            id: String = UUID.randomUUID().toString(),
            kind: Kind = Kind.Other,
            atEpochMs: Long = System.currentTimeMillis(),
            source: String? = null,
            title: String? = null,
            text: String? = null,
            amount: String? = null,
        ) = ShortcutEvent(
            id, kind, atEpochMs,
            cleaned(source, MAX_SOURCE), cleaned(title, MAX_TITLE), cleaned(text, MAX_TEXT), cleaned(amount, MAX_AMOUNT),
        )

        /** Trims and caps by Unicode code points, as Python counts characters and iOS unicode scalars. */
        private fun cleaned(value: String?, limit: Int): String? {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            return if (trimmed.codePointCount(0, trimmed.length) <= limit) trimmed
            else trimmed.substring(0, trimmed.offsetByCodePoints(0, limit))
        }
    }
}

/** Sign-in codes and magic links: never logged. Matches the host's `looks_like_code`. */
object ShortcutEventFilter {
    private const val UNICODE_ICASE = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE

    // Android's ICU Pattern enables Unicode character classes by default and throws
    // IllegalArgumentException if Pattern.UNICODE_CHARACTER_CLASS is passed; OpenJDK needs the flag.
    private fun compileUnicode(pattern: String, flags: Int = 0): Regex = try {
        Pattern.compile(pattern, flags or Pattern.UNICODE_CHARACTER_CLASS).toRegex()
    } catch (_: IllegalArgumentException) {
        Pattern.compile(pattern, flags).toRegex()
    }

    private val words = compileUnicode(
        """\b(verification|verify|security|login|log-in|sign-in|signin|one[- ]time|two[- ]factor|authentication|auth|confirmation|access)\s+(code|password|pin|link)\b|\b(otp|2fa|passcode)\b|\b(your|the|this|ton|votre)\s+code\b|\bcode\s*(is|:|est)|\bcode de (vérification|sécurité|confirmation)\b|\bmot de passe (à usage unique|temporaire)\b""",
        UNICODE_ICASE,
    )
    private val digits = compileUnicode(
        """(?<![\d.,$€£])\b\d{4,8}\b(?![.,]\d)|\b\d{3}[- ]\d{3}\b|\b[A-Z0-9]{3,4}-[A-Z0-9]{3,4}\b""",
    )
    private val link = compileUnicode(
        """\b(sign[- ]?in|log[- ]?in|verification|verify|magic|confirm)\b[^\n]{0,80}https?://""",
        UNICODE_ICASE,
    )

    fun looksLikeCode(vararg parts: String?): Boolean {
        val text = parts.filterNotNull().joinToString(" ")
        return (words.containsMatchIn(text) && digits.containsMatchIn(text)) || link.containsMatchIn(text)
    }

    /** Every field an automation takes: a code in From or Amount stays on the phone too. */
    fun looksLikeCode(event: ShortcutEvent): Boolean = looksLikeCode(event.source, event.title, event.text, event.amount)
}

/** Sealed end-to-end inbox messages: X25519, HKDF-SHA256, ChaCha20-Poly1305 via [SealingScheme]. */
object ShortcutInboxCrypto {
    const val SALT = "conduit-inbox-v1"
    const val INGEST_INFO = "conduit-inbox-v1 ingest device-to-host"
    const val ANSWER_INFO = "conduit-inbox-v1 answer host-to-device"
    const val AAD_TAG = "conduit-inbox/1"

    typealias Failure = SealingScheme.Failure
    typealias DeviceKeys = SealingScheme.DeviceKeys

    class SessionKey(val kid: String, val ingest: ByteArray, val answer: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is SessionKey && kid == other.kid && ingest.contentEquals(other.ingest) && answer.contentEquals(other.answer)
        override fun hashCode(): Int = kid.hashCode()
    }

    private val scheme = SealingScheme(
        salt = SALT,
        ingestInfo = INGEST_INFO,
        kidLabel = "conduit-inbox-kid\n",
        aadTag = AAD_TAG,
        extraInfos = mapOf("answer" to ANSWER_INFO),
    )

    fun newDeviceKeys(): DeviceKeys = scheme.newDeviceKeys()
    fun keyId(devicePublic: ByteArray, hostPublic: ByteArray): String = scheme.keyId(devicePublic, hostPublic)
    fun ingestAAD(kid: String, deviceId: String, batchId: String): ByteArray = scheme.aad(kid, deviceId, batchId)
    fun listAAD(kid: String, deviceId: String, requestId: String): ByteArray = "$AAD_TAG\nlist\nkid=$kid\ndev=$deviceId\nreq=$requestId".toByteArray()

    fun agree(device: DeviceKeys, deviceId: String, hostPublicKey: String, kid: String): SessionKey {
        val agreed = scheme.agree(device, deviceId, hostPublicKey, kid)
        return SessionKey(agreed.kid, agreed.key, agreed.extras.getValue("answer"))
    }

    fun envelope(plaintext: ByteArray, key: SessionKey, deviceId: String, batchId: String): JsonObject =
        scheme.envelope(plaintext, SealingScheme.SessionKey(key.kid, key.ingest, deviceId), batchId)

    fun openAnswer(body: JsonObject, key: SessionKey, deviceId: String, requestId: String): ByteArray =
        SealingScheme.openSealed(body, key.answer, listAAD(key.kid, deviceId, requestId)) ?: throw Failure("malformed answer")
}

/** The dashboard and profile an event was logged for (iOS `ShortcutInboxScope`). */
@Serializable
data class ShortcutInboxScope(val dashboardId: String, val profile: String) {
    /** A stable name for this inbox's queue slot and key. */
    val storageId: String
        get() = MessageDigest.getInstance("SHA-256")
            .digest("${dashboardId.lowercase()}\n$profile".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
}

@Serializable
private data class StoredSlot(
    val scope: ShortcutInboxScope? = null,
    val deviceId: String? = null,
    val events: List<ShortcutEvent> = emptyList(),
)

@Serializable
private data class StoredKey(val kid: String, val ingest: String, val answer: String)

private val queueJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private const val QUEUE_KEY = "queue"

private fun readAllSlots(storage: ShortcutInboxStorage): MutableMap<String, StoredSlot>? {
    val raw = try { storage.get(QUEUE_KEY) } catch (_: Exception) { return null } ?: return mutableMapOf()
    return try {
        queueJson.decodeFromString<Map<String, StoredSlot>>(raw).toMutableMap()
    } catch (_: Exception) {
        // Never keep an unreadable queue: start over, as iOS sets the file aside.
        runCatching { storage.remove(QUEUE_KEY) }
        mutableMapOf()
    }
}

private fun writeAllSlots(storage: ShortcutInboxStorage, all: Map<String, StoredSlot>): Boolean =
    runCatching { storage.put(QUEUE_KEY, queueJson.encodeToString(all)) }.isSuccess

/**
 * Events waiting per dashboard and profile, oldest first: at most [CAPACITY]
 * per inbox, never older than [KEEP_DAYS] days.
 */
class ShortcutInboxQueue(
    private val storage: ShortcutInboxStorage,
    val scope: ShortcutInboxScope,
    private val localState: ShortcutInboxLocalState? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private fun saveSlot(all: MutableMap<String, StoredSlot>, slot: StoredSlot, waiting: Int): Boolean {
        all[scope.storageId] = slot
        if (!writeAllSlots(storage, all)) return false
        localState?.noteQueue(scope.storageId, waiting)
        return true
    }

    /** The id this inbox's events go under, made on first use; null when it can't be stored. */
    fun ensureDeviceId(): String? = synchronized(storage) {
        val all = readAllSlots(storage) ?: return null
        val existing = all[scope.storageId]
        existing?.deviceId?.let { return it }
        val made = newId("inbox-")
        val next = (existing ?: StoredSlot(scope = scope)).copy(scope = existing?.scope ?: scope, deviceId = made)
        made.takeIf { saveSlot(all, next, next.events.count { it.atEpochMs >= now() - KEEP_MS }) }
    }

    /** The id this inbox already has; null before its first event. */
    val knownDeviceId: String? get() = synchronized(storage) { readAllSlots(storage)?.get(scope.storageId)?.deviceId }

    fun pending(now: Long = now()): List<ShortcutEvent> = synchronized(storage) {
        val all = readAllSlots(storage) ?: return emptyList()
        val slot = all[scope.storageId] ?: return emptyList()
        val kept = slot.events.filter { it.atEpochMs >= now - KEEP_MS }
        if (kept.size != slot.events.size) saveSlot(all, slot.copy(events = kept), kept.size)
        else localState?.noteQueue(scope.storageId, kept.size)
        kept
    }

    /** False when the event couldn't be kept. */
    fun add(event: ShortcutEvent, now: Long = now()): Boolean = synchronized(storage) {
        val all = readAllSlots(storage) ?: return false
        if (event.atEpochMs < now - KEEP_MS) return true
        val existing = all[scope.storageId]
        val kept = (existing?.events.orEmpty().filter { it.atEpochMs >= now - KEEP_MS } + event).takeLast(CAPACITY)
        saveSlot(all, StoredSlot(existing?.scope ?: scope, existing?.deviceId, kept), kept.size)
    }

    fun remove(sent: List<ShortcutEvent>) = remove(sent.map { it.id }.toSet())

    fun remove(ids: Set<String>) {
        synchronized(storage) {
            val all = readAllSlots(storage) ?: return
            val slot = all[scope.storageId]?.takeIf { s -> s.events.any { it.id in ids } } ?: return
            val kept = slot.events.filter { it.atEpochMs >= now() - KEEP_MS && it.id !in ids }
            saveSlot(all, slot.copy(events = kept), kept.size)
        }
    }

    /** Forgets what waits for this inbox; its device id stays. */
    fun clear() {
        synchronized(storage) {
            val all = readAllSlots(storage) ?: return
            val slot = all[scope.storageId]?.takeIf { it.events.isNotEmpty() } ?: return
            saveSlot(all, slot.copy(events = emptyList()), 0)
        }
    }

    companion object {
        const val CAPACITY = 50
        const val KEEP_DAYS = 30
        const val KEEP_MS = KEEP_DAYS * 86_400_000L

        /** Forgets every inbox of a dashboard the user removed, and its keys. */
        fun forgetDashboard(dashboardId: String, storage: ShortcutInboxStorage, localState: ShortcutInboxLocalState? = null) {
            synchronized(storage) {
                val all = readAllSlots(storage) ?: return
                val gone = all.filterValues { it.scope?.dashboardId?.equals(dashboardId, ignoreCase = true) == true }
                if (gone.isEmpty()) return
                for ((id, slot) in gone) {
                    all.remove(id)
                    ShortcutInboxKeyStore(storage, slot.scope!!, localState).clear()
                    localState?.noteQueue(id, 0)
                }
                writeAllSlots(storage, all)
            }
        }
    }
}

/** The key this inbox agreed with its profile, kept encrypted per scope. */
class ShortcutInboxKeyStore(
    private val storage: ShortcutInboxStorage,
    private val scope: ShortcutInboxScope,
    private val localState: ShortcutInboxLocalState? = null,
) {
    private val slot = "key.${scope.storageId}"

    fun load(): ShortcutInboxCrypto.SessionKey? {
        val stored = runCatching { storage.get(slot)?.let { queueJson.decodeFromString<StoredKey>(it) } }.getOrNull() ?: return null
        val ingest = NotificationE2E.base64UrlDecoded(stored.ingest)?.takeIf { it.size == 32 } ?: return null
        val answer = NotificationE2E.base64UrlDecoded(stored.answer)?.takeIf { it.size == 32 } ?: return null
        return ShortcutInboxCrypto.SessionKey(stored.kid, ingest, answer)
    }

    fun save(key: ShortcutInboxCrypto.SessionKey): Boolean = runCatching {
        val payload = StoredKey(key.kid, NotificationE2E.base64Url(key.ingest), NotificationE2E.base64Url(key.answer))
        storage.put(slot, queueJson.encodeToString(payload))
        localState?.noteKey(scope.storageId, true)
    }.isSuccess

    fun clear() {
        runCatching { storage.remove(slot) }
        localState?.noteKey(scope.storageId, false)
    }
}

/** In-memory view of each inbox's key and waiting count so Settings never reads disk while drawing. */
class ShortcutInboxLocalState {
    data class Snapshot(val waiting: Map<String, Int> = emptyMap(), val keyed: Map<String, Boolean> = emptyMap()) {
        /** Whether this inbox has a key or waiting events; null until it's known. */
        fun hasLocalData(scope: ShortcutInboxScope): Boolean? =
            waiting[scope.storageId]?.let { w -> keyed[scope.storageId]?.let { k -> k || w > 0 } }
    }

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun hasLocalData(scope: ShortcutInboxScope): Boolean? = _snapshot.value.hasLocalData(scope)
    fun waitingCount(scope: ShortcutInboxScope): Int? = _snapshot.value.waiting[scope.storageId]

    /** Reads one inbox's state from disk, unless already known. */
    fun load(scope: ShortcutInboxScope, queue: ShortcutInboxQueue, keys: ShortcutInboxKeyStore, now: Long) {
        val id = scope.storageId
        val count = _snapshot.value.waiting[id] ?: queue.pending(now).size
        val keyed = _snapshot.value.keyed[id] ?: (keys.load() != null)
        _snapshot.update { s ->
            s.copy(
                waiting = if (id in s.waiting) s.waiting else s.waiting + (id to count),
                keyed = if (id in s.keyed) s.keyed else s.keyed + (id to keyed),
            )
        }
    }

    fun noteQueue(storageId: String, waiting: Int) =
        _snapshot.update { s -> if (s.waiting[storageId] == waiting) s else s.copy(waiting = s.waiting + (storageId to waiting)) }

    fun noteKey(storageId: String, keyed: Boolean) =
        _snapshot.update { s -> if (s.keyed[storageId] == keyed) s else s.copy(keyed = s.keyed + (storageId to keyed)) }
}

/**
 * Per-install token gating exported [LogToHermesReceiver] broadcasts.
 * The gate defaults to ON so arbitrary installed apps cannot inject events;
 * users can copy, regenerate, or turn off the gate in Settings > Shortcuts inbox.
 */
class ShortcutBroadcastAuth(
    private val storage: ShortcutInboxStorage,
    private val random: SecureRandom = SecureRandom(),
) {
    fun isTokenRequired(): Boolean = synchronized(storage) {
        runCatching { storage.get(REQUIRE_TOKEN_KEY) }.getOrNull() != "false"
    }

    fun setTokenRequired(required: Boolean): Boolean = synchronized(storage) {
        runCatching { storage.put(REQUIRE_TOKEN_KEY, if (required) "true" else "false") }.isSuccess
    }

    fun existingToken(): String? = synchronized(storage) {
        runCatching { storage.get(TOKEN_KEY) }.getOrNull()?.takeIf(String::isNotBlank)
    }

    /** Returns this install's token, generating and persisting one on first access. */
    fun token(): String? = synchronized(storage) {
        existingToken() ?: generateAndSave()
    }

    /** Replaces this install's token with a new random value. */
    fun regenerateToken(): String? = synchronized(storage) {
        generateAndSave()
    }

    fun isAuthorized(supplied: String?): Boolean {
        if (!isTokenRequired()) return true
        val expected = existingToken() ?: return false
        val actual = supplied?.trim()?.takeIf(String::isNotEmpty) ?: return false
        return constantTimeEquals(expected, actual)
    }

    private fun generateAndSave(): String? {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        val created = NotificationE2E.base64Url(bytes)
        return created.takeIf { runCatching { storage.put(TOKEN_KEY, created) }.isSuccess }
    }

    companion object {
        private const val TOKEN_KEY = "broadcast_token"
        private const val REQUIRE_TOKEN_KEY = "broadcast_token_required"
        private const val TOKEN_BYTES = 32

        internal fun constantTimeEquals(expected: String, actual: String): Boolean =
            MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                actual.toByteArray(Charsets.UTF_8),
            )
    }
}

/** One inbox operation at a time (sends, key agreements, lists and deletes). */
class ShortcutInboxGate {
    private val mutex = Mutex()
    suspend fun <T> run(operation: suspend () -> T): T = mutex.withLock { operation() }
}

/** What the phone couldn't do itself (iOS `ShortcutInboxUnavailable`). */
sealed class ShortcutInboxUnavailable(message: String) : Exception(message) {
    object Storage : ShortcutInboxUnavailable("storage")
    object OutOfTime : ShortcutInboxUnavailable("out of time")
    object OtherDashboard : ShortcutInboxUnavailable("another dashboard is in use")
    object NotConnected : ShortcutInboxUnavailable("not connected")
}

typealias ShortcutInboxRequest = suspend (path: String, method: String, body: JsonObject?) -> JsonObject

/** Sends what's waiting, this run's event last, in one sealed batch. */
class ShortcutInboxSender(
    private val queue: ShortcutInboxQueue,
    private val keys: ShortcutInboxKeyStore,
    private val deviceName: String = "Android",
    private val timeZone: ZoneId = ZoneId.systemDefault(),
) {
    suspend fun send(request: ShortcutInboxRequest): Int {
        val events = queue.pending()
        if (events.isEmpty()) return 0
        val deviceId = queue.ensureDeviceId() ?: throw ShortcutInboxUnavailable.Storage
        val batchId = newId("batch-")
        val plaintext = buildJsonObject {
            put("batch_id", batchId)
            putJsonObject("device") { put("name", deviceName); put("time_zone", timeZone.id) }
            put("keep_days", ShortcutInboxQueue.KEEP_DAYS)
            putJsonArray("events") { events.forEach { add(it.json(timeZone)) } }
        }.toString().toByteArray()

        suspend fun post(key: ShortcutInboxCrypto.SessionKey) =
            request("$BASE/ingest", "POST", ShortcutInboxCrypto.envelope(plaintext, key, deviceId, batchId))

        try {
            post(ensureKey(deviceId, request))
        } catch (e: DashboardHttpException) {
            if (e.status != 409 || !HostKeyConflict.isKeyLoss(e.detail)) throw e
            // The host forgot or replaced this phone's key: agree a new one, once.
            keys.clear()
            post(ensureKey(deviceId, request))
        }
        queue.remove(events)
        return events.size
    }

    private suspend fun ensureKey(deviceId: String, request: ShortcutInboxRequest): ShortcutInboxCrypto.SessionKey {
        val status = request("$BASE/status?device_id=${SealedHostClient.encode(deviceId)}", "GET", null)
        val hostKid = (status["device"] as? JsonObject)?.stringValue("kid")
        keys.load()?.takeIf { hostKid != null && it.kid == hostKid }?.let { return it }
        val device = ShortcutInboxCrypto.newDeviceKeys()
        val answer = request(
            "$BASE/key",
            "POST",
            buildJsonObject {
                put("device_id", deviceId)
                put("device_name", deviceName)
                put("public_key", NotificationE2E.base64Url(device.publicKey))
            },
        )
        val hostPublic = answer.stringValue("host_public_key")
        val kid = answer.stringValue("kid")
        if (hostPublic == null || kid == null) throw IOException("The host didn't return a key.")
        return ShortcutInboxCrypto.agree(device, deviceId, hostPublic, kid).also(keys::save)
    }

    companion object {
        const val BASE = "/api/plugins/conduit_push/inbox"
    }
}

/** One logged event as the Settings page shows it (iOS `ShortcutInboxEntry`). */
data class ShortcutInboxEntry(
    val id: String,
    val kind: ShortcutEvent.Kind,
    val atEpochMs: Long? = null,
    val source: String? = null,
    val title: String? = null,
    val text: String? = null,
    val amount: String? = null,
) {
    companion object {
        fun parse(item: JsonObject): ShortcutInboxEntry? = item.stringValue("id")?.let { id ->
            ShortcutInboxEntry(
                id, ShortcutEvent.Kind.fromWire(item.stringValue("kind")), item.stringValue("at")?.let(::parseIsoTime),
                item.stringValue("source"), item.stringValue("title"), item.stringValue("text"), item.stringValue("amount"),
            )
        }
    }
}

/** Settings > Shortcuts inbox: reads back and deletes what this phone logged. */
class ShortcutInboxBrowser(
    private val queue: ShortcutInboxQueue,
    private val keys: ShortcutInboxKeyStore,
    private val pageSize: Int = 50,
) {
    data class Page(val entries: List<ShortcutInboxEntry>, val next: Cursor?)
    data class Cursor(val at: Long, val id: String)

    suspend fun page(before: Cursor? = null, request: ShortcutInboxRequest): Page {
        val key = keys.load() ?: return Page(emptyList(), null)
        val deviceId = queue.knownDeviceId ?: return Page(emptyList(), null)
        val requestId = newId("list-")
        val body = buildJsonObject {
            put("device_id", deviceId); put("kid", key.kid); put("request_id", requestId); put("limit", pageSize)
            before?.let { putJsonArray("before") { add(JsonPrimitive(it.at)); add(JsonPrimitive(it.id)) } }
        }
        val answer = try {
            request("${ShortcutInboxSender.BASE}/list", "POST", body)
        } catch (e: DashboardHttpException) {
            if (e.status == 409 && HostKeyConflict.isKeyLoss(e.detail)) {
                keys.clear()
                return Page(emptyList(), null)
            }
            throw e
        }
        val opened = ShortcutInboxCrypto.openAnswer(answer, key, deviceId, requestId)
        val page = runCatching { Json.parseToJsonElement(opened.decodeToString()) as? JsonObject }.getOrNull()
            ?.takeIf { it.stringValue("request_id") == requestId }
            ?: throw ShortcutInboxCrypto.Failure("malformed answer")
        val entries = (page["events"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(ShortcutInboxEntry::parse) }
        val next = (page["next"] as? JsonArray)?.takeIf { it.size == 2 }?.let { raw ->
            val at = (raw[0] as? JsonPrimitive)?.longOrNull
            val id = (raw[1] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (at != null && id != null) Cursor(at, id) else null
        }
        return Page(entries, next)
    }

    suspend fun delete(ids: List<String>, request: ShortcutInboxRequest?): Int {
        if (ids.isEmpty()) return 0
        queue.remove(ids.toSet())
        if (request == null) throw ShortcutInboxUnavailable.NotConnected
        val key = keys.load() ?: return 0
        val deviceId = queue.knownDeviceId ?: return 0
        val body = buildJsonObject {
            put("device_id", deviceId); put("kid", key.kid)
            putJsonArray("ids") { ids.forEach { add(JsonPrimitive(it)) } }
        }
        val answer = request("${ShortcutInboxSender.BASE}/delete", "POST", body)
        return (answer["deleted"] as? JsonPrimitive)?.intOrNull ?: 0
    }

    suspend fun deleteAll(request: ShortcutInboxRequest?) {
        queue.clear()
        val deviceId = queue.knownDeviceId ?: return keys.clear()
        if (request == null) throw ShortcutInboxUnavailable.NotConnected
        request("${ShortcutInboxSender.BASE}/wipe", "POST", buildJsonObject { put("device_id", deviceId) })
        keys.clear()
    }
}

internal fun parseIsoTime(text: String): Long? =
    runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()

private fun newId(prefix: String): String =
    prefix + UUID.randomUUID().toString().replace("-", "").lowercase().take(24)

private fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
