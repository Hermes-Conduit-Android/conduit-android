package app.conduit.android.phone

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneOffset

class LocalRemindersPhoneSourceTest {

    private var clock = 1_765_000_000_000L

    private fun newSource(storage: MutableMap<String, String> = mutableMapOf()): LocalRemindersPhoneSource =
        LocalRemindersPhoneSource(
            loadRaw = { storage["reminders"] },
            saveRaw = { storage["reminders"] = it; true },
            now = { clock },
            zone = { ZoneOffset.UTC },
        )

    private fun change(kind: PhoneChange.Kind, id: String = "ch1", reminderId: String? = null, fields: Map<String, Any?> = emptyMap()): PhoneChange {
        val obj = buildJsonObject {
            put("id", id)
            put("kind", kind.wire)
            if (reminderId != null) {
                put("target", buildJsonObject { put("reminder_id", reminderId) })
            }
            put(
                "fields",
                buildJsonObject {
                    fields.forEach { (k, v) ->
                        when (v) {
                            is String -> put(k, v)
                            is Boolean -> put(k, v)
                            is Int -> put(k, v)
                        }
                    }
                },
            )
        }
        return PhoneChange.fromJson(obj)!!
    }

    @Test
    fun `CRUD lifecycle, stable r_ hash across reloads, and details gating`() = runBlocking {
        val backing = mutableMapOf<String, String>()
        val source = newSource(backing)

        val addedId = source.apply(
            change(
                PhoneChange.Kind.ADD_REMINDER,
                fields = mapOf(
                    "title" to "Buy milk",
                    "priority" to 5,
                    "due" to "2026-12-20",
                    "due_all_day" to true,
                    "notes" to "Oat milk",
                    "url" to "https://example.com/list",
                ),
            ),
        )
        assertNotNull(addedId)
        assertTrue(addedId.startsWith("r_"))
        assertEquals(24, addedId.length)

        // Reload from storage and verify ID stability.
        val reloaded = newSource(backing)
        val withoutDetails = reloaded.reminders(emptySet(), details = false, completedSinceMillis = 0L, limit = 100)
        assertEquals(1, withoutDetails.size)
        val itemNoDetails = withoutDetails.single()
        assertEquals(addedId, itemNoDetails["id"]!!.jsonPrimitive.content)
        assertEquals("Buy milk", itemNoDetails["title"]!!.jsonPrimitive.content)
        assertEquals(5, itemNoDetails["priority"]!!.jsonPrimitive.int)
        assertEquals("2026-12-20", itemNoDetails["due"]!!.jsonPrimitive.content)
        assertTrue(itemNoDetails["due_all_day"]!!.jsonPrimitive.boolean)
        assertNull(itemNoDetails["notes"])
        assertNull(itemNoDetails["url"])

        val withDetails = reloaded.reminders(emptySet(), details = true, completedSinceMillis = 0L, limit = 100).single()
        assertEquals("Oat milk", withDetails["notes"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/list", withDetails["url"]!!.jsonPrimitive.content)

        // Update reminder.
        reloaded.apply(
            change(
                PhoneChange.Kind.UPDATE_REMINDER,
                reminderId = addedId,
                fields = mapOf("title" to "Buy oat milk", "priority" to 1),
            ),
        )
        val updated = reloaded.reminders(emptySet(), details = true, completedSinceMillis = 0L, limit = 100).single()
        assertEquals("Buy oat milk", updated["title"]!!.jsonPrimitive.content)
        assertEquals(1, updated["priority"]!!.jsonPrimitive.int)

        // Complete reminder.
        reloaded.apply(change(PhoneChange.Kind.COMPLETE_REMINDER, reminderId = addedId, fields = mapOf("completed" to true)))
        val done = reloaded.reminders(emptySet(), details = false, completedSinceMillis = clock - 1000L, limit = 100).single()
        assertTrue(done["completed"]!!.jsonPrimitive.boolean)
        assertNotNull(done["completed_at"])

        // Delete reminder.
        reloaded.apply(change(PhoneChange.Kind.DELETE_REMINDER, reminderId = addedId))
        assertTrue(reloaded.reminders(emptySet(), details = false, completedSinceMillis = 0L, limit = 100).isEmpty())
    }

    @Test
    fun `14-day completed reminder retention excludes older completed items`() = runBlocking {
        val source = newSource()
        val id1 = source.apply(change(PhoneChange.Kind.ADD_REMINDER, fields = mapOf("title" to "Old done")))
        source.apply(change(PhoneChange.Kind.COMPLETE_REMINDER, reminderId = id1))

        val dayMs = 86_400_000L
        clock += 20L * dayMs

        val id2 = source.apply(change(PhoneChange.Kind.ADD_REMINDER, fields = mapOf("title" to "Recent done")))
        source.apply(change(PhoneChange.Kind.COMPLETE_REMINDER, reminderId = id2))

        val id3 = source.apply(change(PhoneChange.Kind.ADD_REMINDER, fields = mapOf("title" to "Still open")))

        val since = clock - PhoneSyncLimits.COMPLETED_REMINDER_DAYS * dayMs
        val shown = source.reminders(emptySet(), details = false, completedSinceMillis = since, limit = 100)
        val ids = shown.map { it["id"]!!.jsonPrimitive.content }.toSet()
        assertFalse(id1 in ids)
        assertTrue(id2 in ids)
        assertTrue(id3 in ids)
    }

    @Test
    fun `setCompleted and delete persist explicitly, sort open first, and skip failed saves`() = runBlocking {
        var changes = 0
        var allowSave = true
        val source = LocalRemindersPhoneSource({ null }, { allowSave }, now = { clock }, zone = { ZoneOffset.UTC }, onChanged = { changes++ })
        val first = source.apply(change(PhoneChange.Kind.ADD_REMINDER, id = "c1", fields = mapOf("title" to "First")))
        val second = source.apply(change(PhoneChange.Kind.ADD_REMINDER, id = "c2", fields = mapOf("title" to "Second")))
        source.setCompleted(first, true)
        source.setCompleted(first, true)
        assertEquals(listOf("Second", "First"), source.all().map { it.title })
        assertNotNull(source.all().last().completedAtMillis)
        assertEquals(3, changes)

        allowSave = false
        try {
            source.delete(second)
            fail("Expected save failure")
        } catch (_: IllegalStateException) {
            assertEquals(2, source.all().size)
            assertEquals(3, changes)
        }

        allowSave = true
        source.setCompleted(first, false)
        assertNull(source.all().first { it.sharedId == first }.completedAtMillis)
        source.delete(second)
        assertEquals(listOf(first), source.all().map { it.sharedId })
        assertEquals(5, changes)
    }

    @Test
    fun `removeAdded removes newly added item and location alarm is refused`() = runBlocking {
        val source = newSource()
        val id = source.apply(change(PhoneChange.Kind.ADD_REMINDER, fields = mapOf("title" to "Temp")))
        source.removeAdded(id)
        assertTrue(source.all().isEmpty())

        val withLoc = PhoneChange.fromJson(
            buildJsonObject {
                put("id", "ch_loc")
                put("kind", "add_reminder")
                put(
                    "fields",
                    buildJsonObject {
                        put("title", "Arrive home")
                        put("location_alarm", buildJsonObject { put("name", "Home") })
                    },
                )
            },
        )!!
        try {
            source.apply(withLoc)
            fail("Expected LocationAlarm error")
        } catch (_: PhoneCalendarSourceError.LocationAlarm) {
            // Expected.
        }
    }
}
