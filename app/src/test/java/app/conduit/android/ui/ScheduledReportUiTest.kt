package app.conduit.android.ui

import android.app.Application
import android.content.ClipboardManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import coil3.ColorImage
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class ScheduledReportUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun previewExpansionAndQuote() {
        val body = "# Today\n1\n2\n3\n4\n5\nLast line"
        val message = ChatMessage(
            "daily", Role.System,
            "[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n$body",
            displayKind = "internal_notification",
        )
        val app = RuntimeEnvironment.getApplication()
        val saved = ChatDeviceSettings.values.value
        var quoted = ""
        try {
            ChatDeviceSettings.update(app) { it.copy(openReportsInFull = false) }
            compose.setContent { MaterialTheme { MessageItem(message, onQuote = { quoted = it }) } }
            compose.onNodeWithText("Daily").assertIsDisplayed()
            compose.onNodeWithText("Last line", substring = true).assertDoesNotExist()
            compose.runOnIdle { ChatDeviceSettings.update(app) { it.copy(openReportsInFull = true) } }
            compose.onNodeWithText("Last line", substring = true).assertExists()
            compose.onNodeWithText("Show less").performClick()
            compose.onNodeWithText("Show all").performClick()
            compose.onNodeWithText("Quote").performClick()
            assertEquals("Daily\n$body", quoted)
        } finally {
            ChatDeviceSettings.update(app) { saved }
        }
    }

    private fun report(text: String) = ChatMessage("r", Role.System, text, displayKind = "internal_notification")

    @Test fun reportTheBotActsOnIsOneLineThatOpens() {
        val message = report("[Cronjob \"Stock check\" output — scheduled job, not the user.]\n\nTwo items low.")
        compose.setContent { MaterialTheme { MessageItem(message) } }
        compose.onNodeWithText("[Cronjob", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Two items low.").assertDoesNotExist()
        compose.onNodeWithText("Show all").assertDoesNotExist()
        compose.onNodeWithText("Stock check").performClick()
        compose.onNodeWithText("Two items low.").assertExists()
        compose.onNodeWithText("Show less").performClick()
        compose.onNodeWithText("Two items low.").assertDoesNotExist()
    }

    @Test fun reportTheBotActsOnStacksItsTimeAtLargeText() {
        val name = "Weekly garden, greenhouse and balcony plan"
        val message = report("[Cronjob \"$name\" output]\n\nWater the tomatoes.").copy(timestamp = 1_800_000_000.0)
        var scale by mutableFloatStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                MaterialTheme { MessageItem(message) }
            }
        }
        fun lines() = mutableListOf<TextLayoutResult>().also { found ->
            compose.onNodeWithText(name, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(found) }
        }.single().layoutInput.maxLines
        assertEquals(1, lines())
        compose.runOnIdle { scale = 1.5f }
        assertEquals(2, lines())
        val nameBox = compose.onNodeWithText(name, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val timeBox = compose.onNode(hasText(":", substring = true), useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(timeBox.top >= nameBox.bottom)
    }

    @Test fun reportTheBotActsOnWithNoWordsDoesNotOpen() {
        compose.setContent { MaterialTheme { MessageItem(report("[Cronjob \"Stock check\" output]")) } }
        compose.onNodeWithText("Stock check").assertIsNotEnabled()
    }

    @Test fun longJobNameTakesTwoLines() {
        val name = "Weekly garden, greenhouse and balcony plan"
        compose.setContent { MaterialTheme { MessageItem(report("[Cron job \"$name\" report: shown in the chat, no reply asked for]\n\nWater the tomatoes.")) } }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(name).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(2, layouts.single().layoutInput.maxLines)
    }

    @Test fun copyTakesTheReportAsPlainText() {
        val message = report("[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n# Today\n**Walk**\n@image:/demo/plot.png")
        compose.setContent { MaterialTheme { MessageItem(message) } }
        compose.onNodeWithContentDescription("Copy").performClick()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals("Today\nWalk\nplot.png", clipboard.primaryClip?.getItemAt(0)?.text.toString())
    }

    @Test fun pictureOpensFromTheOpenReport() {
        var opened = ""
        val asked = mutableListOf<String>()
        val message = report("[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n@image:/demo/plot.png")
        val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).components {
            add(Fetcher.Factory<Uri> { _, _, _ -> Fetcher { ImageFetchResult(ColorImage(width = 40, height = 40), false, DataSource.MEMORY) } })
        }.build()
        compose.setContent {
            MaterialTheme { MessageItem(message, imageLoader = loader, resolvePicture = { it.also(asked::add) }, onOpenPicture = { opened = it }) }
        }
        compose.onNodeWithText("plot.png").assertExists()
        assertEquals(emptyList<String>(), asked)
        compose.onNodeWithText("Show all").performClick()
        compose.onNodeWithContentDescription("plot.png").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("/demo/plot.png", opened)
    }

    @Test fun pictureThatCannotLoadShowsItsName() {
        val message = report("[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n@image:/demo/plot.png")
        val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).components {
            add(Fetcher.Factory<Uri> { _, _, _ -> Fetcher { error("gone") } })
        }.build()
        compose.setContent { MaterialTheme { MessageItem(message, imageLoader = loader) } }
        compose.onNodeWithText("Show all").performClick()
        compose.waitUntil { compose.onAllNodesWithText("plot.png").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Image unavailable").assertDoesNotExist()
        compose.onNodeWithText("/demo", substring = true).assertDoesNotExist()
    }

    /** Where the second item of a two-item list starts, below the first. */
    private fun listStep(message: ChatMessage, first: String, second: String): Float {
        compose.setContent { MaterialTheme { MessageItem(message) } }
        compose.onNodeWithText("Show all").performClick()
        val top = compose.onNodeWithText(first).getUnclippedBoundsInRoot()
        return compose.onNodeWithText(second).getUnclippedBoundsInRoot().top.value - top.bottom.value
    }

    @Test fun longListItemsGetMoreSpace() {
        val long = "Ask the building manager whether the spare parking bay is free next week"
        assertEquals(10f, listStep(report("[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n- $long\n- Milk"), long, "Milk"), 0.6f)
    }

    @Test fun longListItemsOutsideAReportKeepTheirSpace() {
        val long = "Ask the building manager whether the spare parking bay is free next week"
        compose.setContent { MaterialTheme { MarkdownContent("- $long\n- Milk") } }
        val top = compose.onNodeWithText(long).getUnclippedBoundsInRoot()
        assertEquals(6f, compose.onNodeWithText("Milk").getUnclippedBoundsInRoot().top.value - top.bottom.value, 0.6f)
    }

    @Test fun shortListItemsKeepTheirSpace() =
        assertEquals(6f, listStep(report("[Cron job \"Daily\" report: shown in the chat, no reply asked for]\n\n- Bread\n- Milk"), "Bread", "Milk"), 0.6f)
}
