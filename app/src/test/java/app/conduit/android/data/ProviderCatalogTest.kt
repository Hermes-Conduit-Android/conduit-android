package app.conduit.android.data

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderCatalogTest {
    private fun env(
        variable: String,
        provider: String? = null,
        isSet: Boolean = false,
        category: String? = "provider",
        label: String? = null,
        url: String? = null,
        profiles: List<EnvProviderProfile> = emptyList(),
    ) = EnvEntry(
        variable = variable,
        category = category,
        isSet = isSet,
        isPassword = false,
        provider = provider,
        providerLabel = label,
        providerPrimary = false,
        url = url,
        description = null,
        providerProfiles = profiles,
    )

    private fun poolRow(
        id: String,
        index: Int,
        label: String = "key",
        source: String = "pool",
        authType: String = "api_key",
    ) = PoolRow(id = id, index = index, label = label, source = source, authType = authType)

    private fun oauth(
        id: String,
        name: String = id,
        flow: String = "device_code",
        loggedIn: Boolean = false,
    ) = OAuthProviderEntry(
        id = id,
        name = name,
        flow = flow,
        loggedIn = loggedIn,
        cliCommand = "hermes auth login $id",
        docsUrl = "https://docs.example.com/$id",
        disconnectable = true,
    )

    private fun entry(
        env: List<EnvEntry> = emptyList(),
        oauth: List<OAuthProviderEntry> = emptyList(),
        endpoints: List<CustomEndpointEntry> = emptyList(),
        poolShared: List<ProviderPool> = emptyList(),
        poolProfile: List<ProviderPool> = emptyList(),
        onMainProfile: Boolean = true,
        catalog: List<ProviderInfo> = emptyList(),
    ) = ProviderCatalog.entries(env, oauth, endpoints, poolShared, poolProfile, onMainProfile, catalog)

    @Test
    fun savedEnvVarIsConfigured() {
        val rows = entry(
            env = listOf(env("OPENAI_API_KEY", provider = "openai", isSet = true)),
            onMainProfile = false,
        )
        val row = rows.single()
        assertEquals("openai", row.id)
        assertEquals(ProviderEntry.Status.CONFIGURED, row.status)
        assertEquals(listOf("OPENAI_API_KEY"), row.key?.savedVars)
    }

    @Test
    fun sharedPoolRowIsSharedKey() {
        val rows = entry(
            env = listOf(env("ANTHROPIC_API_KEY", provider = "anthropic")),
            poolShared = listOf(ProviderPool("anthropic", listOf(poolRow("shared-1", 1)))),
        )
        val row = rows.single()
        assertEquals(ProviderEntry.Status.SHARED_KEY, row.status)
        assertEquals(1, row.key?.sharedRows?.size)
        assertEquals(ProviderEntry.KeyAccess.State.SHARED, row.key?.state)
    }

    @Test
    fun nonMainProfileOwnPoolRowIsOwnKey() {
        val rows = entry(
            env = listOf(env("ANTHROPIC_API_KEY", provider = "anthropic")),
            poolProfile = listOf(ProviderPool("anthropic", listOf(poolRow("own-1", 1)))),
            onMainProfile = false,
        )
        val row = rows.single()
        assertEquals(ProviderEntry.Status.OWN_KEY, row.status)
        assertEquals(listOf("own-1"), row.key?.ownRows?.map { it.id })
        assertFalse(row.key?.oldCopy ?: true)
    }

    @Test
    fun mainProfileCopyRowIsOldCopy() {
        val rows = entry(
            env = listOf(env("ANTHROPIC_API_KEY", provider = "anthropic")),
            poolProfile = listOf(
                ProviderPool(
                    "anthropic",
                    listOf(poolRow("copy-1", 1, label = ProviderEntry.SHARED_KEY_LABEL)),
                ),
            ),
            onMainProfile = false,
        )
        val row = rows.single()
        assertEquals(ProviderEntry.Status.OLD_COPY, row.status)
        assertTrue(row.key?.oldCopy == true)
    }

    @Test
    fun mainProfileOnlySavedEnvIsMainProfileOnly() {
        val rows = entry(
            env = listOf(env("OPENAI_API_KEY", provider = "openai", isSet = true)),
            onMainProfile = true,
        )
        assertEquals(ProviderEntry.Status.MAIN_PROFILE_ONLY, rows.single().status)
        assertEquals(ProviderEntry.KeyAccess.State.MAIN_PROFILE_ONLY, rows.single().key?.state)
    }

    @Test
    fun borrowedOnlyProviderShowsHeldVars() {
        val rows = entry(
            env = listOf(
                env(
                    "HERMES_API_KEY",
                    provider = "nous",
                    isSet = true,
                    profiles = listOf(EnvProviderProfile(provider = "openrouter", providerLabel = null, url = null, primary = false)),
                ),
            ),
        )
        val row = rows.single { it.id == "openrouter" }
        assertEquals(listOf("HERMES_API_KEY"), row.key?.heldVars)
        assertTrue(row.key?.borrowedOnly == true)
        assertTrue(row.key?.removableVars.orEmpty().isEmpty())
        assertEquals(ProviderEntry.Status.CONFIGURED, row.status)
    }

    @Test
    fun envEntriesWithOtherCategoryAreIgnored() {
        val rows = entry(
            env = listOf(env("WEIRD_KEY", provider = "weird", isSet = true, category = "other")),
        )
        assertTrue(rows.isEmpty())
    }

    @Test
    fun oauthDeviceCodeLoggedInIsSignedIn() {
        val main = entry(oauth = listOf(oauth("github", loggedIn = true))).single()
        assertEquals(ProviderEntry.Status.SIGNED_IN, main.status)
        assertEquals(ProviderEntry.AccountAccess.Flow.DEVICE_CODE, main.account?.flow)
        assertFalse(main.account?.signsOutHere ?: true)

        val other = entry(oauth = listOf(oauth("github", loggedIn = true)), onMainProfile = false).single()
        assertTrue(other.account?.signsOutHere ?: false)
    }

    @Test
    fun oauthExternalNotSignedInIsNotConnected() {
        val row = entry(oauth = listOf(oauth("copilot", flow = "external", loggedIn = false))).single()
        assertEquals(ProviderEntry.Status.NOT_CONNECTED, row.status)
        assertEquals(ProviderEntry.AccountAccess.Flow.EXTERNAL, row.account?.flow)
        assertFalse(row.account?.signedIn ?: true)
    }

    @Test
    fun declaredButUnsetEnvOnlyIsNotConnectedAndNotCounted() {
        val rows = entry(
            env = listOf(
                env("OPENAI_API_KEY", provider = "openai", isSet = false),
                env("ANTHROPIC_API_KEY", provider = "anthropic", isSet = true),
            ),
            onMainProfile = false,
        )
        assertEquals(ProviderEntry.Status.NOT_CONNECTED, rows.single { it.id == "openai" }.status)
        assertEquals(ProviderEntry.Status.CONFIGURED, rows.single { it.id == "anthropic" }.status)
        assertEquals(1, ProviderCatalog.credentialCounts(rows).providers)
    }

    @Test
    fun customEndpointIsFirstWithKeptAddress() {
        val rows = entry(
            env = listOf(env("OPENAI_API_KEY", provider = "openai", isSet = true, label = "Alpha")),
            endpoints = listOf(
                CustomEndpointEntry(
                    id = "local",
                    name = "Zed",
                    baseURL = "https://user:secret@api.example.com:8443/v1/chat?x=1#frag",
                    model = "m1",
                    models = listOf("m1", "m2"),
                    apiMode = "chat_completions",
                    hasAPIKey = true,
                    isCurrent = true,
                ),
            ),
        )
        val first = rows.first()
        assertEquals("endpoint:local", first.id)
        assertEquals(ProviderEntry.Status.CUSTOM_ENDPOINT, first.status)
        assertNull(first.key)
        assertNull(first.account)
        assertEquals("https://api.example.com:8443", first.endpoint?.address)
        assertEquals("local", first.endpoint?.endpointId)
        assertEquals("openai", rows.last().id)
    }

    @Test
    fun builtInsOrderByLowercaseNameThenId() {
        val rows = entry(
            env = listOf(
                env("A_KEY", provider = "zeta", isSet = true, label = "Alpha"),
                env("B_KEY", provider = "alpha", isSet = true, label = "Alpha"),
                env("C_KEY", provider = "beta", isSet = true, label = "beta"),
            ),
        )
        assertEquals(listOf("alpha", "zeta", "beta"), rows.map { it.id })
    }

    @Test
    fun catalogOnlyProviderNamesButDoesNotCreateRow() {
        val rows = entry(
            env = listOf(env("DEEPSEEK_API_KEY", provider = "deepseek", isSet = true)),
            catalog = listOf(
                ProviderInfo(name = "deepseek", models = emptyList(), displayName = "DeepSeek"),
                ProviderInfo(name = "ghost", models = emptyList(), displayName = "Ghost"),
            ),
        )
        assertEquals(1, rows.size)
        assertEquals("deepseek", rows.single().id)
        assertEquals("DeepSeek", rows.single().name)
    }

    @Test
    fun keysInUseSumsSharedOwnAndSaved() {
        val key = ProviderEntry.KeyAccess(
            savedVars = listOf("A_KEY"),
            sharedRows = listOf(poolRow("s1", 1), poolRow("s2", 2)),
            profileRows = listOf(poolRow("o1", 1), poolRow("env:A_KEY", 2, source = "env:A_KEY")),
            onMainProfile = false,
        )
        assertEquals(4, key.keysInUse)
        assertEquals(listOf("o1"), key.ownRows.map { it.id })
    }

    @Test
    fun credentialCountsTotalsProvidersKeysAndSignIns() {
        val rows = entry(
            env = listOf(
                env("OPENAI_API_KEY", provider = "openai", isSet = true),
                env("ANTHROPIC_API_KEY", provider = "anthropic", isSet = true),
            ),
            oauth = listOf(oauth("github", loggedIn = true)),
            poolShared = listOf(ProviderPool("openai", listOf(poolRow("s1", 1)))),
            onMainProfile = false,
        )
        val counts = ProviderCatalog.credentialCounts(rows)
        assertEquals(3, counts.providers)
        assertEquals(3, counts.keys)
        assertEquals(1, counts.signIns)
    }

    @Test
    fun poolRowsFiltersApiKeyAndSortsByIndex() {
        val pools = listOf(
            ProviderPool(
                "openai",
                listOf(
                    poolRow("r3", 3),
                    poolRow("r1", 1, authType = "API_KEY"),
                    poolRow("oauth-row", 2, authType = "oauth"),
                ),
            ),
            ProviderPool("other", listOf(poolRow("x", 1))),
        )
        assertEquals(listOf("r1", "r3"), ProviderCatalog.poolRows(pools, "openai", apiKeyOnly = true).map { it.id })
        assertEquals(listOf("r1", "oauth-row", "r3"), ProviderCatalog.poolRows(pools, "openai").map { it.id })
    }

    @Test
    fun summaryDropsEndpointPathAndPoolIdentifiers() {
        val rows = entry(
            env = listOf(env("OPENAI_API_KEY", provider = "openai", isSet = true)),
            poolShared = listOf(ProviderPool("openai", listOf(poolRow("pool-row-secret-id", 1)))),
            endpoints = listOf(
                CustomEndpointEntry(
                    id = "local",
                    name = "Local",
                    baseURL = "https://user:sk-live-secret@api.example.com:8443/v1/chat?x=1",
                    model = "m1",
                    models = listOf("m1"),
                    apiMode = "chat_completions",
                    hasAPIKey = true,
                    isCurrent = true,
                ),
            ),
        )
        val summary = ProviderCatalog.summary(rows)
        val endpointSummary = summary.single { it.id == "endpoint:local" }
        assertEquals("https://api.example.com:8443", endpointSummary.endpointAddress)
        assertEquals(listOf("OPENAI_API_KEY"), summary.single { it.id == "openai" }.vars)
        val encoded = Json.encodeToString(summary)
        assertFalse(encoded.contains("pool-row-secret-id"))
        assertFalse(encoded.contains("sk-live-secret"))
        assertFalse(encoded.contains("/v1"))
    }

    @Test
    fun summaryRoundTripRebuildsDisplayOnlyEntries() {
        val original = entry(
            env = listOf(env("ANTHROPIC_API_KEY", provider = "anthropic", isSet = true)),
            oauth = listOf(oauth("github", loggedIn = true)),
            endpoints = listOf(
                CustomEndpointEntry(
                    id = "local",
                    name = "Local",
                    baseURL = "https://api.example.com/v1",
                    model = "m1",
                    models = listOf("m1"),
                    apiMode = "chat_completions",
                    hasAPIKey = true,
                    isCurrent = false,
                ),
            ),
            onMainProfile = true,
        )
        val summaries = ProviderCatalog.summary(original)
        val rebuilt = ProviderCatalog.entriesFromSummary(summaries, onMainProfile = true)

        assertEquals(original.map { it.id }, rebuilt.map { it.id })
        assertEquals(original.map { it.name }, rebuilt.map { it.name })
        assertEquals(original.map { it.status }, rebuilt.map { it.status })
        assertEquals(original.map { it.key?.state?.name }, rebuilt.map { it.key?.state?.name })
        assertEquals(
            original.map { it.key?.keysInUse ?: 0 },
            rebuilt.map { it.key?.keysInUse ?: 0 },
        )
        assertEquals(
            original.map { it.key?.borrowedOnly ?: false },
            rebuilt.map { it.key?.borrowedOnly ?: false },
        )

        val anthropic = rebuilt.single { it.id == "anthropic" }
        assertEquals(listOf("ANTHROPIC_API_KEY"), anthropic.key?.savedVars)
        assertTrue(anthropic.key?.sharedRows.orEmpty().isEmpty())
        assertTrue(anthropic.key?.profileRows.orEmpty().isEmpty())
        assertEquals(ProviderEntry.Status.MAIN_PROFILE_ONLY, anthropic.status)
        assertEquals(ProviderEntry.KeyAccess.State.MAIN_PROFILE_ONLY, anthropic.key?.state)
        assertEquals(1, anthropic.key?.keysInUse)

        val github = rebuilt.single { it.id == "github" }
        assertEquals(true, github.account?.signedIn)
        assertEquals(ProviderEntry.AccountAccess.Flow.DEVICE_CODE, github.account?.flow)

        val endpoint = rebuilt.single { it.id == "endpoint:local" }
        assertEquals("local", endpoint.endpoint?.endpointId)
        assertEquals("https://api.example.com", endpoint.endpoint?.address)
        assertEquals("m1", endpoint.endpoint?.model)
        assertTrue(endpoint.endpoint?.hasAPIKey == true)
    }


    @Test
    fun summaryRoundTripKeepsSharedOwnOldCopyAndBorrowedOnly() {
        val original = listOf(
            entry(
                env = listOf(env("ANTHROPIC_API_KEY", provider = "anthropic", isSet = true)),
                poolShared = listOf(ProviderPool("anthropic", listOf(poolRow("s1", 1)))),
                onMainProfile = false,
            ),
            entry(
                env = listOf(env("OPENAI_API_KEY", provider = "openai", isSet = true)),
                poolProfile = listOf(ProviderPool("openai", listOf(poolRow("o1", 1)))),
                onMainProfile = false,
            ),
            entry(
                env = listOf(env("ANTHROPIC_API_KEY", provider = "anthropic")),
                poolProfile = listOf(
                    ProviderPool(
                        "anthropic",
                        listOf(poolRow("old", 1, label = ProviderEntry.SHARED_KEY_LABEL)),
                    ),
                ),
                onMainProfile = false,
            ),
            entry(
                env = listOf(
                    env(
                        "HERMES_API_KEY",
                        provider = "nous",
                        isSet = true,
                        profiles = listOf(
                            EnvProviderProfile(provider = "openrouter", providerLabel = null, url = null, primary = false),
                        ),
                    ),
                ),
            ),
        ).flatten().filter { it.id != "nous" }

        val rebuilt = ProviderCatalog.entriesFromSummary(ProviderCatalog.summary(original), onMainProfile = false)

        assertEquals(
            listOf(
                ProviderEntry.Status.SHARED_KEY,
                ProviderEntry.Status.OWN_KEY,
                ProviderEntry.Status.OLD_COPY,
                ProviderEntry.Status.CONFIGURED,
            ),
            rebuilt.map { it.status },
        )
        assertEquals(
            listOf(
                ProviderEntry.KeyAccess.State.SHARED,
                ProviderEntry.KeyAccess.State.OWN,
                ProviderEntry.KeyAccess.State.OLD_COPY,
                ProviderEntry.KeyAccess.State.NONE,
            ),
            rebuilt.map { it.key?.state },
        )
        assertEquals(listOf(2, 2, 1, 0), rebuilt.map { it.key?.keysInUse })
        assertEquals(listOf(false, false, false, true), rebuilt.map { it.key?.borrowedOnly })
        assertTrue(rebuilt.all { it.key?.sharedRows.orEmpty().isEmpty() && it.key?.profileRows.orEmpty().isEmpty() })
    }

    @Test
    fun unknownStatusInSummaryFallsBackToNotConnected() {
        val rebuilt = ProviderCatalog.entriesFromSummary(
            listOf(ProviderCatalog.ProviderSummary(id = "x", name = "X", status = "BOGUS")),
            onMainProfile = true,
        )
        assertEquals(ProviderEntry.Status.NOT_CONNECTED, rebuilt.single().status)
        assertNull(rebuilt.single().key)
        assertNull(rebuilt.single().account)
        assertNull(rebuilt.single().endpoint)
    }
}
