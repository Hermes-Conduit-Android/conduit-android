package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fallback and helper models, after iOS ProfileFallbackModel and HelperModelSlot. */
class ModelExtrasTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `fallback entries read objects and legacy provider slash model strings and keep their extras`() {
        val list = ProfileFallbackModel.list(
            Json.parseToJsonElement(
                """[{"provider":"openrouter","model":"a/b","base_url":"http://x","key_env":"K"}," anthropic/claude "," lone ","/x",7,""]""",
            ),
        )
        assertEquals(listOf("openrouter" to "a/b", "anthropic" to "claude", "" to "lone", "" to "/x"), list.map { it.provider to it.model })
        assertEquals(setOf("base_url", "key_env"), list[0].extras.keys)
        assertTrue(list[0].isComplete)
        assertFalse(list[2].isComplete)
        assertTrue(ProfileFallbackModel.list(null).isEmpty())
    }

    @Test
    fun `a saved fallback keeps its hand-written routing`() {
        val entry = ProfileFallbackModel.list(Json.parseToJsonElement("""[{"provider":"p","model":"m","base_url":"http://x"}]""")).single()
        assertEquals(obj("""{"base_url":"http://x","provider":"p","model":"m"}"""), entry.toJson())
    }

    @Test
    fun `subagent fallbacks follow the chat's while unset`() {
        assertTrue(ProfileFallbackChain.delegationIn(obj("""{}""")).inherits)
        assertTrue(ProfileFallbackChain.delegationIn(obj("""{"delegation":{"fallback_providers":null}}""")).inherits)
        val own = ProfileFallbackChain.delegationIn(obj("""{"delegation":{"fallback_providers":[]}}"""))
        assertFalse(own.inherits)
        assertTrue(own.entries.isEmpty())
        assertEquals("m", ProfileFallbackChain.delegationIn(obj("""{"delegation":{"fallback_providers":["p/m"]}}""")).entries.single().model)
    }

    private val answer = obj(
        """{"tasks":[
          {"task":"vision","provider":"auto","model":"","reasoning_effort":""},
          {"task":"compression","provider":"openrouter","model":"x/y","reasoning_effort":"low","base_url":"https://user:pw@host.test:8080/v1/key"},
          {"task":"pulse_memory","provider":"auto","model":""},
          {"task":"group_router","provider":"auto","model":""},
          {"task":"my_plugin_slot","label":"My slot","hint":" Does a thing ","provider":"auto","model":"","inherit_from":"vision","plugin":"p"},
          {"task":"new_thing","provider":"anthropic","model":""},
          {"provider":"auto"}
        ]}""",
    )

    @Test
    fun `helper slots are named by Conduit, the plugin's label, or the key made readable`() {
        val slots = HelperModelSlot.slots(answer)
        assertEquals(listOf("vision", "compression", "group_router", "my_plugin_slot", "new_thing"), slots.map { it.id })
        assertEquals("Image reading", slots[0].title)
        assertEquals("Compaction", slots[1].title)
        assertEquals("My slot", slots[3].title)
        assertEquals("Does a thing", slots[3].caption)
        assertEquals("New thing", slots[4].title)
        assertEquals("", slots[4].caption)
    }

    @Test
    fun `another profile leaves out the default-only slots, and checks that ask can include Pulse's`() {
        assertFalse(HelperModelSlot.slots(answer, inDefaultProfile = false).any { it.id == "group_router" })
        assertTrue(HelperModelSlot.slots(answer, includingSetElsewhere = true).any { it.id == "pulse_memory" })
        assertFalse(HelperModelSlot.slots(answer).any { it.id == "pulse_memory" })
    }

    @Test
    fun `a slot says what it runs on`() {
        val slots = HelperModelSlot.slots(answer).associateBy { it.id }
        assertEquals("Same as chats", slots.getValue("vision").value)
        assertEquals("x/y · host.test:8080", slots.getValue("compression").value)
        assertEquals("Same as Image reading", slots.getValue("my_plugin_slot").value)
        assertTrue(slots.getValue("new_thing").setting.providerOnly)
        assertFalse(slots.getValue("new_thing").setting.followsChats)
        assertEquals("anthropic default", slots.getValue("new_thing").value)
        assertEquals("low", slots.getValue("compression").setting.reasoningEffort)
        assertNull(slots.getValue("vision").setting.reasoningEffort)
    }

    @Test
    fun `a slot's own endpoint stays with its provider only`() {
        val slot = HelperModelSetting("vision", "custom", "a", null, baseUrl = "https://host.test/v1")
        assertEquals("host.test", slot.withModel("custom", "b").endpointHost)
        assertNull(slot.withModel("anthropic", "b").baseUrl)
        assertNull(slot.withModel("auto", "").baseUrl)
    }

    @Test
    fun `review intervals are whole numbers, 10 while unset`() {
        assertEquals(0, BackgroundReview.parseInterval("0"))
        assertEquals(25, BackgroundReview.parseInterval(" 25 "))
        listOf("", "-1", "1.5", "1,000", "abc", "1000000000", "٣").forEach { assertNull(it, BackgroundReview.parseInterval(it)) }

        val key = BackgroundReview.MEMORY_INTERVAL
        assertEquals(10, BackgroundReview.interval(emptyMap(), key))
        assertEquals(5, BackgroundReview.interval(mapOf(key to ProfileSettingValue.Number(5.0)), key))
        assertEquals(7, BackgroundReview.interval(mapOf(key to ProfileSettingValue.Text("7")), key))
        assertTrue(BackgroundReview.isOn(emptyMap()))
    }

    @Test
    fun `saving a slot sends the whole setting, null reasoning meaning same as chats`() {
        val body = HelperModelSetting("vision", "", "m", null).assignmentBody("work", confirmed = true)
        assertEquals("auxiliary", (body["scope"] as JsonPrimitive).content)
        assertEquals("auto", (body["provider"] as JsonPrimitive).content)
        assertTrue(body["reasoning_effort"] is JsonNull)
        assertEquals("work", (body["profile"] as JsonPrimitive).content)
        assertEquals("true", (body["confirm_expensive_model"] as JsonPrimitive).content)
        assertFalse("confirm_expensive_model" in HelperModelSetting("vision", "auto", "", "low").assignmentBody("default"))
        assertTrue(body["task"] != null && body.size == 7)
        assertTrue(JsonArray(emptyList()).isEmpty())
    }
}
