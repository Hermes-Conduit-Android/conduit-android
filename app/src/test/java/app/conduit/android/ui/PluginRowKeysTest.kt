package app.conduit.android.ui

import app.conduit.android.data.AgentPluginRow
import app.conduit.android.data.PluginCatalogEntry
import app.conduit.android.data.PluginsParse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PluginRowKeysTest {

    @Test
    fun `duplicate installed plugin names still get unique list keys`() {
        val rows = listOf(
            AgentPluginRow("same", null, "", "user", "enabled", true, false, "/plugins/a/same", false, null),
            AgentPluginRow("same", null, "", "user", "enabled", true, false, "/plugins/b/same", false, null),
        )
        val keys = rows.mapIndexed(::installedPluginKey)

        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `duplicate catalog names still get unique list keys`() {
        val entries = listOf(
            PluginCatalogEntry("same", "Same", "", "official", "", false, false, "a", "1", "https://example.com/a", emptyList(), emptyList()),
            PluginCatalogEntry("same", "Same", "", "community", "", false, false, "b", "2", "https://example.com/b", emptyList(), emptyList()),
        )
        val keys = entries.mapIndexed(::availablePluginKey)

        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `duplicate plugin names survive parsing into the lists that get keyed`() {
        val installed = PluginsParse.installed(
            Json.parseToJsonElement(
                """{"plugins":[{"name":"same","source":"user","path":"/plugins/a/same"},{"name":"same","source":"user","path":"/plugins/b/same"}]}""",
            ).jsonObject,
        )
        val available = PluginsParse.available(
            PluginsParse.catalog(
                Json.parseToJsonElement("""{"entries":[{"name":"same"},{"name":"same"}]}""").jsonObject,
            ),
            "",
        )

        assertEquals(2, installed.size)
        assertEquals(2, available.size)
        assertEquals(2, installed.mapIndexed(::installedPluginKey).toSet().size)
        assertEquals(2, available.mapIndexed(::availablePluginKey).toSet().size)
    }
}
