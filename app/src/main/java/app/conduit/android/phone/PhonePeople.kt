package app.conduit.android.phone

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds
import androidx.core.content.ContextCompat
import app.conduit.android.data.tr
import app.conduit.android.location.SharingStorage
import app.conduit.android.location.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.text.Normalizer
import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

@Serializable
data class PhonePerson(
    val id: String,
    val name: String,
    val nickname: String? = null,
    val relation: String? = null,
    val organization: String? = null,
    val phones: List<Phone> = emptyList(),
    val emails: List<Email> = emptyList(),
    val birthday: String? = null,
    /** On-device Android contact lookup key / ID; never sent on the wire. */
    val contactId: String? = null,
) {
    @Serializable data class Phone(val number: String, val label: String? = null)
    @Serializable data class Email(val address: String, val label: String? = null)

    fun toWireJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        nickname?.takeIf { it.isNotEmpty() }?.let { put("nickname", it) }
        relation?.trim()?.take(RELATION_LENGTH)?.takeIf { it.isNotEmpty() }?.let { put("relation", it) }
        organization?.takeIf { it.isNotEmpty() }?.let { put("organization", it) }
        if (phones.isNotEmpty()) {
            put("phones", JsonArray(phones.take(10).map { p ->
                buildJsonObject { put("number", p.number); p.label?.takeIf { it.isNotEmpty() }?.let { put("label", it) } }
            }))
        }
        if (emails.isNotEmpty()) {
            put("emails", JsonArray(emails.take(10).map { e ->
                buildJsonObject { put("address", e.address); e.label?.takeIf { it.isNotEmpty() }?.let { put("label", it) } }
            }))
        }
        birthday?.takeIf { it.isNotEmpty() }?.let { put("birthday", it) }
    }

    companion object {
        /** The host refuses the whole upload over this (phone_store's MAX_CONTACTS). */
        const val MAXIMUM = 200
        const val RELATION_LENGTH = 40
        private val DIALABLE_CHARS = "0123456789+()*#.,;/ -".toSet()
        private val TYPOGRAPHIC_DASHES = "\u2010\u2011\u2012\u2013\u2014".toSet()
        private val COMBINING_MARKS = Regex("\\p{Mn}+")

        fun idForContact(identifier: String): String =
            "p_" + MessageDigest.getInstance("SHA-256").digest(identifier.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

        fun isDialable(number: String): Boolean =
            number.length in 1..40 && number.all { it in DIALABLE_CHARS } && number.any { it.isDigit() }

        fun plainNumber(number: String): String =
            number.map { ch -> if (ch.isWhitespace()) ' ' else if (ch in TYPOGRAPHIC_DASHES) '-' else ch }.joinToString("").trim()

        fun formatBirthday(year: Int?, month: Int, day: Int): String? =
            if (month !in 1..12 || day !in 1..31) null
            else if (year != null && year > 0) String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
            else String.format(Locale.US, "--%02d-%02d", month, day)

        /** Matches a chat ContactCard person against the user's shared picked people (iOS `RichPerson.match`). */
        fun match(people: List<PhonePerson>, name: String, dialablePhone: String?, email: String?): PhonePerson? {
            val tail = dialablePhone?.filter(Char::isDigit)?.takeLast(9)
            if (tail != null && tail.length >= 7) {
                people.firstOrNull { p -> p.phones.any { it.number.filter { c -> c in '0'..'9' }.takeLast(9) == tail } }?.let { return it }
            }
            email?.lowercase(Locale.ROOT)?.let { lower ->
                people.firstOrNull { p -> p.emails.any { it.address.lowercase(Locale.ROOT) == lower } }?.let { return it }
            }
            val folded = fold(name).takeIf { it.isNotEmpty() } ?: return null
            return people.firstOrNull { p -> listOfNotNull(p.name, p.nickname).any { it.isNotEmpty() && fold(it) == folded } }
        }

        private fun fold(value: String): String =
            COMBINING_MARKS.replace(Normalizer.normalize(value.trim(), Normalizer.Form.NFD), "").lowercase(Locale.ROOT)
    }
}

enum class PhoneContactsAccess {
    NOT_ASKED, DENIED, READ_ONLY, FULL;
    val canRead: Boolean get() = this == READ_ONLY || this == FULL
    val canWrite: Boolean get() = this == FULL
}

enum class PhonePersonProblem { NOT_SHARED, NOT_FOUND, UNREADABLE }

sealed interface PhoneContactRead {
    data class Person(val person: PhonePerson) : PhoneContactRead
    data class Problem(val problem: PhonePersonProblem) : PhoneContactRead
}

data class PhoneContactEdit(
    val givenName: String? = null,
    val familyName: String? = null,
    val nickname: String? = null,
    val organization: String? = null,
    val relation: String? = null,
    val phones: List<PhonePerson.Phone>? = null,
    val emails: List<PhonePerson.Email>? = null,
    val birthday: String? = null,
) {
    val hasName: Boolean get() = givenName != null || familyName != null || organization != null
    val hasAnyField: Boolean get() = hasName || nickname != null || relation != null || phones != null || emails != null || birthday != null

    /** Concise single-line summary for confirmation cards, matching iOS `PhoneContactEdit.summary`. */
    fun summary(): String = buildList {
        listOfNotNull(givenName, familyName).joinToString(" ").takeIf { it.isNotEmpty() }?.let(::add)
        nickname?.let { add("\u201C$it\u201D") }
        organization?.let(::add)
        relation?.let(::add)
        phones?.let { add(if (it.isEmpty()) tr("no phone numbers") else it.joinToString(", ") { p -> p.number }) }
        emails?.let { add(if (it.isEmpty()) tr("no email addresses") else it.joinToString(", ") { e -> e.address }) }
        birthday?.let(::parseBirthdayParts)?.let { (year, month, day) ->
            runCatching {
                if (year == null) MonthDay.of(month, day).format(DateTimeFormatter.ofPattern("MMM d"))
                else LocalDate.of(year, month, day).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
            }.getOrNull()?.let(::add)
        }
    }.joinToString(" · ")

    companion object {
        fun fromJson(json: JsonObject): PhoneContactEdit? {
            fun text(key: String, limit: Int) = json.string(key)?.trim()?.take(limit)?.takeIf { it.isNotEmpty() }
            val phones = (json["phones"] as? JsonArray)?.let { list ->
                usable(list.size, list.mapNotNull { entry ->
                    val o = entry as? JsonObject ?: return@mapNotNull null
                    val num = o.string("number")?.let(PhonePerson::plainNumber)?.takeIf(PhonePerson::isDialable) ?: return@mapNotNull null
                    PhonePerson.Phone(num, o.string("label"))
                })
            }
            val emails = (json["emails"] as? JsonArray)?.let { list ->
                usable(list.size, list.mapNotNull { entry ->
                    val o = entry as? JsonObject ?: return@mapNotNull null
                    val addr = o.string("address")?.takeIf { '@' in it && ' ' !in it && it.length <= 254 } ?: return@mapNotNull null
                    PhonePerson.Email(addr, o.string("label"))
                })
            }
            val edit = PhoneContactEdit(
                givenName = text("given_name", 120),
                familyName = text("family_name", 120),
                nickname = text("nickname", 120),
                organization = text("organization", 120),
                relation = text("relation", PhonePerson.RELATION_LENGTH),
                phones = phones,
                emails = emails,
                birthday = json.string("birthday")?.takeIf { parseBirthdayParts(it) != null },
            )
            return edit.takeIf {
                it.givenName != null || it.familyName != null || it.nickname != null || it.organization != null ||
                    it.relation != null || it.phones != null || it.emails != null || it.birthday != null
            }
        }

        /** Explicit empty `[]` clears; non-empty list with nothing usable returns null (no-op). */
        private fun <T> usable(sentSize: Int, kept: List<T>): List<T>? =
            if (kept.isEmpty() && sentSize > 0) null else kept.take(10)

        fun parseBirthdayParts(text: String): Triple<Int?, Int, Int>? {
            val noYear = text.startsWith("--")
            val parts = (if (noYear) text.removePrefix("--") else text).split('-')
            val (y, m, d) = when {
                noYear && parts.size == 2 && parts[0].length == 2 && parts[1].length == 2 ->
                    Triple(null, parts[0].toIntOrNull(), parts[1].toIntOrNull())
                !noYear && text.length == 10 && parts.size == 3 && parts[0].length == 4 && parts[1].length == 2 && parts[2].length == 2 ->
                    Triple(parts[0].toIntOrNull(), parts[1].toIntOrNull(), parts[2].toIntOrNull())
                else -> return null
            }
            if (m == null || d == null) return null
            val validDate = runCatching {
                if (y == null) MonthDay.of(m, d) else if (y > 0) LocalDate.of(y, m, d) else return null
            }.isSuccess
            return if (validDate) Triple(y, m, d) else null
        }
    }
}

sealed class PhoneContactChangeError(message: String) : Exception(message) {
    class NoAccess : PhoneContactChangeError(tr("Conduit needs Contacts access to change contacts. Allow it in Android Settings."))
    class NotFound : PhoneContactChangeError(tr("That contact isn't on this phone any more."))
}

object PhonePeopleStore {
    const val STORAGE_KEY = "phone.people.v1"

    fun load(storage: SharingStorage): List<PhonePerson> = storage.readObj(STORAGE_KEY) ?: emptyList()
    fun save(storage: SharingStorage, people: List<PhonePerson>) = storage.writeList(STORAGE_KEY, people.take(PhonePerson.MAXIMUM))

    /** Merges newly picked people, preserving existing `relation` labels on re-picked contacts. */
    fun merging(picked: List<PhonePerson>, into: List<PhonePerson>): List<PhonePerson> {
        val result = into.toMutableList()
        for (person in picked) {
            val idx = result.indexOfFirst { it.id == person.id }
            if (idx >= 0) result[idx] = person.copy(relation = result[idx].relation ?: person.relation)
            else result.add(person)
        }
        return result.take(PhonePerson.MAXIMUM)
    }

    fun refreshed(
        people: List<PhonePerson>,
        reads: Map<String, PhoneContactRead>,
        found: Map<String, String>?,
    ): Pair<List<PhonePerson>, Map<String, PhonePersonProblem>> {
        val problems = mutableMapOf<String, PhonePersonProblem>()
        val refreshed = people.map { person ->
            val identifier = person.contactId ?: found?.get(person.id) ?: run {
                problems[person.id] = if (found == null) PhonePersonProblem.UNREADABLE else PhonePersonProblem.NOT_FOUND
                return@map person
            }
            val kept = person.copy(contactId = identifier)
            when (val read = reads[identifier]) {
                is PhoneContactRead.Person -> read.person.copy(id = person.id, contactId = identifier, relation = person.relation)
                is PhoneContactRead.Problem -> { problems[person.id] = read.problem; kept }
                null -> kept
            }
        }
        return refreshed to problems
    }
}

/**
 * Privacy-first Android Contacts source: single-contact `PickContact` URI reads without `READ_CONTACTS`,
 * optional `READ_CONTACTS` refresh, and `ContactsContract.applyBatch` writes behind `WRITE_CONTACTS`.
 */
class AndroidContactsPhoneSource(private val context: Context) : PhoneContactsSource {

    override val access: PhoneContactsAccess
        get() {
            val canRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            val canWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED
            return when {
                canRead && canWrite -> PhoneContactsAccess.FULL
                canRead -> PhoneContactsAccess.READ_ONLY
                else -> PhoneContactsAccess.DENIED
            }
        }

    /** Reads one contact URI from `ActivityResultContracts.PickContact` (works with temporary URI grant). */
    suspend fun readPickedContactUri(uri: Uri): PhonePerson? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val (contactId, lookupKey, displayName) = queryContactHeader(resolver, uri) ?: return@withContext null
        val stableKey = lookupKey?.takeIf { it.isNotBlank() } ?: contactId.toString()
        val data = readContactData(resolver, uri, contactId)
        val resolvedName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: data.organization?.takeIf { it.isNotEmpty() } ?: return@withContext null
        PhonePerson(
            id = PhonePerson.idForContact(stableKey),
            name = resolvedName.take(120),
            nickname = data.nickname?.take(120),
            organization = data.organization?.takeIf { it != resolvedName }?.take(120),
            phones = data.phones.take(10),
            emails = data.emails.take(10),
            birthday = data.birthday,
            contactId = stableKey,
        )
    }

    /** Up to [limit] contacts on this phone, by name. Needs READ_CONTACTS; empty without it. */
    suspend fun all(limit: Int): List<PhonePerson> = withContext(Dispatchers.IO) {
        if (!access.canRead) return@withContext emptyList()
        val resolver = context.contentResolver
        val rows = mutableListOf<Triple<Long, String?, String?>>()
        runCatching {
            resolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                null, null, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
            )?.use { c ->
                while (c.moveToNext() && rows.size < limit) rows += Triple(c.getLong(0), c.getString(1), c.getString(2))
            }
        }
        rows.mapNotNull { (id, lookupKey, displayName) ->
            val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id)
            val data = runCatching { readContactData(resolver, uri, id) }.getOrNull() ?: ContactDetails()
            val stableKey = lookupKey?.takeIf { it.isNotBlank() } ?: id.toString()
            val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: data.organization?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            PhonePerson(
                id = PhonePerson.idForContact(stableKey),
                name = name.take(120),
                nickname = data.nickname?.take(120),
                organization = data.organization?.takeIf { it != name }?.take(120),
                phones = data.phones.take(10),
                emails = data.emails.take(10),
                birthday = data.birthday,
                contactId = stableKey,
            )
        }
    }

    override suspend fun read(identifiers: List<String>): Map<String, PhoneContactRead> = withContext(Dispatchers.IO) {
        if (!access.canRead) return@withContext emptyMap()
        val resolver = context.contentResolver
        buildMap {
            for (identifier in identifiers) {
                try {
                    val uri = resolveContactUri(resolver, identifier)
                    if (uri == null) put(identifier, PhoneContactRead.Problem(PhonePersonProblem.NOT_FOUND))
                    else readPickedContactUri(uri)?.let { put(identifier, PhoneContactRead.Person(it.copy(contactId = identifier))) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    put(identifier, PhoneContactRead.Problem(PhonePersonProblem.UNREADABLE))
                }
            }
        }
    }

    override suspend fun identifiers(forIds: Set<String>): Map<String, String>? = withContext(Dispatchers.IO) {
        if (!access.canRead) return@withContext null
        try {
            val found = mutableMapOf<String, String>()
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext() && found.size < forIds.size) {
                    val key = c.getString(1)?.takeIf { it.isNotBlank() } ?: c.getLong(0).toString()
                    val hashed = PhonePerson.idForContact(key)
                    if (hashed in forIds) found.putIfAbsent(hashed, key)
                }
            }
            found
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun applyChange(change: PhoneChange, contactId: String?): String = withContext(Dispatchers.IO) {
        if (!access.canWrite) throw PhoneContactChangeError.NoAccess()
        val resolver = context.contentResolver
        when (change.kind) {
            PhoneChange.Kind.ADD_CONTACT -> addContact(resolver, change.fields.contact ?: throw PhoneContactChangeError.NotFound())
            PhoneChange.Kind.UPDATE_CONTACT -> updateContact(resolver, contactId ?: throw PhoneContactChangeError.NotFound(), change.fields.contact ?: throw PhoneContactChangeError.NotFound())
            PhoneChange.Kind.DELETE_CONTACT -> (contactId ?: throw PhoneContactChangeError.NotFound()).also { deleteContact(resolver, it) }
            else -> throw PhoneContactChangeError.NotFound()
        }
    }

    private fun addContact(resolver: ContentResolver, edit: PhoneContactEdit): String {
        val ops = arrayListOf(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build(),
        )
        appendEditOps(resolver, ops, rawContactId = null, edit = edit, existingName = null to null)
        val rawUri = applyBatch(resolver, ops).firstOrNull()?.uri ?: throw PhoneContactChangeError.NotFound()
        val rawId = ContentUris.parseId(rawUri)
        val cid = resolver.queryOne(ContactsContract.RawContacts.CONTENT_URI, arrayOf(ContactsContract.RawContacts.CONTACT_ID), "${ContactsContract.RawContacts._ID}=?", arrayOf(rawId.toString())) { it.getLong(0) }
        return cid?.let { queryContactHeader(resolver, ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, it))?.second ?: it.toString() }
            ?: throw PhoneContactChangeError.NotFound()
    }

    private fun updateContact(resolver: ContentResolver, identifier: String, edit: PhoneContactEdit): String {
        val contactUri = resolveContactUri(resolver, identifier) ?: throw PhoneContactChangeError.NotFound()
        val (numericId, lookupKey, _) = queryContactHeader(resolver, contactUri) ?: throw PhoneContactChangeError.NotFound()
        val rawId = resolver.queryOne(
            ContactsContract.RawContacts.CONTENT_URI, arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.CONTACT_ID}=? AND ${ContactsContract.RawContacts.DELETED}=0 AND ${ContactsContract.RawContacts.RAW_CONTACT_IS_READ_ONLY}=0",
            arrayOf(numericId.toString()),
        ) { it.getLong(0) } ?: resolver.queryOne(
            ContactsContract.RawContacts.CONTENT_URI, arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.CONTACT_ID}=? AND ${ContactsContract.RawContacts.DELETED}=0",
            arrayOf(numericId.toString()),
        ) { it.getLong(0) } ?: throw PhoneContactChangeError.NotFound()
        val existingName = if (edit.givenName != null || edit.familyName != null) {
            resolver.queryOne(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(CommonDataKinds.StructuredName.GIVEN_NAME, CommonDataKinds.StructuredName.FAMILY_NAME),
                "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                arrayOf(rawId.toString(), CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
            ) { it.getString(0) to it.getString(1) } ?: (null to null)
        } else null to null
        val ops = ArrayList<ContentProviderOperation>()
        appendEditOps(resolver, ops, rawId, edit, existingName)
        if (ops.isNotEmpty()) applyBatch(resolver, ops)
        return lookupKey?.takeIf { it.isNotBlank() } ?: identifier
    }

    private fun deleteContact(resolver: ContentResolver, identifier: String) {
        val contactUri = resolveContactUri(resolver, identifier) ?: throw PhoneContactChangeError.NotFound()
        val (numericId, _, _) = queryContactHeader(resolver, contactUri) ?: throw PhoneContactChangeError.NotFound()
        val ops = arrayListOf(
            ContentProviderOperation.newDelete(ContactsContract.RawContacts.CONTENT_URI)
                .withSelection("${ContactsContract.RawContacts.CONTACT_ID}=?", arrayOf(numericId.toString())).build(),
        )
        if ((applyBatch(resolver, ops).firstOrNull()?.count ?: 0) == 0) throw PhoneContactChangeError.NotFound()
    }

    private fun appendEditOps(
        resolver: ContentResolver,
        ops: MutableList<ContentProviderOperation>,
        rawContactId: Long?,
        edit: PhoneContactEdit,
        existingName: Pair<String?, String?>,
    ) {
        fun existingRowId(mime: String): Long? = rawContactId?.let { id ->
            resolver.queryOne(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data._ID),
                "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                arrayOf(id.toString(), mime),
            ) { it.getLong(0) }
        }
        fun upsertSingle(mime: String, vararg values: Pair<String, Any?>) {
            val rowId = existingRowId(mime)
            if (rowId != null) {
                val b = ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection("${ContactsContract.Data._ID}=?", arrayOf(rowId.toString()))
                for ((k, v) in values) if (v != null) b.withValue(k, v)
                ops += b.build()
            } else {
                ops += dataInsert(rawContactId, mime, *values)
            }
        }
        fun replaceMime(mime: String) { if (rawContactId != null) ops += deleteMimeOp(rawContactId, mime) }
        if (edit.givenName != null || edit.familyName != null) {
            val given = edit.givenName ?: existingName.first
            val family = edit.familyName ?: existingName.second
            upsertSingle(
                CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                CommonDataKinds.StructuredName.DISPLAY_NAME to listOfNotNull(given, family).joinToString(" "),
                CommonDataKinds.StructuredName.GIVEN_NAME to given,
                CommonDataKinds.StructuredName.FAMILY_NAME to family,
            )
        }
        edit.nickname?.let { upsertSingle(CommonDataKinds.Nickname.CONTENT_ITEM_TYPE, CommonDataKinds.Nickname.NAME to it) }
        edit.organization?.let { upsertSingle(CommonDataKinds.Organization.CONTENT_ITEM_TYPE, CommonDataKinds.Organization.COMPANY to it) }
        edit.phones?.let { list ->
            replaceMime(CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
            list.forEach { p ->
                val (type, custom) = phoneLabelToType(p.label)
                ops += dataInsert(rawContactId, CommonDataKinds.Phone.CONTENT_ITEM_TYPE, CommonDataKinds.Phone.NUMBER to p.number, CommonDataKinds.Phone.TYPE to type, CommonDataKinds.Phone.LABEL to custom)
            }
        }
        edit.emails?.let { list ->
            replaceMime(CommonDataKinds.Email.CONTENT_ITEM_TYPE)
            list.forEach { e ->
                val (type, custom) = emailLabelToType(e.label)
                ops += dataInsert(rawContactId, CommonDataKinds.Email.CONTENT_ITEM_TYPE, CommonDataKinds.Email.ADDRESS to e.address, CommonDataKinds.Email.TYPE to type, CommonDataKinds.Email.LABEL to custom)
            }
        }
        edit.birthday?.let { bday ->
            if (rawContactId != null) {
                ops += ContentProviderOperation.newDelete(ContactsContract.Data.CONTENT_URI).withSelection(
                    "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=? AND ${CommonDataKinds.Event.TYPE}=?",
                    arrayOf(rawContactId.toString(), CommonDataKinds.Event.CONTENT_ITEM_TYPE, CommonDataKinds.Event.TYPE_BIRTHDAY.toString()),
                ).build()
            }
            ops += dataInsert(rawContactId, CommonDataKinds.Event.CONTENT_ITEM_TYPE, CommonDataKinds.Event.START_DATE to bday, CommonDataKinds.Event.TYPE to CommonDataKinds.Event.TYPE_BIRTHDAY)
        }
    }

    private fun dataInsert(rawContactId: Long?, mimeType: String, vararg values: Pair<String, Any?>): ContentProviderOperation {
        val b = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI).withValue(ContactsContract.Data.MIMETYPE, mimeType)
        if (rawContactId != null) b.withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
        else b.withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
        for ((k, v) in values) if (v != null) b.withValue(k, v)
        return b.build()
    }

    private fun deleteMimeOp(rawContactId: Long, mimeType: String): ContentProviderOperation =
        ContentProviderOperation.newDelete(ContactsContract.Data.CONTENT_URI)
            .withSelection("${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?", arrayOf(rawContactId.toString(), mimeType))
            .build()

    private fun applyBatch(resolver: ContentResolver, ops: ArrayList<ContentProviderOperation>) = try {
        resolver.applyBatch(ContactsContract.AUTHORITY, ops)
    } catch (_: SecurityException) {
        throw PhoneContactChangeError.NoAccess()
    }

    private fun resolveContactUri(resolver: ContentResolver, identifier: String): Uri? {
        ContactsContract.Contacts.lookupContact(resolver, Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_LOOKUP_URI, Uri.encode(identifier)))?.let { return it }
        return identifier.toLongOrNull()?.let { id ->
            ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id).takeIf { queryContactHeader(resolver, it) != null }
        }
    }

    private fun queryContactHeader(resolver: ContentResolver, uri: Uri): Triple<Long, String?, String?>? =
        resolver.queryOne(uri, arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)) {
            Triple(it.getLong(0), it.getString(1), it.getString(2))
        }

    private inline fun <T> ContentResolver.queryOne(
        uri: Uri,
        projection: Array<String>,
        selection: String? = null,
        selectionArgs: Array<String>? = null,
        read: (Cursor) -> T,
    ): T? = query(uri, projection, selection, selectionArgs, null)?.use { if (it.moveToFirst()) read(it) else null }

    private data class ContactDetails(
        val nickname: String? = null, val organization: String? = null,
        val phones: List<PhonePerson.Phone> = emptyList(), val emails: List<PhonePerson.Email> = emptyList(), val birthday: String? = null,
    )

    private fun readContactData(resolver: ContentResolver, contactUri: Uri, contactId: Long): ContactDetails {
        var nickname: String? = null; var organization: String? = null; var birthday: String? = null
        val phones = mutableListOf<PhonePerson.Phone>(); val emails = mutableListOf<PhonePerson.Email>()
        val projection = arrayOf(ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA2, ContactsContract.Data.DATA3)
        // Query the granted picker URI's /data directory first so PickContact works without READ_CONTACTS.
        val grantedDataUri = Uri.withAppendedPath(contactUri, ContactsContract.Contacts.Data.CONTENT_DIRECTORY)
        val fallbackDataUri = Uri.withAppendedPath(
            ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId),
            ContactsContract.Contacts.Data.CONTENT_DIRECTORY,
        )
        val cursor = runCatching { resolver.query(grantedDataUri, projection, null, null, null) }.getOrNull()
            ?: if (fallbackDataUri != grantedDataUri) {
                runCatching { resolver.query(fallbackDataUri, projection, null, null, null) }.getOrNull()
            } else null
        cursor?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(0) ?: continue
                val d1 = c.getString(1)?.trim().orEmpty()
                // A name row's data2 holds the given name, not a number: SQLite reads 0 there, other cursors throw.
                val d2 = runCatching { c.getInt(2) }.getOrDefault(0)
                val d3 = c.getString(3)
                when (mime) {
                    CommonDataKinds.Nickname.CONTENT_ITEM_TYPE -> if (nickname == null && d1.isNotEmpty()) nickname = d1
                    CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> if (organization == null && d1.isNotEmpty()) organization = d1
                    CommonDataKinds.Phone.CONTENT_ITEM_TYPE -> PhonePerson.plainNumber(d1).takeIf(PhonePerson::isDialable)?.let {
                        phones += PhonePerson.Phone(it, CommonDataKinds.Phone.getTypeLabel(context.resources, d2, d3)?.toString())
                    }
                    CommonDataKinds.Email.CONTENT_ITEM_TYPE -> if ('@' in d1 && ' ' !in d1 && d1.length <= 254) {
                        emails += PhonePerson.Email(d1, CommonDataKinds.Email.getTypeLabel(context.resources, d2, d3)?.toString())
                    }
                    CommonDataKinds.Event.CONTENT_ITEM_TYPE -> if (d2 == CommonDataKinds.Event.TYPE_BIRTHDAY && birthday == null) {
                        birthday = PhoneContactEdit.parseBirthdayParts(d1)?.let { (y, m, d) -> PhonePerson.formatBirthday(y, m, d) }
                    }
                }
            }
        }
        return ContactDetails(nickname, organization, phones, emails, birthday)
    }

    private fun phoneLabelToType(label: String?): Pair<Int, String?> {
        val clean = label?.trim()?.takeIf { it.isNotEmpty() } ?: return CommonDataKinds.Phone.TYPE_MOBILE to null
        return PHONE_LABEL_TYPES[clean.lowercase(Locale.ROOT)]?.let { it to null } ?: (CommonDataKinds.Phone.TYPE_CUSTOM to clean)
    }

    private fun emailLabelToType(label: String?): Pair<Int, String?> {
        val clean = label?.trim()?.takeIf { it.isNotEmpty() } ?: return CommonDataKinds.Email.TYPE_OTHER to null
        return EMAIL_LABEL_TYPES[clean.lowercase(Locale.ROOT)]?.let { it to null } ?: (CommonDataKinds.Email.TYPE_CUSTOM to clean)
    }

    companion object {
        private val PHONE_LABEL_TYPES = mapOf(
            "mobile" to CommonDataKinds.Phone.TYPE_MOBILE, "cell" to CommonDataKinds.Phone.TYPE_MOBILE, "iphone" to CommonDataKinds.Phone.TYPE_MOBILE,
            "home" to CommonDataKinds.Phone.TYPE_HOME, "work" to CommonDataKinds.Phone.TYPE_WORK,
            "main" to CommonDataKinds.Phone.TYPE_MAIN, "other" to CommonDataKinds.Phone.TYPE_OTHER,
        )
        private val EMAIL_LABEL_TYPES = mapOf(
            "home" to CommonDataKinds.Email.TYPE_HOME, "work" to CommonDataKinds.Email.TYPE_WORK,
            "mobile" to CommonDataKinds.Email.TYPE_MOBILE, "cell" to CommonDataKinds.Email.TYPE_MOBILE, "other" to CommonDataKinds.Email.TYPE_OTHER,
        )
    }
}
