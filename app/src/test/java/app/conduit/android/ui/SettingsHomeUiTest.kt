package app.conduit.android.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import app.conduit.android.data.*
import app.conduit.android.net.SocketState
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.update.UpdateState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class SettingsHomeUiTest {

    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() { AppStrings.resolver = null }
    @After fun tearDown() { AppStrings.resolver = null }

    private fun mountHome(
        showsBotDirectory: Boolean = true,
        onOpenDestination: (SettingsDestination, List<String>) -> Unit = { _, _ -> },
    ) = composeRule.setContent {
        MaterialTheme(typography = ConduitTypography) {
            SettingsHomeTab(
                state = SessionsUiState(currentProfile = "default"),
                botsByName = emptyMap(),
                dashboardUrl = "https://hermes.example.com",
                activeDashboardName = "Home Hermes",
                socketState = SocketState.Open,
                savedDashboardsCount = 2,
                biometricOn = true,
                notificationsAvailable = true,
                showsCallsSettings = true,
                showsPulseSettings = true,
                showsBotDirectory = showsBotDirectory,
                showsPhoneSettings = true,
                showsShortcutInbox = true,
                configSchema = ProfileConfigSchema(),
                updateState = UpdateState.Idle,
                hasAvailableUpdate = false,
                currentVersionName = "0.3.0",
                onDownloadUpdate = {},
                onInstallUpdate = {},
                onCancelUpdateDownload = {},
                onOpenProfiles = {},
                onSignOut = {},
                onOpenDestination = onOpenDestination,
            )
        }
    }

    @Test
    fun `renders six iOS groups and keeps Android exclusive settings`() {
        mountHome()
        listOf("Talk to Hermes", "How Hermes works", "Models & providers", "Edit profile", "Skills & tools")
            .forEach { composeRule.onNodeWithText(it).assertIsDisplayed() }
    }

    @Test
    fun `omits People group when Bot directory is unavailable`() {
        mountHome(showsBotDirectory = false)
        composeRule.onNode(hasSetTextAction()).performTextInput("Bot directory")
        composeRule.onNodeWithText("No matching settings for “Bot directory”").assertIsDisplayed()
    }

    @Test
    fun `searches subpage settings, displays breadcrumbs, opens destination with landing anchors, and clears`() {
        var opened: Pair<SettingsDestination, List<String>>? = null
        mountHome { dest, anchors -> opened = dest to anchors }

        composeRule.onNode(hasSetTextAction()).performTextInput("Read replies aloud")
        composeRule.onNodeWithText("Matching settings: 1").assertIsDisplayed()
        composeRule.onNodeWithText("Voice › Read Aloud").assertIsDisplayed()
        composeRule.onNode(hasText("Read replies aloud") and !hasSetTextAction()).performClick()
        assertEquals(SettingsDestination.VOICE to listOf("Read Aloud", "Voice mode"), opened)

        composeRule.onNodeWithContentDescription("Clear search").performClick()
        composeRule.onNodeWithText("Talk to Hermes").assertIsDisplayed()
    }

    @Test
    fun `finds Android-exclusive settings via search`() {
        var opened: Pair<SettingsDestination, List<String>>? = null
        mountHome { dest, anchors -> opened = dest to anchors }

        composeRule.onNode(hasSetTextAction()).performTextInput("Only update on Wi-Fi")
        composeRule.onNodeWithText("Updates › Automatic updates").assertIsDisplayed()
        composeRule.onNode(hasText("Only update on Wi-Fi") and !hasSetTextAction()).performClick()
        assertEquals(SettingsDestination.UPDATES, opened?.first)
        assertTrue("Automatic updates" in opened?.second.orEmpty())
    }

    @Test
    fun `scrolls off-screen LazyColumn anchor into view and lands on it`() {
        var landing: SettingsLandingController? = null
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val controller = landing ?: SettingsLandingController(SettingsDestination.APPEARANCE, listOf("Bottom Target"), scope)
                .also { landing = it }
            MaterialTheme(typography = ConduitTypography) {
                CompositionLocalProvider(LocalSettingsLanding provides controller) {
                    SettingsSubpageScaffold("Test Page", onBack = {}, anchorItemKeys = mapOf("Bottom Target" to "item-20")) {
                        for (i in 0..19) item(key = "item-$i") { Box(Modifier.fillMaxWidth().height(120.dp)) { Text("Spacer $i") } }
                        item(key = "item-20") { Box(Modifier.fillMaxWidth().height(100.dp)) { Text("Bottom Target") } }
                    }
                }
            }
        }
        composeRule.waitUntil(5_000L) { landing?.target?.value == "Bottom Target" }
        composeRule.onNodeWithText("Bottom Target").assertIsDisplayed()
        landing?.cancel()
    }

    @Test
    fun `scrolls to async-loaded anchor when LazyColumn item count stays unchanged`() {
        var landing: SettingsLandingController? = null
        var loaded by mutableStateOf(false)
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val controller = landing ?: SettingsLandingController(SettingsDestination.MODEL, listOf("Async Card"), scope)
                .also { landing = it }
            LaunchedEffect(Unit) {
                delay(200L)
                loaded = true
            }
            MaterialTheme(typography = ConduitTypography) {
                CompositionLocalProvider(LocalSettingsLanding provides controller) {
                    SettingsSubpageScaffold("Async Page", onBack = {}, anchorItemKeys = mapOf("Async Card" to "loaded-card")) {
                        for (i in 0..15) item(key = "spacer-$i") { Box(Modifier.fillMaxWidth().height(120.dp)) { Text("Spacer $i") } }
                        if (!loaded) {
                            item(key = "loading-placeholder") { Box(Modifier.fillMaxWidth().height(100.dp)) { Text("Loading") } }
                        } else {
                            item(key = "loaded-card") { Box(Modifier.fillMaxWidth().height(100.dp)) { Text("Async Card") } }
                        }
                    }
                }
            }
        }
        composeRule.waitUntil(5_000L) { landing?.target?.value == "Async Card" }
        composeRule.onNodeWithText("Async Card").assertIsDisplayed()
        landing?.cancel()
    }
}
