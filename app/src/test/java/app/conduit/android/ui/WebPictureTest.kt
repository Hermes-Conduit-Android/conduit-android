package app.conduit.android.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import coil3.ColorImage
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A reply's picture from another website waits for a tap, and says so (#591). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class WebPictureTest {
    @get:Rule val compose = createComposeRule()

    private val loaded = CopyOnWriteArrayList<String>()
    private val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication()).components {
        add(Fetcher.Factory<Uri> { uri, _, _ ->
            Fetcher {
                loaded += uri.toString()
                ImageFetchResult(ColorImage(width = 40, height = 40), false, DataSource.MEMORY)
            }
        })
    }.build()

    private fun show(url: String) = compose.setContent {
        MaterialTheme {
            MarkdownContent("![Lighthouse at dusk]($url)", imageLoader = loader, pictureBaseUrl = "https://hermes.example.org")
        }
    }

    @Test fun webPictureSaysItLoadsOnATapAndWaitsForIt() {
        val url = "https://example.com/lighthouse.jpg"
        show(url)

        compose.onNodeWithText("Tap to load picture")
            .assertTextEquals("Lighthouse at dusk", "example.com", "Tap to load picture")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher("click label is Show") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Show" })
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assertHeightIsAtLeast(48.dp)
        assertEquals(emptyList<String>(), loaded)

        compose.onNodeWithText("Tap to load picture").performClick()
        compose.waitUntil { loaded.isNotEmpty() }
        assertEquals(listOf(url), loaded)
        compose.onNodeWithContentDescription("Lighthouse at dusk").assertExists()
        compose.onNodeWithText("Tap to load picture").assertDoesNotExist()
    }

    @Test fun pictureFromTheDashboardLoadsWithoutATap() {
        show("https://hermes.example.org/lighthouse.jpg")
        compose.waitUntil { loaded.isNotEmpty() }
        compose.onNodeWithText("Tap to load picture").assertDoesNotExist()
    }
}
