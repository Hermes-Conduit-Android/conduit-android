package app.conduit.android.data

import app.conduit.android.data.VaultItemDraft.IdentifierType
import app.conduit.android.net.RpcError
import app.conduit.android.net.RpcSocketClosedException
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Settings > Passwords & logins, after iOS `CredentialVaultTests`. Every value here is made up. */
class CredentialVaultTest {
    @get:Rule val folder = TemporaryFolder()

    private val dashboard = "https://hermes.example"
    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private var inUse = true
    private var answer: suspend (String) -> JsonElement = { method ->
        json(
            when (method) {
                "vault.sources" -> """{"sources":[{"name":"local","display_name":"Hermes vault","enabled":true,"unlocked":true,"installed":true},
                    {"name":"keywarden","display_name":"Keywarden","enabled":true,"needs_unlock":true,"unlocked":true,"installed":true}]}"""
                "vault.list" -> """{"items":[{"id":"a1","kind":"login","label":"Work","origin":"https://github.com","identifier":"me","identifier_type":"username",
                    "created_at":"2026-11-07T19:22:43.888123+00:00","revision":2,"has_otp":true,"backend":"local"},
                    {"id":"kw1","kind":"login","label":"Bank","backend":"keywarden"},{"kind":"login","label":"No id"}]}"""
                "vault.add" -> """{"id":"n1"}"""
                "vault.remove" -> """{"removed":true}"""
                else -> "{}"
            },
        )
    }

    private val keptVaults by lazy { KeptVaults(folder.root) }
    private val vault by lazy { vault("default") }

    private fun vault(profile: String) = CredentialVault(dashboard, profile, keptVaults, { inUse }) { method, params, _ ->
        sent += method to params
        answer(method)
    }

    private fun json(text: String) = Json.parseToJsonElement(text)
    private fun VaultItemDraft.refusal(editing: Boolean = false) = runCatching { request(editing) }.exceptionOrNull()?.message
    private fun keptText() = folder.root.walkTopDown().filter(File::isFile).joinToString { it.readText() }

    private val login = VaultItemDraft(origin = "github.com", identifier = "me@example.com", password = "hunter2", otpSecret = "JBSW Y3DP")

    @Test
    fun `origins are keyed as Hermes keys them`() {
        val origins = mapOf(
            "github.com" to "https://github.com",
            " https://GitHub.com/login?next=1 " to "https://github.com",
            "https://example.com:443" to "https://example.com",
            "http://192.168.1.4:8080/admin" to "http://192.168.1.4:8080",
            "https://[2001:DB8::1]:8080/x" to "https://[2001:db8::1]:8080",
            "https://someone:secret@example.com" to "https://example.com",
            "" to null,
            "not a site" to null,
            "ftp://files.example.com" to null,
        )
        origins.forEach { (typed, origin) -> assertEquals(typed, origin, VaultItemDraft.normalizedOrigin(typed)) }
    }

    @Test
    fun `a login needs its site, identifier and password`() {
        assertEquals("Enter the site's address, like github.com.", VaultItemDraft().refusal())
        val draft = VaultItemDraft(origin = "github.com", identifier = "  me@example.com ", password = "   ")
        assertEquals("Spaces alone are no password", "Enter the login's email or username and its password.", draft.refusal())

        val request = draft.copy(password = " p@ss word ").request()
        assertEquals("A login with no label is named for its site", "github.com", request.label)
        assertEquals("https://github.com", request.origin)
        assertEquals(mapOf("identifier_type" to "email", "identifier" to "me@example.com", "password" to " p@ss word "), request.secret)

        assertEquals("JBSWY3DPEHPK3PXP", draft.copy(password = "x", otpSecret = " JBSW Y3DP-EHPK 3PXP ").request().secret["otp_secret"])
        val link = "otpauth://totp/Work:me?secret=JBSW-Y3DP"
        assertEquals(link, draft.copy(password = "x", otpSecret = link).request().secret["otp_secret"])
    }

    @Test
    fun `a card sends its digits and a two digit month`() {
        val card = VaultItemDraft(VaultKind.Payment, "Visa", cardNumber = "4242 4242-4242 4242", expMonth = "3", expYear = "2029", cvc = "123")
        val request = card.request()
        assertNull("A card's site is optional", request.origin)
        assertEquals(mapOf("card_number" to "4242424242424242", "exp_month" to "03", "exp_year" to "2029", "cvc" to "123"), request.secret)
        assertEquals("Enter the expiry month (1 to 12) and year.", card.copy(expMonth = "13").refusal())
        assertEquals("Enter the expiry month (1 to 12) and year.", card.copy(expYear = "202").refusal())
        assertEquals("Enter the card number.", card.copy(cardNumber = "4242 abcd").refusal())
        assertEquals("Enter the security code.", card.copy(cvc = " ").refusal())
        assertEquals("Give it a label.", card.copy(label = " ").refusal())
    }

    @Test
    fun `an address needs street, city, postal code and country`() {
        val address = VaultItemDraft(VaultKind.Address, "Home", addressLine1 = "1 Main St", city = "Springfield", postalCode = "12345")
        assertEquals("Enter the street, city, postal code and country.", address.refusal())
        assertEquals(
            mapOf("address_line1" to "1 Main St", "city" to "Springfield", "postal_code" to "12345", "country" to "US"),
            address.copy(country = "US").request().secret,
        )
        assertEquals("A site typed wrong isn't dropped", "Enter the site's address, like github.com.", address.copy(country = "US", origin = "shop example").refusal())
    }

    @Test
    fun `an edit sends only what was typed`() {
        val item = VaultItem("a1", "login", "Work", "https://github.com", "me", "username", revision = 2, hasOtp = true)
        val draft = VaultItemDraft.editing(item)
        assertEquals(IdentifierType.Username, draft.identifierType)
        val request = draft.copy(label = "Home").request(editing = true)
        assertEquals("Home", request.label)
        assertEquals("No password: Hermes keeps the saved one", mapOf("identifier_type" to "username", "identifier" to "me"), request.secret)
        assertEquals("Enter the login's email or username.", draft.copy(identifier = " ").refusal(editing = true))

        val card = VaultItemDraft.editing(VaultItem("b2", "payment", "Visa", "https://shop.example"))
        assertEquals("Half an expiry would pair with the saved other half", "Enter the expiry month (1 to 12) and year.", card.copy(expMonth = "3").refusal(editing = true))
        val expiry = card.copy(expMonth = "3", expYear = "30", origin = "").request(editing = true)
        assertNull(expiry.origin)
        assertEquals(mapOf("exp_month" to "03", "exp_year" to "30"), expiry.secret)

        assertTrue(item.isEditable)
        assertFalse("A manager's items are edited in the manager", item.copy(source = "keywarden").isEditable)
        val unknown = VaultItem("p1", "passkey", "Key")
        assertTrue("The form has no fields for this kind, so it can only be removed", unknown.isLocal && !unknown.isEditable)
    }

    @Test
    fun `nothing typed shows in a draft's or request's text`() {
        val text = "$login ${login.request()} ${login.copy(kind = VaultKind.Payment, cardNumber = "4242")}"
        listOf("hunter2", "JBSW", "4242", "me@example.com").forEach { assertFalse(it, it in text) }
    }

    @Test
    fun `the list is what Hermes describes, with any manager it names`() = runBlocking {
        val snapshot = vault.load()
        assertEquals(listOf("vault.sources", "vault.list"), sent.map { it.first })
        assertEquals(listOf("a1", "kw1"), snapshot.items.map { it.id })
        assertEquals(VaultItem("a1", "login", "Work", "https://github.com", "me", "username", "2026-11-07T19:22:43.888123+00:00", 2, true), snapshot.items[0])
        assertEquals(2026, snapshot.items[0].createdAt?.year)
        assertEquals(listOf("Keywarden"), snapshot.managers.map { it.displayName })
        assertEquals("The page opens on it next time", snapshot, KeptVaults(folder.root).load("$dashboard/", "default"))
        assertNull("Each profile has its own", keptVaults.load(dashboard, "work"))
    }

    @Test
    fun `each change sends what Hermes takes`() = runBlocking {
        val item = vault.load().items[0]
        sent.clear()
        vault.add(login.request())
        vault.edit(item, VaultItemDraft.editing(item).copy(label = "Home").request(editing = true))
        vault.edit(item.copy(revision = null), VaultItemDraft.editing(item).request(editing = true))
        vault.remove("a1")
        vault.setEnabled("keywarden", false)
        vault.unlock("keywarden", "open sesame")
        vault.lock("keywarden")
        assertEquals(
            listOf(
                "vault.add" to """{"kind":"login","label":"github.com","origin":"https://github.com","secret":{"identifier_type":"email","identifier":"me@example.com","otp_secret":"JBSWY3DP","password":"hunter2"}}""",
                "vault.update" to """{"id":"a1","expected_revision":2,"label":"Home","origin":"https://github.com","secret":{"identifier_type":"username","identifier":"me"}}""",
                "vault.update" to """{"id":"a1","label":"Work","origin":"https://github.com","secret":{"identifier_type":"username","identifier":"me"}}""",
                "vault.remove" to """{"id":"a1"}""",
                "vault.source.set" to """{"name":"keywarden","enabled":false}""",
                "vault.unlock" to """{"name":"keywarden","password":"open sesame"}""",
                "vault.lock" to """{"name":"keywarden"}""",
            ).map { it.first to json(it.second) },
            sent,
        )
    }

    @Test
    fun `a change Hermes took is what the kept list shows, with no secret`() = runBlocking {
        val item = vault.load().items[0]
        vault.add(login.request())
        vault.edit(item, VaultItemDraft.editing(item).copy(label = "Home", password = "hunter3").request(editing = true))
        val kept = vault.kept()!!
        assertEquals(listOf("Home", "Bank", "github.com"), kept.items.map { it.label })
        assertEquals("Its key is still saved, and the next list says which revision this made", item.copy(label = "Home", revision = null, awaitsList = true), kept.items[0])
        assertEquals(VaultItem("n1", "login", "github.com", "https://github.com", "me@example.com", "email", hasOtp = true, awaitsList = true), kept.items[2])
        listOf("hunter", "JBSW").forEach { assertFalse(it, it in keptText()) }

        vault.lock("keywarden")
        assertEquals("Hermes may still have it unlocked: the next list says", kept, vault.kept())
        vault.setEnabled("keywarden", false)
        assertEquals("A turned-off manager's items go", listOf("a1", "n1"), vault.kept()!!.items.map { it.id })
        vault.setEnabled("keywarden", true)
        assertEquals("Turned on, it stays locked", listOf(true to false), vault.kept()!!.managers.map { it.enabled to it.unlocked })
        vault.unlock("keywarden", "open sesame")
        assertTrue(vault.kept()!!.managers.single().unlocked)
        assertFalse("open sesame" in keptText())
        vault.remove("a1")
        assertEquals(listOf("n1"), vault.kept()!!.items.map { it.id })
        vault.load()
        assertFalse("The list says which revision it is now", vault.kept()!!.items.any { it.awaitsList })
    }

    @Test
    fun `a refused change leaves the kept list and says Hermes' words`() = runBlocking {
        val before = vault.load()
        answer = { throw RpcError(5195, "This item changed. Reopen it before saving.", null, "vault.update") }
        val refused = runCatching { vault.edit(before.items[0], login.request()) }.exceptionOrNull()
        assertEquals("This item changed. Reopen it before saving.", refused?.message)
        assertEquals(before, vault.kept())
    }

    @Test
    fun `a read asked before a change never puts the old list back`() = runBlocking {
        vault.load()
        val listed = CompletableDeferred<Unit>()
        val first = answer
        answer = { method -> if (method == "vault.list") listed.await(); first(method) }
        val read = launch(start = CoroutineStart.UNDISPATCHED) { vault.load() }
        yield()
        vault.remove("a1")
        listed.complete(Unit)
        read.join()
        assertEquals(listOf("kw1"), vault.kept()!!.items.map { it.id })
    }

    @Test
    fun `a read a later one overtook doesn't replace its list`() = runBlocking {
        val first = answer
        val slow = CompletableDeferred<Unit>()
        answer = { method -> if (method == "vault.list") { slow.await(); json("""{"items":[]}""") } else first(method) }
        val read = launch(start = CoroutineStart.UNDISPATCHED) { vault.load() }
        yield()
        answer = first
        val newer = vault.load()
        slow.complete(Unit)
        read.join()
        assertEquals(newer, vault.kept())
    }

    @Test
    fun `a change the phone can't keep is still returned, and the list from before it goes`() = runBlocking {
        val before = vault.load()
        val file = folder.root.walkTopDown().single(File::isFile)
        // In the way of the file it writes first.
        File(file.path + ".tmp/blocked").mkdirs()
        val change = vault.edit(before.items[0], login.request())
        assertEquals(listOf("github.com" to true, "Bank" to false), change(before).items.map { it.label to it.awaitsList })
        assertNull(vault.kept())
    }

    @Test
    fun `leaving the page doesn't lose a change Hermes took`() = runBlocking {
        vault.load()
        val took = CompletableDeferred<JsonElement>()
        answer = { took.await() }
        val change = launch(start = CoroutineStart.UNDISPATCHED) { vault.remove("a1") }
        change.cancel()
        took.complete(json("""{"removed":true}"""))
        change.join()
        assertEquals(listOf("kw1"), vault.kept()!!.items.map { it.id })
    }

    @Test
    fun `an answer after a sign-out keeps nothing`() = runBlocking {
        val first = answer
        answer = { method -> first(method).also { if (method == "vault.list") inUse = false } }
        vault.load()
        assertNull(vault.kept())
    }

    @Test
    fun `an older Hermes, a lost connection and no answer each say so`() = runBlocking {
        suspend fun refusal(call: suspend () -> Unit) = runCatching { call() }.exceptionOrNull()?.message
        answer = { throw RpcError(-32601, "unknown method", null) }
        assertEquals("This Hermes has no credential vault yet. Update Hermes to 0.23 or later to keep logins here.", refusal { vault.load() })
        assertEquals(
            "This Hermes can't edit saved items yet. Update Hermes, or remove this one and add it again.",
            refusal { vault.edit(VaultItem("a1", "login", "Work"), login.request()) },
        )
        answer = { throw RpcSocketClosedException("socket closed") }
        assertEquals("That was interrupted before it finished. Try again.", refusal { vault.remove("a1") })
        assertEquals("Hermes may have saved this. Check the list before you try again.", refusal { vault.add(login.request()) })
        answer = { withTimeout(1) { CompletableDeferred<JsonElement>().await() } }
        assertEquals("Hermes didn't answer.", refusal { vault.unlock("keywarden", "open sesame") })
        assertEquals("Hermes may have saved this. Check the list before you try again.", refusal { vault.add(login.request()) })
        inUse = false
        sent.clear()
        assertEquals("Connect to Hermes to see its saved logins.", refusal { vault.unlock("keywarden", "open sesame") })
        assertTrue("Nothing is sent to another connection", sent.isEmpty())
    }

    @Test
    fun `dashboards whose paths differ in case keep their own list, and a wipe takes both`() = runBlocking {
        val cache = ChatCache(folder.root)
        cache.vaults.save("https://hermes.example/Team", "default", vault.load(), cache.vaults.mark())
        assertNull(cache.vaults.load("https://hermes.example/team", "default"))
        assertTrue("A host has no case", cache.vaults.load("https://Hermes.Example/Team/", "default") != null)
        cache.vaults.save("https://hermes.example/team", "default", vault.load(), cache.vaults.mark())
        // Conduit's list of saved dashboards has these two as one.
        cache.wipeDashboard("https://hermes.example/team")
        assertNull(cache.vaults.load("https://hermes.example/Team", "default"))
        assertNull(cache.vaults.load("https://hermes.example/team", "default"))
    }

    @Test
    fun `wiping the saved chats takes the kept lists too`() = runBlocking {
        val cache = ChatCache(folder.root)
        val snapshot = vault.load()
        cache.vaults.save(dashboard, "work", snapshot, cache.vaults.mark())
        cache.wipeDashboard("$dashboard/")
        assertNull(cache.vaults.load(dashboard, "default"))
        assertNull(cache.vaults.load(dashboard, "work"))
    }

    @Test
    fun `a manager says what its state means`() {
        val missing = VaultSource("keywarden", "Keywarden", enabled = false, unlocked = false, installed = false)
        assertEquals("Not detected", missing.status)
        assertTrue("Keywarden" in missing.caption)
        assertEquals("Off", missing.copy(installed = true).status)
        assertEquals("Locked", missing.copy(installed = true, enabled = true).status)
        assertEquals("Unlocked", missing.copy(installed = true, enabled = true, unlocked = true).status)
    }
}
