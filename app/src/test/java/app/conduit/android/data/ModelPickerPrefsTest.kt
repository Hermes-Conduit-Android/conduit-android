package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Device-local model chooser state, after the iOS model picker's preferences. */
class ModelPickerPrefsTest {

    private fun model(id: String, label: String? = null) = ModelInfo(id, label, false)

    private fun provider(
        name: String,
        vararg models: ModelInfo,
        displayName: String? = null,
        aliases: List<String> = emptyList(),
    ) = ProviderInfo(name, models.toList(), displayName, aliases)

    // --- visibility ---

    @Test
    fun `model keys use the unit separator and normalized provider`() {
        assertEquals("\u001F", ModelVisibility.SEPARATOR)
        assertEquals(1, ModelVisibility.SEPARATOR.length)
        assertEquals("openai\u001FGPT-5", ModelVisibility.modelKey("  OpenAI ", "GPT-5"))
    }

    @Test
    fun `hiding and unhiding a provider preserves its model choices`() {
        val visibility = ModelVisibility()
            .setModelHidden("OpenAI", "gpt-5", true)
            .setModelHidden("openai", "gpt-4", true)
            .setProviderHidden(" OpenAI ", true)
        assertEquals(setOf("openai"), visibility.hiddenProviders)
        assertTrue(visibility.isProviderHidden("openai"))
        assertTrue(visibility.isModelHidden("OPENAI", "gpt-5"))
        assertEquals(setOf("openai\u001Fgpt-5", "openai\u001Fgpt-4"), visibility.hiddenModels)

        val unhidden = visibility.setProviderHidden("OpenAI", false)
        assertFalse(unhidden.isProviderHidden("openai"))
        assertTrue(unhidden.hiddenProviders.isEmpty())
        assertTrue(unhidden.isModelHidden("OpenAI", "gpt-5"))
        assertTrue(unhidden.isModelHidden("openai", "gpt-4"))
        assertEquals(visibility.hiddenModels, unhidden.hiddenModels)
    }

    @Test
    fun `model hide and unhide updates the stored key`() {
        val hidden = ModelVisibility().setModelHidden(" OpenAI ", "GPT-5", true)
        assertEquals(setOf("openai\u001FGPT-5"), hidden.hiddenModels)
        assertTrue(hidden.isModelHidden("openai", "GPT-5"))
        assertFalse(hidden.isModelHidden("openai", "gpt-5"))

        val shown = hidden.setModelHidden("OPENAI", "GPT-5", false)
        assertFalse(shown.isModelHidden("openai", "GPT-5"))
        assertTrue(shown.hiddenModels.isEmpty())
    }

    @Test
    fun `isHidden is the union of provider and model hidden`() {
        val modelHidden = ModelVisibility().setModelHidden("openai", "gpt-5", true)
        assertTrue(modelHidden.isHidden("openai", "gpt-5"))
        assertFalse(modelHidden.isHidden("openai", "gpt-4"))

        val providerHidden = ModelVisibility().setProviderHidden("openai", true)
        assertTrue(providerHidden.isHidden("OpenAI", "anything"))
        assertTrue(providerHidden.isHidden("openai", "gpt-5"))
    }

    @Test
    fun `visible filters providers and models in order and drops empty rows`() {
        val openai = provider("openai", model("gpt-5"), model("gpt-4"))
        val anthropic = provider("anthropic", model("claude", "Claude"))
        val hidden = provider("hidden", model("x"))
        val emptied = provider("emptied", model("only"))
        val empty = provider("empty")
        val visibility = ModelVisibility()
            .setModelHidden("openai", "gpt-5", true)
            .setModelHidden("hidden", "x", true)
            .setProviderHidden("hidden", true)
            .setModelHidden("emptied", "only", true)

        val visible = visibility.visible(listOf(openai, anthropic, hidden, emptied, empty))

        assertEquals(listOf("openai", "anthropic"), visible.map { it.name })
        assertEquals(listOf("gpt-4"), visible[0].models.map { it.id })
        assertEquals(listOf("claude"), visible[1].models.map { it.id })
        // A hidden provider's model entries stay in the stored set.
        assertTrue(visibility.hiddenModels.contains("hidden\u001Fx"))
    }

    // --- quick picks ---

    @Test
    fun `togglePin appends in order and removes without duplicates`() {
        val first = ModelQuickPicks().togglePin("OpenAI", "gpt-5")
        val second = first.togglePin("openai", "gpt-4")
        assertEquals(listOf("gpt-5", "gpt-4"), second.pinned.map { it.model })
        assertTrue(second.isPinned(" OPENAI ", "gpt-5"))
        assertFalse(second.isPinned("anthropic", "gpt-5"))
        assertTrue(ModelQuickPick(" OpenAI ", "gpt-5").sameAs(ModelQuickPick("openai", "gpt-5")))
        assertFalse(ModelQuickPick("openai", "gpt-5").sameAs(ModelQuickPick("openai", "GPT-5")))

        val duplicated = second.copy(pinned = second.pinned + ModelQuickPick(" openai ", "gpt-5"))
        val removed = duplicated.togglePin("openai", "gpt-5")
        assertEquals(listOf("gpt-4"), removed.pinned.map { it.model })
        assertFalse(removed.isPinned("openai", "gpt-5"))
        assertTrue(removed.togglePin("openai", "gpt-4").pinned.isEmpty())
    }

    @Test
    fun `recordSwitch puts from then to newest first and handles null or equal picks`() {
        val a = ModelQuickPick("openai", "a")
        val b = ModelQuickPick("OpenAI", "b")
        val pinned = listOf(ModelQuickPick("anthropic", "claude"))
        val picks = ModelQuickPicks(pinned = pinned)

        val fromNull = picks.recordSwitch(a, null)
        assertEquals(listOf(a), fromNull.recent)
        assertEquals(pinned, fromNull.pinned)

        val fromSame = fromNull.recordSwitch(ModelQuickPick("openai", "a"), ModelQuickPick("OPENAI", "a"))
        assertEquals(listOf(a), fromSame.recent)

        val switched = fromNull.recordSwitch(b, a)
        assertEquals(listOf(a, b), switched.recent)
        assertEquals(pinned, switched.pinned)
    }

    @Test
    fun `recordSwitch dedupes against existing entries and caps the recent list`() {
        val existing = (1..20).map { ModelQuickPick("p", "m$it") }
        val picks = ModelQuickPicks(pinned = listOf(ModelQuickPick("p", "pin")), recent = existing)

        val deduped = picks.recordSwitch(to = existing[4], from = existing[1])
        assertEquals(
            listOf("m2", "m5", "m1", "m3", "m4") + (6..20).map { "m$it" },
            deduped.recent.map { it.model },
        )

        val capped = picks.recordSwitch(
            to = ModelQuickPick("p", "new-to"),
            from = ModelQuickPick("p", "new-from"),
        )
        assertEquals(
            listOf("new-from", "new-to") + (1..18).map { "m$it" },
            capped.recent.map { it.model },
        )
        assertEquals(20, capped.recent.size)
        assertEquals(20, ModelQuickPicks.RECENT_LIMIT)
        assertEquals(picks.pinned, capped.pinned)
    }

    @Test
    fun `togglePin and recordSwitch ignore blank providers and models`() {
        val picks = ModelQuickPicks(
            pinned = listOf(ModelQuickPick("openai", "gpt-5")),
            recent = listOf(ModelQuickPick("anthropic", "claude")),
        )
        assertEquals(picks, picks.togglePin("", "gpt-5"))
        assertEquals(picks, picks.togglePin("openai", " "))
        assertEquals(picks, picks.togglePin("  ", "\t"))

        assertEquals(picks, picks.recordSwitch(ModelQuickPick("", ""), null))
        assertEquals(picks, picks.recordSwitch(ModelQuickPick(" ", "m"), ModelQuickPick("", "n")))
        assertEquals(picks, picks.recordSwitch(ModelQuickPick("", "m"), null))

        val to = ModelQuickPick("openai", "b")
        val from = ModelQuickPick("openai", "a")
        assertEquals(listOf(to), ModelQuickPicks().recordSwitch(to, ModelQuickPick("", "a")).recent)
        assertEquals(listOf(to), ModelQuickPicks().recordSwitch(to, ModelQuickPick("openai", " ")).recent)
        assertEquals(listOf(from), ModelQuickPicks().recordSwitch(ModelQuickPick(" ", "b"), from).recent)
    }

    @Test
    fun `recentRows excludes pinned and current entries and caps at five`() {
        val pinned = ModelQuickPick("p", "pin")
        val recent = listOf(
            ModelQuickPick("p", "r1"),
            pinned,
            ModelQuickPick("p", "cur"),
            ModelQuickPick("p", "r2"),
            ModelQuickPick("p", "r3"),
            ModelQuickPick("p", "r4"),
            ModelQuickPick("p", "r5"),
            ModelQuickPick("p", "r6"),
        )
        val picks = ModelQuickPicks(pinned = listOf(pinned), recent = recent)

        assertEquals(
            listOf("r1", "r2", "r3", "r4", "r5"),
            picks.recentRows(ModelQuickPick("P", "cur")).map { it.model },
        )
        assertEquals(5, ModelQuickPicks.RECENT_SHOWN)
    }

    @Test
    fun `rowsIn keeps listed picks under catalog names without duplicates`() {
        val providers = listOf(
            // An alias of the first row is the second row's exact name, which wins.
            provider("anthropic", model("claude"), aliases = listOf("claude-code", "openai")),
            provider("openai", model("gpt")),
            provider("expired"),
        )
        val gone = ModelQuickPick("anthropic", "retired")
        val picks = listOf(
            ModelQuickPick("claude-code", "claude"),
            ModelQuickPick("anthropic", "claude"),
            gone,
            ModelQuickPick("missing", "claude"),
            ModelQuickPick("expired", "gpt"),
            ModelQuickPick("OpenAI", "gpt"),
        )

        assertEquals(
            listOf("anthropic" to "claude", "openai" to "gpt"),
            picks.rowsIn(providers).map { it.provider.name to it.model.id },
        )
    }

    @Test
    fun `togglePin on a catalog row removes pins saved under an alias`() {
        val row = provider("anthropic", model("claude"), aliases = listOf("claude-code"))
        val kept = ModelQuickPick("openai", "claude")
        val picks = ModelQuickPicks(pinned = listOf(ModelQuickPick("claude-code", "claude"), kept))

        val unpinned = picks.togglePin(row, "claude", listOf(row))
        assertEquals(listOf(kept), unpinned.pinned)
        assertEquals(
            listOf(kept, ModelQuickPick("anthropic", "claude")),
            unpinned.togglePin(row, "claude", listOf(row)).pinned,
        )
    }

    // --- search ---

    @Test
    fun `modelSearchQuery lowercases splits dedupes and keeps order`() {
        assertEquals(listOf("gpt", "4o", "openai"), modelSearchQuery("  GPT   gpt\n4O\tOpenAI  "))
        assertTrue(modelSearchQuery(" \t\n ").isEmpty())
    }

    @Test
    fun `search matches every word across model and provider fields`() {
        val providers = listOf(
            provider(
                "vendor-a",
                model("model-one", "Fast Thing"),
                model("model-two", "Deep Thinker"),
                displayName = "Studio Alpha",
                aliases = listOf("alias-a"),
            ),
            provider(
                "vendor-b",
                model("model-three", "Smart Model"),
                displayName = "Studio Beta",
                aliases = listOf("alias-b"),
            ),
        )

        assertEquals(listOf("model-one"), modelSearchMatches("vendor-a fast", providers).map { it.model.id })
        assertEquals(listOf("model-two"), modelSearchMatches("alpha deep", providers).map { it.model.id })
        assertEquals(listOf("model-three"), modelSearchMatches("model-three smart", providers).map { it.model.id })
        assertEquals(listOf("model-three"), modelSearchMatches("studio beta model-three", providers).map { it.model.id })
        assertEquals(listOf("model-three"), modelSearchMatches("ALIAS-B smart", providers).map { it.model.id })
        assertEquals(
            listOf("model-one", "model-two", "model-three"),
            modelSearchMatches("model vendor", providers).map { it.model.id },
        )
        assertTrue(modelSearchMatches("fast deep", providers).isEmpty())
    }

    @Test
    fun `search excludes hidden providers and models when includeHidden is false`() {
        val providers = listOf(
            provider("vendor-a", model("model-one"), model("model-two")),
            provider("vendor-b", model("model-three")),
        )
        val visibility = ModelVisibility()
            .setModelHidden("vendor-a", "model-one", true)
            .setProviderHidden("vendor-b", true)

        assertEquals(
            listOf("model-one", "model-two", "model-three"),
            modelSearchMatches("model", providers, visibility).map { it.model.id },
        )
        assertEquals(
            listOf("model-one", "model-two", "model-three"),
            modelSearchMatches("model", providers, visibility, includeHidden = true).map { it.model.id },
        )
        assertEquals(
            listOf("model-two"),
            modelSearchMatches("model", providers, visibility, includeHidden = false).map { it.model.id },
        )
        assertEquals(
            listOf("model-one", "model-two", "model-three"),
            modelSearchMatches("model", providers, null, includeHidden = false).map { it.model.id },
        )
    }

    @Test
    fun `empty search query returns no matches`() {
        val providers = listOf(provider("vendor", model("model-one")))
        assertTrue(modelSearchMatches("", providers).isEmpty())
        assertTrue(modelSearchMatches(" \t\n ", providers).isEmpty())
    }

    @Test
    fun `typed id accepts custom multi word ids and rejects listed or blank ids`() {
        val providers = listOf(
            provider("openai", model("openai/gpt-oss:20b"), model("gpt-5")),
        )

        assertEquals("custom/model", modelSearchTypedID("  custom/model  ", providers))
        assertEquals("my custom:20b", modelSearchTypedID("  my custom:20b ", providers))
        assertNull(modelSearchTypedID("  GPT-5 ", providers))
        assertNull(modelSearchTypedID("  openai/gpt-oss:20b ", providers))
        assertNull(modelSearchTypedID("   ", providers))
        assertNull(modelSearchTypedID("custom\nid", providers))
    }

    @Test
    fun `typed id providers put preferred first and skip blank or model-less input`() {
        val a = provider("a", model("a1"))
        val empty = provider("empty")
        val b = provider("b", model("b1"), aliases = listOf("bee"))
        val c = provider("c", model("c1"))

        assertEquals(
            listOf("b", "a", "c"),
            modelSearchTypedIDProviders("custom", listOf(a, empty, b, c), "BEE").map { it.name },
        )
        assertEquals(
            listOf("a", "b", "c"),
            modelSearchTypedIDProviders("custom", listOf(a, empty, b, c), "unknown").map { it.name },
        )
        assertEquals(
            listOf("a", "b", "c"),
            modelSearchTypedIDProviders("custom", listOf(a, empty, b, c), null).map { it.name },
        )
        assertTrue(modelSearchTypedIDProviders("  ", listOf(a, b), "a").isEmpty())
        assertTrue(modelSearchTypedIDProviders("custom", listOf(empty), "a").isEmpty())
    }

    // --- persistence codecs ---

    @Test
    fun `codecs round trip and garbage decodes to defaults`() {
        assertEquals("default", ModelPickerPrefs.bucket(null))
        assertEquals("default", ModelPickerPrefs.bucket("   "))
        assertEquals("dash-1", ModelPickerPrefs.bucket("  dash-1  "))
        assertEquals("visibility_dash-1", ModelPickerPrefs.visibilityKey("dash-1"))
        assertEquals("quick_picks_dash-1", ModelPickerPrefs.quickPicksKey("dash-1"))

        val visibility = ModelVisibility()
            .setProviderHidden("OpenAI", true)
            .setModelHidden("Anthropic", "claude", true)
        val visibilityJson = ModelPickerPrefs.encodeVisibility(visibility)
        assertEquals(visibility, ModelPickerPrefs.decodeVisibility(visibilityJson))
        assertEquals(visibilityJson, ModelPickerPrefs.encodeVisibility(visibility))
        assertEquals(ModelVisibility(), ModelPickerPrefs.decodeVisibility(null))
        assertEquals(ModelVisibility(), ModelPickerPrefs.decodeVisibility("not json"))
        assertEquals(ModelVisibility(), ModelPickerPrefs.decodeVisibility("[1,2]"))

        val picks = ModelQuickPicks(
            pinned = listOf(ModelQuickPick("openai", "gpt-5")),
            recent = listOf(ModelQuickPick("anthropic", "claude")),
        )
        val picksJson = ModelPickerPrefs.encodeQuickPicks(picks)
        assertEquals(picks, ModelPickerPrefs.decodeQuickPicks(picksJson))
        assertEquals(picksJson, ModelPickerPrefs.encodeQuickPicks(picks))
        assertEquals(ModelQuickPicks(), ModelPickerPrefs.decodeQuickPicks(null))
        assertEquals(ModelQuickPicks(), ModelPickerPrefs.decodeQuickPicks("{broken"))
        assertEquals(ModelQuickPicks(), ModelPickerPrefs.decodeQuickPicks("[]"))
    }
}
