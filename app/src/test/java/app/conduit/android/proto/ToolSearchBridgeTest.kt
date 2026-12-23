package app.conduit.android.proto

import org.junit.Assert.assertEquals
import org.junit.Test

/** Mirrors iOS `testToolSearchBridgeResolvesOnlyASingleConcreteTool` (`ToolSearchBridgeTests.swift`). */
class ToolSearchBridgeTest {

    private fun step(input: String?, name: String = "tool_call") =
        ToolStep(id = "t1", name = name, input = input, output = null, done = true)

    @Test
    fun `a single call gives the tool and its own arguments`() {
        val shown = step("""{"title":"Dinner"}""", name = "conduit_show")
        listOf(
            """{"calls":[{"name":"conduit_show","arguments":{"title":"Dinner"}}]}""",
            """{"calls":{"name":"conduit_show","arguments":{"title":"Dinner"}}}""",
            """{"calls":"[{\"name\":\"conduit_show\",\"arguments\":{\"title\":\"Dinner\"}}]"}""",
            """{"calls":[{"name":" conduit_show ","arguments":"{\"title\":\"Dinner\"}"}]}""",
            """{"name":"conduit_show","arguments":{"title":"Dinner"}}""",
            """{"calls":null,"name":"conduit_show","arguments":{"title":"Dinner"}}""",
        ).forEach { assertEquals(shown, ToolSearchBridge.unwrapped(step(it))) }
    }

    @Test
    fun `a call without arguments has none`() {
        listOf("", ""","arguments":null""", ""","arguments":" """").forEach {
            val wrapped = step("""{"calls":[{"name":"conduit_health"$it}]}""")
            assertEquals(step(null, name = "conduit_health"), ToolSearchBridge.unwrapped(wrapped))
        }
    }

    @Test
    fun `anything else keeps the wrapper`() {
        listOf(
            null,
            "not json",
            "[]",
            "{}",
            """{"calls":[]}""",
            """{"calls":["conduit_show"]}""",
            """{"calls":"not json","name":"conduit_show"}""",
            """{"calls":[{"name":"a"},{"name":"b"}]}""",
            """{"calls":[{"name":"tool_search"}]}""",
            """{"calls":[{"name":"Tool_Describe"}]}""",
            """{"name":"tool_call"}""",
            """{"calls":[{"name":"Connectors__mail__send"}]}""",
            """{"calls":[{"name":"  "}]}""",
            """{"calls":[{"name":7}]}""",
            """{"calls":[{"name":"conduit_show","arguments":"not json"}]}""",
            """{"calls":[{"name":"conduit_show","arguments":[1]}]}""",
            """{"calls":[{"name":"conduit_show","arguments":7}]}""",
        ).forEach { assertEquals(step(it), ToolSearchBridge.unwrapped(step(it))) }
    }

    @Test
    fun `only the wrapper is unwrapped`() {
        val envelope = """{"calls":[{"name":"conduit_show"}]}"""
        assertEquals("conduit_show", ToolSearchBridge.unwrapped(step(envelope, name = " Tool_Call ")).name)
        assertEquals(step(envelope, name = "web_search"), ToolSearchBridge.unwrapped(step(envelope, name = "web_search")))
    }
}
