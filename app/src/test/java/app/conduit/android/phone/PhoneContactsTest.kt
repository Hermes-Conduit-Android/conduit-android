package app.conduit.android.phone

import app.conduit.android.location.bool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneContactsTest {

    @Test
    fun dialableAndPlainNumberHandleTypographicCharacters() {
        assertEquals("+1 555-0100", PhonePerson.plainNumber(" +1\u00A0555\u20130100 "))
        assertEquals("555-01-23", PhonePerson.plainNumber("555\u201001\u201423"))
        assertTrue(PhonePerson.isDialable("+1 (555) 010-9999"))
        assertTrue(PhonePerson.isDialable("*67 555-0100;123"))
        assertFalse(PhonePerson.isDialable("1-800-FLOWERS"))
        assertFalse(PhonePerson.isDialable("---"))
        assertFalse(PhonePerson.isDialable(""))
        assertFalse(PhonePerson.isDialable("1".repeat(41)))
    }

    @Test
    fun contactIdHashIsStableAndPrefixed() {
        val first = PhonePerson.idForContact("lookup-key-abc")
        val second = PhonePerson.idForContact("lookup-key-abc")
        assertEquals(first, second)
        assertTrue(first.startsWith("p_"))
        assertEquals(18, first.length)
        assertTrue(first.removePrefix("p_").all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun contactEditDistinguishesEmptyClearFromAllUnusableList() {
        // Explicit empty [] clears phones/emails
        val clear = PhoneContactEdit.fromJson(
            buildJsonObject {
                put("phones", buildJsonArray {})
                put("emails", buildJsonArray {})
            },
        )
        assertNotNull(clear)
        assertEquals(emptyList<PhonePerson.Phone>(), clear?.phones)
        assertEquals(emptyList<PhonePerson.Email>(), clear?.emails)
        assertTrue(clear!!.summary().contains("no phone numbers"))
        assertTrue(clear.summary().contains("no email addresses"))

        // Non-empty list whose entries all fail validation is treated as null (no-op)
        val unusable = PhoneContactEdit.fromJson(
            buildJsonObject {
                put("phones", buildJsonArray { add(buildJsonObject { put("number", "not-a-number") }) })
                put("emails", buildJsonArray { add(buildJsonObject { put("address", "no at sign") }) })
            },
        )
        assertNull(unusable)

        // Partial valid list with nickname & birthday
        val partial = PhoneContactEdit.fromJson(
            buildJsonObject {
                put("given_name", "Alex")
                put("family_name", "Rivera")
                put("birthday", "--04-15")
                put("phones", buildJsonArray {
                    add(buildJsonObject { put("number", "bad") })
                    add(buildJsonObject { put("number", "+1\u00A0555\u20130199"); put("label", "mobile") })
                })
            },
        )
        assertNotNull(partial)
        assertTrue(partial!!.hasName)
        assertEquals(1, partial.phones?.size)
        assertEquals("+1 555-0199", partial.phones?.first()?.number)
        assertEquals("--04-15", partial.birthday)
        assertNotNull(PhoneContactEdit.parseBirthdayParts("1992-04-15"))
        assertNull(PhoneContactEdit.parseBirthdayParts("1992-13-01"))
        assertNull(PhoneContactEdit.parseBirthdayParts("2026-02-31"))
        assertNull(PhoneContactEdit.parseBirthdayParts("--4-5"))

        // effectiveSharing gates contacts_edit on WRITE_CONTACTS authorization
        val prefs = PhoneSyncPreferences(contacts = true, contactsEdit = true)
        assertEquals(false, PhoneSyncEngine.effectiveSharing(prefs, PhoneCalendarAccess.OFF, false, contactsEditable = false).bool("contacts_edit"))
        assertEquals(true, PhoneSyncEngine.effectiveSharing(prefs, PhoneCalendarAccess.OFF, false, contactsEditable = true).bool("contacts_edit"))
    }

    @Test
    fun personMatchingByPhoneEmailAndName() {
        val people = listOf(
            PhonePerson(
                id = "p_1",
                name = "José García",
                nickname = "Pepe",
                relation = "brother",
                phones = listOf(PhonePerson.Phone("+1 555-014-8899")),
                emails = listOf(PhonePerson.Email("jose@example.com")),
            ),
        )
        assertEquals("p_1", PhonePerson.match(people, "Other", "5550148899", null)?.id)
        assertEquals("p_1", PhonePerson.match(people, "Other", null, "JOSE@EXAMPLE.COM")?.id)
        assertEquals("p_1", PhonePerson.match(people, "Jose Garcia", null, null)?.id)
        assertEquals("p_1", PhonePerson.match(people, "pepe", null, null)?.id)
        assertNull(PhonePerson.match(people, "Unknown", null, null))
    }

    @Test
    fun contactAddUpdateDeleteAlwaysAskAndSyncPickedPeople() = runTest {
        val fakeContacts = FakeContactsSource()
        val harness = PhoneSyncTestHarness(
            preferences = PhoneSyncPreferences(
                destination = PhoneSyncDestination("d1", "default", "host.local"),
                contacts = true,
                contactsEdit = true,
                autoAdd = true,
            ),
            contactsSource = fakeContacts,
        )

        // 1. Add contact — always asks on a card even with auto=true and autoAdd=true
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_add_c")
                put("kind", "add_contact")
                put("auto", true)
                put("fields", buildJsonObject {
                    put("given_name", "Sam")
                    put("family_name", "Lee")
                    put("relation", "dentist")
                    put("phones", buildJsonArray {
                        add(buildJsonObject { put("number", "+1 555 0100"); put("label", "work") })
                    })
                })
            },
        )
        harness.engine.sync()
        assertEquals(1, harness.engine.prompts.value.size)
        val addPrompt = harness.engine.prompts.value.single()
        harness.engine.answer(addPrompt, approve = true)

        assertEquals(1, harness.engine.people.value.size)
        val added = harness.engine.people.value.single()
        assertEquals("Sam Lee", added.name)
        assertEquals("dentist", added.relation)
        assertEquals(PhoneChangeResult.Outcome.APPLIED, harness.engine.state.value.answered["ch_add_c"]?.outcome)
        assertEquals(added.id, harness.engine.state.value.answered["ch_add_c"]?.itemId)

        // 2. Update contact — card carries phone's known personName and updates phone & relation
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_upd_c")
                put("kind", "update_contact")
                put("target", buildJsonObject { put("contact_id", added.id) })
                put("fields", buildJsonObject {
                    put("relation", "family dentist")
                    put("emails", buildJsonArray {
                        add(buildJsonObject { put("address", "sam@clinic.test"); put("label", "work") })
                    })
                })
            },
        )
        harness.engine.sync()
        val updPrompt = harness.engine.prompts.value.single()
        assertEquals("Sam Lee", updPrompt.personName)
        harness.engine.answer(updPrompt, approve = true)

        val updated = harness.engine.people.value.single()
        assertEquals("family dentist", updated.relation)
        assertEquals("sam@clinic.test", updated.emails.single().address)

        // 3. Delete contact — removes from Contacts and picked people
        harness.enqueueChanges(
            buildJsonObject {
                put("id", "ch_del_c")
                put("kind", "delete_contact")
                put("target", buildJsonObject { put("contact_id", added.id) })
            },
        )
        harness.engine.sync()
        val delPrompt = harness.engine.prompts.value.single()
        harness.engine.answer(delPrompt, approve = true)

        assertTrue(harness.engine.people.value.isEmpty())
        assertTrue(fakeContacts.store.isEmpty())
        assertEquals(PhoneChangeResult.Outcome.APPLIED, harness.engine.state.value.answered["ch_del_c"]?.outcome)
    }
}
