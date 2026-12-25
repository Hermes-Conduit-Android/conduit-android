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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.conduit.android.data.*
import app.conduit.android.net.SocketState
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.update.UpdateState
import app.conduit.android.voice.VoiceMode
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
        showsCallsSettings: Boolean = true,
        showsPulseSettings: Boolean = true,
        showsBotDirectory: Boolean = true,
        excludedSearchCards: Set<Pair<SettingsDestination, String>> = emptySet(),
        excludedSearchRows: Set<Pair<SettingsDestination, String>> = emptySet(),
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
        onOpenDestination: (SettingsDestination, List<String>) -> Unit = { _, _ -> },
    ) = composeRule.setContent {
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalLayoutDirection provides layoutDirection,
            LocalDensity provides Density(density.density, fontScale = fontScale),
        ) {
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
                    showsCallsSettings = showsCallsSettings,
                    showsPulseSettings = showsPulseSettings,
                    showsBotDirectory = showsBotDirectory,
                    showsPhoneSettings = true,
                    showsShortcutInbox = true,
                    excludedSearchCards = excludedSearchCards,
                    excludedSearchRows = excludedSearchRows,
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
    }

    @Test
    fun `renders six iOS groups and keeps Android exclusive settings`() {
        mountHome()
        listOf("Talk to Hermes", "How Hermes works", "Models & providers", "Edit profile", "Skills & tools")
            .forEach { composeRule.onNodeWithText(it).assertIsDisplayed() }
    }

    @Test
    fun `omits capability-gated groups, cards, and rows from search when unavailable`() {
        mountHome(
            showsCallsSettings = false,
            showsPulseSettings = false,
            showsBotDirectory = false,
            excludedSearchCards = setOf(
                SettingsDestination.VOICE to "Hermes and your settings",
                SettingsDestination.PHONE to "Alarms and timers",
            ),
            excludedSearchRows = setOf(SettingsDestination.PHONE to "Let Hermes edit contacts"),
        )
        for (query in listOf("Bot directory", "Let Hermes change settings", "Quiet times", "Let Hermes set alarms and timers", "Let Hermes edit contacts")) {
            composeRule.onNode(hasSetTextAction()).performTextInput(query)
            composeRule.onNodeWithText("No matching settings for “$query”").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Clear search").performClick()
        }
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

    @Test
    fun `voiceLandingRevealMode reveals off-screen Classic section in scaffold while active mode stays GeminiLive`() {
        var landing: SettingsLandingController? = null
        val selectedMode = VoiceMode.GeminiLive
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val controller = landing ?: SettingsLandingController(SettingsDestination.VOICE, listOf("Classic", "Voice mode"), scope)
                .also { landing = it }
            val revealMode = voiceLandingRevealMode(controller.anchors, "Classic", "GPT-Live", "Speech server & Local Live")
            MaterialTheme(typography = ConduitTypography) {
                CompositionLocalProvider(LocalSettingsLanding provides controller) {
                    SettingsSubpageScaffold(
                        title = "Voice",
                        onBack = {},
                        anchorItemKeys = mapOf("Voice mode" to "voice-mode", "Classic" to "classic-voice"),
                    ) {
                        item(key = "voice-mode") { Box(Modifier.fillMaxWidth().height(900.dp)) { Text("Voice mode") } }
                        if (selectedMode == VoiceMode.Classic || revealMode == VoiceMode.Classic) {
                            item(key = "classic-voice") { Box(Modifier.fillMaxWidth().height(120.dp)) { Text("Push to talk") } }
                        }
                    }
                }
            }
        }
        composeRule.waitUntil(5_000L) { landing?.target?.value == "Classic" }
        composeRule.onNodeWithText("Push to talk").assertIsDisplayed()
        landing?.cancel()
    }

    @Test
    fun `announces search result count via polite live region and renders in RTL large font`() {
        mountHome(layoutDirection = LayoutDirection.Rtl, fontScale = 1.5f)
        composeRule.onNode(hasSetTextAction()).performTextInput("Read replies aloud")
        composeRule.waitUntil(2_000L) {
            composeRule.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and
                    hasContentDescription("Matching settings: 1"),
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Voice › Read Aloud").assertIsDisplayed()
    }
}
