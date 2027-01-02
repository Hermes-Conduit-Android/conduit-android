package app.conduit.android.data

import app.conduit.android.net.DashboardUrl
import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import java.io.File
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/*
 * Settings > Passwords & logins: Hermes' credential vault over `vault.*` (iOS `CredentialVault.swift`,
 * `AppState+CredentialVault.swift`). Hermes answers with metadata only. What the user types into the
 * Add, Edit or Unlock form goes once onto the socket: it is never kept, logged or shown again.
 */

/** The kinds the form has fields for; Hermes' own name for each is [wire]. */
enum class VaultKind(val wire: String, private val titleEn: String) {
    Login("login", "Login"),
    Payment("payment", "Payment card"),
    Address("address", "Postal address");

    val title: String get() = tr(titleEn)
}

/** One saved login, card or address as `vault.list` describes it: never a password, card number or address line. */
@Serializable
data class VaultItem(
    val id: String,
    /** Hermes' own kind name; one Conduit doesn't know yet shows as is. */
    val kind: String,
    val label: String,
    val origin: String? = null,
    /** A login's email, phone number or username, which Hermes treats as metadata. */
    val identifier: String? = null,
    val identifierType: String? = null,
    val created: String? = null,
    /** How many times Hermes changed it; null on an older Hermes, or after an edit here until the list is read again. */
    val revision: Int? = null,
    /** An authenticator key is saved: Hermes makes the 2FA codes itself. */
    val hasOtp: Boolean = false,
    /** [VaultSource.LOCAL] for Hermes' own vault, else the password manager's name. */
    val source: String = VaultSource.LOCAL,
    /** Saved or edited here since the list was read: its revision is unknown, so another edit could undo someone else's. */
    val awaitsList: Boolean = false,
) {
    val knownKind: VaultKind? get() = VaultKind.entries.firstOrNull { it.wire == kind }

    /** Only Hermes' own vault removes and edits items; a password manager's are managed in that manager. */
    val isLocal: Boolean get() = source == VaultSource.LOCAL

    /** A kind the form has no fields for can only be removed. */
    val isEditable: Boolean get() = isLocal && knownKind != null

    val createdAt: OffsetDateTime? get() = created?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }

    /** The origin without its scheme, or null when the label already says it. */
    val shownOrigin: String?
        get() = origin?.removePrefix("https://")?.removePrefix("http://")?.takeIf { it.isNotEmpty() && it != label }

    companion object {
        fun parse(o: JsonObject): VaultItem? = VaultItem(
            id = o.text("id") ?: return null,
            kind = o.text("kind") ?: return null,
            label = o.text("label").orEmpty(),
            origin = o.text("origin"),
            identifier = o.text("identifier"),
            identifierType = o.text("identifier_type"),
            created = o.text("created_at"),
            revision = (o["revision"] as? JsonPrimitive)?.intOrNull,
            hasOtp = o.flag("has_otp"),
            source = o.text("backend") ?: VaultSource.LOCAL,
        )
    }
}

/** A place Hermes takes logins from (`vault.sources`): its own vault, then each password manager it supports. */
@Serializable
data class VaultSource(
    val name: String,
    val displayName: String,
    val enabled: Boolean,
    val unlocked: Boolean,
    /** The manager's command-line tool is on the Hermes computer. */
    val installed: Boolean,
) {
    val status: String
        get() = when {
            !installed -> tr("Not detected")
            !enabled -> tr("Off")
            unlocked -> tr("Unlocked")
            else -> tr("Locked")
        }

    val caption: String
        get() = when {
            !installed -> trf("Not detected. Install the %s command-line tool on the Hermes computer and sign in to it; Hermes picks it up automatically.", displayName)
            !enabled -> tr("Detected but turned off for Hermes.")
            // iOS says it locks itself after 30 idle minutes; Hermes 1.1 no longer does.
            unlocked -> tr("Unlocked. Hermes can use its logins without asking you.")
            else -> tr("Detected. Hermes asks you to unlock it when it needs a login, or unlock it now.")
        }

    companion object {
        const val LOCAL = "local"

        fun parse(o: JsonObject): VaultSource? {
            val name = o.text("name") ?: return null
            return VaultSource(name, o.text("display_name") ?: name, o.flag("enabled"), o.flag("unlocked"), o.flag("installed"))
        }
    }
}

/** What the page shows: metadata only, so it can be kept on the phone for the page to open on. */
@Serializable
data class VaultSnapshot(val items: List<VaultItem>, val sources: List<VaultSource>) {
    /** The password managers, without Hermes' own vault. */
    val managers: List<VaultSource> get() = sources.filter { it.name != VaultSource.LOCAL }

    /** An item Hermes saved, as `vault.list` will describe it. */
    fun adding(id: String, request: VaultItemRequest): VaultSnapshot =
        if (items.any { it.id == id }) this else copy(items = items + VaultItem(id, request.kind, "").described(request))

    /** An item Hermes changed. Its new revision comes with the next list. */
    fun editing(id: String, request: VaultItemRequest): VaultSnapshot =
        copy(items = items.map { if (it.id == id) it.described(request) else it })

    fun removing(id: String): VaultSnapshot = copy(items = items.filterNot { it.id == id })

    /** A source after a change Hermes took. An off or locked manager's items aren't listed, so they go with it. */
    fun changingSource(name: String, change: (VaultSource) -> VaultSource): VaultSnapshot {
        val changed = sources.map { if (it.name == name) change(it) else it }
        val hidden = changed.any { it.name == name && !(it.enabled && it.unlocked) }
        return VaultSnapshot(if (hidden) items.filterNot { it.source == name } else items, changed)
    }

    private fun VaultItem.described(request: VaultItemRequest) = copy(
        label = request.label,
        origin = request.origin,
        identifier = request.secret["identifier"],
        identifierType = request.secret["identifier_type"],
        revision = null,
        hasOtp = hasOtp || "otp_secret" in request.secret,
        awaitsList = true,
    )
}

/** What `vault.add` takes, and `vault.update` with the item's id. Not a data class: its text never holds [secret]. */
class VaultItemRequest(val kind: String, val label: String, val origin: String?, val secret: Map<String, String>)

/** Why the form can't be saved yet, in the words it shows. */
class VaultDraftException(message: String) : Exception(message)

/** The Add and Edit form's fields. They live in the form's own state; its text never holds them. */
data class VaultItemDraft(
    val kind: VaultKind = VaultKind.Login,
    val label: String = "",
    val origin: String = "",
    val identifierType: IdentifierType = IdentifierType.Email,
    val identifier: String = "",
    val password: String = "",
    val otpSecret: String = "",
    val cardNumber: String = "",
    val cardholderName: String = "",
    val expMonth: String = "",
    val expYear: String = "",
    val cvc: String = "",
    val postalCode: String = "",
    val addressLine1: String = "",
    val addressLine2: String = "",
    val city: String = "",
    val state: String = "",
    val country: String = "",
) {
    enum class IdentifierType(val wire: String, private val titleEn: String) {
        Email("email", "Email"),
        Phone("phone", "Phone"),
        Username("username", "Username");

        val title: String get() = tr(titleEn)
    }

    override fun toString() = "VaultItemDraft(${kind.wire})"

    /**
     * The request this draft makes; throws [VaultDraftException] when it can't be saved yet. When [editing],
     * a secret field left blank is left out, so Hermes keeps the saved one.
     */
    fun request(editing: Boolean = false): VaultItemRequest {
        val site = siteUrl(origin)
        if (site == null && (kind == VaultKind.Login || origin.isNotBlank())) refuse("Enter the site's address, like github.com.")
        // A login with no label is named for its site, as Hermes names one saved on a sign-in page.
        val name = label.trim().ifEmpty { site?.host ?: refuse("Give it a label.") }
        val secret = when (kind) {
            VaultKind.Login -> loginSecret(editing)
            VaultKind.Payment -> cardSecret(editing)
            VaultKind.Address -> addressSecret(editing)
        }
        return VaultItemRequest(kind.wire, name, site?.let(::originOf), secret)
    }

    private fun loginSecret(editing: Boolean): Map<String, String> {
        if (identifier.isBlank() || (password.isBlank() && !editing)) {
            refuse(if (editing) "Enter the login's email or username." else "Enter the login's email or username and its password.")
        }
        // Sites show the key in groups; Hermes takes it without the spaces and dashes.
        val key = otpSecret.trim().let { if (it.startsWith("otpauth://", ignoreCase = true)) it else it.withoutGroups() }
        // The password goes as typed; the rest is trimmed.
        return filled("identifier_type" to identifierType.wire, "identifier" to identifier, "otp_secret" to key) +
            if (password.isBlank()) emptyMap() else mapOf("password" to password)
    }

    private fun cardSecret(editing: Boolean): Map<String, String> {
        val digits = cardNumber.withoutGroups()
        if ((digits.isEmpty() && !editing) || !digits.isDigits()) refuse("Enter the card number.")
        val year = expYear.trim()
        val month = expMonth.trim().toIntOrNull()
        // A new expiry is a month and a year; one alone would pair with the saved other half.
        val changesExpiry = !editing || expMonth.isNotBlank() || year.isNotEmpty()
        if (changesExpiry && (month !in 1..12 || year.length !in setOf(2, 4) || !year.isDigits())) {
            refuse("Enter the expiry month (1 to 12) and year.")
        }
        if (cvc.isBlank() && !editing) refuse("Enter the security code.")
        return filled(
            "card_number" to digits,
            "exp_month" to if (changesExpiry) month.toString().padStart(2, '0') else "",
            "exp_year" to year,
            "cvc" to cvc,
            "cardholder_name" to cardholderName,
            "billing_postal_code" to postalCode,
        )
    }

    private fun addressSecret(editing: Boolean): Map<String, String> {
        if (!editing && listOf(addressLine1, city, postalCode, country).any { it.isBlank() }) {
            refuse("Enter the street, city, postal code and country.")
        }
        return filled(
            "address_line1" to addressLine1,
            "address_line2" to addressLine2,
            "city" to city,
            "state" to state,
            "postal_code" to postalCode,
            "country" to country,
        )
    }

    companion object {
        /** The Edit form's start: what Hermes describes. The secret fields stay empty, since Hermes never sends them. */
        fun editing(item: VaultItem) = VaultItemDraft(
            kind = item.knownKind ?: VaultKind.Login,
            label = item.label,
            origin = item.origin.orEmpty(),
            identifierType = IdentifierType.entries.firstOrNull { it.wire == item.identifierType } ?: IdentifierType.Email,
            identifier = item.identifier.orEmpty(),
        )

        /** The site as Hermes keys a login by it, `scheme://host[:port]`; null when there's no host. */
        fun normalizedOrigin(typed: String): String? = siteUrl(typed)?.let(::originOf)

        private fun siteUrl(typed: String): HttpUrl? {
            val value = typed.trim()
            if (value.isEmpty() || value.any { it.isWhitespace() }) return null
            return (if ("://" in value) value else "https://$value").toHttpUrlOrNull()
        }

        private fun originOf(url: HttpUrl): String {
            val host = if (':' in url.host) "[${url.host}]" else url.host
            val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
            return "${url.scheme}://$host$port"
        }

        private fun refuse(reasonEn: String): Nothing = throw VaultDraftException(tr(reasonEn))

        private fun filled(vararg fields: Pair<String, String>): Map<String, String> =
            fields.associate { (key, value) -> key to value.trim() }.filterValues { it.isNotEmpty() }

        private fun String.withoutGroups() = filterNot { it.isWhitespace() || it == '-' }
        private fun String.isDigits() = all { it in '0'..'9' }
    }
}

/** Why the vault can't be shown or changed, when Hermes gave no words of its own. */
class CredentialVaultException(message: String) : Exception(message)

/**
 * The lists the page opened on last, one for each dashboard and profile, beside the offline chats
 * ([ChatCache]) and wiped with them.
 */
class KeptVaults(private val root: File?, private val files: SealedFiles = SealedFiles()) {
    private val marks = AtomicInteger()
    private val newest = mutableMapOf<File, Int>()

    /** Taken before a read, for [save]: one asked before a change, or before a read already saved, never puts its older list back. */
    fun mark(): Int = marks.incrementAndGet()

    @Synchronized
    fun load(dashboard: String, profile: String): VaultSnapshot? {
        val file = file(dashboard, profile)?.takeIf { it.isFile } ?: return null
        return runCatching { files.read(file)?.let { json.decodeFromString<VaultSnapshot>(it.first()) } }.onFailure { file.delete() }.getOrNull()
    }

    @Synchronized
    fun save(dashboard: String, profile: String, snapshot: VaultSnapshot, since: Int) {
        val file = file(dashboard, profile) ?: return
        if (since < (newest[file] ?: 0)) return
        newest[file] = since
        write(file, snapshot)
    }

    /** Changes the kept list once Hermes took the change it shows. */
    @Synchronized
    fun change(dashboard: String, profile: String, edit: (VaultSnapshot) -> VaultSnapshot) {
        val file = file(dashboard, profile) ?: return
        newest[file] = mark()
        // As in [write]: a list that can't be opened to be changed is one from before.
        if (files.isLocked(file)) file.delete() else load(dashboard, profile)?.let { write(file, edit(it)) }
    }

    /** Runs [wipe] with no change half made, which would put the old list back after it. */
    @Synchronized
    internal fun between(wipe: () -> Unit) = wipe()

    /** Seals a list an older build left readable; under this store's lock, so no change made meanwhile is undone. */
    @Synchronized
    internal fun seal(file: File) {
        files.sealInPlace(file)
    }

    private fun write(file: File, snapshot: VaultSnapshot) {
        // No list is better than one from before.
        if (!files.write(file, json.encodeToString(VaultSnapshot.serializer(), snapshot))) file.delete()
    }

    /** In the folder [ChatCache.wipeDashboard] clears, which ignores case; two dashboards whose paths differ only in case keep a file each. */
    private fun file(dashboard: String, profile: String): File? {
        val folder = ChatCache.normalizeDashboard(dashboard).ifEmpty { return null }
        val address = runCatching { DashboardUrl.normalize(dashboard) }.getOrDefault(folder)
        return File(File(File(root ?: return null, ChatCache.scopeKey(folder)), ChatCache.scopeKey(profile)), "$FILE_PREFIX${ChatCache.scopeKey(address)}.json")
    }

    internal companion object {
        const val FILE_PREFIX = "vault-"
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/**
 * [profile]'s vault on [dashboard]. [call] sends a request only on that dashboard's own open socket, so
 * nothing typed for one Hermes reaches another switched to meanwhile.
 */
class CredentialVault(
    val dashboard: String,
    val profile: String,
    private val kept: KeptVaults?,
    private val isInUse: () -> Boolean,
    private val call: suspend (method: String, params: JsonObject, timeoutMs: Long) -> JsonElement,
) {
    /** The list as Hermes gave it last time. */
    fun kept(): VaultSnapshot? = kept?.load(dashboard, profile)

    suspend fun load(): VaultSnapshot {
        val mark = kept?.mark() ?: 0
        // Sources first: an unlocked manager's items come with the list.
        val sources = ask("vault.sources").rows("sources", VaultSource::parse)
        val items = ask("vault.list", timeoutMs = 45_000).rows("items", VaultItem::parse)
        // A sign-out meanwhile already wiped what was kept.
        return VaultSnapshot(items, sources).also { if (isInUse()) kept?.save(dashboard, profile, it, mark) }
    }

    /** Saves an item in Hermes' own vault. */
    suspend fun add(request: VaultItemRequest) = write(
        "vault.add",
        buildJsonObject {
            put("kind", request.kind)
            put("label", request.label)
            request.origin?.let { put("origin", it) }
            put("secret", request.secretJson())
        },
        // Sent again, it would be saved twice.
        unanswered = "Hermes may have saved this. Check the list before you try again.",
    ) { answer -> (answer as? JsonObject)?.text("id")?.let { adding(it, request) } ?: this }

    /**
     * Changes an item in Hermes' own vault. A secret the request leaves out stays as saved, no origin removes
     * the site, and Hermes turns down an edit over a change made since the item was listed.
     */
    suspend fun edit(item: VaultItem, request: VaultItemRequest) = write(
        "vault.update",
        buildJsonObject {
            put("id", item.id)
            item.revision?.let { put("expected_revision", it) }
            put("label", request.label)
            put("origin", request.origin.orEmpty())
            put("secret", request.secretJson())
        },
        unsupported = "This Hermes can't edit saved items yet. Update Hermes, or remove this one and add it again.",
    ) { editing(item.id, request) }

    /** Deletes an item from Hermes' own vault; one already gone leaves the kept list too. */
    suspend fun remove(id: String) = write("vault.remove", buildJsonObject { put("id", id) }) { removing(id) }

    /** Turns a manager on or off as a login source; turning it off also locks it. */
    suspend fun setEnabled(name: String, enabled: Boolean) =
        write("vault.source.set", buildJsonObject { put("name", name); put("enabled", enabled) }) {
            changingSource(name) { it.copy(enabled = enabled, unlocked = enabled && it.unlocked) }
        }

    /** Hermes hands the master password to the manager's own tool and keeps only its session. */
    suspend fun unlock(name: String, password: String) =
        write("vault.unlock", buildJsonObject { put("name", name); put("password", password) }, timeoutMs = 60_000) {
            changingSource(name) { it.copy(unlocked = true) }
        }

    /** Hermes says yes even when a token keeps the manager unlocked, so only the next list shows it locked. */
    suspend fun lock(name: String) = write("vault.lock", buildJsonObject { put("name", name) }) { this }

    /**
     * Sends a change, and once Hermes took it changes the list kept for this dashboard and profile, the one
     * open by then or not. Leaving the page doesn't cut that short. Returns the change, for the list on screen.
     */
    private suspend fun write(
        method: String,
        params: JsonObject,
        timeoutMs: Long = 30_000,
        unsupported: String = UNSUPPORTED,
        unanswered: String? = null,
        change: VaultSnapshot.(JsonElement) -> VaultSnapshot,
    ): (VaultSnapshot) -> VaultSnapshot = withContext(NonCancellable) {
        val answer = ask(method, params, timeoutMs, unsupported, unanswered)
        val taken = { list: VaultSnapshot -> list.change(answer) }
        kept?.change(dashboard, profile, taken)
        taken
    }

    private suspend fun ask(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = 30_000,
        unsupported: String = UNSUPPORTED,
        unanswered: String? = null,
    ): JsonElement = try {
        if (!isInUse()) throw CredentialVaultException(tr(NOT_CONNECTED))
        call(method, params, timeoutMs)
    } catch (e: RpcError) {
        throw if (e.code == METHOD_NOT_FOUND) CredentialVaultException(tr(unsupported)) else e
    } catch (e: RpcSocketClosedException) {
        throw CredentialVaultException(tr(unanswered ?: "That was interrupted before it finished. Try again."))
    } catch (e: TimeoutCancellationException) {
        // Not a cancellation of the caller, which would end its work with no word.
        throw CredentialVaultException(tr(unanswered ?: "Hermes didn't answer."))
    }

    private fun VaultItemRequest.secretJson() = JsonObject(secret.mapValues { JsonPrimitive(it.value) })

    private fun <T : Any> JsonElement.rows(key: String, parse: (JsonObject) -> T?): List<T> =
        ((this as? JsonObject)?.get(key) as? JsonArray)?.mapNotNull { row -> (row as? JsonObject)?.let(parse) }
            ?: throw CredentialVaultException(tr("The dashboard answered unexpectedly. Try again."))

    private companion object {
        const val METHOD_NOT_FOUND = -32601
        const val NOT_CONNECTED = "Connect to Hermes to see its saved logins."
        const val UNSUPPORTED = "This Hermes has no credential vault yet. Update Hermes to 0.23 or later to keep logins here."
    }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }

private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
