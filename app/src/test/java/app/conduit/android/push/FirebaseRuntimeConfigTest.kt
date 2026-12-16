package app.conduit.android.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-device runtime Firebase configuration: the google-services.json
 * parser, validation, the stored-JSON round trip the encrypted push store
 * uses, and the availability rule. Every value here is synthetic — no
 * real Firebase project's values appear in tests.
 */
class FirebaseRuntimeConfigTest {

    private val packageName = "app.conduit.android"

    private val fakeConfig = FirebaseRuntimeConfig(
        apiKey = "fake-api-key-for-tests",
        projectId = "fake-project-12345",
        gcmSenderId = "123456789012",
        applicationId = "1:123456789012:android:fakeapp0123456789",
        storageBucket = "fake-project-12345.appspot.com",
    )

    private fun clientJson(packageName: String, appId: String, apiKey: String): String =
        """
        {
          "client_info": {
            "mobilesdk_app_id": "$appId",
            "android_client_info": { "package_name": "$packageName" }
          },
          "api_key": [ { "current_key": "$apiKey" } ]
        }
        """.trimIndent()

    private fun googleServicesJson(
        clients: List<String>,
        projectInfo: String = """
          {
            "project_number": "123456789012",
            "project_id": "fake-project-12345",
            "storage_bucket": "fake-project-12345.appspot.com"
          }
        """.trimIndent(),
    ): String =
        """{ "project_info": $projectInfo, "client": [${clients.joinToString(", ")}] }"""

    private fun parseSuccess(json: String): FirebaseRuntimeConfig {
        val result = FirebaseRuntimeConfigParser.parse(json, packageName)
        assertTrue("expected success but was $result", result is FirebaseRuntimeConfigParseResult.Success)
        return (result as FirebaseRuntimeConfigParseResult.Success).config
    }

    private fun parseFailureReason(json: String): FirebaseRuntimeConfigParseResult.FailureReason {
        val result = FirebaseRuntimeConfigParser.parse(json, packageName)
        assertTrue("expected failure but was $result", result is FirebaseRuntimeConfigParseResult.Failure)
        return (result as FirebaseRuntimeConfigParseResult.Failure).reason
    }

    @Test
    fun `parses a valid google-services json for this package`() {
        val json = googleServicesJson(
            listOf(clientJson(packageName, fakeConfig.applicationId, fakeConfig.apiKey)),
        )

        assertEquals(fakeConfig, parseSuccess(json))
    }

    @Test
    fun `parses json with a leading byte order mark`() {
        val json = googleServicesJson(
            listOf(clientJson(packageName, fakeConfig.applicationId, fakeConfig.apiKey)),
        )

        assertEquals(fakeConfig, parseSuccess("\uFEFF$json"))
    }

    @Test
    fun `parses json with whitespace before a byte order mark`() {
        val json = googleServicesJson(
            listOf(clientJson(packageName, fakeConfig.applicationId, fakeConfig.apiKey)),
        )

        assertEquals(fakeConfig, parseSuccess("  \n\uFEFF$json"))
    }

    @Test
    fun `a byte order mark alone is malformed json`() {
        val result = FirebaseRuntimeConfigParser.parse("  \n\uFEFF ", packageName)

        assertEquals(
            FirebaseRuntimeConfigParseResult.Failure(
                FirebaseRuntimeConfigParseResult.FailureReason.MALFORMED_JSON,
            ),
            result,
        )
    }

    @Test
    fun `parses without a storage bucket`() {
        val json = googleServicesJson(
            clients = listOf(clientJson(packageName, fakeConfig.applicationId, fakeConfig.apiKey)),
            projectInfo = """
              { "project_number": "123456789012", "project_id": "fake-project-12345" }
            """.trimIndent(),
        )

        assertEquals(fakeConfig.copy(storageBucket = null), parseSuccess(json))
    }

    @Test
    fun `chooses the matching client among several`() {
        val json = googleServicesJson(
            listOf(
                clientJson("com.example.other", "1:123456789012:android:otherapp012345678", "other-fake-key"),
                clientJson(packageName, fakeConfig.applicationId, fakeConfig.apiKey),
                clientJson("com.example.third", "1:123456789012:android:thirdapp01234567", "third-fake-key"),
            ),
        )

        assertEquals(fakeConfig, parseSuccess(json))
    }

    @Test
    fun `rejects a file whose clients are all for other packages`() {
        val json = googleServicesJson(
            listOf(clientJson("com.example.other", "1:123456789012:android:otherapp012345678", "other-fake-key")),
        )

        assertEquals(
            FirebaseRuntimeConfigParseResult.FailureReason.NO_MATCHING_CLIENT,
            parseFailureReason(json),
        )
    }

    @Test
    fun `rejects malformed json`() {
        assertEquals(
            FirebaseRuntimeConfigParseResult.FailureReason.MALFORMED_JSON,
            parseFailureReason("{ this is not json"),
        )
        assertEquals(
            FirebaseRuntimeConfigParseResult.FailureReason.MALFORMED_JSON,
            parseFailureReason("[1, 2, 3]"),
        )
        assertEquals(
            FirebaseRuntimeConfigParseResult.FailureReason.MALFORMED_JSON,
            parseFailureReason(""),
        )
    }

    @Test
    fun `rejects a matching client that is missing its api key`() {
        val client = """
          {
            "client_info": {
              "mobilesdk_app_id": "${fakeConfig.applicationId}",
              "android_client_info": { "package_name": "$packageName" }
            }
          }
        """.trimIndent()
        val json = googleServicesJson(listOf(client))

        assertEquals(
            FirebaseRuntimeConfigParseResult.FailureReason.MISSING_FIELD,
            parseFailureReason(json),
        )
    }

    @Test
    fun `rejects a file missing the project number`() {
        val json = googleServicesJson(
            clients = listOf(clientJson(packageName, fakeConfig.applicationId, fakeConfig.apiKey)),
            projectInfo = """{ "project_id": "fake-project-12345" }""",
        )

        assertEquals(
            FirebaseRuntimeConfigParseResult.FailureReason.MISSING_FIELD,
            parseFailureReason(json),
        )
    }

    @Test
    fun `validation requires every required field without whitespace`() {
        assertTrue(fakeConfig.isValid())
        assertTrue(fakeConfig.copy(storageBucket = null).isValid())
        assertFalse(fakeConfig.copy(apiKey = " ").isValid())
        assertFalse(fakeConfig.copy(projectId = "").isValid())
        assertFalse(fakeConfig.copy(gcmSenderId = "123 456").isValid())
        assertFalse(fakeConfig.copy(applicationId = "").isValid())
        assertFalse(fakeConfig.copy(storageBucket = "has space").isValid())
    }

    @Test
    fun `normalization trims fields and drops an empty bucket`() {
        val padded = fakeConfig.copy(
            apiKey = "  ${fakeConfig.apiKey} ",
            storageBucket = "  ",
        )

        assertEquals(
            fakeConfig.copy(storageBucket = null),
            padded.normalized(),
        )
    }

    @Test
    fun `stored json round-trips through the serializer the encrypted store uses`() {
        val stored = firebaseRuntimeConfigToJson(fakeConfig).toString()
        val restored = firebaseRuntimeConfigFromJson(Json.parseToJsonElement(stored) as? JsonObject)

        assertEquals(fakeConfig, restored)
        assertEquals(
            fakeConfig.copy(storageBucket = null),
            firebaseRuntimeConfigFromJson(
                firebaseRuntimeConfigToJson(fakeConfig.copy(storageBucket = null)),
            ),
        )
    }

    @Test
    fun `stored json missing a required field reads as no config`() {
        val stored = firebaseRuntimeConfigToJson(fakeConfig).toMutableMap().apply {
            remove("project_id")
        }

        assertNull(firebaseRuntimeConfigFromJson(JsonObject(stored)))
        assertNull(firebaseRuntimeConfigFromJson(null))
    }

    @Test
    fun `the in-memory store round-trips and clears a runtime config`() {
        val store = InMemoryPushStore()
        assertNull(store.firebaseRuntimeConfig)

        store.firebaseRuntimeConfig = fakeConfig
        assertEquals(fakeConfig, store.firebaseRuntimeConfig)

        store.firebaseRuntimeConfig = null
        assertNull(store.firebaseRuntimeConfig)
    }

    @Test
    fun `availability follows the stored config when there is no baked-in app`() {
        val store = InMemoryPushStore()

        // No baked-in default app (the public build): stored decides.
        assertFalse(FirebaseRuntime.isAvailable(bakedDefaultPresent = false, store.firebaseRuntimeConfig))

        store.firebaseRuntimeConfig = fakeConfig
        assertTrue(FirebaseRuntime.isAvailable(bakedDefaultPresent = false, store.firebaseRuntimeConfig))

        // Clearing flips availability back at once, in this same process.
        store.firebaseRuntimeConfig = null
        assertFalse(FirebaseRuntime.isAvailable(bakedDefaultPresent = false, store.firebaseRuntimeConfig))
    }

    @Test
    fun `a baked-in default app stays available with no stored config`() {
        assertTrue(FirebaseRuntime.isAvailable(bakedDefaultPresent = true, storedConfig = null))
        assertTrue(FirebaseRuntime.isAvailable(bakedDefaultPresent = true, storedConfig = fakeConfig))
    }

    @Test
    fun `effectiveConfig prefers valid stored config over baked and falls back on clear`() {
        val bakedConfig = FirebaseRuntimeConfig(
            apiKey = "fake-baked-api-key",
            projectId = "fake-baked-project",
            gcmSenderId = "111111111111",
            applicationId = "1:111111111111:android:fakebaked012345",
        )
        assertNull(FirebaseRuntime.effectiveConfig(bakedConfig = null, storedConfig = null))
        assertEquals(
            bakedConfig,
            FirebaseRuntime.effectiveConfig(bakedConfig = bakedConfig, storedConfig = null),
        )
        assertEquals(
            fakeConfig,
            FirebaseRuntime.effectiveConfig(bakedConfig = bakedConfig, storedConfig = fakeConfig),
        )
        val blankStored = FirebaseRuntimeConfig("", "", "", "")
        assertEquals(
            bakedConfig,
            FirebaseRuntime.effectiveConfig(bakedConfig = bakedConfig, storedConfig = blankStored),
        )
    }
}
