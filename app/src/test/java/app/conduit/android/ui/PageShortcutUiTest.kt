package app.conduit.android.ui

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.OpenPage
import app.conduit.android.data.PageStorage
import app.conduit.android.data.PagesApi
import app.conduit.android.launch.PageLink
import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.core.content.pm.ShortcutManagerCompat

/** A Live Page opened from its home-screen shortcut, and the Add to home screen item its More menu keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class PageShortcutUiTest {
    @get:Rule val composeRule = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val dashboard = "5e3e8b6c-2a1f-4a36-9c0a-8a52f1b1d5c2"
    private val link = PageLink.create("habit-1a2b3c", dashboard, "ada")!!
    private val api = PagesApi(DashboardHttp("https://example.invalid", AuthMode.Token("t"), OkHttpClient()), "ada") { emptyList() }
    private val page = OpenPage("Habit tracker", "<h1>Hi</h1>", PageStorage(api, "habit-1a2b3c"))

    @Before fun allowPinning() {
        val manager = context.getSystemService(android.content.pm.ShortcutManager::class.java)
        org.robolectric.Shadows.shadowOf(manager).setIsRequestPinShortcutSupported(true)
    }

    private fun waitFor(text: String) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun `no connection says so, and Try Again opens the page`() {
        var loads = 0
        composeRule.setContent {
            PageShortcut(
                link = link,
                load = {
                    loads++
                    if (loads == 1) {
                        PageShortcutLoad.Failed(
                            "Couldn't reach this page's dashboard. Check this device's network connection, then try again.",
                            canRetry = true,
                        )
                    } else PageShortcutLoad.Ready(api, page)
                },
                onClose = {},
            )
        }
        waitFor("Couldn't reach this page's dashboard")
        composeRule.onNodeWithText("Try Again").assertIsDisplayed().performClick()
        waitFor("Habit tracker")
        assertEquals(2, loads)
        composeRule.onAllNodesWithText("Couldn't reach this page's dashboard").assertCountEquals(0)
    }

    @Test fun `nothing of the page is drawn while it loads`() {
        val gate = CompletableDeferred<PageShortcutLoad>()
        composeRule.setContent { PageShortcut(link, load = { gate.await() }, onClose = {}) }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Habit tracker").assertCountEquals(0)
        composeRule.onNodeWithText("Done").assertIsDisplayed()
        gate.complete(PageShortcutLoad.Ready(api, page))
        waitFor("Habit tracker")
        composeRule.onNodeWithText("Done").assertIsDisplayed()
    }

    @Test fun `a page gone from the host says so, offers no retry, and Done closes it`() {
        var closed = false
        composeRule.setContent {
            PageShortcut(link, load = { PageShortcutLoad.Failed("Page no longer on the host", canRetry = false) }, onClose = { closed = true })
        }
        waitFor("Page no longer on the host")
        composeRule.onAllNodesWithText("Try Again").assertCountEquals(0)
        composeRule.onAllNodesWithText("Habit tracker").assertCountEquals(0)
        composeRule.onNodeWithText("Done").performClick()
        assertTrue(closed)
    }

    @Test fun `a page whose dashboard moved on closes itself without drawing anything`() {
        // The caller (AppNav) drops the shortcut when it closes, as it does for Done.
        val closed = mutableStateOf(false)
        composeRule.setContent {
            if (!closed.value) {
                PageShortcut(link, load = { PageShortcutLoad.Stale }, onClose = { closed.value = true })
            }
        }
        composeRule.waitUntil(5_000) { closed.value }
        composeRule.waitForIdle()
        assertTrue(closed.value)
        composeRule.onAllNodesWithText("Habit tracker").assertCountEquals(0)
        composeRule.onAllNodesWithText("Done").assertCountEquals(0)
    }

    @Test fun `Add to home screen pins the shortcut's own page`() {
        var closed = false
        composeRule.setContent {
            PageShortcut(link, load = { PageShortcutLoad.Ready(api, page) }, onClose = { closed = true })
        }
        waitFor("Habit tracker")
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Add to home screen").performClick()
        composeRule.waitForIdle()
        val pinned = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
        assertEquals(1, pinned.size)
        assertEquals("live-page:$dashboard:ada:habit-1a2b3c", pinned.single().id)
        assertEquals("Habit tracker", pinned.single().shortLabel.toString())
        assertEquals(link.url, pinned.single().intent.dataString)
        assertFalse(closed)
    }
}
