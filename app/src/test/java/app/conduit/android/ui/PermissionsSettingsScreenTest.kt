package app.conduit.android.ui

import android.Manifest
import android.app.Application
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import app.conduit.android.data.PermissionAccessScreen
import app.conduit.android.data.PermissionCatalog
import app.conduit.android.data.PermissionGroup
import app.conduit.android.data.PermissionPrompt
import app.conduit.android.data.PermissionRow
import app.conduit.android.data.PermissionRule
import app.conduit.android.data.PermissionSnapshot
import app.conduit.android.data.PermissionState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class PermissionsSettingsScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private class FakeProbe(private val snapshot: PermissionSnapshot) : PermissionProbe {
        override suspend fun snapshot() = snapshot
    }

    @Test
    fun `rows show granted and refused things in plain words and open their own screen`() {
        val probe = FakeProbe(
            PermissionSnapshot(
                granted = setOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION),
                access = mapOf(PermissionAccessScreen.OVERLAY to true),
                healthAllowed = true,
            ),
        )
        compose.setContent { ConduitTheme { PermissionsSettingsScreen(onBack = {}, onOpenHealth = {}, probe = probe) } }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Allow Microphone").fetchSemanticsNodes().isNotEmpty() }

        // A granted row has nothing to press; a refused one asks Android for its own permissions.
        compose.onAllNodesWithContentDescription("Allow Camera").assertCountEquals(0)
        compose.onNodeWithContentDescription("Allow Microphone").assertExists()
        // Location is allowed while using; all the time is not, so that row opens phone settings.
        compose.onNodeWithText("Only while the app is open").assertExists()
        compose.onNodeWithContentDescription("Open phone settings for Location all the time").assertExists()

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Show over other apps"))
        compose.onNodeWithText("Show over other apps").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Open phone settings for Show over other apps").assertCountEquals(0)
        compose.onNodeWithContentDescription("Open phone settings for Calls from Hermes").assertExists()
    }

    @Test
    fun `an allowed row has no button and a refused one asks Android`() {
        var asked: List<String>? = null
        compose.setContent {
            ConduitTheme {
                Column {
                    PermissionRowItem(
                        row = PermissionCatalog.rows(35).first { it.id == PermissionCatalog.CAMERA },
                        state = PermissionState.NOT_ALLOWED,
                        prompt = PermissionPrompt.Ask(listOf(Manifest.permission.CAMERA)),
                        onAsk = { asked = it },
                        onOpenAccess = {},
                        onOpenHealth = {},
                    )
                    PermissionRowItem(
                        row = PermissionCatalog.rows(35).first { it.id == PermissionCatalog.MICROPHONE },
                        state = PermissionState.ALLOWED,
                        prompt = null,
                        onAsk = {},
                        onOpenAccess = {},
                        onOpenHealth = {},
                    )
                }
            }
        }
        compose.onAllNodesWithText("Allow").assertCountEquals(1)
        compose.onNodeWithContentDescription("Allow Camera").performClick()
        assertEquals(listOf(Manifest.permission.CAMERA), asked)
        compose.onAllNodesWithText("Open phone settings").assertCountEquals(0)
    }

    @Test
    fun `a refusal Android will not repeat says so and opens this app's settings`() {
        var opened: PermissionAccessScreen? = null
        compose.setContent {
            ConduitTheme {
                PermissionRowItem(
                    row = PermissionCatalog.rows(35).first { it.id == PermissionCatalog.MICROPHONE },
                    state = PermissionState.WONT_ASK,
                    prompt = PermissionPrompt.Open(PermissionAccessScreen.APP_SETTINGS),
                    onAsk = {},
                    onOpenAccess = { opened = it },
                    onOpenHealth = {},
                )
            }
        }
        compose.onNodeWithText("Not allowed").assertIsDisplayed()
        compose.onNodeWithText("Android won't ask again. Turn it on in this phone's settings.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Open phone settings for Microphone").performClick()
        assertEquals(PermissionAccessScreen.APP_SETTINGS, opened)
    }

    @Test
    fun `special access rows show their state and open phone settings`() {
        var opened: PermissionAccessScreen? = null
        var healthOpened = false
        compose.setContent {
            ConduitTheme {
                Column {
                    PermissionRowItem(
                        row = PermissionCatalog.rows(35).first { it.id == PermissionCatalog.CALLS },
                        state = PermissionState.NOT_ALLOWED,
                        prompt = PermissionPrompt.Open(PermissionAccessScreen.FULL_SCREEN_INTENT),
                        onAsk = {},
                        onOpenAccess = { opened = it },
                        onOpenHealth = {},
                    )
                    PermissionRowItem(
                        row = PermissionCatalog.rows(35).first { it.id == PermissionCatalog.OVERLAY },
                        state = PermissionState.ALLOWED,
                        prompt = null,
                        onAsk = {},
                        onOpenAccess = {},
                        onOpenHealth = {},
                    )
                    PermissionRowItem(
                        row = PermissionCatalog.rows(35).first { it.id == PermissionCatalog.HEALTH },
                        state = PermissionState.ALLOWED,
                        prompt = PermissionPrompt.Health,
                        onAsk = {},
                        onOpenAccess = {},
                        onOpenHealth = { healthOpened = true },
                    )
                }
            }
        }
        compose.onAllNodesWithText("Allowed").assertCountEquals(2)
        compose.onAllNodesWithText("Not allowed").assertCountEquals(1)
        compose.onAllNodesWithText("Open phone settings").assertCountEquals(1)
        compose.onNodeWithContentDescription("Open phone settings for Calls from Hermes").performClick()
        assertEquals(PermissionAccessScreen.FULL_SCREEN_INTENT, opened)

        compose.onNodeWithContentDescription("Open Health settings for Health data").performClick()
        assertTrue(healthOpened)
    }

    @Test
    fun `a permission only a computer can grant shows its command and says it cannot be checked`() {
        val command = "adb shell appops set app.conduit.android GET_USAGE_STATS allow"
        compose.setContent {
            ConduitTheme {
                PermissionRowItem(
                    row = PermissionRow(
                        "usage", PermissionGroup.COMPUTER, "Usage access", "Let Hermes see which apps you use.",
                        PermissionRule.FromComputer(listOf(command), checkCommand = "adb shell appops get app.conduit.android GET_USAGE_STATS"),
                    ),
                    state = PermissionState.NOT_CHECKABLE,
                    prompt = null,
                    onAsk = {},
                    onOpenAccess = {},
                    onOpenHealth = {},
                )
            }
        }
        compose.onNodeWithText("Can't be checked on this phone").assertIsDisplayed()
        compose.onNodeWithText("Usage access").assertIsDisplayed()
        compose.onNodeWithText(command).assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Copy Command").assertCountEquals(2)
        compose.onAllNodesWithText("Allow").assertCountEquals(0)
        compose.onAllNodesWithText("Open phone settings").assertCountEquals(0)
    }

    @Test
    fun `each kind of access opens the screen in android's settings that switches it`() {
        val context = RuntimeEnvironment.getApplication()
        val pkg = context.packageName
        val expected = mapOf(
            PermissionAccessScreen.APP_SETTINGS to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            PermissionAccessScreen.OVERLAY to Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            PermissionAccessScreen.EXACT_ALARMS to Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            PermissionAccessScreen.FULL_SCREEN_INTENT to Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
            PermissionAccessScreen.UNKNOWN_APP_SOURCES to Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            PermissionAccessScreen.NOTIFICATION_ACCESS to Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            PermissionAccessScreen.DND_ACCESS to Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
            PermissionAccessScreen.BATTERY to Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
        )
        for ((screen, action) in expected) {
            val intent = permissionAccessIntent(context, screen)
            assertEquals(screen.name, action, intent.action)
            if (screen == PermissionAccessScreen.APP_SETTINGS || screen == PermissionAccessScreen.OVERLAY ||
                screen == PermissionAccessScreen.EXACT_ALARMS || screen == PermissionAccessScreen.FULL_SCREEN_INTENT ||
                screen == PermissionAccessScreen.UNKNOWN_APP_SOURCES
            ) {
                assertEquals(screen.name, "package:$pkg", intent.dataString)
            }
        }
        val notifications = permissionAccessIntent(context, PermissionAccessScreen.APP_NOTIFICATIONS)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, notifications.action)
        assertEquals(pkg, notifications.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    @Config(sdk = [33])
    fun `full screen calls open app details before android 14`() {
        val intent = permissionAccessIntent(RuntimeEnvironment.getApplication(), PermissionAccessScreen.FULL_SCREEN_INTENT)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
    }

    @Test
    @Config(sdk = [28])
    fun `alarms and calls open app details where android has no screen for them`() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, permissionAccessIntent(context, PermissionAccessScreen.EXACT_ALARMS).action)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, permissionAccessIntent(context, PermissionAccessScreen.FULL_SCREEN_INTENT).action)
    }

    @Test
    fun `the probe reads granted permissions and remembers refusals Android will not ask again`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val probe = AndroidPermissionProbe(compose.activity)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val before = probe.snapshot()
        assertTrue(Manifest.permission.CAMERA in before.granted)
        assertFalse(Manifest.permission.RECORD_AUDIO in before.granted)
        assertFalse(Manifest.permission.RECORD_AUDIO in before.wontAsk)

        probe.rememberAsked(listOf(Manifest.permission.RECORD_AUDIO))
        assertTrue(Manifest.permission.RECORD_AUDIO in probe.snapshot().wontAsk)

        // Granted later, a remembered refusal is dropped and does not outlive the grant.
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val after = probe.snapshot()
        assertTrue(Manifest.permission.RECORD_AUDIO in after.granted)
        assertFalse(Manifest.permission.RECORD_AUDIO in after.wontAsk)
    }
}
