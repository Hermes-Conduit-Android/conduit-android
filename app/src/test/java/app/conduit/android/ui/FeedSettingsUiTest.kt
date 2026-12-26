package app.conduit.android.ui

import app.conduit.android.data.FeedDot
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.FakeFeedsHost
import app.conduit.android.data.FeedDots
import app.conduit.android.data.FeedIcons
import app.conduit.android.data.FeedIcon
import app.conduit.android.data.FeedListener
import app.conduit.android.data.FeedPush
import app.conduit.android.data.FeedSource
import app.conduit.android.data.FeedsApi
import app.conduit.android.data.FeedsStore
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Making, changing and removing feeds, and the host's listener, over an in-memory host. On Robolectric's
 * small default screen: at w400dp any Material dialog with a text field never goes idle there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FeedSettingsUiTest {
    @get:Rule val compose = createComposeRule()

    private val host = FakeFeedsHost()
    private val scope = MainScope()
    private var sources = listOf(FeedSource("default"))
    private val store = FeedsStore(
        scope = scope,
        dashboardId = { "home" },
        bind = { host },
        isSupported = { true },
        sources = { sources },
        isForeground = { true },
    )
    private val changes = FeedChangesViewModel(store, "home")
    private val made = mutableListOf<String>()
    private var deleted = false

    @After fun tearDown() = scope.cancel()

    private fun settings(profile: String = "default", id: String = FakeFeedsHost.feedId(1)) {
        compose.setContent {
            MaterialTheme {
                FeedSettingsScreen(store, changes, "home", profile, id, "https://hermes.example:9119", { deleted = true }, {})
            }
        }
        compose.waitForIdle()
    }

    private fun create() {
        compose.setContent {
            MaterialTheme { FeedCreateScreen(store, changes, { profile, feed -> made += "$profile ${feed.name} ${feed.push}" }, {}) }
        }
        // Not runBlocking: the store works on the main thread, which is this one.
        scope.launch { store.refresh() }
        compose.waitForIdle()
    }

    /** The settings are longer than the screen, and only what's near it is composed. */
    private fun reveal(text: String) {
        if (compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty()) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true))
        }
    }

    private fun tap(text: String) {
        reveal(text)
        val node = compose.onAllNodesWithText(text).onLast()
        // Nothing in a dialog or menu scrolls.
        runCatching { node.performScrollTo() }
        node.performClick()
        compose.waitForIdle()
    }

    private fun clip() = ApplicationProvider.getApplicationContext<Application>()
        .getSystemService(ClipboardManager::class.java).primaryClip

    private fun changes(method: String) = host.calls.filter { it.method == method }.map { it.body.toString() }

    @Test fun anIconIsThisPhonesOwnAndCanGoBackToTheSuggestedOne() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        host.feed(1, "Backups")
        settings()
        tap("Icon")
        compose.onNodeWithContentDescription("Backup").assertIsSelected()
        compose.onNodeWithContentDescription("Car").performScrollTo().performClick()
        compose.waitForIdle()
        reveal("Car")
        compose.onNodeWithText("Car").assertIsDisplayed()
        FeedIcons.init(app)
        assertEquals(mapOf(FakeFeedsHost.feedId(1) to FeedIcon.CAR), FeedIcons.chosen.value)
        tap("Icon")
        tap("Automatic")
        compose.onNodeWithText("Backup").assertIsDisplayed()
        FeedIcons.init(app)
        assertTrue(FeedIcons.chosen.value.isEmpty())
        assertTrue(host.calls.none { it.method != "GET" })
    }

    @Test fun theInboxDotChoiceIsThisPhonesOwnAndGoesWithTheFeed() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        FeedDots.init(app)
        host.report(host.feed(1, "Backups"), 1, "Done")
        settings()
        reveal("Inbox dot")
        compose.onNodeWithText("Critical only leaves ordinary reports waiting without lighting the dot.").assertExists()
        tap("All reports")
        tap("Critical only")
        FeedDots.init(app)
        assertEquals(setOf("home|default|${FakeFeedsHost.feedId(1)}"), FeedDots.criticalOnly.value)
        assertEquals(0, store.state.value.dotUnread(FeedDots.criticalOnly.value))
        // Nothing went to the host, so nothing was marked read.
        assertTrue(host.calls.none { it.method != "GET" })
        assertEquals(1, store.state.value.unread)
        tap("Delete Feed…")
        tap("Delete")
        assertTrue(deleted)
        FeedDots.init(app)
        assertTrue(FeedDots.criticalOnly.value.isEmpty())
    }

    @Test fun aChangeSendsOnlyWhatItChanges() {
        host.feed(1, "Backups") { it.copy(group = "Home", push = FeedPush.NOTIFY) }
        settings()
        tap("Muted")
        tap("Name")
        compose.onNode(hasSetTextAction()).performTextReplacement("  Nightly backups ")
        tap("Save")
        assertEquals(listOf("""{"muted":true}""", """{"name":"Nightly backups"}"""), changes("PATCH"))
        compose.onAllNodesWithText("Nightly backups").onFirst().assertIsDisplayed()
        assertEquals("Home", host.feeds.getValue("default").single().group)
    }

    @Test fun shorterHistoryWarnsThatReportsGoAtOnce() {
        host.feed(1, "Backups")
        settings()
        compose.onNodeWithText("30 days").performScrollTo().assertIsDisplayed()
        tap("Keep reports")
        compose.onNode(hasSetTextAction()).performTextReplacement("400")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("7")
        compose.onNodeWithText("Reports older than this are deleted from the host now, for every device.").assertIsDisplayed()
        tap("Save")
        assertEquals(listOf("""{"keep_days":7}"""), changes("PATCH"))
    }

    @Test fun theTokenIsReadOnlyToBeCopied() {
        host.feed(1, "Backups")
        settings()
        assertTrue(compose.onAllNodesWithText(FakeFeedsHost.TOKEN, substring = true).fetchSemanticsNodes().isEmpty())
        assertFalse(store.state.value.toString().contains(FakeFeedsHost.TOKEN))
        tap("Token")
        assertEquals(FakeFeedsHost.TOKEN, clip()!!.getItemAt(0).text)
        assertTrue(clip()!!.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertFalse(changes.state.value.toString().contains(FakeFeedsHost.TOKEN))
        tap("New Token…")
        assertTrue(changes("POST").isEmpty())
        tap("Keep the Old One for a Day")
        assertEquals(listOf("""{"keep_old":true}"""), changes("POST"))
        tap("Copy a Test Command")
        assertTrue("Bearer cf_fictional_new_token" in clip()!!.getItemAt(0).text)
        assertTrue(clip()!!.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
    }

    @Test fun theListenerChangesOnlyOnceConfirmed() {
        host.feed(1, "Backups")
        host.listener = FeedListener(enabled = true, state = "taken")
        settings()
        reveal("Port 8650 is in use")
        compose.onNodeWithText("Port 8650 is in use").performScrollTo().assertIsDisplayed()
        tap("Port")
        compose.onNode(hasSetTextAction()).performTextReplacement("80")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("8651")
        tap("Save")
        tap("Reachable from")
        tap("The network")
        assertEquals(listOf("""{"port":8651}"""), changes("PUT"))
        tap("Change")
        tap("Take reports")
        tap("Cancel")
        assertEquals(listOf("""{"port":8651}""", """{"bind":"network"}"""), changes("PUT"))
        assertTrue(host.listener.enabled)
    }

    @Test fun aListenerThatIsOnButSilentIsNotCalledOff() {
        host.feed(1, "Backups")
        host.listener = FeedListener(enabled = true, state = "off")
        settings()
        reveal("choose another port below")
        reveal("Not listening")
        assertTrue(compose.onAllNodesWithText("Turn it on below", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun noTestCommandGoesToAPortAnotherProgramHas() {
        host.feed(1, "Backups")
        host.listener = FeedListener(enabled = true, state = "taken")
        settings()
        reveal("Token")
        compose.onNodeWithText("Copy a Test Command").assertDoesNotExist()
    }

    @Test fun theAddressAndTestCommandUseTheListenerAsItIsNow() {
        host.feed(1, "Backups")
        settings()
        host.listener = host.listener.copy(port = 8652)
        tap("Address")
        assertTrue(":8652/" in clip()!!.getItemAt(0).text)
        host.listener = host.listener.copy(port = 8651)
        tap("Copy a Test Command")
        assertTrue(":8651/" in clip()!!.getItemAt(0).text)
        host.listener = host.listener.copy(state = "taken")
        tap("Copy a Test Command")
        reveal("Port 8651 is in use")
        compose.onNodeWithText("Copy a Test Command").assertDoesNotExist()
    }

    @Test fun aFailedReadShowsOverTheFeedReadBefore() {
        host.feed(1, "Backups")
        settings()
        host.before = { if (it.method == "GET") throw DashboardHttpException(502, "bad gateway") }
        compose.onNodeWithContentDescription("Refresh").performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); store.state.value.failed.isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText(store.state.value.failed.getValue("default")).assertIsDisplayed()
    }

    @Test fun onlyTheOwnerChangesTheListener() {
        host.feed(1, "Backups")
        host.before = { if (it.method == "PUT") throw DashboardHttpException(403, "answers the dashboard's owner only") }
        settings()
        tap("Take reports")
        tap("Turn Off")
        assertTrue("Only the host's owner can change it." in changes.state.value.failure.orEmpty())
        assertTrue(host.listener.enabled)
    }

    @Test fun deletingAsksFirst() {
        host.report(host.feed(1, "Backups"), 1, "Done")
        settings()
        tap("Delete Feed…")
        tap("Cancel")
        assertTrue(changes("DELETE").isEmpty())
        tap("Delete Feed…")
        tap("Delete")
        assertTrue(deleted)
        assertTrue(host.reports.getValue("default").isEmpty())
    }

    @Test fun aFeedGoneMeanwhileSaysSo() {
        settings()
        compose.onNodeWithText("This feed is gone from its host.").assertIsDisplayed()
    }

    @Test fun aNewFeedGoesToTheProfileChosenAndExplainsTheListener() {
        sources = listOf(FeedSource("default"), FeedSource("work", "Work"))
        host.listener = FeedListener()
        create()
        reveal("The first feed also turns on")
        compose.onNodeWithText("The first feed also turns on the host's listener", substring = true).performScrollTo().assertIsDisplayed()
        reveal("Create")
        compose.onNodeWithText("Create").assertIsNotEnabled()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasSetTextAction())
        compose.onNode(hasSetTextAction()).performTextInput("Deploys")
        tap("Keep in")
        tap("Work")
        tap("Notifications")
        tap("Notify")
        tap("Create")
        assertEquals(listOf("work Deploys NOTIFY"), made)
        assertEquals(listOf("work"), host.calls.filter { it.method == "POST" }.map { it.profile })
    }

    @Test fun aLostAnswerFindsTheFeedInsteadOfMakingAnother() {
        create()
        host.afterWrite = { throw IOException("timeout") }
        compose.onNode(hasSetTextAction()).performTextInput("Deploys")
        tap("Create")
        assertEquals(listOf("default Deploys BADGE"), made)
        assertEquals(1, changes("POST").size)
    }

    @Test fun aLostAnswerThatCannotBeCheckedSaysTheFeedMayExist() {
        create()
        host.afterWrite = { host.before = { throw IOException("offline") }; throw IOException("timeout") }
        compose.onNode(hasSetTextAction()).performTextInput("Deploys")
        tap("Create")
        compose.onNodeWithText("the feed may exist already", substring = true).assertIsDisplayed()
        assertEquals(1, changes("POST").size)
        assertTrue(made.isEmpty())
    }

    @Test fun aFeedMadeUnderAnotherNameIsNotTakenForLost() {
        create()
        host.before = {
            if (it.method == "POST") {
                host.feed(9, "Deploys (2)")
                throw IOException("timeout")
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Deploys")
        tap("Create")
        compose.onNodeWithText("the feed may exist already", substring = true).assertIsDisplayed()
        assertTrue(made.isEmpty())
    }

    @Test fun aFeedMadeWhileThePageWasRotatedStillOpens() {
        val answer = CompletableDeferred<Unit>()
        host.before = { if (it.method == "POST") answer.await() }
        val page = StateRestorationTester(compose)
        page.setContent {
            MaterialTheme { FeedCreateScreen(store, changes, { profile, feed -> made += "$profile ${feed.name} ${feed.push}" }, {}) }
        }
        scope.launch { store.refresh() }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextInput("Deploys")
        tap("Create")
        page.emulateSavedInstanceStateRestore()
        answer.complete(Unit)
        compose.waitForIdle()
        assertEquals(listOf("default Deploys BADGE"), made)
    }

    @Test fun theHostsOwnReasonShowsWhenItRefuses() {
        host.before = { if (it.method == "POST" && it.path == FeedsApi.PATH) throw DashboardHttpException(409, "A profile keeps at most 500 feeds") }
        create()
        compose.onNode(hasSetTextAction()).performTextInput("One more")
        tap("Create")
        compose.onNodeWithText("A profile keeps at most 500 feeds").assertIsDisplayed()
        reveal("Create")
        compose.onNodeWithText("Create").assertIsEnabled()
    }

    @Test fun theSwitchSendsOnlyPermissionAndARefusalLeavesItOff() {
        host.feed(1, "Backups") { it.copy(hermesReports = false, inboxDot = FeedDot.WARNING) }
        settings()
        val title = "Let Hermes file reports"
        tap(title)
        assertEquals(true, store.state.value.rows.single().feed.hermesReports)
        tap(title)
        host.before = { if (it.method == "PATCH") throw DashboardHttpException(409, "Change refused") }
        tap(title)
        compose.onNodeWithText("Change refused").assertIsDisplayed()
        assertEquals(false, store.state.value.rows.single().feed.hermesReports)
        assertEquals(FeedDot.WARNING, store.state.value.rows.single().feed.inboxDot)
        assertEquals(listOf(true, false, true).map { """{"hermes_reports":$it}""" }, changes("PATCH"))
    }

    @Test fun theFourChoicesChangeOnlyTheDot() {
        host.feed(1, "Backups") { it.copy(inboxDot = FeedDot.ALL) }
        settings()
        val choices = listOf(FeedDot.WARNING, FeedDot.CRITICAL, FeedDot.NEVER, FeedDot.ALL)
        for (choice in choices) {
            tap("Inbox dot")
            tap(choice.title)
            assertEquals(choice, store.state.value.rows.single().feed.inboxDot)
        }
        assertEquals(choices.map { """{"inbox_dot":"${it.wire}"}""" }, changes("PATCH"))
        reveal("Sending reports")
        compose.onNodeWithText("Let Hermes file reports").assertDoesNotExist()
    }
}
